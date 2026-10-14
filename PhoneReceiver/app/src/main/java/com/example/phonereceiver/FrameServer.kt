package com.example.phonereceiver

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class Frame(val captureTs: Long, val recvTs: Long, val jpeg: ByteArray)

/*
 * glasses -> phone message types (first byte)
 *   0 frame   : long ts, int len, jpeg
 *   1 trigger : long tapTs                       (glasses elapsedRealtime)
 *   2 ping    : int seq, long ts
 *   3 ack     : int searchId, long tapTs, long displayTs   (result shown on glasses)
 *   4 rtt     : int seq, int rttMs                (measured on glasses clock only)
 * phone -> glasses
 *   0 text    : bool isFinal, int searchId, long tapTs, int len, bytes
 *   1 pong    : int seq, long ts
 */
class FrameServer(
    private val log: RunLogger,
    private val onFrame: (Frame) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onTrigger: (Long) -> Unit,
    private val onAck: (Int, Long, Long) -> Unit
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

    fun sendText(isFinal: Boolean, id: Int, tapTs: Long, text: String) {
        val o = glassesOut ?: return
        try {
            val b = text.toByteArray()
            synchronized(o) {
                o.writeByte(0); o.writeBoolean(isFinal); o.writeInt(id); o.writeLong(tapTs)
                o.writeInt(b.size); o.write(b); o.flush()
            }
            log.downBytes.addAndGet(18L + b.size)
        } catch (_: Exception) {}
    }

    private fun sendPong(seq: Int, ts: Long) {
        val o = glassesOut ?: return
        try {
            synchronized(o) { o.writeByte(1); o.writeInt(seq); o.writeLong(ts); o.flush() }
            log.downBytes.addAndGet(13L)
        } catch (_: Exception) {}
    }

    private fun handleGlasses(s: Socket) {
        s.tcpNoDelay = true
        val inp = DataInputStream(s.getInputStream().buffered(64 * 1024))
        glassesOut = DataOutputStream(s.getOutputStream().buffered(4096))
        log.onConnect(s.inetAddress.hostAddress ?: "?")
        try {
            while (running) {
                when (inp.readByte().toInt()) {
                    0 -> {
                        val ts = inp.readLong()
                        val len = inp.readInt()
                        if (len <= 0 || len > 5_000_000) return
                        val buf = ByteArray(len)
                        inp.readFully(buf)
                        log.upBytes.addAndGet(13L + len)
                        log.onFrame(len)               // arrival time, before any decoding
                        val f = Frame(ts, System.currentTimeMillis(), buf)
                        latest.set(f)
                        onFrame(f)
                    }
                    1 -> { val ts = inp.readLong(); log.upBytes.addAndGet(9L); onTrigger(ts) }
                    2 -> {
                        val seq = inp.readInt(); val ts = inp.readLong()
                        log.upBytes.addAndGet(13L)
                        log.onPingRx(seq)
                        sendPong(seq, ts)
                    }
                    3 -> {
                        val id = inp.readInt(); val tapTs = inp.readLong(); val dTs = inp.readLong()
                        log.upBytes.addAndGet(21L)
                        onAck(id, tapTs, dTs)
                    }
                    4 -> {
                        val seq = inp.readInt(); val rtt = inp.readInt()
                        log.upBytes.addAndGet(9L)
                        log.onRtt(seq, rtt.toLong())
                    }
                    else -> return
                }
            }
        } catch (_: Exception) {
        } finally {
            glassesOut = null
            log.onDisconnect()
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
                val hdr = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.jpeg.size}\r\n\r\n".toByteArray()
                o.write(hdr); o.write(f.jpeg); o.write("\r\n".toByteArray()); o.flush()
                log.mjpegBytes.addAndGet(hdr.size + f.jpeg.size + 2L)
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