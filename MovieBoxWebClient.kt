package com.moviebox.app.providers

import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * MovieBox Web adapter ported from the user's supplied Vega provider files:
 * catalog.ts, posts.ts, meta.ts, episodes.ts, stream.ts and utils.ts.
 *
 * The adapter returns UHD Stream's existing provider JSON contract so the current
 * search, source chooser, subtitle UI and ExoPlayer can consume it.
 */
object MovieBoxWebClient {
    const val KEY = "movieboxweb"
    private const val TAG = "MovieBoxWeb"
    private const val BASE = "https://officialmoviebox.com"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun request(url: String, referer: String = "$BASE/"): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/json,*/*")
            // Match the public MovieBox Web provider's anonymous-session request headers.
            .header("Cookie", "token=")
            .header("Referer", referer)
            .header("Origin", BASE)
            .header("x-client-info", """{"timezone":"Asia/Colombo"}""")
            .header("x-source", "")
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("MovieBox Web returned HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    private fun apiJson(path: String): JSONObject = JSONObject(request(BASE + path))

    private fun poster(raw: String?): String {
        val value = raw.orEmpty().trim()
        if (value.isBlank()) return ""
        return try {
            val u = value.toHttpUrl()
            u.newBuilder().setQueryParameter("x-oss-process", "image/resize,w_500").build().toString()
        } catch (_: Exception) {
            if (value.startsWith("//")) "https:$value" else value
        }
    }

    private fun hydrateNuxt(html: String): Any? {
        val doc = Jsoup.parse(html)
        val serialized = doc.selectFirst("#__NUXT_DATA__")?.data()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("#__NUXT_DATA__")?.html()?.takeIf { it.isNotBlank() }
            ?: return null
        val raw = JSONTokener(serialized).nextValue() as? JSONArray ?: return null
        val cache = HashMap<Int, Any?>()
        val active = HashSet<Int>()
        fun hydrate(index: Int): Any? {
            if (index == -1 || index == -2) return null
            if (index == -3) return Double.NaN
            if (index == -4) return Double.POSITIVE_INFINITY
            if (index == -5) return Double.NEGATIVE_INFINITY
            if (index < 0 || index >= raw.length()) return null
            if (cache.containsKey(index)) return cache[index]
            if (!active.add(index)) return null
            val value = raw.opt(index)
            val result: Any? = when (value) {
                is JSONArray -> {
                    val type = value.optString(0)
                    if (type in setOf("Reactive", "ShallowReactive", "Ref", "ShallowRef")) {
                        hydrate(value.optInt(1, -1))
                    } else if (type == "Set") {
                        val set = mutableListOf<Any?>()
                        for (i in 1 until value.length()) set.add(hydrate(value.optInt(i, -1)))
                        set
                    } else {
                        val list = mutableListOf<Any?>()
                        for (i in 0 until value.length()) list.add(hydrate(value.optInt(i, -1)))
                        list
                    }
                }
                is JSONObject -> {
                    val map = linkedMapOf<String, Any?>()
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k != "__proto__") map[k] = hydrate(value.optInt(k, -1))
                    }
                    map
                }
                else -> value
            }
            cache[index] = result
            active.remove(index)
            return result
        }
        return hydrate(0)
    }

    private fun findDetail(value: Any?): JSONObject? {
        when (value) {
            is JSONObject -> {
                val subject = value.optJSONObject("subject")
                val resource = value.optJSONObject("resource")
                if (subject != null && resource != null) return value
                val keys = value.keys()
                while (keys.hasNext()) findDetail(value.opt(keys.next()))?.let { return it }
            }
            is Map<*, *> -> {
                val subject = value["subject"] as? Map<*, *>
                val resource = value["resource"] as? Map<*, *>
                if (subject != null && resource != null) {
                    return JSONObject().put("subject", JSONObject(subject)).put("resource", JSONObject(resource))
                }
                value.values.forEach { findDetail(it)?.let { found -> return found } }
            }
            is List<*> -> value.forEach { findDetail(it)?.let { found -> return found } }
        }
        return null
    }

    private fun detail(path: String): JSONObject {
        val clean = path.removePrefix("/moviesDetail/")
        val html = request("$BASE/moviesDetail/$clean")
        val hydrated = hydrateNuxt(html) ?: error("MovieBox Web detail data was not found")
        return findDetail(hydrated) ?: error("MovieBox Web subject metadata was not found")
    }

    private fun detailPathFromHref(href: String): String =
        href.substringAfter("/moviesDetail/").substringBefore("?").trim('/')

    private fun subjectCard(item: JSONObject, fallbackTv: Boolean? = null): JSONObject? {
        val title = item.optString("title").ifBlank { item.optString("name") }
        val path = item.optString("detailPath")
        if (title.isBlank() || path.isBlank() || item.optBoolean("hasResource", true).not()) return null
        val cover = item.optJSONObject("cover")?.optString("url").orEmpty()
        val type = item.optInt("subjectType", if (fallbackTv == true) 2 else 1)
        return JSONObject()
            .put("id", path)
            .put("name", title)
            .put("year", item.optString("releaseDate").take(4))
            .put("isTv", type == 2)
            .put("poster", poster(cover))
            .put("genres", JSONArray())
    }

    fun catalogue(category: String, page: Int): JSONObject {
        val p = page.coerceAtLeast(1)
        val params = BASE.toHttpUrl().newBuilder().addPathSegments("wefeed-h5api-bff/subject/trending")
            .addQueryParameter("page", p.toString())
            .addQueryParameter("perPage", "18")
        if (category == "movies") params.addQueryParameter("tabId", "ONEROOM_MOVIE")
        if (category == "series") params.addQueryParameter("tabId", "ONEROOM_TV")
        val json = apiJson(params.build().encodedPath.let { params.build().toString().removePrefix(BASE) })
        if (json.optInt("code", -1) != 0) error(json.optString("message", "MovieBox Web catalogue request failed"))
        val data = json.optJSONObject("data")?.optJSONArray("subjectList") ?: JSONArray()
        val cards = JSONArray()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            subjectCard(item, category == "series")?.let(cards::put)
        }
        val section = JSONObject().put("title", when(category) {
            "movies" -> "MovieBox Web Movies"
            "series" -> "MovieBox Web TV Series"
            else -> "MovieBox Web Trending"
        }).put("type", "SUBJECTS_MOVIE").put("items", cards)
        return JSONObject().put("ok", true).put("sections", JSONArray().put(section))
    }

    fun search(title: String, year: String, isTv: Int): JSONObject {
        require(title.isNotBlank()) { "Enter a title to search" }
        val url = "$BASE/newWeb/searchResult?keyword=" + URLEncoder.encode(title.trim(), "UTF-8")
        val doc = Jsoup.parse(request(url), BASE)
        val hrefs = linkedSetOf<String>()
        doc.select("a[href^=/moviesDetail/]").forEach { a ->
            val href = a.attr("href")
            if (href.startsWith("/moviesDetail/")) hrefs.add(detailPathFromHref(href))
        }
        val items = JSONArray()
        for (path in hrefs.take(8)) {
            try {
                val parsed = detail(path)
                val subject = parsed.optJSONObject("subject") ?: continue
                val name = subject.optString("title")
                if (name.isBlank()) continue
                val subjectType = subject.optInt("subjectType", 1)
                val tv = subjectType == 2
                if (isTv >= 0 && tv != (isTv == 1)) continue
                val gotYear = subject.optString("releaseDate").take(4)
                if (year.length >= 4 && gotYear.length >= 4) {
                    val a = year.take(4).toIntOrNull()
                    val b = gotYear.toIntOrNull()
                    if (a != null && b != null && kotlin.math.abs(a - b) > 1) continue
                }
                val subjectId = subject.optString("subjectId")
                val detailPath = subject.optString("detailPath").ifBlank { path }
                if (subjectId.isBlank()) continue
                val resource = parsed.optJSONObject("resource") ?: JSONObject()
                val seasons = resource.optJSONArray("seasons") ?: JSONArray()
                val dubs = subject.optJSONArray("dubs") ?: JSONArray()
                val langs = JSONArray()
                if (dubs.length() == 0) {
                    langs.put(langToken(subjectId, detailPath, "Original", subjectId, detailPath, seasons, tv))
                } else {
                    for (j in 0 until dubs.length()) {
                        val dub = dubs.optJSONObject(j) ?: continue
                        val sid = dub.optString("subjectId").ifBlank { subjectId }
                        val dp = dub.optString("detailPath").ifBlank { detailPath }
                        val label = dub.optString("lanName").ifBlank { dub.optString("lanCode").ifBlank { "Original" } }
                        langs.put(langToken(sid, dp, label, subjectId, detailPath, seasons, tv))
                    }
                }
                val cover = subject.optJSONObject("cover")?.optString("url").orEmpty()
                items.put(JSONObject().put("id", subjectId).put("name", name).put("year", gotYear)
                    .put("isTv", tv).put("poster", poster(cover)).put("langs", langs))
            } catch (e: Exception) {
                Log.d(TAG, "Skipping search result $path: ${e.message}")
            }
        }
        return JSONObject().put("ok", true).put("items", items)
    }

    private fun langToken(id: String, path: String, language: String, fallbackId: String, fallbackPath: String, seasons: JSONArray, isTv: Boolean): JSONObject {
        val token = JSONObject().put("subjectId", id).put("detailPath", path).put("language", language)
            .put("fallbackSubjectId", fallbackId).put("fallbackDetailPath", fallbackPath)
            .put("isTv", isTv).put("seasons", seasons)
        return JSONObject().put("id", token.toString()).put("name", language)
    }

    fun streams(subjectIdArg: String, season: Int, episode: Int, resourceId: String): JSONObject {
        val token = try { JSONObject(resourceId) } catch (_: Exception) { JSONObject() }
        val subjectId = token.optString("subjectId").ifBlank { subjectIdArg }
        val detailPath = token.optString("detailPath")
        require(subjectId.isNotBlank() && detailPath.isNotBlank()) { "MovieBox Web playback information is missing; search the title again" }
        val language = token.optString("language", "Original")
        val isSeries = token.optBoolean("isTv", season > 0)
        fun play(id: String, path: String, includeEpisode: Boolean): JSONObject? {
            val params = BASE.toHttpUrl().newBuilder().addPathSegments("wefeed-h5api-bff/subject/play")
                .addQueryParameter("subjectId", id).addQueryParameter("detailPath", path)
            if (includeEpisode && isSeries) {
                params.addQueryParameter("se", season.coerceAtLeast(1).toString())
                params.addQueryParameter("ep", episode.coerceAtLeast(1).toString())
            }

            // The web provider sends the play API with a watch-page Referer carrying
            // the selected subject and episode. Some upstream responses reject a bare
            // /movies/{detailPath} Referer.
            val watch = BASE.toHttpUrl().newBuilder()
                .addPathSegments("movies")
                .addPathSegments(path.trim('/'))
                .addQueryParameter("id", id)
                .addQueryParameter("type", "/movie/detail")
                .addQueryParameter("detailSe", if (isSeries && includeEpisode) season.coerceAtLeast(1).toString() else "")
                .addQueryParameter("detailEp", if (isSeries && includeEpisode) episode.coerceAtLeast(1).toString() else "")
                .addQueryParameter("lang", "en")
                .build()
                .toString()

            return try { JSONObject(request(params.build().toString(), watch)) } catch (e: Exception) {
                Log.w(TAG, "Play API failed: ${e.message}"); null
            }
        }
        var result = play(subjectId, detailPath, true)
        if (!hasPlayable(result)) {
            val fallbackId = token.optString("fallbackSubjectId")
            val fallbackPath = token.optString("fallbackDetailPath")
            if (fallbackId.isNotBlank() && fallbackPath.isNotBlank()) result = play(fallbackId, fallbackPath, true)
        }
        if (!hasPlayable(result)) result = play(subjectId, detailPath, false)
        val data = result?.optJSONObject("data") ?: error(result?.optString("message").orEmpty().ifBlank { "MovieBox Web returned no playable streams" })
        val sources = JSONArray()
        val subs = JSONArray()
        val all = JSONArray()
        listOf("streams", "hls", "dash").forEach { key ->
            val arr = data.optJSONArray(key) ?: return@forEach
            for (i in 0 until arr.length()) {
                val src = arr.optJSONObject(i) ?: continue
                if (src.optString("url").isBlank() || src.optBoolean("vipLocked")) continue
                all.put(src)
            }
        }
        for (i in 0 until all.length()) {
            val src = all.optJSONObject(i) ?: continue
            val url = src.optString("url")
            val format = src.optString("format")
            val quality = src.optString("resolutions").split(",").mapNotNull { it.trim().toIntOrNull() }
                .filter { it in listOf(360,480,720,1080,2160) }.maxOrNull() ?: 0
            val type = when {
                format.equals("HLS", true) || format.equals("M3U8", true) || url.substringBefore("?").endsWith(".m3u8", true) -> "HLS"
                format.equals("DASH", true) || format.equals("MPD", true) || url.substringBefore("?").endsWith(".mpd", true) -> "DASH"
                else -> "MP4"
            }
            sources.put(JSONObject().put("url", url).put("format", type)
                .put("resolutions", if (quality > 0) quality.toString() else "")
                .put("name", "$language ${src.optString("resolutions").ifBlank { format }}".trim())
                .put("headers", JSONObject().put("Referer", "$BASE/").put("Origin", BASE).put("User-Agent", UA))
                .put("langs", language).put("size", ""))
            val streamId = src.optString("id")
            if (streamId.isNotBlank() && format.isNotBlank()) {
                val captionUrl = BASE.toHttpUrl().newBuilder().addPathSegments("wefeed-h5api-bff/subject/caption")
                    .addQueryParameter("format", format).addQueryParameter("id", streamId)
                    .addQueryParameter("subjectId", subjectId).addQueryParameter("detailPath", detailPath).build().toString()
                try {
                    val captionReferer = BASE.toHttpUrl().newBuilder()
                        .addPathSegments("movies")
                        .addPathSegments(detailPath.trim('/'))
                        .addQueryParameter("id", subjectId)
                        .addQueryParameter("type", "/movie/detail")
                        .addQueryParameter("detailSe", if (isSeries) season.coerceAtLeast(1).toString() else "")
                        .addQueryParameter("detailEp", if (isSeries) episode.coerceAtLeast(1).toString() else "")
                        .addQueryParameter("lang", "en")
                        .build()
                        .toString()
                    val capRoot = JSONObject(request(captionUrl, captionReferer))
                    val captions = capRoot.optJSONObject("data")?.optJSONArray("captions") ?: JSONArray()
                    for (j in 0 until captions.length()) {
                        val c = captions.optJSONObject(j) ?: continue
                        if (c.optString("url").isNotBlank()) subs.put(JSONObject().put("url", c.optString("url"))
                            .put("lan", c.optString("lan", "und")).put("lanName", c.optString("lanName", "Subtitle")))
                    }
                } catch (_: Exception) { }
            }
        }
        if (sources.length() == 0) error("MovieBox Web returned no playable streams for this episode")
        return JSONObject().put("ok", true).put("streams", sources).put("subs", subs)
    }

    private fun hasPlayable(result: JSONObject?): Boolean {
        if (result == null || result.optInt("code", -1) != 0) return false
        val data = result.optJSONObject("data") ?: return false
        if (data.optBoolean("hasResource", true).not()) return false
        return listOf("streams", "hls", "dash").any { key ->
            val a = data.optJSONArray(key) ?: return@any false
            (0 until a.length()).any { i ->
                val s = a.optJSONObject(i)
                s != null && s.optString("url").isNotBlank() && !s.optBoolean("vipLocked")
            }
        }
    }
}
