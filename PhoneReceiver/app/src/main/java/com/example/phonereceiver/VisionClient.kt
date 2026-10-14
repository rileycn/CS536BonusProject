package com.example.phonereceiver

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class VisionResult(val text: String, val bytesUp: Int, val bytesDown: Int)

object VisionClient {
    // Fast and cheap. Swap to "claude-sonnet-5-5" for better accuracy.
    private const val MODEL = "claude-haiku-5-5"

    private const val SYSTEM = "You are the search engine for a pair of smart glasses. " +
            "The user is looking at something and wants to know what it is. " +
            "Reply in plain text, no markdown. Line 1: a title of at most 5 words naming the main thing. " +
            "Then 2 or 3 short lines (at most 12 words each) with the most useful facts: " +
            "what it is, key details, and any text you can read. " +
            "If the image is unclear, say so briefly."

    fun describe(jpeg: ByteArray): VisionResult {
        val key = BuildConfig.ANTHROPIC_API_KEY
        if (key.isBlank()) throw IllegalStateException("No API key in local.properties")

        val image = JSONObject()
            .put("type", "image")
            .put("source", JSONObject()
                .put("type", "base64")
                .put("media_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)))
        val text = JSONObject().put("type", "text").put("text", "What am I looking at?")
        val body = JSONObject()
            .put("model", MODEL)
            .put("max_tokens", 300)
            .put("system", SYSTEM)
            .put("messages", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("content", JSONArray().put(image).put(text))))
        val payload = body.toString().toByteArray()

        val conn = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("x-api-key", key)
            setRequestProperty("anthropic-version", "2023-06-01")
            setRequestProperty("content-type", "application/json")
        }
        conn.outputStream.use { it.write(payload) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val resp = stream.bufferedReader().use { it.readText() }
        if (code !in 200..299) {
            val msg = try { JSONObject(resp).getJSONObject("error").getString("message") }
            catch (_: Exception) { resp.take(100) }
            throw RuntimeException("HTTP $code: $msg")
        }
        val content = JSONObject(resp).getJSONArray("content")
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val block = content.getJSONObject(i)
            if (block.optString("type") == "text") sb.append(block.getString("text"))
        }
        return VisionResult(sb.toString().trim(), payload.size, resp.toByteArray().size)
    }
}