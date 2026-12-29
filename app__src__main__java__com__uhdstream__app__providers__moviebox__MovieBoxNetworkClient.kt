package com.uhdstream.app.providers.moviebox

import com.uhdstream.app.providers.AppDohDns
import com.uhdstream.app.providers.ProviderHub

import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * MovieBox Web adapter based on the supplied movieBoxWeb provider source.
 * Uses its public, unauthenticated web/API endpoints; it does not import website
 * sessions, bypass account checks, or attempt to unlock VIP-only streams.
 */
object MovieBoxNetworkClient {
    private const val TAG = "MovieBoxNetworkClient"
    private const val BASE = "https://officialmoviebox.com"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    // Same DNS as Castle: DoH first, so ISP-blocked hosts still resolve.
    private val client = OkHttpClient.Builder()
        .dns(AppDohDns)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(16, TimeUnit.SECONDS)
        .followRedirects(true)
        .retryOnConnectionFailure(true)
        .build()
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(6) { r ->
        Thread(r, "moviebox-io").apply { isDaemon = true }
    }
    private val searchCache = object : LinkedHashMap<String, Pair<Long, List<Found>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<Found>>>?) = size > 40
    }
    private const val CACHE_MS = 10 * 60 * 1000L

    data class Found(
        val id: String,
        val title: String,
        val year: String,
        val isTv: Boolean,
        val poster: String,
        val detailPath: String,
        val language: String,
        val fallbackId: String = "",
        val fallbackPath: String = ""
    )

    private data class Dub(val id: String, val language: String, val detailPath: String)

    data class Result(val streams: JSONArray, val subtitles: JSONArray)

    private data class Preview(
        val detailPath: String,
        val title: String,
        val year: String,
        val isTv: Boolean,
        val poster: String,
        val hasResource: Boolean?
    )

    private data class Detail(
        val subjectId: String,
        val title: String,
        val year: String,
        val isTv: Boolean,
        val poster: String,
        val detailPath: String,
        val dubs: List<Dub>
    )

    /**
     * Same headers as the original movieBoxWeb provider:
     *  - HTML pages (search / detail): plain browser request, no API headers, no Origin.
     *  - API calls (play / caption): JSON Accept, empty token cookie, x-client-info, x-source, Referer.
     */
    private fun request(url: String, referer: String = "$BASE/", api: Boolean = false): String {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        if (api) {
            b.header("Accept", "application/json")
                .header("Referer", referer)
                .header("Cookie", "token=")
                .header("x-client-info", "{\"timezone\":\"Asia/Colombo\"}")
                .header("x-source", "")
        } else {
            b.header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
        }
        client.newCall(b.build()).execute().use { response: okhttp3.Response ->
            if (!response.isSuccessful) throw IllegalStateException("MovieBox returned HTTP ${response.code} for ${response.request.url.encodedPath}")
            return response.body?.string() ?: ""
        }
    }

    private fun norm(value: String): String {
        val ascii = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]|\\{[^\\}]*\\}"), " ")
        return ascii.replace(Regex("[^a-z0-9]+"), " ").trim().replace(Regex("\\s+"), " ")
    }

    private fun titleMatches(wanted: String, actual: String): Boolean {
        val a = norm(wanted); val b = norm(actual)
        if (a.isBlank() || b.isBlank()) return false
        if (a == b || a.replace(" ", "") == b.replace(" ", "")) return true
        val at = a.split(" ").filter { it.length > 1 }.toSet()
        val bt = b.split(" ").filter { it.length > 1 }.toSet()
        val union = at union bt
        return union.isNotEmpty() && (at intersect bt).size >= 2 && (at intersect bt).size.toDouble() / union.size >= .72
    }

    private fun yearMatches(wanted: String, actual: String): Boolean {
        val a = wanted.take(4).toIntOrNull() ?: return true
        val b = actual.take(4).toIntOrNull() ?: return true
        return kotlin.math.abs(a - b) <= 1
    }

    /** Decode the Nuxt payload format used by the supplied MovieBox provider. */
    private fun parseNuxt(html: String): Any? {
        val element = Jsoup.parse(html).selectFirst("#__NUXT_DATA__") ?: return null
        val values = JSONArray(element.data().ifBlank { element.html() })
        val memo = HashMap<Int, Any?>()
        val active = HashSet<Int>()
        fun hydrate(index: Int): Any? {
            if (index == -1 || index == -2) return JSONObject.NULL
            if (index == -3) return Double.NaN
            if (index == -4) return Double.POSITIVE_INFINITY
            if (index == -5) return Double.NEGATIVE_INFINITY
            if (index == -6) return -0.0
            if (index < 0 || index >= values.length()) return JSONObject.NULL
            if (memo.containsKey(index)) return memo[index]
            if (!active.add(index)) return JSONObject.NULL
            val raw = values.opt(index)
            val result: Any? = when (raw) {
                is JSONArray -> {
                    val marker = raw.optString(0)
                    if (marker in setOf("Reactive", "ShallowReactive", "Ref", "ShallowRef")) {
                        hydrate(raw.optInt(1, -2))
                    } else if (marker == "Set") {
                        val arr = JSONArray()
                        for (i in 1 until raw.length()) arr.put(hydrate(raw.optInt(i, -2)))
                        arr
                    } else {
                        val arr = JSONArray()
                        for (i in 0 until raw.length()) {
                            val item = raw.opt(i)
                            arr.put(if (item is Number) hydrate(item.toInt()) else item)
                        }
                        arr
                    }
                }
                is JSONObject -> {
                    val obj = JSONObject()
                    val keys = raw.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (key == "__proto__") continue
                        val item = raw.opt(key)
                        obj.put(key, if (item is Number) hydrate(item.toInt()) else item)
                    }
                    obj
                }
                else -> raw
            }
            active.remove(index)
            memo[index] = result
            return result
        }
        return hydrate(0)
    }

    private fun walk(value: Any?, visit: (JSONObject) -> Unit, seen: MutableSet<Int> = HashSet()) {
        when (value) {
            is JSONObject -> {
                val identity = System.identityHashCode(value)
                if (!seen.add(identity)) return
                visit(value)
                val keys = value.keys()
                while (keys.hasNext()) walk(value.opt(keys.next()), visit, seen)
            }
            is JSONArray -> for (i in 0 until value.length()) walk(value.opt(i), visit, seen)
        }
    }

    private fun string(obj: JSONObject, key: String): String = obj.opt(key).takeUnless { it == null || it == JSONObject.NULL }?.toString().orEmpty()
    private fun poster(obj: JSONObject): String {
        val cover = obj.optJSONObject("cover")
        val raw = cover?.optString("url").orEmpty()
        if (raw.isBlank()) return ""
        return try {
            val u = raw.toHttpUrl().newBuilder()
            if (u.build().host.endsWith(".aoneroom.com")) u.setQueryParameter("x-oss-process", "image/resize,w_600,limit_1")
            u.build().toString()
        } catch (_: Throwable) { raw }
    }

    private fun previews(html: String): List<Preview> {
        val data = parseNuxt(html)
        val byPath = LinkedHashMap<String, Preview>()
        walk(data, { o: JSONObject ->
            val path = string(o, "detailPath")
            val title = string(o, "title")
            if (path.isNotBlank() && title.isNotBlank()) {
                val type = o.optInt("subjectType", -1)
                val release = string(o, "releaseDate")
                val has = if (o.has("hasResource") && !o.isNull("hasResource")) o.optBoolean("hasResource") else null
                byPath[path] = Preview(path, title, release.take(4), type == 2, poster(o), has)
            }
        })
        val doc = Jsoup.parse(html)
        val ordered = LinkedHashMap<String, Preview>()
        for (a in doc.select("a[href^=/moviesDetail/]")) {
            val href = a.attr("href")
            val path = href.removePrefix("/moviesDetail/").substringBefore('?').trim('/')
            val p = byPath[path] ?: continue
            ordered[path] = p
        }
        if (ordered.isEmpty()) ordered.putAll(byPath)
        return ordered.values.toList()
    }

    private fun parseDetail(html: String, detailPath: String): Detail? {
        val root = parseNuxt(html) ?: return null
        var found: JSONObject? = null
        walk(root, { o: JSONObject -> if (found == null && o.has("subject") && o.opt("subject") is JSONObject && o.opt("resource") is JSONObject) found = o })
        val subject = found?.optJSONObject("subject") ?: return null
        val subjectId = string(subject, "subjectId")
        if (subjectId.isBlank()) return null
        val mainPath = string(subject, "detailPath").ifBlank { detailPath }
        val dubs = ArrayList<Dub>()
        val dubArray = subject.optJSONArray("dubs")
        if (dubArray != null) for (i in 0 until dubArray.length()) {
            val dub = dubArray.optJSONObject(i) ?: continue
            val id = string(dub, "subjectId")
            if (id.isNotBlank()) dubs.add(Dub(id, string(dub, "lanName").ifBlank { string(dub, "lanCode").ifBlank { "Original" } },
                string(dub, "detailPath").ifBlank { mainPath }))
        }
        if (dubs.isEmpty()) dubs.add(Dub(subjectId, "Original", mainPath))
        val release = string(subject, "releaseDate")
        return Detail(subjectId, string(subject, "title"), release.take(4), subject.optInt("subjectType") == 2, poster(subject), mainPath, dubs.distinctBy { it.id })
    }

    fun search(title: String, year: String, isTv: Int): List<Found> {
        require(title.isNotBlank()) { "MovieBox search title is empty" }
        val key = "${norm(title)}|${year.take(4)}|$isTv"
        synchronized(searchCache) {
            searchCache[key]?.let { if (System.currentTimeMillis() - it.first < CACHE_MS) return it.second }
        }
        // Try the full title first, then the part before a ":" / " - " subtitle.
        val queries = listOf(title.trim(), title.split(Regex("\\s[-\\u2013\\u2014]\\s|:")).first().trim())
            .filter { it.length >= 2 }.distinct()
        var candidates: List<Preview> = emptyList()
        for (q in queries) {
            val html = request("$BASE/newWeb/searchResult?keyword=${URLEncoder.encode(q, "UTF-8")}")
            candidates = previews(html).filter { p ->
                ProviderHub.looseTitleMatches(title, p.title, year, p.year) && yearMatches(year, p.year) &&
                    (isTv < 0 || (isTv == 1) == p.isTv) && p.hasResource != false
            }.take(5)
            if (candidates.isNotEmpty()) break
        }
        // Detail pages are fetched in parallel (they used to run one after another, which was too slow).
        val futures = candidates.map { c ->
            pool.submit<Detail?> {
                try { parseDetail(request("$BASE/moviesDetail/${c.detailPath}"), c.detailPath) }
                catch (e: Throwable) { Log.w(TAG, "MovieBox detail lookup failed for ${c.detailPath}", e); null }
            }
        }
        val result = ArrayList<Found>()
        for ((candidate, future) in candidates.zip(futures)) {
            val detail = try { future.get(14, TimeUnit.SECONDS) } catch (e: Throwable) { future.cancel(true); null } ?: continue
            if (!ProviderHub.looseTitleMatches(title, detail.title, year, detail.year) || !yearMatches(year, detail.year) || (isTv >= 0 && (isTv == 1) != detail.isTv)) continue
            for (dub in detail.dubs) {
                // Fallback = the main subject (or another dub) in case this dub has no stream.
                val alt = if (detail.subjectId != dub.id) detail.subjectId to detail.detailPath
                          else detail.dubs.firstOrNull { it.id != dub.id }?.let { it.id to it.detailPath }
                result.add(Found(dub.id, detail.title.ifBlank { candidate.title }, detail.year.ifBlank { candidate.year }, detail.isTv,
                    detail.poster.ifBlank { candidate.poster }, dub.detailPath.ifBlank { candidate.detailPath }, dub.language,
                    alt?.first.orEmpty(), alt?.second.orEmpty()))
            }
        }
        val out = result.distinctBy { "${it.id}|${it.detailPath}" }.take(12)
        if (out.isNotEmpty()) synchronized(searchCache) { searchCache[key] = System.currentTimeMillis() to out }
        return out
    }

    private fun apiJson(path: String, referer: String): JSONObject {
        val body = request("$BASE$path", referer, api = true)
        return JSONObject(body)
    }

    fun streams(subjectId: String, isTv: Int, season: Int, episode: Int, detailPath: String): Result {
        require(subjectId.isNotBlank()) { "MovieBox subject ID is missing" }
        require(detailPath.isNotBlank()) { "MovieBox detail path is missing" }
        // 1) Public token-free H5 web path (ported from MovieBox-Tv); 2) officialmoviebox.com below.
        try {
            MovieBoxH5.fetch(subjectId, if (isTv == 1) season else 0, if (isTv == 1) episode else 0, detailPath)?.let { h5 ->
                val h = JSONObject().put("User-Agent", MovieBoxH5.MOBILE_UA).put("Referer", MovieBoxH5.CDN_REFERER)
                val arr = JSONArray()
                for (w in h5.streams) {
                    val clean = w.url.substringBefore('?').lowercase(Locale.ROOT)
                    val type = when { clean.endsWith(".m3u8") -> "HLS"; clean.endsWith(".mpd") -> "DASH"; else -> "MP4" }
                    val q = if (w.resolution > 0) w.resolution.toString() else ""
                    val codecTag = if (w.codec.isNullOrBlank()) "" else " (" + w.codec + ")"
                    val h5Name = "MovieBox H5 " + w.quality + codecTag
                    arr.put(JSONObject().put("url", w.url).put("format", type).put("resolutions", q)
                        .put("name", h5Name).put("headers", h)
                        .put("langs", "").put("size", com.uhdstream.app.providers.ProviderHttp.humanSize(w.sizeBytes)))
                }
                if (arr.length() > 0) return Result(arr, h5.subs)
            }
        } catch (e: Throwable) { Log.w(TAG, "MovieBox H5 path failed, using web fallback", e) }
        val isSeries = isTv == 1
        val se = season.coerceAtLeast(1)
        val ep = episode.coerceAtLeast(1)
        val watchQuery = "id=${URLEncoder.encode(subjectId, "UTF-8")}&type=%2Fmovie%2Fdetail&detailSe=${if (isSeries) se else ""}&detailEp=${if (isSeries) ep else ""}&lang=en"
        val referer = "$BASE/movies/$detailPath?$watchQuery"
        fun play(params: LinkedHashMap<String, String>): JSONObject? {
            val url = "$BASE/wefeed-h5api-bff/subject/play?" + params.entries.joinToString("&") { "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}" }
            return try { apiJson(url.removePrefix(BASE), referer) } catch (e: Throwable) {
                if (e.message?.contains("HTTP 429") == true) throw IllegalStateException("MovieBox is temporarily rate limiting requests. Try again later.")
                Log.w(TAG, "MovieBox play request failed", e); null
            }
        }
        val params = linkedMapOf("subjectId" to subjectId, "detailPath" to detailPath)
        if (isSeries) { params["se"] = se.toString(); params["ep"] = ep.toString() }
        var payload = play(params)
        fun hasSources(o: JSONObject?): Boolean {
            val data = o?.optJSONObject("data") ?: return false
            if (data.optBoolean("hasResource", true).not()) return false
            val all = JSONArray()
            for (key in listOf("streams", "hls", "dash")) {
                val arr = data.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) all.put(arr.opt(i))
            }
            for (i in 0 until all.length()) {
                val s = all.optJSONObject(i) ?: continue
                if (string(s, "url").isNotBlank() && !s.optBoolean("vipLocked")) return true
            }
            return false
        }
        if (!hasSources(payload) && isSeries) {
            payload = play(linkedMapOf("subjectId" to subjectId, "detailPath" to detailPath))
        }
        val data = payload?.optJSONObject("data")
        if (payload == null || payload.optInt("code", -1) != 0 || data == null || data.optBoolean("hasResource", true).not()) {
            throw IllegalStateException(payload?.optString("message")?.takeIf { it.isNotBlank() } ?: "MovieBox has no playable source for this title or episode")
        }
        val all = JSONArray()
        for (key in listOf("streams", "hls", "dash")) {
            val arr = data.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) all.put(arr.opt(i))
        }
        val headers = JSONObject().put("User-Agent", UA).put("Referer", "$BASE/").put("Origin", BASE)
        val streams = JSONArray(); val subtitles = JSONArray()
        for (i in 0 until all.length()) {
            val source = all.optJSONObject(i) ?: continue
            val url = string(source, "url")
            if (url.isBlank() || source.optBoolean("vipLocked")) continue
            if (!MovieBoxFilter.isUsable(url, source.optLong("duration", 0).takeIf { it > 0 }, source.optLong("size", 0).takeIf { it > 0 })) continue
            val format = string(source, "format")
            val resolution = string(source, "resolutions")
            val clean = url.substringBefore('?').lowercase(Locale.ROOT)
            val type = when {
                format.equals("HLS", true) || format.equals("M3U8", true) || clean.endsWith(".m3u8") -> "HLS"
                format.equals("DASH", true) || format.equals("MPD", true) || clean.endsWith(".mpd") -> "DASH"
                else -> "MP4"
            }
            val quality = resolution.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in listOf(360,480,720,1080,2160) }.maxOrNull()?.toString().orEmpty()
            streams.put(JSONObject().put("url", url).put("format", type).put("resolutions", quality)
                .put("name", "MovieBox Web ${quality}p".trim()).put("headers", headers).put("langs", "").put("size", ""))
        }
        // Captions are the same for every resolution, so ask once, with a short timeout, and never block playback on it.
        var best: JSONObject? = null; var bestQ = -1
        for (i in 0 until all.length()) {
            val src = all.optJSONObject(i) ?: continue
            if (string(src, "url").isBlank() || src.optBoolean("vipLocked") || string(src, "id").isBlank() || string(src, "format").isBlank()) continue
            val q = string(src, "resolutions").split(',').mapNotNull { it.trim().toIntOrNull() }.maxOrNull() ?: 0
            if (q > bestQ) { bestQ = q; best = src }
        }
        best?.let { src ->
            val fut = pool.submit<JSONArray> {
                val capUrl = "$BASE/wefeed-h5api-bff/subject/caption?format=${URLEncoder.encode(string(src, "format"), "UTF-8")}&id=${URLEncoder.encode(string(src, "id"), "UTF-8")}&subjectId=${URLEncoder.encode(subjectId, "UTF-8")}&detailPath=${URLEncoder.encode(detailPath, "UTF-8")}"
                apiJson(capUrl.removePrefix(BASE), referer).optJSONObject("data")?.optJSONArray("captions") ?: JSONArray()
            }
            try {
                val capData = fut.get(4, TimeUnit.SECONDS)
                for (j in 0 until capData.length()) {
                    val cap = capData.optJSONObject(j) ?: continue
                    val capUrlValue = string(cap, "url")
                    if (capUrlValue.isNotBlank()) subtitles.put(JSONObject().put("url", capUrlValue)
                        .put("lan", string(cap, "lan").ifBlank { "und" })
                        .put("lanName", string(cap, "lanName").ifBlank { "Subtitle" }))
                }
            } catch (e: Throwable) { fut.cancel(true); Log.d(TAG, "MovieBox captions unavailable", e) }
        }
        if (streams.length() == 0) throw IllegalStateException("MovieBox returned no non-VIP playable streams")
        return Result(streams, subtitles)
    }
}
