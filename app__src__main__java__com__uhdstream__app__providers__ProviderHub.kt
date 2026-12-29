package com.uhdstream.app.providers

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import com.uhdstream.app.providers.bdix.CircleFtpProvider
import com.uhdstream.app.providers.castle.CastleNetworkClient
import com.uhdstream.app.providers.dramachi.DramachiProvider
import com.uhdstream.app.providers.moviebox.MovieBoxNetworkClient
import com.uhdstream.app.providers.moviebox.MovieBoxTvClient
import com.uhdstream.app.providers.moviebox.MovieBoxTvProvider
import kotlinx.coroutines.runBlocking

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

    @Volatile private var ready = false

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        // drop stored data of providers that no longer exist
        for (name in listOf("mxplayer_ep_cache")) {
            try { context.applicationContext.deleteSharedPreferences(name) } catch (_: Throwable) {}
        }
        MovieBoxTvClient.init(context)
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

    private val numWords = mapOf(
        "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6",
        "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10",
        "ii" to "2", "iii" to "3", "iv" to "4", "vi" to "6"
    )

    private fun canonTokens(s: String?): List<String> =
        norm((s ?: "").replace("&", " and ")).split(" ")
            .filter { it.isNotBlank() && it != "the" }
            .map { numWords[it] ?: it }

    /** Text before a ":" or " - " subtitle separator. */
    private fun mainPart(s: String): String = s.split(Regex("\\s[-\\u2013\\u2014]\\s|:")).first()

    /**
     * More forgiving title match for providers whose titles differ from the catalogue
     * ("Dune: Part Two" vs "Dune Part 2", missing/extra subtitle, "&" vs "and", leading "The").
     * The looser rules only apply when both release years are known and equal.
     */
    fun looseTitleMatches(want: String, got: String, wantYear: String, gotYear: String?): Boolean {
        if (titleMatches(want, got)) return true
        val a = canonTokens(want); val b = canonTokens(got)
        if (a.isEmpty() || b.isEmpty()) return false
        val ac = a.joinToString(""); val bc = b.joinToString("")
        if (ac == bc) return true
        val ya = wantYear.take(4).toIntOrNull(); val yb = gotYear?.take(4)?.toIntOrNull()
        if (ya == null || yb == null || ya != yb) return false
        val ma = canonTokens(mainPart(want)).joinToString(""); val mb = canonTokens(mainPart(got)).joinToString("")
        if (ma.length >= 4 && ma == mb) return true
        if (ac.length >= 5 && bc.length >= 5 && (ac.contains(bc) || bc.contains(ac)) &&
            kotlin.math.abs(ac.length - bc.length) <= maxOf(12, minOf(ac.length, bc.length) / 2)) return true
        val sa = a.toSet(); val sb = b.toSet()
        val inter = sa.intersect(sb).size; val uni = sa.union(sb).size
        return uni > 0 && inter >= 2 && inter.toDouble() / uni >= 0.6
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

    /** Provider ids the UI registers (see NATIVE_PROVIDERS in index.html). */
    const val MOVIEBOX_TV = "moviebox"
    const val MOVIEBOX = "movieBoxWeb"
    const val CASTLE = "castle"
    const val CIRCLEFTP = "circleftp"
    const val DRAMACHI = "dramachi"

    private fun hitJson(h: Hit, fallbackId: String = "", fallbackPath: String = "") =
        cand(h.id, h.title, h.year, h.isTv, h.poster, listOf(lang("", h.lang.ifBlank { "Original" })))
            .put("detailPath", h.detailPath)
            .put("fallbackSubjectId", fallbackId).put("fallbackDetailPath", fallbackPath)

    private fun itemsJson(items: List<JSONObject>) = JSONObject().put("ok", true).put("items", JSONArray(items)).toString()

    /** @param isTv 1 = series, 0 = movie, -1 = unknown */
    fun search(provider: String, title: String, year: String, isTv: Int): String = guarded {
        when (provider) {
            MOVIEBOX_TV -> itemsJson(MovieBoxTvProvider.search(title, year, isTv).map { f ->
                hitJson(Hit(f.id, f.title, f.year, f.isTv, f.poster, f.detailPath, f.language), f.fallbackId, f.fallbackPath)
            })
            MOVIEBOX -> itemsJson(MovieBoxNetworkClient.search(title, year, isTv).map { f ->
                hitJson(Hit(f.id, f.title, f.year, f.isTv, f.poster, f.detailPath, f.language), f.fallbackId, f.fallbackPath)
            })
            CASTLE -> {
                val q = listOf(title.trim(), mainTitle(title)).filter { it.length >= 2 }.distinct()
                var found: List<com.uhdstream.app.providers.castle.MovieSubject> = emptyList()
                for (query in q) {
                    found = runBlocking { CastleNetworkClient.search(query) }
                        .filter { looseTitleMatches(title, it.name, year, it.year) && yearOk(year, it.year) && (isTv < 0 || (isTv == 1) == it.isTvShow) }
                        .take(4)
                    if (found.isNotEmpty()) break
                }
                itemsJson(found.flatMap { s ->
                    // one row per dub/audio track so the player can offer them separately
                    val langs = s.resourceDetectors.ifEmpty { listOf(com.uhdstream.app.providers.castle.ResourceDetector("", "Original")) }
                    langs.map { l ->
                        cand(s.id, s.name, s.year, s.isTvShow, s.poster, listOf(lang(l.resourceId, l.name))).put("detailPath", "")
                    }
                })
            }
            CIRCLEFTP -> itemsJson(CircleFtpProvider.search(mainTitle(title)).filter(matches(title, year, isTv)).take(6).map { hitJson(it) })
            DRAMACHI -> itemsJson(DramachiProvider.search(mainTitle(title)).filter(matches(title, year, isTv)).take(6).map { hitJson(it) })
            else -> throw IllegalArgumentException("unknown provider $provider")
        }
    }

    private fun mainTitle(s: String) = s.split(Regex("\\s[-\\u2013\\u2014]\\s|:")).first().trim()

    private fun matches(title: String, year: String, isTv: Int): (Hit) -> Boolean = { h ->
        looseTitleMatches(title, h.title, year, h.year) && yearOk(year, h.year) && (isTv < 0 || (isTv == 1) == h.isTv)
    }

    private fun filterSubject(name: String, got: String?, gotTv: Boolean, want: String, wantYear: String, isTv: Int) =
        titleMatches(want, name) && yearOk(wantYear, got) && (isTv < 0 || (isTv == 1) == gotTv)

    private fun streamsJson(streams: List<Src>, subs: JSONArray = JSONArray()): String {
        if (streams.isEmpty()) throw IllegalStateException("No playable streams found")
        val arr = JSONArray()
        streams.forEach { s -> arr.put(streamJson(s.url, "", s.quality, s.name, JSONObject(s.headers), s.langs, s.size)) }
        return JSONObject().put("ok", true).put("streams", arr).put("subs", subs).toString()
    }

    /** @param resourceId what search() put in langs[0].id, or the detail path when that was blank (MovieBox) */
    fun streams(provider: String, subjectId: String, isTv: Int, season: Int, episode: Int, resourceId: String): String = guarded {
        when (provider) {
            MOVIEBOX_TV -> {
                val r = MovieBoxTvProvider.streams(subjectId, isTv, season, episode, resourceId)
                JSONObject().put("ok", true).put("streams", r.streams).put("subs", r.subtitles).toString()
            }
            MOVIEBOX -> {
                val r = MovieBoxNetworkClient.streams(subjectId, isTv, season, episode, resourceId)
                JSONObject().put("ok", true).put("streams", r.streams).put("subs", r.subtitles).toString()
            }
            CASTLE -> {
                val info = runBlocking {
                    CastleNetworkClient.getPlayInfo(subjectId, episode.coerceAtLeast(1), season.coerceAtLeast(1), resourceId.ifBlank { null })
                }
                val subs = JSONArray()
                info.subTitleList.forEach { subs.put(subJson(it.url, it.language, it.language)) }
                streamsJson(info.streamList.map { s ->
                    Src(s.url, s.quality, "Castle ${s.quality}".trim(), "", s.size,
                        if (s.cookie.isBlank()) emptyMap() else mapOf("Cookie" to s.cookie))
                }, subs)
            }
            CIRCLEFTP -> streamsJson(CircleFtpProvider.streams(subjectId, isTv == 1, season, episode))
            DRAMACHI -> streamsJson(DramachiProvider.streams(subjectId, season, episode))
            else -> throw IllegalArgumentException("unknown provider $provider")
        }
    }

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
        JSONObject().put("ok", false).put("error", (t.message ?: t.javaClass.simpleName).take(700)).toString()
    }
}
