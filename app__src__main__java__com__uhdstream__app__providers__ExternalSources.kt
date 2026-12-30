package com.uhdstream.app.providers

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Entry point for user-added M3U playlists (Live TV). Blocking: call off the main thread.
 * Nothing here throws; failures come back as {"ok":false,"error":...}, so one broken playlist
 * never affects another.
 */
object ExternalSources {
    private const val MAX_PLAYLIST = 15 * 1024 * 1024
    private const val USER_AGENT = "UHDStream/1.0 (Android)"

    /** Pass either a playlist [url], or the [text] of a file the user picked. */
    fun playlist(url: String, text: String): String = guarded {
        val source = url.trim()
        val parsed = if (text.isNotEmpty()) PlaylistParser.parse(text) else {
            require(PlaylistParser.isHttp(source)) { "Playlist URL must start with http or https" }
            val (finalUrl, body) = get(source, MAX_PLAYLIST)
            PlaylistParser.parse(body, finalUrl)
        }
        check(parsed.channels.isNotEmpty()) {
            if (parsed.drmSkipped > 0) "No supported DRM channels found. Check DRM type and license URL."
            else "No playable channels found in this playlist"
        }
        val channels = JSONArray()
        parsed.channels.forEach { c ->
            val headers = JSONObject().put("User-Agent", USER_AGENT)
            c.headers.forEach { (k, v) -> headers.put(k, v) }
            channels.put(JSONObject().put("name", c.name).put("url", c.url).put("group", c.group)
                .put("logo", c.logo).put("type", PlaylistParser.typeOf(c.url)).put("headers", headers)
                .put("drmScheme", c.drmScheme).put("drmLicenseUrl", c.drmLicenseUrl)
                .put("drmHeaders", JSONObject(c.drmHeaders)))
        }
        JSONObject().put("ok", true).put("channels", channels).put("drmSkipped", parsed.drmSkipped)
            .put("unsupportedSkipped", parsed.unsupportedSkipped).put("truncated", parsed.truncated)
    }


