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
