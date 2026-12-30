package com.uhdstream.app.providers

import java.net.URI
import java.net.URLDecoder

/**
 * M3U / M3U8 playlist parser, ported from MovieBox-TUI's src/providers/tv/parser.rs and extended
 * with request headers and Kodi-style DRM metadata. DRM entries are retained for the
 * Media3 DRM path; the mpv/FFmpeg path remains unchanged for clear streams.
 */
object PlaylistParser {
    const val MAX_CHANNELS = 15000

    data class Channel(
        val name: String,
        val url: String,
        val group: String = "",
        val logo: String = "",
        val headers: Map<String, String> = emptyMap(),
        val drmScheme: String = "",
        val drmLicenseUrl: String = "",
        val drmHeaders: Map<String, String> = emptyMap()
    )

    data class Result(val channels: List<Channel>, val drmSkipped: Int, val unsupportedSkipped: Int, val truncated: Boolean)

    private val ATTR = Regex("""([A-Za-z0-9_-]+)=(?:"([^"]*)"|'([^']*)')""")

    /** @param sourceUrl where the playlist came from ("" for a local file); used for relative entries. */
    fun parse(content: String, sourceUrl: String = ""): Result {
        val text = content.removePrefix("﻿")
        // The link is itself an HLS stream, not a channel list
        if (text.lineSequence().any { it.startsWith("#EXT-X-STREAM-INF") || it.startsWith("#EXT-X-TARGETDURATION") }) {
            val one = if (sourceUrl.isBlank()) emptyList() else listOf(Channel(nameFromUrl(sourceUrl), sourceUrl))
            return Result(one, 0, 0, false)
        }

        val out = ArrayList<Channel>()
        var drm = 0
        var unsupported = 0
        var truncated = false
        var name = ""
        var group = ""
        var logo = ""
        var drmScheme = ""
        var drmLicenseUrl = ""
        var drmHeaders = LinkedHashMap<String, String>()
        var headers = LinkedHashMap<String, String>()

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:", true) -> {
                    val comma = titleComma(line)
                    val head = if (comma >= 0) line.substring(0, comma) else line
                    val attrs = ATTR.findAll(head).associate {
                        it.groupValues[1].lowercase() to (it.groupValues[2].ifEmpty { it.groupValues[3] })
                    }
                    name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    if (name.isEmpty()) name = attrs["tvg-name"].orEmpty()
                    group = attrs["group-title"].orEmpty().ifEmpty { group }
                    logo = attrs["tvg-logo"].orEmpty()
                }
                line.startsWith("#EXTGRP:", true) -> group = line.substringAfter(':').trim()
                line.startsWith("#EXTVLCOPT:", true) -> {
                    val opt = line.substringAfter(':')
                    val value = opt.substringAfter('=', "").trim()
                    when (opt.substringBefore('=').trim().lowercase()) {
                        "http-user-agent" -> headers["User-Agent"] = value
                        "http-referrer", "http-referer" -> headers["Referer"] = value
                        "http-origin" -> headers["Origin"] = value
                    }
                }
                line.startsWith("#EXTHTTP:", true) -> {
                    val rawJson = line.substringAfter(':').trim()
                    try {
                        val obj = org.json.JSONObject(rawJson)
                        obj.keys().forEach { k ->
                            val v = obj.optString(k, "").trim()
                            if (k.isNotBlank() && v.isNotEmpty()) {
                                val hk = when (k.lowercase()) {
                                    "cookie" -> "Cookie"
                                    "user-agent" -> "User-Agent"
                                    "referer", "referrer" -> "Referer"
                                    "origin" -> "Origin"
                                    else -> k
                                }
                                headers[hk] = v
                            }
                        }
                    } catch (_: Exception) {}
                }
                line.startsWith("#KODIPROP:", true) -> {
                    val prop = line.substringAfter(':').trim()
                    val key = prop.substringBefore('=', "").trim().lowercase()
                    val value = prop.substringAfter('=', "").trim()
                    when (key) {
                        "inputstream.adaptive.license_type" -> drmScheme = when (value.lowercase()) {
                            "com.widevine.alpha", "widevine" -> "widevine"
                            "com.microsoft.playready", "playready" -> "playready"
                            "org.w3.clearkey", "clearkey" -> "clearkey"
                            else -> value.lowercase()
                        }
                        "inputstream.adaptive.license_key" -> {
                            // Kodi syntax: URL|Header=value&Header2=value|... . Only the
                            // license URL and request headers are needed by Media3.
                            val parts = value.split('|')
                            drmLicenseUrl = parts.firstOrNull().orEmpty().trim()
                            val headerPart = parts.getOrNull(1).orEmpty()
                            headerPart.split('&').forEach { pair ->
                                if (!pair.contains('=')) return@forEach
                                val hk = pair.substringBefore('=').trim()
                                val hv = pair.substringAfter('=').trim()
                                if (hk.isNotEmpty()) drmHeaders[hk] = hv
                            }
                        }
                    }
                }
                line.startsWith("#") -> {}
                else -> {
                    var url = line.substringBefore('|').trim()
                    val suffix = line.substringAfter('|', "")
                    for (pair in suffix.split('&')) {
                        val key = pair.substringBefore('=', "").trim()
                        if (key.isEmpty() || !pair.contains('=')) continue
                        val value = pair.substringAfter('=').trim()
                        val decoded = try { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { value }
                        when (key.lowercase()) {
                            "user-agent" -> headers["User-Agent"] = decoded
                            "referer", "referrer" -> headers["Referer"] = decoded
                            "origin" -> headers["Origin"] = decoded
                            "cookie" -> headers["Cookie"] = decoded
                        }
                    }
                    url = absolute(url, sourceUrl)
                    when {
                        !isHttp(url) -> unsupported++
                        out.size >= MAX_CHANNELS -> truncated = true
                        else -> {
                            val hasDrm = drmScheme.isNotBlank() || drmLicenseUrl.isNotBlank()
                            if (hasDrm && (drmScheme !in setOf("widevine", "playready", "clearkey") || drmLicenseUrl.isBlank())) drm++
                            else out.add(Channel(name.ifEmpty { nameFromUrl(url) }, url, group, logo, headers,
                                drmScheme.takeIf { hasDrm }.orEmpty(), drmLicenseUrl.takeIf { hasDrm }.orEmpty(), drmHeaders))
                        }
                    }
                    name = ""; group = ""; logo = ""
                    drmScheme = ""; drmLicenseUrl = ""; drmHeaders = LinkedHashMap()
                    headers = LinkedHashMap()
                }
            }
        }
        return Result(out, drm, unsupported, truncated)
    }

    /** PlayerActivity source type from the URL alone; "" when the URL doesn't say. */
    fun typeOf(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> "m3u8"
            path.endsWith(".mpd") -> "mpd"
            path.contains(".ism/") || path.endsWith(".ism") -> "ism"
            listOf(".mp4", ".mkv", ".webm", ".ts", ".mov", ".avi", ".mp3", ".aac").any { path.endsWith(it) } -> "mp4"
            else -> ""
        }
    }

    fun isHttp(url: String) = url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun absolute(url: String, base: String): String =
        if (url.contains("://") || base.isBlank()) url
        else try { URI(base).resolve(url.replace(" ", "%20")).toString() } catch (_: Exception) { url }

    private fun nameFromUrl(url: String): String =
        url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { "Channel" }

    /** The first comma outside quotes separates the attributes from the channel title. */
    private fun titleComma(line: String): Int {
        var quote = ' '
        for (i in line.indices) {
            val c = line[i]
            if (quote != ' ') { if (c == quote) quote = ' ' }
            else if (c == '"' || (c == '\'' && i > 0 && line[i - 1] == '=')) quote = c
            else if (c == ',') return i
        }
        return line.indexOf(',')
    }
}
