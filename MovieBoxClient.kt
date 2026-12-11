package com.moviebox.app.providers

import android.content.Context
import android.util.Base64
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * MovieBox mobile-API client, ported from AnyFilm's MovieBoxDirectSearchClient (signing, guest token,
 * device id) and extended with detail + play-info/v2. Talks to upstream directly; AnyFilm's
 * LocalMovieBoxServer proxy is NOT needed. Keeps its own SharedPreferences ("uhd_prov_moviebox").
 */
object MovieBoxClient {
    private const val TAG = "MovieBoxClient"
    private const val BASE_URL = "https://api.inmoviebox.com"
    // India-facing MovieBox gateway mirrors; retry only on transport/HTTP failures.
    private val HOST_POOL = listOf(
        BASE_URL,
        "https://apig.inmoviebox.com",
        "https://api6.aoneroom.com",
        "https://api5.aoneroom.com",
        "https://api4.aoneroom.com"
    )
    private const val SIGN_KEY = "76iRl07s0xSN9jqmEWAt79EBJZulIQIsV64FZr2O"
    private const val UA_MB = "MovieBox/4.0.02 (Android 14; Pixel 6)"

    @Volatile private var appCtx: Context? = null
    @Volatile var lastError: String? = null
        private set
    fun init(context: Context) { appCtx = context.applicationContext }

    private val client = OkHttpClient.Builder()
        .dns(AppDohDns)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    class Hit(val id: String, val name: String, val poster: String, val isTv: Boolean, val year: String, val adult: Boolean = false, val rating: String = "", val genres: List<String> = emptyList())
    class Lang(val resourceId: String, val name: String)
    class Stream(val url: String, val height: Int, val cookie: String, val size: String, val format: String = "")
    class Streams(val streams: List<Stream>, val subs: List<Triple<String, String, String>>)

    private fun ctx(): Context = appCtx ?: throw IllegalStateException("MovieBoxClient not initialised")
    private fun prefs() = ctx().getSharedPreferences("uhd_prov_moviebox", Context.MODE_PRIVATE)
    private fun region(): String = "IN"

    private fun findItems(root: JSONObject): JSONArray? {
        val keys = listOf("items", "list", "subjects", "rows", "recommendList", "subjectList", "records", "dataList")
        val candidates = listOfNotNull(root.optJSONObject("data"), root.optJSONObject("result"), root)
        for (obj in candidates) {
            for (key in keys) obj.optJSONArray(key)?.let { return it }
            val nested = obj.optJSONObject("data") ?: obj.optJSONObject("result")
            if (nested != null) for (key in keys) nested.optJSONArray(key)?.let { return it }
        }
        return null
    }

    private fun hitFrom(item: JSONObject, defaultIsTv: Boolean? = null): Hit? {
        val title = item.optString("title").ifBlank { item.optString("name") }
            .ifBlank { item.optString("subjectName") }
        val id = item.optString("subjectId").ifBlank { item.optString("id") }
        if (title.isBlank() || id.isBlank()) return null
        val cover = item.optJSONObject("cover")
        val poster = cover?.optString("url").orEmpty()
            .ifBlank { item.optString("coverVerticalUrl") }
            .ifBlank { item.optString("poster") }
            .ifBlank { item.optString("posterUrl") }
            .ifBlank { item.optString("cover") }
            .ifBlank { item.optString("image") }
        val tags = item.optJSONArray("genres") ?: item.optJSONArray("tags") ?: item.optJSONArray("genreList")
        val genres = mutableListOf<String>()
        if (tags != null) for (j in 0 until tags.length()) {
            val tag = tags.opt(j)
            genres.add(if (tag is JSONObject) tag.optString("name").ifBlank { tag.optString("title") } else tag.toString())
        }
        val typeText = item.optString("type").lowercase()
        val isTv = when {
            item.has("subjectType") -> item.optInt("subjectType") == 2
            item.has("isTv") -> item.optBoolean("isTv")
            item.has("isSeries") -> item.optBoolean("isSeries")
            typeText == "tv" || typeText == "series" -> true
            typeText == "movie" -> false
            else -> defaultIsTv ?: false
        }
        return Hit(
            id, title, poster, isTv,
            item.optString("releaseDate").take(4).ifBlank { item.optString("year").take(4) },
            item.optBoolean("adult") || item.optBoolean("isAdult") || item.optBoolean("is_adult"),
            item.optString("rating").ifBlank { item.optString("ageRating") }.ifBlank { item.optString("contentRating") },
            genres
        )
    }

