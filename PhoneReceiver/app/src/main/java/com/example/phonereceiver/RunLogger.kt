package com.example.phonereceiver

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Writes one CSV per run: t_ms,event,a,b,c,d,e,f   (t_ms = phone wall clock)
 *   start  a=scenario b=model c=stall_threshold_ms
 *   sec    a=fps b=up_bps c=down_bps d=laptop_mjpeg_bps e=jitter_ms f=max_gap_ms     (once per second)
 *   frame  a=bytes b=inter-arrival_ms
 *   stall  a=gap_ms                                                                  (gap > STALL_MS)
 *   conn   a=connect|disconnect b=ip
 *   ping_rx a=seq        rtt a=rtt_ms b=seq
 *   search a=id b=api_ms c=ok(1/0) d=api_up_bytes e=api_down_bytes f=text_len
 *   t2r    a=id b=tap_to_result_ms c=glasses|phone
 *   error  a=where b=message         tap_dropped
 *   ctx    a=transport b=link_down_kbps c=link_up_kbps d=signal
 */
class RunLogger(private val ctx: Context, private val onLive: (String) -> Unit) {
    companion object { const val STALL_MS = 200L }

    // Always counting, so the live monitor works even when not recording
    val upBytes = AtomicLong()     // glasses -> phone
    val downBytes = AtomicLong()   // phone -> glasses
    val mjpegBytes = AtomicLong()  // phone -> laptop browser

    @Volatile
    var active = false
        private set
    var runId = ""
        private set

    private val logDir get() = File(ctx.getExternalFilesDir(null), "logs")
    private var writer: BufferedWriter? = null
    private var startMs = 0L
    private var lastFrameMs = 0L
    private val gaps = ArrayList<Long>()
    private var frames = 0
    private var prevUp = 0L
    private var prevDown = 0L
    private var prevMjpeg = 0L
    private var lastRtt = -1L
    private var stalls = 0
    private var drops = 0
    private var searches = 0
    private var searchFails = 0
    private var lastT2r = -1L
    private var lastApi = -1L
    private var tickCount = 0
    private val timer = Executors.newSingleThreadScheduledExecutor()

    init {
        timer.scheduleAtFixedRate({ try { tick() } catch (_: Exception) {} }, 1, 1, TimeUnit.SECONDS)
    }

    @Synchronized
    fun log(event: String, a: Any = "", b: Any = "", c: Any = "", d: Any = "", e: Any = "", f: Any = "") {
        val w = writer ?: return
        try {
            w.write("${System.currentTimeMillis()},$event,${s(a)},${s(b)},${s(c)},${s(d)},${s(e)},${s(f)}\n")
        } catch (_: Exception) {}
    }

    private fun s(x: Any) = x.toString().replace(',', ';').replace('\n', ' ').replace('\r', ' ')

    @Synchronized
    fun start(scenario: String): String {
        if (active) return runId
        val dir = logDir.apply { mkdirs() }
        val safe = scenario.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").ifEmpty { "run" }
        val n = (dir.listFiles()?.count { it.name.startsWith("${safe}_run") } ?: 0) + 1
        runId = "%s_run%02d".format(Locale.US, safe, n)
        writer = BufferedWriter(FileWriter(File(dir, "$runId.csv")))
        writer!!.write("t_ms,event,a,b,c,d,e,f\n")
        startMs = SystemClock.elapsedRealtime()
        gaps.clear(); frames = 0; lastFrameMs = 0L
        stalls = 0; drops = 0; searches = 0; searchFails = 0
        lastRtt = -1; lastT2r = -1; lastApi = -1; tickCount = 0
        prevUp = upBytes.get(); prevDown = downBytes.get(); prevMjpeg = mjpegBytes.get()
        active = true
        log("start", scenario, Build.MODEL, STALL_MS)
        logContext()
        return runId
    }

