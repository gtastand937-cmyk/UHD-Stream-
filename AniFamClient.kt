package com.moviebox.app.providers

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Existing AniFam provider transport. Keeps the public AniFam app API and its native
 * play/resolve flow; no third-party resolver or synthetic stream URLs are used.
 */
object AniFamClient {
    private const val BASE = "https://anifam.net"
    private const val JSON = "application/json; charset=utf-8"
    private const val UA = "okhttp/4.12.0"

    private val client = OkHttpClient.Builder()
        .dns(AppDohDns)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    class Anime(
        val id: Int, val title: String, val altTitles: List<String>, val poster: String,
        val type: String, val hasSub: Boolean, val hasDub: Boolean, val year: String
    )
    class Episode(val id: Int, val number: Int)
    class Source(
        val url: String, val kind: String, val heights: List<Int>,
        val headers: Map<String, String>, val subs: List<Triple<String, String, String>>
    )

    private val episodeCache = ConcurrentHashMap<Int, List<Episode>>()

    private fun req(path: String): Request.Builder = Request.Builder()
        .url(if (path.startsWith("http")) path else BASE + path)
        .header("Accept", "application/json")
        .header("User-Agent", UA)
        .header("X-App-Version", "20")
        .header("X-App-Platform", "android")
        .header("Referer", "$BASE/")
        .header("Origin", BASE)

