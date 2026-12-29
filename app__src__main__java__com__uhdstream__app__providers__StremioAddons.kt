package com.uhdstream.app.providers

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Stremio add-on protocol (manifest / stream / subtitles), ported from MovieBox-TUI's
 * src/providers/addons. Only add-ons the user installs are contacted; none are preinstalled.
 * Only direct http(s) streams are played. Torrent, YouTube and external-page entries are skipped.
 */
object StremioAddons {
    private const val MAX_STREAMS = 30
    private const val MAX_SUBS = 40
    private const val USER_AGENT = "UHDStream/1.0 (Android)"

    fun normalizeManifestUrl(raw: String): String {
        var url = raw.trim().removeSurrounding("\"")
        require(url.isNotEmpty()) { "Enter an add-on manifest URL" }
        if (url.startsWith("stremio://", true)) url = "https://" + url.substring("stremio://".length)
        else if (!url.contains("://")) url = "https://$url"
        require(PlaylistParser.isHttp(url)) { "Add-on URL must start with http, https or stremio" }
        val cut = url.indexOfFirst { it == '?' || it == '#' }
        val path = if (cut >= 0) url.substring(0, cut) else url
        val rest = if (cut >= 0) url.substring(cut) else ""
        return if (path.endsWith("/manifest.json")) url else path.trimEnd('/') + "/manifest.json" + rest
    }

    fun baseUrl(manifestUrl: String): String = normalizeManifestUrl(manifestUrl).substringBeforeLast("/manifest.json")

    private fun strings(a: JSONArray?): JSONArray {
        val out = JSONArray()
        if (a != null) for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotEmpty() }?.let { out.put(it) }
        return out
    }

    /** Summary of a manifest, as stored by the page. */
    fun parseManifest(body: String, manifestUrl: String): JSONObject {
        val m = JSONObject(body)
        val name = m.optString("name").trim()
        require(name.isNotEmpty()) { "This URL is not a Stremio add-on manifest" }
        val topTypes = strings(m.optJSONArray("types"))
        val topPrefixes = strings(m.optJSONArray("idPrefixes"))

        // A resource is either "stream" or {"name":"stream","types":[..],"idPrefixes":[..]}
        fun resource(wanted: String): JSONObject? {
            val list = m.optJSONArray("resources") ?: return null
            for (i in 0 until list.length()) {
                val obj = list.optJSONObject(i)
                if ((obj?.optString("name") ?: list.optString(i)) != wanted) continue
                return JSONObject()
                    .put("types", strings(obj?.optJSONArray("types") ?: topTypes))
                    .put("idPrefixes", strings(obj?.optJSONArray("idPrefixes") ?: topPrefixes))
            }
            return null
        }

        val search = JSONArray()
        val catalogs = m.optJSONArray("catalogs") ?: JSONArray()
        for (i in 0 until catalogs.length()) {
            val c = catalogs.optJSONObject(i) ?: continue
            val extra = c.optJSONArray("extra") ?: JSONArray()
            val supported = c.optJSONArray("extraSupported") ?: JSONArray()
            val searchable = (0 until extra.length()).any { extra.optJSONObject(it)?.optString("name") == "search" } ||
                (0 until supported.length()).any { supported.optString(it) == "search" }
            val type = c.optString("type")
            val id = c.optString("id")
            if (searchable && id.isNotEmpty() && (type == "movie" || type == "series")) {
                search.put(JSONObject().put("type", type).put("id", id))
            }
        }

        val out = JSONObject()
            .put("url", manifestUrl)
            .put("base", baseUrl(manifestUrl))
            .put("name", name.take(60))
            .put("version", m.optString("version"))
            .put("description", m.optString("description").take(200))
            .put("search", search)
        resource("stream")?.let { out.put("stream", it) }
        resource("subtitles")?.let { out.put("subtitles", it) }
        require(out.has("stream") || search.length() > 0) { "$name provides neither streams nor a searchable catalogue" }
        return out
    }

    fun endpoint(manifestUrl: String, resource: String, type: String, videoId: String): String {
        // ':' separates id, season and episode and is left readable
        val id = URLEncoder.encode(videoId, "UTF-8").replace("+", "%20").replace("%3A", ":")
        return baseUrl(manifestUrl) + "/" + resource + "/" + URLEncoder.encode(type, "UTF-8") + "/" + id + ".json"
    }

    class Streams(val streams: JSONArray, val subs: JSONArray, val skipped: Int)

    private val QUALITY = Regex("""(?<![a-z0-9])(2160p|4k|1440p|1080p|720p|480p|360p)(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    fun parseStreams(body: String, addonName: String): Streams {
        val list = JSONObject(body).optJSONArray("streams") ?: JSONArray()
        val out = JSONArray()
        val subs = JSONArray()
        val seen = HashSet<String>()
        var skipped = 0
        for (i in 0 until list.length()) {
            val s = list.optJSONObject(i) ?: continue
            val url = s.optString("url")
            if (!PlaylistParser.isHttp(url)) { skipped++; continue }
            if (out.length() >= MAX_STREAMS || !seen.add(url)) continue

            val hints = s.optJSONObject("behaviorHints") ?: JSONObject()
            val headers = JSONObject().put("User-Agent", USER_AGENT)
            val given = hints.optJSONObject("proxyHeaders")?.optJSONObject("request") ?: hints.optJSONObject("headers")
            given?.keys()?.forEach { k -> headers.put(k, given.optString(k)) }

            val file = hints.optString("filename")
            val label = listOf(s.optString("name"), s.optString("title").ifEmpty { s.optString("description") })
                .joinToString(" ").replace(Regex("\\s+"), " ").trim()
            val quality = QUALITY.find("$label $file")?.value?.lowercase()
            val height = when (quality) { null -> ""; "4k" -> "2160"; else -> quality.dropLast(1) }
            val type = PlaylistParser.typeOf(url).ifEmpty { PlaylistParser.typeOf(file) }
            val bytes = hints.optLong("videoSize", 0L)

            out.put(JSONObject()
                .put("url", url)
                .put("format", when (type) { "m3u8" -> "HLS"; "mpd" -> "DASH"; "ism" -> "SS"; else -> "MP4" })
                .put("resolutions", height)
                .put("name", label.ifEmpty { addonName }.take(80))
                .put("headers", headers)
                .put("langs", "")
                .put("file", file)
                .put("size", when {
                    bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)
                    bytes >= 1L shl 20 -> "${bytes shr 20} MB"
                    else -> ""
                }))
            addSubtitles(s.optJSONArray("subtitles"), subs)
        }
        return Streams(out, subs, skipped)
    }

    fun parseSubtitles(body: String, into: JSONArray) = addSubtitles(JSONObject(body).optJSONArray("subtitles"), into)

    private fun addSubtitles(list: JSONArray?, into: JSONArray) {
        if (list == null) return
        val seen = (0 until into.length()).mapNotNull { into.optJSONObject(it)?.optString("url") }.toHashSet()
        for (i in 0 until list.length()) {
            if (into.length() >= MAX_SUBS) return
            val o = list.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (!PlaylistParser.isHttp(url) || !seen.add(url)) continue
            val lang = o.optString("lang").ifEmpty { "und" }
            into.put(JSONObject().put("url", url).put("lan", lang).put("lanName", lang))
        }
    }
}
