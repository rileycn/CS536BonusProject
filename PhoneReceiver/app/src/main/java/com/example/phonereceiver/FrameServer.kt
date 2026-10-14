package com.example.phonereceiver

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class Frame(val captureTs: Long, val recvTs: Long, val jpeg: ByteArray)

class FrameServer(
    private val onFrame: (Frame) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onTrigger: () -> Unit
) {
    val latest = AtomicReference<Frame?>(null)
    @Volatile private var glassesOut: DataOutputStream? = null
    @Volatile private var running = false
    private var tcp: ServerSocket? = null
    private var http: ServerSocket? = null

    fun start() {
        running = true
        thread(name = "tcp-in") {
            tcp = ServerSocket(5000)
            while (running) {
                try {
                    val s = tcp!!.accept()
                    onStatus("Glasses connected: ${s.inetAddress.hostAddress}")
                    handleGlasses(s)
                    onStatus("Glasses disconnected")
                } catch (e: Exception) { if (running) onStatus("TCP error: ${e.message}") }
            }
        }
        thread(name = "http-out") {
            http = ServerSocket(8080)
            while (running) {
                try {
                    val c = http!!.accept()
                    thread { serveMjpeg(c) }
                } catch (_: Exception) {}
            }
        }
    }

    /** Sends "title\nbody" text to the glasses. Safe to call from any thread. */
    fun sendToGlasses(text: String) {
        val o = glassesOut ?: return
        try {
            val b = text.toByteArray()
            synchronized(o) { o.writeInt(b.size); o.write(b); o.flush() }
        } catch (_: Exception) {}
    }

    private fun handleGlasses(s: Socket) {
        s.tcpNoDelay = true
        val inp = DataInputStream(s.getInputStream().buffered(64 * 1024))
        glassesOut = DataOutputStream(s.getOutputStream())
        try {
            while (running) {
                when (inp.readByte().toInt()) {
                    0 -> { // frame
                        val ts = inp.readLong()
                        val len = inp.readInt()
                        if (len <= 0 || len > 5_000_000) return
                        val buf = ByteArray(len)
                        inp.readFully(buf)
                        val f = Frame(ts, System.currentTimeMillis(), buf)
                        latest.set(f)
                        onFrame(f)
                    }
                    1 -> onTrigger() // tap on the glasses
                    else -> return
                }
            }
        } catch (_: Exception) {
        } finally {
            glassesOut = null
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun serveMjpeg(c: Socket) {
        try {
            c.getInputStream().bufferedReader().readLine()
            val o = c.getOutputStream()
            o.write(("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
            var lastSent: Frame? = null
            while (running && !c.isClosed) {
                val f = latest.get()
                if (f == null || f === lastSent) { Thread.sleep(10); continue }
                o.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.jpeg.size}\r\n\r\n".toByteArray())
                o.write(f.jpeg); o.write("\r\n".toByteArray()); o.flush()
                lastSent = f
            }
        } catch (_: Exception) {
        } finally { try { c.close() } catch (_: Exception) {} }
    }

    fun stop() {
        running = false
        try { tcp?.close() } catch (_: Exception) {}
        try { http?.close() } catch (_: Exception) {}
    }
}