    fun search(query: String): List<Hit> {
        if (query.isBlank()) return emptyList()
        val payload = JSONObject().apply {
            put("keyword", query); put("q", query); put("page", 1)
            put("pageSize", 20); put("perPage", 20); put("subjectType", 0); put("type", 0)
        }.toString()
        lastError = null
        val endpoints = listOf(
            "/wefeed-mobile-bff/subject-api/search/v2",
            "/wefeed-mobile-bff/subject-api/search"
        )
        for (endpoint in endpoints) {
            val raw = signed("POST", endpoint, emptyMap(), payload) ?: continue
            val root = try { JSONObject(raw) } catch (_: Exception) {
                lastError = "MovieBox search returned invalid JSON"; continue
            }
            val arr = findItems(root)
            if (arr != null) {
                val out = ArrayList<Hit>()
                for (i in 0 until arr.length()) hitFrom(arr.optJSONObject(i) ?: continue)?.let(out::add)
                if (out.isNotEmpty()) { lastError = null; return out }
                lastError = root.optString("message").ifBlank { "MovieBox search returned no matching titles" }
            } else {
                lastError = root.optString("message").ifBlank { "MovieBox search response contained no recognised results list" }
            }
        }
        if (lastError == null) lastError = "MovieBox search failed; no HTTP response was received"
        return emptyList()
    }

    /** Native MovieBox catalogue using the same daily recommendation and genre-top feeds as its API client. */
    fun catalogue(category: String = "discover", page: Int = 1): List<Hit> {
        lastError = null
        val safePage = page.coerceAtLeast(1)
        val requests = when (category.lowercase()) {
            "movies" -> listOf(
                Triple("POST", "/wefeed-mobile-bff/subject-api/genre-top",
                    JSONObject().put("type", "movie").put("page", safePage).put("perPage", 24).toString())
            )
            "series" -> listOf(
                Triple("POST", "/wefeed-mobile-bff/subject-api/genre-top",
                    JSONObject().put("type", "tv").put("page", safePage).put("perPage", 24).toString())
            )
            "anime" -> listOf(
                Triple("POST", "/wefeed-mobile-bff/subject-api/genre-top",
                    JSONObject().put("type", "anime").put("page", safePage).put("perPage", 24).toString()),
                Triple("POST", "/wefeed-mobile-bff/subject-api/daily-movie-rec",
                    JSONObject().put("page", safePage).put("pageSize", 24).toString())
            )
            else -> listOf(
                Triple("POST", "/wefeed-mobile-bff/subject-api/daily-movie-rec",
                    JSONObject().put("page", safePage).put("pageSize", 24).toString())
            )
        }
        for ((method, endpoint, payload) in requests) {
            val raw = signed(method, endpoint, emptyMap(), payload) ?: continue
            val root = try { JSONObject(raw) } catch (_: Exception) {
                lastError = "MovieBox catalogue returned invalid JSON"; continue
            }
            val arr = findItems(root)
            if (arr == null) {
                lastError = root.optString("message").ifBlank { "MovieBox catalogue response contained no recognised results list" }
                continue
            }
            val out = ArrayList<Hit>()
            for (i in 0 until arr.length()) {
                val hit = hitFrom(arr.optJSONObject(i) ?: continue,
                    defaultIsTv = when (category) { "series" -> true; "movies" -> false; else -> null }) ?: continue
                if (category == "movies" && hit.isTv) continue
                if (category == "series" && !hit.isTv) continue
                if (category == "anime" && hit.genres.none { it.contains("anime", true) || it.contains("animation", true) }) continue
                out.add(hit)
            }
            if (out.isNotEmpty()) { lastError = null; return out }
            lastError = root.optString("message").ifBlank { "MovieBox returned no titles for this catalogue" }
        }
        return emptyList()
    }