    private fun execute(request: Request): String = client.newCall(request).execute().use { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            val message = try { JSONObject(body).optString("message") } catch (_: Exception) { "" }
            throw IllegalStateException("AniFam HTTP ${response.code}${message.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}")
        }
        if (body.isBlank()) throw IllegalStateException("AniFam returned an empty response")
        body
    }

    private fun get(path: String): String = execute(req(path).get().build())

    private fun post(path: String, body: JSONObject): String =
        execute(req(path).header("Content-Type", JSON)
            .post(body.toString().toRequestBody(JSON.toMediaType())).build())

    private fun payloadArray(root: JSONObject, vararg keys: String): JSONArray? {
        for (key in keys) root.optJSONArray(key)?.let { return it }
        val data = root.optJSONObject("data")
        if (data != null) for (key in keys) data.optJSONArray(key)?.let { return it }
        return root.optJSONArray("data")
    }

    private fun abs(path: String?): String {
        if (path.isNullOrBlank()) return ""
        return try { java.net.URI(BASE).resolve(path).toString() } catch (_: Exception) { path }
    }

    private fun flag(o: JSONObject, key: String, default: Boolean): Boolean {
        if (!o.has(key) || o.isNull(key)) return default
        return when (val v = o.opt(key)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v.equals("true", true) || v == "1" || v.equals("yes", true)
            else -> default
        }
    }

    fun search(q: String): List<Anime> {
        require(q.isNotBlank()) { "Enter an anime title to search AniFam" }
        val raw = get("/api/v1/app/search?q=${URLEncoder.encode(q, "UTF-8")}&page=1")
        val root = JSONObject(raw)
        val arr = payloadArray(root, "items", "results", "anime") ?: JSONArray()
        val out = ArrayList<Anime>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", -1)
            if (id <= 0) continue
            val title = o.optString("title").ifBlank { o.optString("name") }.ifBlank { o.optString("title_jp") }
            if (title.isBlank()) continue
            val alts = listOf(o.optString("title_jp"), o.optString("title_romaji"), o.optString("name"))
                .filter { it.isNotBlank() && !it.equals(title, true) }.distinct()
            val type = o.optString("type").ifBlank { "tv" }
            out.add(Anime(id, title, alts, abs(o.optString("poster")), type,
                flag(o, "sub", true), flag(o, "dub", false), o.optString("year")))
        }
        return out
    }

    fun episodes(animeId: Int): List<Episode> {
        episodeCache[animeId]?.let { return it }
        val root = JSONObject(get("/api/v1/app/anime/$animeId/episodes"))
        val arr = payloadArray(root, "episodes", "items", "results") ?: JSONArray()
        val out = ArrayList<Episode>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", -1)
            val numberValue = o.opt("number")
            val number = when (numberValue) {
                is Number -> numberValue.toDouble().toInt()
                is String -> numberValue.toDoubleOrNull()?.toInt() ?: o.optInt("episode", i + 1)
                else -> o.optInt("episode", i + 1)
            }
            if (id > 0 && number > 0) out.add(Episode(id, number))
        }
        val sorted = out.distinctBy { it.id }.sortedBy { it.number }
        if (sorted.isNotEmpty()) episodeCache[animeId] = sorted
        return sorted
    }

    /** track = "sub" | "dub". Uses the API's play response and, when necessary, resolve endpoint. */
    fun source(animeId: Int, episodeNumber: Int, track: String): Source {
        val normalizedTrack = if (track.equals("dub", true)) "dub" else "sub"
        val ep = episodes(animeId).firstOrNull { it.number == episodeNumber }
            ?: throw IllegalStateException("AniFam has no episode $episodeNumber for anime $animeId")

        val playRoot = JSONObject(post("/api/v1/app/episodes/${ep.id}/play", JSONObject().put("track", normalizedTrack)))
        val playData = playRoot.optJSONObject("data") ?: playRoot
        val sources = playData.optJSONArray("sources") ?: JSONArray()

        fun asSource(o: JSONObject?): Source? {
            if (o == null) return null
            val rawUrl = o.optString("url").ifBlank { o.optString("src") }
            if (rawUrl.isBlank()) return null
            val url = abs(rawUrl)
            val kind = o.optString("kind").ifBlank {
                when {
                    url.substringBefore("?").endsWith(".m3u8", true) -> "hls"
                    url.substringBefore("?").endsWith(".mpd", true) -> "dash"
                    else -> "mp4"
                }
            }.lowercase()
            val headers = LinkedHashMap<String, String>()
            listOf("media_headers", "headers").forEach { key ->
                o.optJSONObject(key)?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
            }
            val heights = ArrayList<Int>()
            o.optJSONArray("qualities")?.let { a ->
                for (i in 0 until a.length()) {
                    val q = a.optJSONObject(i) ?: continue
                    val h = q.optInt("height", q.optInt("resolution", 0))
                    if (h > 0) heights.add(h)
                }
            }
            val subtitles = ArrayList<Triple<String, String, String>>()
            val subArray = o.optJSONArray("subtitles") ?: o.optJSONArray("captions")
            subArray?.let { a ->
                for (i in 0 until a.length()) {
                    val s = a.optJSONObject(i) ?: continue
                    val su = abs(s.optString("url").ifBlank { s.optString("src") })
                    if (su.isBlank()) continue
                    val lang = s.optString("lang").ifBlank { s.optString("language", "und") }
                    val label = s.optString("label").ifBlank { s.optString("name") }
                        .ifBlank { if (lang.equals("en", true)) "English" else lang.uppercase() }
                    subtitles.add(Triple(su, lang, label))
                }
            }
            return Source(url, kind, heights.distinct().sortedDescending(), headers, subtitles)
        }

        // Prefer a direct HLS/DASH/MP4 URL. Resolve a listed server if the play response
        // only advertises server metadata (a common AniFam response shape).
        val candidates = (0 until sources.length()).mapNotNull { sources.optJSONObject(it) }
        val preferred = candidates.sortedBy {
            when (it.optString("kind").lowercase()) { "hls" -> 0; "dash" -> 1; "mp4" -> 2; else -> 3 }
        }
        var selected = preferred.firstNotNullOfOrNull { asSource(it) }
        if (selected == null) {
            val serverIds = preferred.mapNotNull { it.optInt("server_id", -1).takeIf { id -> id > 0 } }
                .ifEmpty { listOf(2) }.distinct()
            for (serverId in serverIds) {
                try {
                    val resolvedRoot = JSONObject(post(
                        "/api/v1/app/episodes/${ep.id}/resolve",
                        JSONObject().put("server_id", serverId).put("track", normalizedTrack)
                    ))
                    val resolvedData = resolvedRoot.optJSONObject("data")
                        ?: resolvedRoot.optJSONObject("source") ?: resolvedRoot
                    selected = asSource(resolvedData)
                    if (selected != null) break
                } catch (_: Exception) {
                    // Try the next server advertised by the actual play response.
                }
            }
        }
        if (selected == null) throw IllegalStateException(
            playRoot.optString("message").ifBlank { "AniFam returned no playable source for episode $episodeNumber (${candidates.size} source entries)" }
        )

        // If subtitles were supplied alongside the play response, preserve them when the
        // resolved server response only contains the media URL.
        if (selected.subs.isEmpty()) {
            val fromPlay = candidates.firstNotNullOfOrNull { asSource(it)?.subs } ?: emptyList()
            if (fromPlay.isNotEmpty()) return Source(selected.url, selected.kind, selected.heights, selected.headers, fromPlay)
        }
        return selected
    }
}
