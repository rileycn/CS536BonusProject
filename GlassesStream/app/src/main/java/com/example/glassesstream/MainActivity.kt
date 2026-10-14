package com.example.glassesstream

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import android.content.Context
import android.net.wifi.WifiManager
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MainActivity : AppCompatActivity() {

    private fun gatewayIp(): String? {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val gw = wm.dhcpInfo.gateway
            if (gw == 0) null
            else InetAddress.getByAddress(
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(gw).array()
            ).hostAddress
        } catch (e: Exception) { null }
    }

    companion object {
        const val PHONE_IP = "192.168.220.225"  // <-- CHANGE to the IP shown in the phone app
        const val PORT = 5000
        const val MIN_FRAME_MS = 66L            // ~15 fps cap
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val writeLock = Any()
    @Volatile private var socket: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    private lateinit var status: TextView
    private lateinit var title: TextView
    private lateinit var body: TextView
    private var lastSent = 0L
    private var lastTap = 0L
    private var frames = 0
    private var lastFpsTs = System.currentTimeMillis()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        title = TextView(this).apply { textSize = 26f; setTextColor(Color.YELLOW) }
        body = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE); setPadding(0, 8, 0, 8) }
        status = TextView(this).apply { textSize = 12f; setTextColor(Color.GRAY); text = "Starting..." }
        title.text = "Tap to search"

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)   // black = transparent on a see-through display
            setPadding(24, 16, 24, 16)
            addView(title); addView(body); addView(status)
        })

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED) startCamera()
        else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
    }

    // Tap on the touchpad, or Enter/D-pad center, triggers a search
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) { triggerSearch(); return true }
        return super.onTouchEvent(e)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == 314 /* INMO left single click */) {
            triggerSearch(); return true
        }
        return super.onKeyDown(keyCode, event)
    }


    private fun triggerSearch() {
        val now = System.currentTimeMillis()
        if (now - lastTap < 1500) return
        lastTap = now
        thread {
            try {
                val o = out ?: return@thread
                synchronized(writeLock) { o.writeByte(1); o.flush() }
            } catch (e: Exception) { Log.e("Glasses", "trigger failed", e) }
        }
    }

    private fun showResult(text: String) {
        val lines = text.trim().split("\n", limit = 2)
        runOnUiThread {
            title.text = lines[0]
            body.text = lines.getOrElse(1) { "" }
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(640, 480))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(executor) { proxy -> sendFrame(proxy) }
            provider.unbindAll()
            try {
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            } catch (e: Exception) {
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun ensureConnected(): Boolean {
        if (out != null) return true
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            val ip = gatewayIp() ?: PHONE_IP
            s.connect(InetSocketAddress(ip, PORT), 2000)
            socket = s
            out = DataOutputStream(s.getOutputStream().buffered(64 * 1024))
            runOnUiThread { status.text = "Connected to $ip" }


            // Reader: results coming back from the phone
            thread(name = "result-in") {
                try {
                    val inp = DataInputStream(s.getInputStream())
                    while (true) {
                        val n = inp.readInt()
                        if (n <= 0 || n > 100_000) break
                        val b = ByteArray(n)
                        inp.readFully(b)
                        showResult(String(b))
                    }
                } catch (_: Exception) {}
            }
            true
        } catch (e: Exception) {
            runOnUiThread { status.text = "Connecting... (${e.message})" }
            Thread.sleep(500)
            false
        }
    }

    private fun sendFrame(proxy: ImageProxy) {
        try {
            val now0 = System.currentTimeMillis()
            if (now0 - lastSent < MIN_FRAME_MS) return   // finally{} closes the proxy
            lastSent = now0
            if (!ensureConnected()) return

            val rotation = proxy.imageInfo.rotationDegrees
            var bmp = proxy.toBitmap()
            if (rotation != 0) {
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
                    Matrix().apply { postRotate(rotation.toFloat()) }, true)
            }
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 70, baos)
            val jpeg = baos.toByteArray()

            synchronized(writeLock) {
                out!!.apply {
                    writeByte(0)                          // message type: frame
                    writeLong(System.currentTimeMillis()) // capture timestamp
                    writeInt(jpeg.size)
                    write(jpeg)
                    flush()
                }
            }
            frames++
            val now = System.currentTimeMillis()
            if (now - lastFpsTs >= 1000) {
                val fps = frames * 1000f / (now - lastFpsTs)
                frames = 0; lastFpsTs = now
                runOnUiThread { status.text = "Streaming %.1f fps".format(fps) }
            }
        } catch (e: Exception) {
            Log.e("Glasses", "send failed", e)
            try { socket?.close() } catch (_: Exception) {}
            out = null; socket = null
        } finally {
            proxy.close()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { socket?.close() } catch (_: Exception) {}
        executor.shutdown()
    }
}