    /** Languages / dubs offered for a subject (MovieBox lists each dub as a resourceDetector). */
    fun languages(subjectId: String): List<Lang> {
        lastError = null
        val raw = signed("GET", "/wefeed-mobile-bff/subject-api/get", mapOf("subjectId" to subjectId), "") ?: return emptyList()
        val root = try { JSONObject(raw) } catch (_: Exception) { lastError = "MovieBox details returned invalid JSON"; return emptyList() }
        val data = root.optJSONObject("data") ?: run { lastError = root.optString("message").ifBlank { "MovieBox details contained no data" }; return emptyList() }
        val out = ArrayList<Lang>()
        // each dub is its own subject; AnyFilm exposes it as resourceId "dub_<subjectId>"
        val dubs = data.optJSONArray("dubs")
        if (dubs != null) for (i in 0 until dubs.length()) {
            val d = dubs.optJSONObject(i) ?: continue
            val sid = d.optString("subjectId")
            if (sid.isBlank()) continue
            out.add(Lang("dub_$sid", d.optString("lanName").ifBlank { "Custom Dub" }))
        }
        val det = data.optJSONArray("resourceDetectors")
        if (det != null) for (i in 0 until det.length()) {
            val d = det.optJSONObject(i) ?: continue
            val rid = d.optString("resourceId")
            val nm = d.optString("name").ifBlank { d.optString("lanName") }
            if (rid.isNotBlank()) out.add(Lang(rid, nm.ifBlank { "Original" }))
        }
        if (out.isEmpty()) lastError = "MovieBox details contained no language/resource list"
        return out
    }

