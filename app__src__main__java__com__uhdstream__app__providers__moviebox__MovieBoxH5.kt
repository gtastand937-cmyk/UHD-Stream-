package com.uhdstream.app.providers.moviebox

import com.uhdstream.app.providers.ProviderHttp
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** One validated stream from MovieBox's public web endpoints. */
data class WebStream(
    val id: String,
    val url: String,
    val quality: String,
    val resolution: Int,
    val sizeBytes: Long?,
    val durationSecs: Long?,
    val codec: String?
)

/**
 * Stream validation shared by every MovieBox web path. Ported from MovieBox-Tv
 * (providers/moviebox/website.rs + adapt.rs): rejects "please update" placeholder clips,
 * short trap videos, DRM, non-https links, unsupported codecs and wrong-episode entries.
 */
object MovieBoxFilter {
    private val DUMMY_MARKERS = listOf("macdn.aoneroom.com", "b164fbfb4347792950bdfbfb563d39d9", "please_update", "update_app")
    private val DEPRECATION_MARKERS = listOf(
        "1c7de0bd3393702d9191801f15f88f8d", "9a0461bc39da389663bf3dbb17091d3f",
        "80da52722ee7de7a4303290af6783424", "b164fbfb43", "/notice.mp4", "please_update", "update_app", "macdn.aoneroom.com"
    )
    private const val TRAP_MAX_DURATION_SECS = 30L
    private const val TRAP_MAX_SIZE_BYTES = 10_000_000L

    fun isDeprecationNotice(url: String): Boolean {
        val l = url.lowercase()
        return DEPRECATION_MARKERS.any { it in l } || ("aoneroom.com/other/" in l && "upgrade" in l)
    }

    fun isPlaceholder(url: String): Boolean {
        val l = url.trim().lowercase()
        return l.isEmpty() || DUMMY_MARKERS.any { it in l } || isDeprecationNotice(l)
    }

    /** Known notice URLs, or a clip of 30 s or less whose size is unknown or under 10 MB. */
    fun isTrap(url: String, durationSecs: Long?, sizeBytes: Long?): Boolean {
        if (url.isBlank() || isDeprecationNotice(url)) return true
        if (durationSecs != null && durationSecs in 1..TRAP_MAX_DURATION_SECS &&
            (sizeBytes == null || sizeBytes == 0L || sizeBytes < TRAP_MAX_SIZE_BYTES)) return true
        return false
    }

