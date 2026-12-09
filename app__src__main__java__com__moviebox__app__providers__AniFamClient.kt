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
 * AniFam client. Same endpoints, headers and base URL as AnyFilm's AniFamApi, but written on plain
 * OkHttp + org.json (no Retrofit / Moshi / KSP). Anonymous: AniFam account login is not used, so no
 * AniFam token is stored here (AnyFilm kept it in its own PreferencesManager).
 */
object AniFamClient {
    private const val BASE = "https://anifam.net"
    private val JSON = "application/json".toMediaType()

    private val client = OkHttpClient.Builder()
        .dns(AppDohDns)
        .connectTimeout(25, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    class Anime(val id: Int, val title: String, val altTitles: List<String>, val poster: String, val type: String,
                val hasSub: Boolean, val hasDub: Boolean, val year: String)
    class Episode(val id: Int, val number: Int)
    class Source(val url: String, val kind: String, val heights: List<Int>, val headers: Map<String, String>,
                 val subs: List<Triple<String, String, String>>)

    private val episodeCache = ConcurrentHashMap<Int, List<Episode>>()

    private fun req(path: String): Request.Builder = Request.Builder().url(BASE + path)
        .header("accept", "application/json").header("x-app-version", "20")
        .header("x-app-platform", "android").header("user-agent", "okhttp/4.12.0")

    private fun get(path: String): String = client.newCall(req(path).get().build()).execute().use {
        if (!it.isSuccessful) throw IllegalStateException("AniFam HTTP ${it.code}")
        it.body?.string().orEmpty()
    }

    private fun post(path: String, body: JSONObject): String =
        client.newCall(req(path).post(body.toString().toRequestBody(JSON)).build()).execute().use {
            if (!it.isSuccessful) throw IllegalStateException("AniFam HTTP ${it.code}")
            it.body?.string().orEmpty()
        }

    private fun abs(p: String?): String = if (p.isNullOrBlank()) "" else if (p.startsWith("http")) p else BASE + p

    fun search(q: String): List<Anime> {
        val raw = get("/api/v1/app/search?q=" + URLEncoder.encode(q, "UTF-8") + "&page=1")
        val arr = JSONObject(raw).optJSONArray("data") ?: JSONArray()
        val out = ArrayList<Anime>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", -1); if (id < 0) continue
            val title = o.optString("title").ifBlank { o.optString("name") }.ifBlank { o.optString("title_jp") }
            if (title.isBlank()) continue
            val alts = listOf(o.optString("title_jp"), o.optString("title_romaji"), o.optString("name")).filter { it.isNotBlank() }
            out.add(Anime(id, title, alts, abs(o.optString("poster")), o.optString("type"),
                o.optInt("sub", 1) != 0, o.optInt("dub", 0) != 0, o.optString("year")))
        }
        return out
    }

    fun episodes(animeId: Int): List<Episode> {
        episodeCache[animeId]?.let { return it }
        val arr = JSONObject(get("/api/v1/app/anime/$animeId/episodes")).optJSONArray("data") ?: JSONArray()
        val out = ArrayList<Episode>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Episode(o.optInt("id"), o.optDouble("number", 1.0).toInt()))
        }
        if (out.isNotEmpty()) episodeCache[animeId] = out
        return out
    }

    /** track = "sub" | "dub". */
    fun source(animeId: Int, episodeNumber: Int, track: String): Source {
        val ep = episodes(animeId).firstOrNull { it.number == episodeNumber }
            ?: throw IllegalStateException("AniFam has no episode $episodeNumber")
        val play = JSONObject(post("/api/v1/app/episodes/${ep.id}/play", JSONObject().put("track", track)))
        val sources = play.optJSONArray("sources") ?: JSONArray()
        fun asSource(o: JSONObject): Source? {
            val u = o.optString("url"); if (u.isBlank()) return null
            val hs = HashMap<String, String>()
            o.optJSONObject("media_headers")?.let { h -> h.keys().forEach { k -> hs[k] = h.optString(k) } }
            val hts = ArrayList<Int>()
            o.optJSONArray("qualities")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.optInt("height", 0)?.takeIf { it > 0 }?.let(hts::add) }
            val subs = ArrayList<Triple<String, String, String>>()
            o.optJSONArray("subtitles")?.let { a -> for (i in 0 until a.length()) {
                val s = a.optJSONObject(i) ?: continue
                val su = s.optString("url"); if (su.isBlank()) continue
                val lang = s.optString("lang").ifBlank { "und" }
                val label = s.optString("label").ifBlank { if (lang.equals("en", true)) "English" else lang.uppercase() }
                subs.add(Triple(su, lang, label))
            } }
            return Source(u, o.optString("kind"), hts, hs, subs)
        }
        var best: Source? = null
        for (i in 0 until sources.length()) {
            val o = sources.optJSONObject(i) ?: continue
            if (o.optString("kind") == "hls") { best = asSource(o); if (best != null) break }
        }
        if (best == null) {
            val sid = sources.optJSONObject(0)?.optInt("server_id", 2) ?: 2
            try {
                val r = JSONObject(post("/api/v1/app/episodes/${ep.id}/resolve", JSONObject().put("server_id", sid).put("track", track)))
                best = asSource(r)
            } catch (_: Exception) {}
        }
        if (best == null) for (i in 0 until sources.length()) { best = sources.optJSONObject(i)?.let(::asSource); if (best != null) break }
        return best ?: throw IllegalStateException("AniFam returned no playable source")
    }
}
