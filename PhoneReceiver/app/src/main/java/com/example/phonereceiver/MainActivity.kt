package com.example.phonereceiver

import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private lateinit var server: FrameServer
    private lateinit var logger: RunLogger
    private lateinit var image: ImageView
    private lateinit var live: TextView
    private lateinit var ipText: TextView
    private lateinit var result: TextView
    private lateinit var logBtn: Button
    private val searching = AtomicBoolean(false)
    private val decoding = AtomicBoolean(false)
    private val decoder = Executors.newSingleThreadExecutor()
    private val nextId = AtomicInteger(0)
    private val phoneStart = ConcurrentHashMap<Int, Long>()   // searches started from the phone button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getSharedPreferences("lens", MODE_PRIVATE)

        ipText = TextView(this).apply { text = "Waiting for glasses...\n${ipHint()}" }
        val scenarioBox = EditText(this).apply {
            hint = "Scenario, e.g. lab_5g"
            setSingleLine()
            setText(prefs.getString("scenario", "lab_5g"))
        }
        logBtn = Button(this).apply { text = "START logging" }
        live = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; text = "..." }
        val searchBtn = Button(this).apply {
            text = "Search what the glasses see"
            setOnClickListener { runSearch(0L) }
        }
        result = TextView(this).apply { textSize = 16f; setPadding(0, 12, 0, 12) }
        image = ImageView(this).apply { adjustViewBounds = true }

        logger = RunLogger(this) { t -> runOnUiThread { live.text = t } }

        logBtn.setOnClickListener {
            if (!logger.active) {
                val sc = scenarioBox.text.toString()
                prefs.edit().putString("scenario", sc).apply()
                val id = logger.start(sc)
                logBtn.text = "STOP logging ($id)"
            } else {
                val file = logger.stop()
                logBtn.text = "START logging"
                result.text = "Saved $file"
            }
        }

        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 24, 24, 24)
                addView(ipText); addView(scenarioBox); addView(logBtn); addView(live)
                addView(searchBtn); addView(result); addView(image)
            })
        })

        server = FrameServer(
            log = logger,
            onFrame = { f ->
                // decode off the receive thread, and skip frames if the decoder is busy,
                // so preview work never distorts the network measurements
                if (decoding.compareAndSet(false, true)) {
                    decoder.execute {
                        try {
                            val bmp = BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size)
                            runOnUiThread { image.setImageBitmap(bmp) }
                        } finally { decoding.set(false) }
                    }
                }
            },
            onStatus = { msg -> runOnUiThread { ipText.text = "$msg\n${ipHint()}" } },
            onTrigger = { tapTs -> runSearch(tapTs) },
            onAck = { id, tapTs, displayTs ->
                if (tapTs != 0L) {
                    logger.onT2r(id, displayTs - tapTs, "glasses")       // both stamps on the glasses clock
                } else {
                    phoneStart.remove(id)?.let {
                        logger.onT2r(id, SystemClock.elapsedRealtime() - it, "phone")
                    }
                }
            }
        )
        server.start()
    }

    /** tapTs = glasses tap time (glasses clock), or 0 if started from the phone button. */
    private fun runSearch(tapTs: Long) {
        if (!searching.compareAndSet(false, true)) { logger.note("tap_dropped"); return }
        val frame = server.latest.get()
        val id = nextId.incrementAndGet()
        if (tapTs == 0L) phoneStart[id] = SystemClock.elapsedRealtime()
        if (frame == null) {
            searching.set(false)
            server.sendText(true, id, tapTs, "No frame yet")
            runOnUiThread { result.text = "No frame yet" }
            return
        }
        thread(name = "lens") {
            server.sendText(false, id, tapTs, "Searching...")
            runOnUiThread { result.text = "Searching..." }
            val t0 = SystemClock.elapsedRealtime()
            var ok = true
            var up = 0
            var down = 0
            var err = ""
            val text = try {
                val r = VisionClient.describe(frame.jpeg)
                up = r.bytesUp; down = r.bytesDown
                r.text
            } catch (e: Exception) {
                ok = false
                err = e.message ?: "unknown error"
                Log.e("Lens", "search failed", e)
                "Search failed\n${err.take(80)}"
            }
            val ms = SystemClock.elapsedRealtime() - t0
            Log.i("Lens", "id=$id api_ms=$ms ok=$ok")
            logger.onSearch(id, ms, ok, up, down, text.length, err)
            server.sendText(true, id, tapTs, text)
            runOnUiThread { result.text = "$text\n\n(API $ms ms)" }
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

    override fun onDestroy() {
        super.onDestroy()
        logger.stop()
        server.stop()
    }
}