package com.example.phonereceiver

import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {
    private lateinit var server: FrameServer
    private lateinit var image: ImageView
    private lateinit var info: TextView
    private var count = 0
    private var lastTs = System.currentTimeMillis()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        image = ImageView(this).apply { adjustViewBounds = true }
        info = TextView(this).apply { text = "Waiting for glasses...\n${ipHint()}" }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(info); addView(image)
        })

        server = FrameServer(
            onFrame = { f ->
                val bmp = BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size)
                count++
                val now = System.currentTimeMillis()
                runOnUiThread {
                    image.setImageBitmap(bmp)
                    if (now - lastTs >= 1000) {
                        info.text = "%d fps | transit+skew: %d ms\n%s"
                            .format(count, f.recvTs - f.captureTs, ipHint())
                        count = 0; lastTs = now
                    }
                }
            },
            onStatus = { msg -> runOnUiThread { info.text = "$msg\n${ipHint()}" } }
        )
        server.start()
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