    fun streams(subjectId: String, isTv: Boolean, season: Int, episode: Int, resourceId: String?): Streams {
        val params = LinkedHashMap<String, String>()
        var sid = subjectId
        var rid: String? = resourceId
        if (rid != null) {
            if (rid.startsWith("dub_")) { sid = rid.removePrefix("dub_"); rid = null }
            else if (rid.startsWith("res_")) rid = rid.removePrefix("res_")
        }
        if (isTv && season > 1 && resourceId.isNullOrBlank()) {
            // later seasons can be separate subjects (as in AnyFilm)
            try {
                val d = JSONObject(signed("GET", "/wefeed-mobile-bff/subject-api/get", mapOf("subjectId" to sid), "") ?: "{}").optJSONObject("data")
                val seasons = d?.optJSONArray("seasons")
                if (seasons != null) for (i in 0 until seasons.length()) {
                    val o = seasons.optJSONObject(i) ?: continue
                    val n = o.optInt("se", o.optInt("season", o.optInt("seasonNumber", -1)))
                    val ss = o.optString("subjectId")
                    if (n == season && ss.isNotBlank() && ss != "0" && ss != sid) { sid = ss; break }
                }
            } catch (_: Exception) {}
        }
        params["subjectId"] = sid
        if (isTv) { params["se"] = season.coerceAtLeast(1).toString(); params["ep"] = episode.coerceAtLeast(1).toString() }
        if (!rid.isNullOrBlank()) params["resourceId"] = rid
        lastError = null
        val v2Params = LinkedHashMap(params)
        val responses = ArrayList<String>()
        signed("GET", "/wefeed-mobile-bff/subject-api/play-info/v2", v2Params, "")?.let(responses::add)
        // The upstream still serves the legacy play-info endpoint for some catalogue regions.
        // Try it only when v2 did not return a usable stream list; no synthetic URLs are created.
        if (responses.isEmpty() || !hasStreamEntries(responses.last())) {
            val legacyParams = LinkedHashMap(params)
            legacyParams.remove("host")
            signed("GET", "/wefeed-mobile-bff/subject-api/play-info", legacyParams, "")?.let(responses::add)
        }
        if (responses.isEmpty()) throw IllegalStateException(lastError ?: "MovieBox playback request failed; check connection or upstream availability")

        var chosenRoot: JSONObject? = null
        var chosenData: JSONObject? = null
        var chosenArray: JSONArray? = null
        for (raw in responses) {
            val root = try { JSONObject(raw) } catch (_: Exception) { continue }
            val data = root.optJSONObject("data") ?: continue
            val arr = data.optJSONArray("streamList") ?: data.optJSONArray("streams") ?: data.optJSONArray("stream_list")
            if (arr != null && arr.length() > 0) {
                chosenRoot = root; chosenData = data; chosenArray = arr
                if (arr.length() > 0) break
            }
        }
        val root = chosenRoot ?: responses.lastOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: throw IllegalStateException("MovieBox playback returned invalid JSON")
        val data = chosenData ?: root.optJSONObject("data")
            ?: throw IllegalStateException(root.optString("message").ifBlank { "MovieBox playback response has no data object" })
        val arr = chosenArray ?: JSONArray()
        val globalCookie = root.optString("signCookie").ifBlank { data.optString("signCookie") }
        val out = ArrayList<Stream>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val st = arr.optJSONObject(i) ?: continue
            var url = st.optString("url").ifBlank { st.optString("playUrl") }.ifBlank { st.optString("src") }
            val cookie = st.optString("signCookie").ifBlank { st.optString("cookie") }.ifBlank { globalCookie }
            // Some responses return multiple mirrors for the same quality.
            val mirrors = st.optJSONArray("urlList") ?: st.optJSONArray("urls")
            val candidates = ArrayList<String>()
            if (url.isNotBlank()) candidates.add(url)
            if (mirrors != null) for (j in 0 until mirrors.length()) {
                val m = mirrors.opt(j)
                val u = if (m is JSONObject) m.optString("url") else m?.toString().orEmpty()
                if (u.isNotBlank()) candidates.add(u)
            }
            for (candidate in candidates) {
                val normalized = candidate.trim()
                if (!normalized.startsWith("https://", true) && !normalized.startsWith("http://", true)) continue
                val placeholder = normalized.contains("please_update", true) || normalized.contains("update_app", true)
                if (placeholder || !seen.add(normalized)) continue
                val h = (st.optString("resolutions").ifBlank { st.optString("resolution") }
                    .ifBlank { st.optString("quality") }.ifBlank { st.optString("height") })
                    .split(",").mapNotNull { it.filter { c -> c.isDigit() }.toIntOrNull() }.maxOrNull() ?: 0
                val declaredFormat = st.optString("format")
                    .ifBlank { st.optString("type") }
                    .ifBlank { st.optString("mimeType") }
                    .ifBlank { st.optString("mime_type") }
                    .ifBlank { st.optString("streamType") }
                val path = normalized.substringBefore("?").lowercase()
                val inferredFormat = when {
                    path.endsWith(".m3u8") -> "HLS"
                    path.endsWith(".mpd") -> "DASH"
                    path.endsWith(".ism") || path.contains(".ism/") -> "SS"
                    path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") -> "MP4"
                    declaredFormat.contains("mpegurl", true) -> "HLS"
                    declaredFormat.contains("dash", true) -> "DASH"
                    declaredFormat.contains("smooth", true) -> "SS"
                    declaredFormat.contains("mp4", true) -> "MP4"
                    else -> declaredFormat.uppercase()
                }
                out.add(Stream(normalized, h, cookie, st.optString("size"), inferredFormat))
            }
        }
        val subs = ArrayList<Triple<String, String, String>>()
        val sarr = data.optJSONArray("captions") ?: data.optJSONArray("subtitles") ?: data.optJSONArray("subTitleList")
        if (sarr != null) for (i in 0 until sarr.length()) {
            val sub = sarr.optJSONObject(i) ?: continue
            val u = sub.optString("url").ifBlank { sub.optString("subtitleUrl") }; if (u.isBlank()) continue
            val lan = sub.optString("lan").ifBlank { sub.optString("language", "und") }
            subs.add(Triple(u, lan, sub.optString("lanName").ifBlank { sub.optString("label").ifBlank { sub.optString("language", lan) } }))
        }
        if (out.isEmpty()) {
            val apiMessage = root.optString("message").ifBlank { data.optString("message") }
            throw IllegalStateException(apiMessage.ifBlank {
                "MovieBox returned no playable stream URLs from v2 or legacy play-info. The title, episode, or selected resource may be unavailable."
            })
        }
        return Streams(out, subs)
    }

    private fun hasStreamEntries(raw: String): Boolean {
        return try {
            val data = JSONObject(raw).optJSONObject("data")
            (data?.optJSONArray("streamList") ?: data?.optJSONArray("streams") ?: data?.optJSONArray("stream_list"))?.length()?.let { it > 0 } == true
        } catch (_: Exception) { false }
    }

    // ---------------- signing / transport (ported unchanged in behaviour from AnyFilm) ----------------

    private fun signed(method: String, endpoint: String, query: Map<String, String>, bodyString: String, retried: Boolean = false): String? {
        val prefs = prefs()
        val reg = region()
        var token = prefs.getString("visitor_token_$reg", null)
        if (token.isNullOrBlank() && endpoint != "/wefeed-mobile-bff/user-api/visitor-login") {
            token = bootstrapGuestToken()
        }
        val ts = System.currentTimeMillis().toString()
        val clientToken = "$ts,${md5(ts.reversed())}"
        val bodyBytes = bodyString.toByteArray(Charsets.UTF_8)
        val bodyLength = if (bodyString.isNotEmpty()) bodyBytes.size.toString() else ""
        val bodyHash = if (bodyString.isNotEmpty()) md5Bytes(bodyBytes.copyOfRange(0, minOf(bodyBytes.size, 102400))) else ""
        val accept = "application/json"
        val contentType = "application/json;charset=UTF-8"
        val keyBytes = try { Base64.decode(SIGN_KEY, Base64.DEFAULT) } catch (_: Exception) { SIGN_KEY.toByteArray() }

        var lastStatus = 0
        var lastDetail = ""
        for (base in HOST_POOL) {
            try {
                val hostName = base.removePrefix("https://").removePrefix("http://")
                val urlBuilder = "$base$endpoint".toHttpUrl().newBuilder()
                urlBuilder.addQueryParameter("host", query["host"] ?: hostName)
                query.filterKeys { it != "host" }.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
                val httpUrl = urlBuilder.build()
                val sortedQuery = httpUrl.queryParameterNames.sorted().joinToString("&") { n ->
                    "$n=${httpUrl.queryParameter(n) ?: ""}"
                }
                val canonicalPath = httpUrl.encodedPath + if (sortedQuery.isNotEmpty()) "?$sortedQuery" else ""
                val canonical = "$method\n$accept\n$contentType\n$bodyLength\n$ts\n$bodyHash\n$canonicalPath"
                val sig = "$ts|2|${Base64.encodeToString(hmacMd5(keyBytes, canonical.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)}"

                val buildStamp = "${ts.toLong() / 1000}${(ts.toLong() % 1000).toString().padStart(3, '0')}000${kotlin.random.Random.nextInt(1000)}"
                val buildTag = "$buildStamp.${md5("03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410" + "oneroom" + buildStamp)}"
                val clientInfo = JSONObject().apply {
                    put("package_name", "com.community.oneroom"); put("version_name", "4.0.02"); put("version_code", 50020126)
                    put("os", "android"); put("os_version", "14"); put("install_ch", "ps"); put("device_id", deviceId())
                    put("install_store", "ps"); put("gaid", ""); put("brand", "Google"); put("model", "Pixel 6")
                    put("system_language", "en"); put("net", "wifi"); put("region", reg); put("timezone", "Asia/Kolkata")
                    put("sp_code", prefs.getString("sp_code", "40401") ?: "40401")
                    put("X-Client-Build", buildTag)
                }.toString()

                val body = if (method == "POST" || method == "PUT") bodyString.toRequestBody(contentType.toMediaTypeOrNull()) else null
                val rb = Request.Builder().url(httpUrl)
                    .header("User-Agent", UA_MB).header("Accept", accept).header("Content-Type", contentType)
                    .header("X-M-Version", "4.0.02").header("X-Client-Build", buildTag)
                    .header("X-Sign-Version", "2.0").header("appid", "4U01pxRu278GqCZKY9").header("region", reg)
                    .header("lang", "en").header("os", "android").header("X-Timestamp", ts)
                    .header("Referer", "$base/").header("X-Client-Token", clientToken)
                    .header("x-tr-signature", sig).header("X-Play-Mode", "2").header("X-Client-Info", clientInfo)
                    .method(method, body)
                if (!token.isNullOrBlank()) rb.header("Authorization", "Bearer $token").header("X-Client-Status", "0")
                else rb.header("X-Client-Status", "1")

                client.newCall(rb.build()).execute().use { resp ->
                    val txt = resp.body?.string() ?: ""
                    if (resp.code == 401 && !retried && endpoint != "/wefeed-mobile-bff/user-api/visitor-login") {
                        prefs.edit().remove("visitor_token_$reg").apply()
                        if (!bootstrapGuestToken().isNullOrBlank()) return signed(method, endpoint, query, bodyString, true)
                    }
                    if (resp.isSuccessful) {
                        lastError = null
                        prefs.edit().putString("active_api_host", base).apply()
                        return txt
                    }
                    lastStatus = resp.code
                    lastDetail = try { JSONObject(txt).optString("message") } catch (_: Exception) { "" }
                    Log.w(TAG, "MovieBox HTTP ${resp.code} at $hostName for ${endpoint.substringAfterLast('/')}")
                }
            } catch (e: Exception) {
                lastDetail = e.message ?: "network error"
                Log.w(TAG, "MovieBox host failed: $base", e)
            }
        }
        lastError = "MovieBox request failed (${if (lastStatus > 0) "HTTP $lastStatus" else "network"}) for ${endpoint.substringAfterLast('/')}" +
            lastDetail.takeIf { it.isNotBlank() }?.let { ": ${it.take(100)}" }.orEmpty()
        return null
    }

    private fun bootstrapGuestToken(): String? = try {
        val id = deviceId()
        val payload = JSONObject().apply { put("device_id", id); put("deviceId", id) }.toString()
        val raw = signed("POST", "/wefeed-mobile-bff/user-api/visitor-login", emptyMap(), payload, true)
        val token = raw?.let { JSONObject(it).optJSONObject("data")?.optString("token") }
        if (!token.isNullOrBlank()) prefs().edit().putString("visitor_token_${region()}", token).apply()
        token
    } catch (_: Exception) { null }

    private fun deviceId(): String {
        val p = prefs()
        var id = p.getString("device_id", null)
        if (id.isNullOrBlank()) { id = UUID.randomUUID().toString().replace("-", ""); p.edit().putString("device_id", id).apply() }
        return id
    }

    private fun md5(s: String) = md5Bytes(s.toByteArray(Charsets.UTF_8))
    private fun md5Bytes(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }
    private fun hmacMd5(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacMD5"); mac.init(SecretKeySpec(key, "HmacMD5")); return mac.doFinal(data)
    }
}