    /**
     * Validate playlist entries before displaying them. Uses short range requests and,
     * for HLS, also checks the first media segment so stale playlist URLs are filtered.
     * Runs on the caller's worker thread; probes are bounded by a small fixed pool.
     */
    fun checkLiveChannels(raw: String): String = guarded {
        val input = JSONArray(raw)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(24)
        try {
            val tasks = (0 until input.length()).map { index ->
                val item = input.optJSONObject(index) ?: JSONObject()
                java.util.concurrent.Callable { if (isLiveChannelAvailable(item)) item else null }
            }
            // A single global deadline prevents a long playlist from making the UI
            // wait once per channel. Timed-out probes are treated as unavailable.
            val results = pool.invokeAll(tasks, 25, java.util.concurrent.TimeUnit.SECONDS)
            val good = JSONArray()
            results.forEach { future ->
                if (!future.isCancelled) {
                    try { future.get()?.let { good.put(it) } } catch (_: Exception) { }
                }
            }
            JSONObject().put("ok", true).put("channels", good)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun isLiveChannelAvailable(item: JSONObject): Boolean {
        val url = item.optString("url").trim()
        if (!PlaylistParser.isHttp(url)) return false
        val headers = item.optJSONObject("headers")
        return try {
            val c = openProbe(url, headers)
            val code = c.responseCode
            if (code !in 200..299) { c.disconnect(); return false }
            val mime = c.contentType.orEmpty().lowercase()
            val bytes = c.inputStream.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(2048)
                while (out.size() < 8192) {
                    val n = stream.read(buffer, 0, minOf(buffer.size, 8192 - out.size()))
                    if (n <= 0) break
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
            c.disconnect()
            if (bytes.isEmpty()) return false
            val body = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
            val hls = mime.contains("mpegurl") || body.startsWith("#EXTM3U")
            if (!hls) return true
            // A valid HLS manifest should contain at least one media/variant URI.
            val line = body.lineSequence().map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return false
            val segment = try { URL(URL(url), line).toString() } catch (_: Exception) { return false }
            val sc = openProbe(segment, headers)
            try { sc.responseCode in 200..299 } finally { sc.disconnect() }
        } catch (_: Exception) { false }
    }

    private fun openProbe(url: String, headers: JSONObject?): HttpURLConnection {
        var current = URL(url)
        repeat(5) {
            val c = current.openConnection() as HttpURLConnection
            c.connectTimeout = 4500
            c.readTimeout = 4500
            c.instanceFollowRedirects = false
            c.requestMethod = "GET"
            c.setRequestProperty("Range", "bytes=0-8191")
            c.setRequestProperty("User-Agent", USER_AGENT)
            c.setRequestProperty("Accept", "*/*")
            headers?.keys()?.forEach { key -> c.setRequestProperty(key, headers.optString(key)) }
            val code = c.responseCode
            if (code !in 300..399) return c
            val next = c.getHeaderField("Location")
            c.disconnect()
            current = URL(current, next ?: return c)
        }
        throw IllegalStateException("Too many redirects")
    }

    /** For stream links without a file extension: ask the server what kind of stream it is. */
    fun streamType(url: String, headersJson: String): String = guarded {
        val headers = JSONObject(headersJson.ifBlank { "{}" })
        val c = open(url, headers)
        try {
            val code = c.responseCode
            check(code in 200..299) { "HTTP $code from the stream server" }
            val mime = c.contentType.orEmpty().lowercase()
            val head = ByteArray(512)
            var n = 0
            if (!mime.contains("mpegurl") && !mime.contains("dash+xml")) {
                // A live stream never ends, so read only the first bytes
                while (n < head.size) {
                    val r = c.inputStream.read(head, n, head.size - n)
                    if (r <= 0) break
                    n += r
                    if (n >= 16) break
                }
            }
            val start = String(head, 0, n, Charsets.UTF_8).removePrefix("﻿").trimStart()
            val type = when {
                mime.contains("mpegurl") || start.startsWith("#EXTM3U") -> "m3u8"
                mime.contains("dash+xml") || start.contains("<MPD") -> "mpd"
                else -> "mp4"
            }
            JSONObject().put("ok", true).put("type", type)
        } finally {
            c.disconnect()
        }
    }

    private fun open(url: String, headers: JSONObject? = null): HttpURLConnection {
        var current = URL(url)
        // HttpURLConnection doesn't follow http <-> https redirects by itself
        repeat(6) {
            val c = current.openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", USER_AGENT)
            c.setRequestProperty("Accept", "*/*")
            headers?.keys()?.forEach { k -> c.setRequestProperty(k, headers.optString(k)) }
            val code = c.responseCode
            if (code !in 300..399) return c
            val next = c.getHeaderField("Location")
            c.disconnect()
            current = URL(current, next ?: throw IllegalStateException("HTTP $code without a destination"))
            check(PlaylistParser.isHttp(current.toString())) { "Redirected to an unsupported address" }
        }
        throw IllegalStateException("Too many redirects")
    }

    /** @return the URL after redirects and the body. */
    private fun get(url: String, cap: Int): Pair<String, String> {
        val c = open(url)
        try {
            val code = c.responseCode
            check(code in 200..299) { "HTTP $code" }
            val out = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                val deadline = System.currentTimeMillis() + 60_000
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    check(out.size() <= cap) { "Response is larger than ${cap / 1024 / 1024} MB" }
                    check(System.currentTimeMillis() < deadline) { "Download took too long" }
                }
            }
            return c.url.toString() to out.toString("UTF-8")
        } finally {
            c.disconnect()
        }
    }

    private inline fun guarded(block: () -> JSONObject): String = try {
        block().toString()
    } catch (t: Throwable) {
        val why = when (t) {
            is java.net.UnknownHostException -> "Server not found"
            is java.net.SocketTimeoutException -> "Timed out"
            is org.json.JSONException -> "The server did not return valid JSON"
            else -> t.message ?: t.javaClass.simpleName
        }
        JSONObject().put("ok", false).put("error", why.take(160)).toString()
    }
}
