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

    class Hit(val id: String, val name: String, val poster: String, val isTv: Boolean, val year: String)
    class Lang(val resourceId: String, val name: String)
    class Stream(val url: String, val height: Int, val cookie: String, val size: String)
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
            out.add(Hit(id, title, poster, it.optInt("subjectType", 1) == 2, it.optString("releaseDate").take(4)))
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
        if (isTv && season > 1) {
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
        val raw = signed("GET", "/wefeed-mobile-bff/subject-api/play-info/v2", params, "")
            ?: throw IllegalStateException(lastError ?: "MovieBox playback request failed; check connection or upstream availability")
        val root = try { JSONObject(raw) } catch (_: Exception) { throw IllegalStateException("MovieBox playback returned invalid JSON") }
        val data = root.optJSONObject("data") ?: throw IllegalStateException(root.optString("message").ifBlank { "MovieBox playback response has no data object" })
        val arr = data.optJSONArray("streamList") ?: data.optJSONArray("streams")
            ?: data.optJSONArray("list") ?: JSONArray()
        val globalCookie = root.optString("signCookie").ifBlank { data.optString("signCookie") }
        val out = ArrayList<Stream>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val st = arr.optJSONObject(i) ?: continue
            var url = st.optString("url").ifBlank { st.optString("src") }
            val cookie = st.optString("signCookie").ifBlank { globalCookie }
            // some responses carry the real path inside the cookie's urlprefix
            if (cookie.contains("urlprefix=")) {
                try {
                    val s = cookie.indexOf("urlprefix=") + "urlprefix=".length
                    var e = cookie.indexOf(":", s)
                    if (e == -1) e = cookie.indexOf(";", s)
                    if (e == -1) e = cookie.length
                    var b64 = cookie.substring(s, e)
                    b64 += "=".repeat((4 - b64.length % 4) % 4)
                    val path = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                    url = if (path.endsWith("/")) "${path}index.m3u8" else "$path/index.m3u8"
                } catch (_: Exception) {}
            }
            val dummy = url.contains("macdn.aoneroom.com") || url.contains("please_update") ||
                url.contains("update_app") || url.contains("b164fbfb43")
            if (url.isBlank() || dummy || !seen.add(url)) continue
            val h = (st.optString("resolutions").ifBlank { st.optString("resolution") }.ifBlank { st.optString("quality") })
                .split(",").mapNotNull { it.filter { c -> c.isDigit() }.toIntOrNull() }.maxOrNull() ?: 0
            out.add(Stream(url, h, cookie, st.optString("size")))
        }
        val subs = ArrayList<Triple<String, String, String>>()
        val sarr = data.optJSONArray("captions") ?: data.optJSONArray("subtitles") ?: data.optJSONArray("subTitleList")
        if (sarr != null) for (i in 0 until sarr.length()) {
            val s = sarr.optJSONObject(i) ?: continue
            val u = s.optString("url"); if (u.isBlank()) continue
            val lan = s.optString("lan").ifBlank { s.optString("language", "und") }
            subs.add(Triple(u, lan, s.optString("lanName").ifBlank { s.optString("language", lan) }))
        }
        if (out.isEmpty()) {
            val apiMessage = root.optString("message").ifBlank { data.optString("message") }
            throw IllegalStateException(apiMessage.ifBlank {
                "MovieBox returned no recognised playable streams (streamList/streams empty). The upstream response may have changed or this title/resource may be unavailable."
            })
        }
        return Streams(out, subs)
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
