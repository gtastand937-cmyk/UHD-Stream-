package com.moviebox.app.providers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single entry point the WebView bridge talks to. Every provider call is isolated: any exception
 * (including Errors from bad parsing) is caught here and turned into {"ok":false,"error":...}, so a
 * broken provider can never crash the app or affect another provider.
 *
 * Output follows UHD Stream's existing stream record (url / format / resolutions / name / headers /
 * langs / size) so the existing player, quality dialog and download sheet work unchanged.
 */
object ProviderHub {
    private const val TAG = "ProviderHub"
    const val CASTLE = "castle"
    const val MOVIEBOX = "moviebox"

    @Volatile private var ready = false
    @Volatile private var appCtx: Context? = null

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        appCtx = context.applicationContext
        // drop the episode cache left behind by the removed MX Player provider
        try { context.applicationContext.deleteSharedPreferences("mxplayer_ep_cache") } catch (_: Throwable) {}
        try { MovieBoxClient.init(context.applicationContext) } catch (t: Throwable) { Log.w(TAG, "MB init: ${t.message}") }
        ready = true
    }

    private fun norm(s: String?): String {
        val plain = java.text.Normalizer.normalize(s ?: "", java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase()
            .replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]|\\{[^\\}]*\\}"), " ")
        return plain.replace(Regex("[^a-z0-9]+"), " ").trim().replace(Regex("\\s+"), " ")
    }

    private fun titleMatches(want: String, got: String): Boolean {
        val w = norm(want)
        if (w.isBlank()) return false
        val wCompact = w.replace(" ", "")
        val wTokens = w.split(" ").filter { it.length > 1 }.toSet()
        val g = norm(got)
        if (g.isBlank()) return false
        val gCompact = g.replace(" ", "")
        if (gCompact == wCompact) return true
        if (wCompact.length >= 5 && gCompact.length >= 5 &&
            (gCompact.contains(wCompact) || wCompact.contains(gCompact)) &&
            kotlin.math.abs(gCompact.length - wCompact.length) <= maxOf(8, wCompact.length / 3)
        ) return true
        val gTokens = g.split(" ").filter { it.length > 1 }.toSet()
        val overlap = wTokens.intersect(gTokens).size
        val union = wTokens.union(gTokens).size
        return union > 0 && overlap >= 2 && overlap.toDouble() / union >= 0.72
    }

    private fun yearOk(want: String, got: String?): Boolean {
        val a = want.take(4).toIntOrNull() ?: return true
        val b = got?.take(4)?.toIntOrNull() ?: return true
        return kotlin.math.abs(a - b) <= 1
    }

    private fun lang(id: String, name: String) = JSONObject().put("id", id).put("name", name)

    private fun cand(id: String, name: String, year: String?, isTv: Boolean, poster: String, langs: List<JSONObject>) =
        JSONObject().put("id", id).put("name", name).put("year", year ?: "").put("isTv", isTv).put("poster", poster)
            .put("langs", JSONArray(langs.ifEmpty { listOf(lang("", "Original")) }))

    /** @param isTv 1 = series, 0 = movie, -1 = unknown */
    fun search(provider: String, title: String, year: String, isTv: Int): String = guarded {
        val out = JSONArray()
        when (provider) {
            CASTLE -> runBlocking {
                CastleNetworkClient.search(title).filter { filterSubject(it.name, it.year, it.isTvShow, title, year, isTv) }.take(2).forEach { s ->
                    val langs = try { CastleNetworkClient.getDetail(s.id)?.resourceDetectors.orEmpty() } catch (_: Throwable) { emptyList() }
                    out.put(cand(s.id, s.name, s.year, s.isTvShow, s.poster, langs.map { lang(it.resourceId, it.name) }))
                }
            }
            MOVIEBOX -> {
                MovieBoxClient.search(title).filter { filterSubject(it.name, it.year, it.isTv, title, year, isTv) }.take(2).forEach { h ->
                    val langs = try { MovieBoxClient.languages(h.id) } catch (_: Throwable) { emptyList() }
                    out.put(cand(h.id, h.name, h.year, h.isTv, h.poster, langs.map { lang(it.resourceId, it.name) })
                        .put("adult", h.adult).put("rating", h.rating).put("genres", JSONArray(h.genres)))
                }
            }
            else -> throw IllegalArgumentException("unknown provider $provider")
        }
        val result = JSONObject().put("ok", true).put("items", out)
        if (provider == MOVIEBOX && out.length() == 0) {
            MovieBoxClient.lastError?.let { result.put("providerError", it) }
        }
        result.toString()
    }

    /** Browse both native provider catalogues; no third-party metadata catalogue is consulted. */
    fun catalogue(provider: String, category: String, page: Int): String = guarded {
        val sections = JSONArray()
        when (provider) {
            CASTLE -> runBlocking {
                val categoryId = when (category) { "movies" -> 2; "series" -> 1; "anime" -> 5; else -> 0 }
                val result = CastleNetworkClient.getCategorySections(categoryId, page.coerceAtLeast(1))
                result.filter { it.type != "BANNER" }.forEach { sec ->
                    val cards = JSONArray()
                    sec.items.forEach { m ->
                        cards.put(JSONObject().put("id", m.id).put("name", m.name)
                            .put("year", m.year ?: "").put("isTv", m.isTvShow)
                            .put("poster", m.poster).put("description", m.description)
                            .put("genres", JSONArray(m.genres)))
                    }
                    if (cards.length() > 0) sections.put(JSONObject().put("title", sec.title)
                        .put("type", sec.type).put("items", cards))
                }
            }
            MOVIEBOX -> {
                val cards = JSONArray()
                MovieBoxClient.catalogue(category, page).forEach { h ->
                    cards.put(JSONObject().put("id", h.id).put("name", h.name)
                        .put("year", h.year).put("isTv", h.isTv).put("poster", h.poster)
                        .put("description", "").put("adult", h.adult).put("rating", h.rating)
                        .put("genres", JSONArray(h.genres)))
                }
                if (cards.length() > 0) sections.put(JSONObject()
                    .put("title", when (category) {
                        "movies" -> "MovieBox Movies"
                        "series" -> "MovieBox Series"
                        "anime" -> "MovieBox Anime"
                        else -> "MovieBox Discover"
                    }).put("type", "MOVIEBOX_SECTION").put("items", cards))
            }
            else -> throw IllegalArgumentException("unknown provider $provider")
        }
        val result = JSONObject().put("ok", true).put("sections", sections)
        if (provider == MOVIEBOX && sections.length() == 0) {
            MovieBoxClient.lastError?.let { result.put("providerError", it) }
        }
        result.toString()
    }

    private fun filterSubject(name: String, got: String?, gotTv: Boolean, want: String, wantYear: String, isTv: Int) =
        titleMatches(want, name) && yearOk(wantYear, got) && (isTv < 0 || (isTv == 1) == gotTv)

    fun streams(provider: String, subjectId: String, isTv: Int, season: Int, episode: Int, resourceId: String): String = guarded {
        val streams = JSONArray()
        val subs = JSONArray()
        val se = season.coerceAtLeast(1)
        val ep = episode.coerceAtLeast(1)
        when (provider) {
            CASTLE -> {
                val info = runBlocking { CastleNetworkClient.getPlayInfo(subjectId, ep, se, resourceId.ifBlank { null }) }
                val hdr = JSONObject().put("User-Agent", "okhttp/4.9.0")
                info.streamList.forEach { s ->
                    // preview/expanded playlists live only in memory: expose them through the loopback server
                    val u = LocalPlaylistServer.urlFor(s.url) ?: s.url
                    streams.put(streamJson(u, hint = "HLS", quality = s.quality, name = "Castle ${s.quality}", headers = hdr,
                        langs = langName(resourceId), size = ""))
                }
                info.subTitleList.forEach { subs.put(subJson(it.url, it.language, it.language)) }
            }
            MOVIEBOX -> {
                val r = MovieBoxClient.streams(subjectId, isTv == 1, se, ep, resourceId.ifBlank { null })
                r.streams.forEach { s ->
                    val hdr = JSONObject().put("User-Agent", "MovieBox/4.0.02 (Android 14; Pixel 6)")
                    if (s.cookie.isNotBlank()) hdr.put("Cookie", s.cookie)
                    streams.put(streamJson(s.url, hint = s.format, quality = if (s.height > 0) "${s.height}p" else "Auto",
                        name = "MovieBox ${if (s.height > 0) "${s.height}p" else "Auto"}", headers = hdr, langs = langName(resourceId), size = s.size))
                }
                r.subs.forEach { subs.put(subJson(it.first, it.second, it.third)) }
            }
            else -> throw IllegalArgumentException("unknown provider $provider")
        }
        if (streams.length() == 0) throw IllegalStateException("no playable streams returned")
        JSONObject().put("ok", true).put("streams", streams).put("subs", subs).toString()
    }

    private fun langName(resourceId: String) = ""

    private fun digits(q: String): Int = q.filter { it.isDigit() }.toIntOrNull() ?: 0

    private fun streamJson(url: String, hint: String, quality: String, name: String, headers: JSONObject, langs: String, size: String): JSONObject {
        val path = url.substringBefore("?").lowercase()
        val fmt = when {
            path.endsWith(".m3u8") -> "HLS"
            path.endsWith(".mpd") -> "DASH"
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") -> "MP4"
            hint.isNotEmpty() -> hint
            else -> hint.uppercase().ifBlank { "AUTO" }
        }
        val h = digits(quality)
        return JSONObject().put("url", url).put("format", fmt).put("resolutions", if (h > 0) h.toString() else "")
            .put("name", name).put("headers", headers).put("langs", langs).put("size", size)
    }

    private fun subJson(url: String, lang: String, label: String) =
        JSONObject().put("url", url).put("lan", lang).put("lanName", label)

    private inline fun guarded(block: () -> String): String = try {
        block()
    } catch (t: Throwable) {
        Log.w(TAG, "provider call failed", t)
        JSONObject().put("ok", false).put("error", (t.message ?: t.javaClass.simpleName).take(160)).toString()
    }
}
