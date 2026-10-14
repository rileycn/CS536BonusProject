package com.example.phonereceiver

import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private lateinit var server: FrameServer
    private lateinit var image: ImageView
    private lateinit var info: TextView
    private lateinit var result: TextView
    private val searching = AtomicBoolean(false)
    private var count = 0
    private var lastTs = System.currentTimeMillis()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        info = TextView(this).apply { text = "Waiting for glasses...\n${ipHint()}" }
        val btn = Button(this).apply {
            text = "Search what the glasses see"
            setOnClickListener { runSearch() }
        }
        result = TextView(this).apply { textSize = 18f; setPadding(0, 16, 0, 16) }
        image = ImageView(this).apply { adjustViewBounds = true }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            addView(info); addView(btn); addView(result); addView(image)
        })

        server = FrameServer(
            onFrame = { f ->
                val bmp = BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size)
                count++
                val now = System.currentTimeMillis()
                runOnUiThread {
                    image.setImageBitmap(bmp)
                    if (now - lastTs >= 1000) {
                        info.text = "%d fps\n%s".format(count, ipHint())
                        count = 0; lastTs = now
                    }
                }
            },
            onStatus = { msg -> runOnUiThread { info.text = "$msg\n${ipHint()}" } },
            onTrigger = { runSearch() }
        )
        server.start()
    }

    private fun runSearch() {
        if (!searching.compareAndSet(false, true)) return // already busy
        val frame = server.latest.get()
        if (frame == null) {
            searching.set(false)
            runOnUiThread { result.text = "No frame yet" }
            return
        }
        thread(name = "lens") {
            val t0 = System.currentTimeMillis()
            server.sendToGlasses("Searching...")
            runOnUiThread { result.text = "Searching..." }
            var ok = true
            val text = try {
                VisionClient.describe(frame.jpeg)
            } catch (e: Exception) {
                ok = false
                Log.e("Lens", "search failed", e)
                "Search failed\n${(e.message ?: "unknown error").take(80)}"
            }
            val ms = System.currentTimeMillis() - t0
            Log.i("Lens", "latency=${ms}ms ok=$ok")   // handy for Part C
            server.sendToGlasses(text)
            runOnUiThread { result.text = "$text\n\n($ms ms)" }
            searching.set(false)
        }
    }

    private fun ipHint(): String {
        val ips = NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress && it.hostAddress?.contains(":") == false }
            .map { it.hostAddress }
        return "Laptop: http://${ips.firstOrNull() ?: "<phone-ip>"}:8080/"
    }

    override fun onDestroy() { super.onDestroy(); server.stop() }
}