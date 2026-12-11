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

    fun search(query: String): List<Hit> {
        if (query.isBlank()) return emptyList()
        val payload = JSONObject().apply {
            put("keyword", query); put("page", 1); put("pageSize", 20)
        }.toString()
        lastError = null
        val raw = signed("POST", "/wefeed-mobile-bff/subject-api/search", emptyMap(), payload)
        if (raw == null) {
            if (lastError == null) lastError = "MovieBox search request failed; no HTTP response was received"
            return emptyList()
        }
        val root = try { JSONObject(raw) } catch (e: Exception) {
            lastError = "MovieBox search returned invalid JSON"
            return emptyList()
        }
        val data = root.optJSONObject("data") ?: run {
            lastError = root.optString("message").ifBlank { "MovieBox search response has no data" }
            return emptyList()
        }
        val arr = data.optJSONArray("items") ?: data.optJSONArray("list") ?: data.optJSONArray("subjects") ?: run {
            lastError = "MovieBox search response contained no recognised results list"
            return emptyList()
        }
        val out = ArrayList<Hit>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val title = it.optString("title").ifBlank { it.optString("name") }
            val id = it.optString("subjectId").ifBlank { it.optString("id") }
            if (title.isBlank() || id.isBlank()) continue
            val poster = it.optJSONObject("cover")?.optString("url").orEmpty().ifBlank { it.optString("poster") }
            val tags = it.optJSONArray("genres") ?: it.optJSONArray("tags")
            val genres = mutableListOf<String>()
            if (tags != null) for (j in 0 until tags.length()) {
                val tag = tags.opt(j)
                genres.add(if (tag is JSONObject) tag.optString("name") else tag.toString())
            }
            out.add(Hit(id, title, poster, it.optInt("subjectType", 1) == 2,
                it.optString("releaseDate").take(4), it.optBoolean("adult") || it.optBoolean("isAdult") || it.optBoolean("is_adult"),
                it.optString("rating").ifBlank { it.optString("ageRating") }, genres))
        }
        return out
    }

    /** Native MovieBox trending catalogue. */
    fun catalogue(page: Int = 1): List<Hit> {
        lastError = null
        val raw = signed("GET", "/wefeed-mobile-bff/subject-api/trending/v2",
            mapOf("page" to page.toString(), "pageSize" to "30"), "") ?: return emptyList()
        val root = try { JSONObject(raw) } catch (_: Exception) {
            lastError = "MovieBox catalogue returned invalid JSON"; return emptyList()
        }
        val data = root.optJSONObject("data") ?: run {
            lastError = root.optString("message").ifBlank { "MovieBox catalogue has no data" }; return emptyList()
        }
        val arrays = listOf("items", "list", "subjects", "rows", "recommendList")
        var arr: JSONArray? = null
        for (key in arrays) {
            val candidate = data.optJSONArray(key)
            if (candidate != null) { arr = candidate; break }
        }
        if (arr == null) {
            // Some responses wrap the list in a nested result object.
            val nested = data.optJSONObject("data")
            for (key in arrays) {
                val candidate = nested?.optJSONArray(key)
                if (candidate != null) { arr = candidate; break }
            }
        }
        val out = ArrayList<Hit>()
        val list = arr ?: return out
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val title = item.optString("title").ifBlank { item.optString("name") }
            val id = item.optString("subjectId").ifBlank { item.optString("id") }
            val cover = item.optJSONObject("cover")
            val poster = cover?.optString("url").orEmpty()
                .ifBlank { item.optString("coverVerticalUrl") }
                .ifBlank { item.optString("poster") }
                .ifBlank { item.optString("cover") }
            if (title.isBlank() || id.isBlank() || poster.isBlank()) continue
            val tags = item.optJSONArray("genres") ?: item.optJSONArray("tags")
            val genres = mutableListOf<String>()
            if (tags != null) for (j in 0 until tags.length()) {
                val tag = tags.opt(j)
                genres.add(if (tag is JSONObject) tag.optString("name") else tag.toString())
            }
            out.add(Hit(id, title, poster, item.optInt("subjectType", 1) == 2,
                item.optString("releaseDate").take(4).ifBlank { item.optString("year") },
                item.optBoolean("adult") || item.optBoolean("isAdult") || item.optBoolean("is_adult"),
                item.optString("rating").ifBlank { item.optString("ageRating") }, genres))
        }
        return out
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
        params["host"] = "api6.aoneroom.com"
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
        val urlBuilder = "$BASE_URL$endpoint".toHttpUrl().newBuilder()
        if (!query.containsKey("host")) urlBuilder.addQueryParameter("host", "api.inmoviebox.com")
        query.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val httpUrl = urlBuilder.build()

        val sortedQuery = httpUrl.queryParameterNames.sorted().joinToString("&") { n -> "$n=${httpUrl.queryParameter(n) ?: ""}" }
        val bodyBytes = bodyString.toByteArray(Charsets.UTF_8)
        val bodyLength = if (bodyString.isNotEmpty()) bodyBytes.size.toString() else ""
        val bodyHash = if (bodyString.isNotEmpty()) md5Bytes(bodyBytes.copyOfRange(0, minOf(bodyBytes.size, 102400))) else ""
        val canonicalPath = httpUrl.encodedPath + if (sortedQuery.isNotEmpty()) "?$sortedQuery" else ""
        val accept = "application/json"
        val contentType = "application/json;charset=UTF-8"
        val canonical = "$method\n$accept\n$contentType\n$bodyLength\n$ts\n$bodyHash\n$canonicalPath"
        val keyBytes = try { Base64.decode(SIGN_KEY, Base64.DEFAULT) } catch (_: Exception) { SIGN_KEY.toByteArray() }
        val sig = "$ts|2|${Base64.encodeToString(hmacMd5(keyBytes, canonical.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)}"

        val clientInfo = JSONObject().apply {
            put("package_name", "com.community.oneroom"); put("version_name", "4.0.02"); put("version_code", 50020126)
            put("os", "android"); put("os_version", "14"); put("install_ch", "ps"); put("device_id", deviceId())
            put("install_store", "ps"); put("gaid", ""); put("brand", "Google"); put("model", "Pixel 6")
            put("system_language", "en"); put("net", "wifi"); put("region", reg); put("timezone", "Asia/Kolkata")
            put("sp_code", prefs.getString("sp_code", "40401") ?: "40401")
        }.toString()

        val body = if (method == "POST" || method == "PUT") bodyString.toRequestBody(contentType.toMediaTypeOrNull()) else null
        val rb = Request.Builder().url(httpUrl)
            .header("User-Agent", UA_MB).header("Accept", accept).header("Content-Type", contentType)
            .header("X-Sign-Version", "2.0").header("appid", "4U01pxRu278GqCZKY9").header("region", reg)
            .header("lang", "en").header("os", "android").header("X-Timestamp", ts)
            .header("Referer", "https://api.inmoviebox.com/").header("X-Client-Token", clientToken)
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
            if (!resp.isSuccessful) {
                val detail = try { JSONObject(txt).optString("message") } catch (_: Exception) { "" }
                lastError = "MovieBox HTTP ${resp.code} for ${endpoint.substringAfterLast('/')}${detail.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}"
                Log.w(TAG, lastError!!)
            }
            return if (resp.isSuccessful) txt else null
        }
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
