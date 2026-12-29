package com.uhdstream.app.providers.dramachi

import com.uhdstream.app.providers.Hit
import com.uhdstream.app.providers.ProviderHttp
import com.uhdstream.app.providers.ProviderHttp.str
import com.uhdstream.app.providers.Src
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Dramachi (Asian dramas / anime) – ported from MovieBox-Tv (moviebox/src/providers/dramachi). */
object DramachiProvider {
    private const val BASE = "https://api.nodeobjects.com/"
    private const val IMAGE_CDN = "https://static.nodeobjects.com/thumbnail/"
    private const val CACHE_MS = 60_000L
    private val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "dramachi-io").apply { isDaemon = true } }

    private data class Ep(val fTitle: String, val fid: String, val disk: String, val quality: String, val size: String)

    @Volatile private var titleCache: Triple<String, Long, JSONObject>? = null
    private val epCache = object : LinkedHashMap<Pair<String, String>, Pair<Long, List<Ep>>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Pair<String, String>, Pair<Long, List<Ep>>>?) = size > 16
    }

    fun search(query: String): List<Hit> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val data = ProviderHttp.getJson("$BASE?interface=search&q=${ProviderHttp.enc(q)}&filter=all&page=1").optJSONArray("data")
            ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until data.length()) {
            val row = data.optJSONObject(i) ?: continue
            val id = str(row, "id")
            if (id.isBlank()) continue
            val content = str(row, "content")
            val isMovie = content.equals("movies", true) || content.equals("movie", true)
            val thumb = str(row, "thumb").trim()
            out.add(Hit(id, str(row, "title"), str(row, "year").trim(), !isMovie, if (thumb.isEmpty()) "" else IMAGE_CDN + thumb))
        }
        return out
    }

    private fun titleDetails(titleId: String): JSONObject {
        titleCache?.let { (id, ts, d) -> if (id == titleId && System.currentTimeMillis() - ts < CACHE_MS) return d }
        val d = ProviderHttp.getJson("$BASE?interface=title_v2&id=${ProviderHttp.enc(titleId)}")
        titleCache = Triple(titleId, System.currentTimeMillis(), d)
        return d
    }

    private fun episodes(titleId: String, rip: String): List<Ep> {
        val key = titleId to rip
        synchronized(epCache) { epCache[key]?.let { if (System.currentTimeMillis() - it.first < CACHE_MS) return it.second } }
        val arr: JSONArray = ProviderHttp.getJson("$BASE?interface=eplist&season=${ProviderHttp.enc(rip)}&id=${ProviderHttp.enc(titleId)}")
            .optJSONArray("episode_list") ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map {
            Ep(str(it, "f_title"), str(it, "fid"), str(it, "disk"), str(it, "quality"), str(it, "size"))
        }.sortedBy { episodeNumber(it.fTitle) ?: Int.MAX_VALUE }
        synchronized(epCache) { epCache[key] = System.currentTimeMillis() to list }
        return list
    }

    private fun resolveFile(ep: Ep): Pair<String, String>? {
        val r = ProviderHttp.getJson("$BASE?interface=getFile&fid=${ProviderHttp.enc(ep.fid)}&findex=${ProviderHttp.enc(ep.disk)}")
        val host = str(r.optJSONObject("hostInfo"), "host").trim('/')
        val info = r.optJSONArray("fileInfo")?.optJSONObject(0) ?: return null
        val raw = str(info, "url").trimStart('/')
        if (host.isBlank() || raw.isBlank()) return null
        val name = str(info, "filename").ifBlank { str(info, "f_title") }.ifBlank { "${ep.fid}.mkv" }
        return "https://$host/cdn/$raw" to name
    }

    /** @param id catalogue id, optionally "id::rip" to force a specific rip/season group. */
    fun streams(id: String, season: Int, episode: Int): List<Src> {
        val (titleId, forcedRip) = id.split("::", limit = 2).let { it[0].trim() to it.getOrNull(1)?.trim() }
        require(titleId.isNotEmpty()) { "Dramachi id is empty" }
        val rip = forcedRip ?: run {
            val seasons = titleDetails(titleId).optJSONObject("seasons")
            fun firstRip(group: JSONObject?) = group?.optJSONArray("versions")?.optJSONObject(0)?.let { str(it, "rip") }?.ifBlank { null }
            var found: String? = null
            if (seasons != null) {
                if (season > 0) found = firstRip(seasons.optJSONObject("Season %02d".format(season)))
                if (found == null) seasons.keys().asSequence().firstOrNull()?.let { found = firstRip(seasons.optJSONObject(it)) }
            }
            found ?: if (season > 0) "Season %02d".format(season) else "hd Rip"
        }
        val eps = episodes(titleId, rip)
        if (eps.isEmpty()) return emptyList()
        val matched = if (season == 0 && episode == 0) eps else {
            val exact = eps.filter { episodeNumber(it.fTitle) == episode }
            when {
                exact.isNotEmpty() -> exact
                episode in 1..eps.size -> listOf(eps[episode - 1])
                else -> emptyList()
            }
        }.filter { it.fid.isNotEmpty() && it.disk.isNotEmpty() }
        val jobs = matched.map { ep -> pool.submit(Callable { runCatching { resolveFile(ep) }.getOrNull()?.let { ep to it } }) }
        return jobs.mapNotNull { runCatching { it.get() }.getOrNull() }.map { (ep, file) ->
            Src(file.first, ep.quality.filter { c -> c.isDigit() }.ifEmpty { "" }, "Dramachi ${ep.quality}".trim(), "", ep.size)
        }.sortedByDescending { it.quality.toIntOrNull() ?: 0 }
    }

    private val QUALITY_SUFFIXES = listOf(" 720p", " 1080p", " 540p", " 480p", " 360p", " DUB", " hi DUB", " ENG Subbed Full")

    private fun cleanEpisodeTitle(raw: String): String {
        var t = raw.trim()
        var changed = true
        while (changed) {
            changed = false
            for (s in QUALITY_SUFFIXES) if (t.endsWith(s)) { t = t.removeSuffix(s).trim(); changed = true }
        }
        return t
    }

    internal fun episodeNumber(fTitle: String): Int? {
        val upper = cleanEpisodeTitle(fTitle).uppercase()
        for (prefix in listOf("EPISODE", "EP.", "EP", "E")) {
            var from = 0
            while (true) {
                val pos = upper.indexOf(prefix, from)
                if (pos < 0) break
                val prev = upper.getOrNull(pos - 1)
                val boundary = prev == null || !prev.isLetter() || (prefix == "E" && prev.isDigit())
                val digits = upper.substring(pos + prefix.length).trimStart(' ', '-', '.', '_').takeWhile { it.isDigit() }
                if (boundary && digits.isNotEmpty()) digits.toIntOrNull()?.let { return it }
                from = pos + prefix.length
            }
        }
        return cleanEpisodeTitle(fTitle).split(Regex("\\s+")).lastOrNull()?.toIntOrNull()
    }
}