    fun isHttps(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 4096) return false
        return try {
            val u = java.net.URI(t)
            u.scheme.equals("https", true) && !u.host.isNullOrBlank() && u.userInfo == null
        } catch (_: Exception) { false }
    }

    /** A usable full-length source URL (https, not a placeholder). Duration/size are optional. */
    fun isUsable(url: String, durationSecs: Long? = null, sizeBytes: Long? = null) =
        isHttps(url) && !isPlaceholder(url) && !isTrap(url, durationSecs, sizeBytes)

    private fun num(o: JSONObject, vararg keys: String): Long? {
        for (k in keys) {
            if (o.isNull(k) || !o.has(k)) continue
            val v = o.opt(k)
            when (v) {
                is Number -> return v.toLong()
                is String -> v.trim().toLongOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun hasDrm(v: Any?): Boolean = when (v) {
        null, JSONObject.NULL -> false
        is Boolean -> v
        is String -> v.isNotEmpty()
        else -> true
    }

    private fun flag(o: JSONObject, k: String): Boolean = o.optBoolean(k, false)

    private fun episodeMismatch(o: JSONObject, season: Int, episode: Int): Boolean {
        if (episode > 0) num(o, "episode", "episodeNumber", "ep")?.let { if (it != episode.toLong()) return true }
        if (season > 0) num(o, "season", "seasonNumber", "se")?.let { if (it != season.toLong()) return true }
        return false
    }

    private fun resolutionOf(o: JSONObject): Int? {
        num(o, "resolution")?.takeIf { it in 1..4320 }?.let { return it.toInt() }
        val r = o.opt("resolutions")
        val parts: List<String> = when (r) {
            is String -> r.split(',')
            is JSONArray -> (0 until r.length()).map { r.opt(it)?.toString().orEmpty() }
            else -> emptyList()
        }
        return parts.mapNotNull { it.trim().trimEnd('p', 'P').toIntOrNull() }.filter { it in 1..4320 }.maxOrNull()
    }

    /**
     * @param urlKeys candidate field names for the link, in priority order
     * @param codecCheck true for play responses: drop codecs other than H.264/HEVC
     */
    fun parse(array: JSONArray?, season: Int, episode: Int, urlKeys: List<String>, codecCheck: Boolean): List<WebStream> {
        if (array == null) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<WebStream>()
        for (i in 0 until array.length()) {
            val s = array.optJSONObject(i) ?: continue
            if (flag(s, "vipLocked") || hasDrm(s.opt("drm"))) continue
            val codec = ProviderHttp.str(s, "codecName").trim().ifEmpty { null }
            if (codecCheck && codec != null) {
                val norm = codec.lowercase().replace(".", "")
                if (norm !in setOf("h264", "avc", "h265", "hevc")) continue
            }
            if (episodeMismatch(s, season, episode)) continue
            val url = urlKeys.map { ProviderHttp.str(s, it).trim() }.firstOrNull { it.isNotEmpty() } ?: continue
            val size = num(s, "size")?.takeIf { it > 0 }
            val dur = num(s, "duration")?.takeIf { it > 0 }
            if (!isUsable(url, dur, size) || !seen.add(url)) continue
            val res = resolutionOf(s)
            val quality = res?.let { "${it}p" }
                ?: ProviderHttp.str(s, "quality").trim().ifEmpty { null }
                ?: ProviderHttp.str(s, "label").trim().ifEmpty { null } ?: "Source"
            val id = if (s.isNull("id")) "" else s.opt("id")?.toString().orEmpty()
            out.add(WebStream(id, url, quality, res ?: 0, size, dur, codec))
        }
        return out.sortedWith(compareByDescending<WebStream> { it.resolution }.thenByDescending { it.sizeBytes ?: 0L }).take(8)
    }

    fun parseCaptions(root: JSONObject?): JSONArray {
        val out = JSONArray()
        val data = root?.optJSONObject("data") ?: root ?: return out
        val caps = data.optJSONArray("captions") ?: data.optJSONArray("subtitles") ?: return out
        for (i in 0 until caps.length()) {
            val c = caps.optJSONObject(i) ?: continue
            val u = ProviderHttp.str(c, "url")
            if (u.isNotBlank()) out.put(JSONObject().put("url", u)
                .put("lan", ProviderHttp.str(c, "lan").ifBlank { "und" })
                .put("lanName", ProviderHttp.str(c, "lanName").ifBlank { "Subtitle" }))
        }
        return out
    }
}

/**
 * Token-free public web path (h5.aoneroom.com): play -> download, as the website itself does.
 * Ported from MovieBox-Tv. Needs no account, signature or session.
 */
object MovieBoxH5 {
    private const val BASE = "https://h5.aoneroom.com"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    const val CDN_REFERER = "https://123movienow.cc/"
    const val MOBILE_UA = UA

    class Result(val streams: List<WebStream>, val subs: JSONArray)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun getJson(url: String, referer: String): JSONObject? = try {
        ProviderHttp.getJson(url, mapOf("User-Agent" to UA, "Accept" to "application/json", "Referer" to referer, "X-No-High-Risk-Restrict" to "1"))
    } catch (_: Throwable) { null }

    private fun code(root: JSONObject): Boolean {
        if (root.isNull("code")) return true
        val c = root.optInt("code", 0)
        return c == 0 || c == 200
    }

    private fun attempts(season: Int, episode: Int): List<Pair<Int, Int>> {
        val a = mutableListOf(season to episode)
        if (season == 0 && episode == 0) a.add(1 to 1) else if (season == 1 && episode == 1) a.add(0 to 0)
        return a
    }

    fun fetch(subjectId: String, season: Int, episode: Int, detailPath: String): Result? {
        if (subjectId.isBlank() || detailPath.isBlank()) return null
        val referer = "$BASE/spa/videoPlayPage/movies/$detailPath?id=${enc(subjectId)}&type=/movie/detail"
        val q = { se: Int, ep: Int -> "?subjectId=${enc(subjectId)}&se=$se&ep=$ep&detail_path=${enc(detailPath)}" }

        for ((se, ep) in attempts(season, episode)) {
            val root = getJson("$BASE/wefeed-h5-bff/web/subject/play${q(se, ep)}", referer) ?: continue
            if (!code(root)) continue
            val data = root.optJSONObject("data") ?: root
            if (!data.optBoolean("hasResource", true) || data.optBoolean("limited") || data.optBoolean("vipLocked")) continue
            val streams = MovieBoxFilter.parse(data.optJSONArray("streams"), se, ep, listOf("url", "playUrl", "src"), true)
            if (streams.isNotEmpty()) return Result(streams, captions(subjectId, detailPath, streams.first().id, referer))
        }
        for ((se, ep) in attempts(season, episode)) {
            val root = getJson("$BASE/wefeed-h5-bff/web/subject/download${q(se, ep)}", referer) ?: continue
            if (!code(root)) continue
            val data = root.optJSONObject("data") ?: root
            val list = data.optJSONArray("downloads") ?: data.optJSONArray("streams")
            val streams = MovieBoxFilter.parse(list, se, ep, listOf("url", "resourceLink", "sourceUrl"), false)
            if (streams.isNotEmpty()) {
                val subs = MovieBoxFilter.parseCaptions(root)
                return Result(streams, if (subs.length() > 0) subs else captions(subjectId, detailPath, streams.first().id, referer))
            }
        }
        return null
    }

    private fun captions(subjectId: String, detailPath: String, streamId: String, referer: String): JSONArray {
        if (streamId.isBlank()) return JSONArray()
        val url = "$BASE/wefeed-h5-bff/web/subject/caption?format=MP4&id=${enc(streamId)}&subjectId=${enc(subjectId)}&detail_path=${enc(detailPath)}"
        return MovieBoxFilter.parseCaptions(getJson(url, referer))
    }
}
