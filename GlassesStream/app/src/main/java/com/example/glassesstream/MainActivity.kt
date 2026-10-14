package com.example.glassesstream

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var socket: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var phoneIp: String? = null
    private lateinit var status: TextView
    private var frames = 0
    private var lastFpsTs = System.currentTimeMillis()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ipBox = EditText(this).apply { hint = "Phone IP (e.g. 192.168.43.1)" }
        val btn = Button(this).apply { text = "Start streaming" }
        status = TextView(this).apply { text = "Idle" }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(ipBox); addView(btn); addView(status)
        })

        btn.setOnClickListener {
            phoneIp = ipBox.text.toString().trim()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) startCamera()
            else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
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
                // Some glasses expose the camera as "front"; fall back
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun ensureConnected(): Boolean {
        if (out != null) return true
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(phoneIp, 5000), 2000)
            socket = s
            out = DataOutputStream(s.getOutputStream().buffered(64 * 1024))
            runOnUiThread { status.text = "Connected to $phoneIp" }
            true
        } catch (e: Exception) {
            runOnUiThread { status.text = "Connecting... (${e.message})" }
            Thread.sleep(500)
            false
        }
    }

    private fun sendFrame(proxy: ImageProxy) {
        try {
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

            out!!.apply {
                writeLong(System.currentTimeMillis()) // capture timestamp (useful for Part C)
                writeInt(jpeg.size)
                write(jpeg)
                flush()
            }
            frames++
            val now = System.currentTimeMillis()
            if (now - lastFpsTs >= 1000) {
                val fps = frames * 1000f / (now - lastFpsTs)
                frames = 0; lastFpsTs = now
                runOnUiThread { status.text = "Streaming %.1f fps, %d KB/frame".format(fps, jpeg.size / 1024) }
            }
        } catch (e: Exception) {
            Log.e("Glasses", "send failed", e)
            try { socket?.close() } catch (_: Exception) {}
            out = null; socket = null   // triggers reconnect on next frame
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