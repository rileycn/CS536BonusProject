package com.example.glassesstream

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.SystemClock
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import java.util.concurrent.Callable

const val ADAPTIVE = true          // set false to get the fixed-quality baseline

class MainActivity : AppCompatActivity() {

    companion object {
        const val PHONE_IP = "192.168.220.225"  // fallback if gateway auto-discovery fails
        const val PORT = 5757
        const val MIN_FRAME_MS = 66L            // ~15 fps cap
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val writeLock = Any()
    @Volatile private var socket: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var jpegQuality = 70
    private lateinit var status: TextView
    private lateinit var title: TextView
    private lateinit var body: TextView
    private var lastSent = 0L
    private var lastTap = 0L
    private var frames = 0
    private var lastFpsTs = System.currentTimeMillis()

    @Volatile private var lastPhoneIp: String? = null

    /** Finds the phone by trying the app's port across the local /24. Returns an already-connected socket. */
    private fun findPhone(): Socket? {
        lastPhoneIp?.let { ip ->   // fast path: reuse the last known address
            try { val s = Socket(); s.connect(InetSocketAddress(ip, PORT), 800); return s } catch (_: Exception) {}
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val me = wm.dhcpInfo.ipAddress
        if (me == 0) return null
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(me).array()
        val prefix = "${b[0].toInt() and 0xff}.${b[1].toInt() and 0xff}.${b[2].toInt() and 0xff}."
        val myLast = b[3].toInt() and 0xff
        val pool = Executors.newFixedThreadPool(64)
        return try {
            val tasks = (1..254).filter { it != myLast }.map { n ->
                Callable<Socket> {
                    val s = Socket()
                    try { s.connect(InetSocketAddress(prefix + n, PORT), 400); s }
                    catch (e: Exception) { try { s.close() } catch (_: Exception) {}; throw e }
                }
            }
            val s = pool.invokeAny(tasks, 5, TimeUnit.SECONDS)
            lastPhoneIp = s.inetAddress.hostAddress
            s
        } catch (e: Exception) { null } finally { pool.shutdownNow() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        title = TextView(this).apply { textSize = 26f; setTextColor(Color.YELLOW); text = "Tap to search" }
        body = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE); setPadding(0, 8, 0, 8) }
        status = TextView(this).apply { textSize = 12f; setTextColor(Color.GRAY); text = "Starting..." }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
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

    // ---- input: touchpad tap, Enter/D-pad, or INMO left single-click (314) ----
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) { triggerSearch(); return true }
        return super.onTouchEvent(e)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == 314) {
            triggerSearch(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun triggerSearch() {
        val ts = SystemClock.elapsedRealtime()          // tap time, glasses clock
        if (ts - lastTap < 1500) return
        lastTap = ts
        thread { send { it.writeByte(1); it.writeLong(ts) } }
    }

    /** Generic small-message sender (shares the lock with the frame writer). */
    private fun send(block: (DataOutputStream) -> Unit) {
        val o = out ?: return
        try {
            synchronized(writeLock) { block(o); o.flush() }
        } catch (e: Exception) { Log.e("Glasses", "send failed", e) }
    }

    /** Returns the glasses-clock time at which the text was actually put on screen. */
    private fun showResult(text: String): Long {
        val lines = text.trim().split("\n", limit = 2)
        val latch = CountDownLatch(1)
        var shown = SystemClock.elapsedRealtime()
        runOnUiThread {
            title.text = lines[0]
            body.text = lines.getOrElse(1) { "" }
            shown = SystemClock.elapsedRealtime()
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        return shown
    }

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
            val s = findPhone() ?: throw java.io.IOException("phone not found on this network")
            val ip = s.inetAddress.hostAddress
            s.tcpNoDelay = true
            socket = s
            out = DataOutputStream(s.getOutputStream().buffered(64 * 1024))
            runOnUiThread { status.text = "Connected to $ip" }

            // Reader: results and pongs coming back from the phone
            thread(name = "result-in") {
                try {
                    val inp = DataInputStream(s.getInputStream().buffered(8192))
                    while (true) {
                        when (inp.readByte().toInt()) {
                            0 -> {
                                val isFinal = inp.readBoolean()
                                val id = inp.readInt()
                                val tapTs = inp.readLong()
                                val n = inp.readInt()
                                if (n < 0 || n > 100_000) return@thread
                                val b = ByteArray(n)
                                inp.readFully(b)
                                val shown = showResult(String(b))
                                if (isFinal) send {
                                    it.writeByte(3); it.writeInt(id); it.writeLong(tapTs); it.writeLong(shown)
                                }
                            }
                            1 -> {
                                val seq = inp.readInt()
                                val ts = inp.readLong()
                                val rtt = SystemClock.elapsedRealtime() - ts   // same clock, no skew
                                if (ADAPTIVE) {
                                    jpegQuality = when {
                                        rtt > 150 -> (jpegQuality - 10).coerceAtLeast(40)   // congested: shrink frames
                                        rtt < 60  -> (jpegQuality + 5).coerceAtMost(80)     // healthy: recover quality
                                        else      -> jpegQuality
                                    }
                                }
                                send { it.writeByte(4); it.writeInt(seq); it.writeInt(rtt.toInt()) }
                            }
                            else -> return@thread
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    // phone went away: force a clean reconnect
                    if (socket === s) {
                        try { s.close() } catch (_: Exception) {}
                        out = null; socket = null
                    }
                }
            }

            // Ping once per second for RTT
            thread(name = "ping") {
                var seq = 0
                while (socket === s) {
                    send { it.writeByte(2); it.writeInt(seq++); it.writeLong(SystemClock.elapsedRealtime()) }
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { return@thread }
                }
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
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            val jpeg = baos.toByteArray()

            synchronized(writeLock) {
                out!!.apply {
                    writeByte(0)
                    writeLong(System.currentTimeMillis())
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