    @Synchronized
    fun stop(): String {
        if (!active) return ""
        log("stop")
        active = false
        try { writer?.flush(); writer?.close() } catch (_: Exception) {}
        writer = null
        return "$runId.csv"
    }

    // ---- events ----
    @Synchronized
    fun onFrame(size: Int) {
        val now = SystemClock.elapsedRealtime()
        var gap: Any = ""
        if (lastFrameMs != 0L) {
            val g = now - lastFrameMs
            gap = g
            gaps.add(g)
            if (g > STALL_MS) { stalls++; log("stall", g) }
        }
        lastFrameMs = now
        frames++
        log("frame", size, gap)
    }

    @Synchronized fun onConnect(ip: String) { lastFrameMs = 0L; log("conn", "connect", ip) }
    @Synchronized fun onDisconnect() { lastFrameMs = 0L; drops++; log("conn", "disconnect") }
    @Synchronized fun onPingRx(seq: Int) { log("ping_rx", seq) }
    @Synchronized fun onRtt(seq: Int, rtt: Long) { lastRtt = rtt; log("rtt", rtt, seq) }
    @Synchronized fun note(event: String, a: Any = "") { log(event, a) }

    @Synchronized
    fun onSearch(id: Int, apiMs: Long, ok: Boolean, up: Int, down: Int, len: Int, err: String) {
        searches++
        if (!ok) searchFails++
        lastApi = apiMs
        log("search", id, apiMs, if (ok) 1 else 0, up, down, len)
        if (!ok) log("error", "api", err)
    }

    @Synchronized
    fun onT2r(id: Int, ms: Long, source: String) { lastT2r = ms; log("t2r", id, ms, source) }

    private fun logContext() {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (caps == null) { log("ctx", "none"); return }
            val t = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                else -> "other"
            }
            val sig = if (Build.VERSION.SDK_INT >= 29) caps.signalStrength else Int.MIN_VALUE
            log("ctx", t, caps.linkDownstreamBandwidthKbps, caps.linkUpstreamBandwidthKbps, sig)
        } catch (_: Exception) {}
    }

    private fun tick() {
        val text: String
        synchronized(this) {
            val up = upBytes.get(); val dn = downBytes.get(); val mj = mjpegBytes.get()
            val dUp = up - prevUp; val dDn = dn - prevDown; val dMj = mj - prevMjpeg
            prevUp = up; prevDown = dn; prevMjpeg = mj

            val n = gaps.size
            val mean = if (n > 0) gaps.average() else 0.0
            var sq = 0.0
            for (g in gaps) sq += (g - mean) * (g - mean)
            val jitter = if (n > 1) sqrt(sq / n) else 0.0
            val maxGap = gaps.maxOrNull() ?: 0L
            val fps = frames
            gaps.clear(); frames = 0

            if (active) {
                log("sec", fps, dUp * 8, dDn * 8, dMj * 8, Math.round(jitter * 10) / 10.0, maxGap)
                tickCount++
                if (tickCount % 10 == 0) logContext()
                try { writer?.flush() } catch (_: Exception) {}
            }
            val el = if (active) (SystemClock.elapsedRealtime() - startMs) / 1000 else 0L
            val head = if (active) String.format(Locale.US, "REC %s  %02d:%02d", runId, el / 60, el % 60)
            else "not recording"
            fun v(x: Long) = if (x < 0) "-" else x.toString()
            text = head + "\n" + String.format(Locale.US,
                "fps %d | up %.2f Mbps | down %.1f kbps | laptop %.2f Mbps\n" +
                        "jitter %.1f ms | max gap %d ms | stalls %d | disconnects %d\n" +
                        "RTT %s ms | searches %d (%d failed)\n" +
                        "tap->result %s ms | API %s ms",
                fps, dUp * 8 / 1e6, dDn * 8 / 1e3, dMj * 8 / 1e6,
                jitter, maxGap, stalls, drops,
                v(lastRtt), searches, searchFails, v(lastT2r), v(lastApi))
        }
        onLive(text)
    }
}