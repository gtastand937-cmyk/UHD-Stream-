package com.uhdstream.app.providers.moviebox

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.uhdstream.app.providers.AppDohDns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CompletionService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Signed MovieBox mobile/TV/Web API client ported from MovieBox-Tv
 * (providers/moviebox/client/mod.rs, helpers.rs, profile.rs, session.rs).
 *
 * Includes host-pool failover, visitor-login session persistence, x-user absorption,
 * 4-step anti-withholding/anti-throttle escalation, unpaced CDN racing, and TV/Web BFF support.
 */
object MovieBoxTvClient {
    private const val TAG = "MovieBoxTvClient"

    val CLASSIC_HOST_POOL = listOf(
        "https://api6.aoneroom.com",
        "https://api5.aoneroom.com",
        "https://api4.aoneroom.com",
        "https://api4sg.aoneroom.com",
        "https://api3.aoneroom.com",
        "https://api6sg.aoneroom.com",
        "https://api.inmoviebox.com"
    )

    val TV_HOST_POOL = listOf(
        "https://tv.aoneroom.com",
        "https://api6.aoneroom.com",
        "https://api4sg.aoneroom.com",
        "https://api.inmoviebox.com"
    )

    private val FALLBACK_REGIONS = listOf("US", "SG", "GB")
    private val RETRY_STATUS_CODES = setOf(406, 407, 429, 500, 502, 503, 504)
    private val TV_RETRY_STATUS_CODES = setOf(403, 404, 406, 407, 429, 500, 502, 503, 504)

    private const val REGION_BLOCK_MESSAGE = "Service not available in current region"
    private const val UNPACED_CDN_HOST = "sacdn.hakunaymatata.com"
    private const val UPGRADE_NOTICE_PATH = "aoneroom.com/other/"

    private const val HOST_FAILURE_COOLDOWN_MS = 60_000L
    private const val REQUEST_DEADLINE_MS = 15_000L
    private const val ESCALATION_STATE_TTL_MS = 5 * 60_000L
    private const val ESCALATION_MAX_HOSTS = 3
    private const val LINK_PROFILE_COOLDOWN_MS = 10 * 60_000L
    private const val UNPACED_HOST_COOLDOWN_MS = 10 * 60_000L
    private const val UNPACED_RACE_BUDGET_MS = 5_000L
    private const val PLAY_INFO_CACHE_TTL_MS = 2 * 60_000L
    private const val WEB_BEARER_TTL_MS = 30 * 60_000L

    const val WEB_API = "https://h5-api.aoneroom.com"
    const val WEB_ORIGIN = "https://movieboxhd.net"
    const val WEB_REFERER_ROOT = "https://movieboxhd.net/"
    const val WEB_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val MEDIA_USER_AGENT = "MovieBoxPro/16.2.1 (Android 14; com.community.mbox.in)"
    private const val WEB_HOME_PATH = "/wefeed-h5api-bff/home"
    private const val WEB_CLIENT_INFO = """{"timezone":"Asia/Kolkata"}"""

    private const val PREFS_NAME = "moviebox_tv_session"
    private const val KEY_TOKEN = "token"
    private const val KEY_UID = "uid"
    private const val KEY_EXP = "exp"
    private const val KEY_CREATED = "created"

    class ApiStatusException(val code: Int, message: String = "MovieBox API HTTP $code") : IOException(message)

    data class Session(
        val token: String,
        val userId: String?,
        val expiresAtSec: Long?,
        val createdAtSec: Long
    ) {
        fun isValid(): Boolean {
            if (token.isBlank()) return false
            val now = System.currentTimeMillis() / 1000L
            return if (expiresAtSec != null) {
                now + 60L < expiresAtSec
            } else {
                now < createdAtSec + 7L * 24L * 3600L
            }
        }
    }

    enum class LinkProfile(val label: String, private val network: String?) {
        ADDRESS_WITHHELD("address-withheld", null),
        VIEWER_NL("viewer-NL", "145.112.0"),
        VIEWER_DE("viewer-DE", "53.128.0"),
        VIEWER_ES("viewer-ES", "83.48.0");

        fun viewerAddress(hostOctet: Int): String? = network?.let { "$it.$hostOctet:443" }
    }

    private data class HeaderOverrides(
        val label: String,
        val forwardedFor: String,
        val viewerAddress: String? = null,
        val withholdCarrier: Boolean = false,
        val carrierOverride: String? = null,
        val versionCodeOverride: Int? = null,
        val region: String = MovieBoxTvCrypto.DEFAULT_REGION,
        val sendRegionHeader: Boolean = false
    ) {
        fun toSignedOptions() = MovieBoxTvCrypto.SignedHeaderOptions(
            forwardedFor = forwardedFor,
            viewerAddress = viewerAddress,
            withholdCarrier = withholdCarrier,
            carrierOverride = carrierOverride,
            versionCodeOverride = versionCodeOverride,
            region = region,
            lang = MovieBoxTvCrypto.DEFAULT_LANG,
            sendRegionHeader = sendRegionHeader,
            extendedHeaders = false
        )
    }

    private class EscalationState {
        private var regionFallbackIdx: Int? = null
        private var regionExpiresAtMs: Long = 0L
        var preferredLinkProfile: LinkProfile = LinkProfile.ADDRESS_WITHHELD
            private set
        private val linkProfileCooldowns = HashMap<LinkProfile, Long>()

        private fun clearIfExpired(nowMs: Long) {
            if (regionFallbackIdx != null && nowMs >= regionExpiresAtMs) {
                regionFallbackIdx = null
                regionExpiresAtMs = 0L
            }
        }

        @Synchronized
        fun reset() {
            regionFallbackIdx = null
            regionExpiresAtMs = 0L
            preferredLinkProfile = LinkProfile.ADDRESS_WITHHELD
            linkProfileCooldowns.clear()
        }

        @Synchronized
        fun nextFallbackRegion(currentRegion: String, nowMs: Long): String? {
            clearIfExpired(nowMs)
            val start = regionFallbackIdx?.plus(1) ?: 0
            for (idx in start until FALLBACK_REGIONS.size) {
                val candidate = FALLBACK_REGIONS[idx]
                if (!candidate.equals(currentRegion, ignoreCase = true)) {
                    regionFallbackIdx = idx
                    regionExpiresAtMs = nowMs + ESCALATION_STATE_TTL_MS
                    return candidate
                }
            }
            return null
        }

        @Synchronized
        fun activeFallbackRegion(nowMs: Long): String? {
            clearIfExpired(nowMs)
            return regionFallbackIdx?.let { FALLBACK_REGIONS.getOrNull(it) }
        }

        @Synchronized
        fun linkProfileAttemptOrder(nowMs: Long): List<LinkProfile> {
            val first = preferredLinkProfile
            val order = ArrayList<LinkProfile>(LinkProfile.entries.size)
            order.add(first)
            for (p in LinkProfile.entries) {
                if (p != first && (linkProfileCooldowns[p] ?: 0L) <= nowMs) {
                    order.add(p)
                }
            }
            return order
        }

        @Synchronized
        fun recordLinkProfileSuccess(issuing: LinkProfile, withheld: List<LinkProfile>, nowMs: Long) {
            val until = nowMs + LINK_PROFILE_COOLDOWN_MS
            for (p in withheld) linkProfileCooldowns[p] = until
            linkProfileCooldowns.remove(issuing)
            preferredLinkProfile = issuing
        }

        @Synchronized
        fun recordLinksWithheldEverywhere(withheld: List<LinkProfile>, nowMs: Long) {
            val until = nowMs + LINK_PROFILE_COOLDOWN_MS
            val first = preferredLinkProfile
            for (p in withheld) {
                if (p != first) linkProfileCooldowns[p] = until
            }
        }
    }

    // API client with followRedirects(false) matching MovieBox-Tv so redirects rotate hosts.
    private val apiClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(AppDohDns)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    // General web client for h5-api.aoneroom.com guest-Bearer requests.
    val webClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(AppDohDns)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val racePool = Executors.newCachedThreadPool { r ->
        Thread(r, "moviebox-tv-race").apply { isDaemon = true }
    }

    private val initPair = MovieBoxTvCrypto.generateClientInfoAndUa(MovieBoxTvCrypto.DEFAULT_REGION)
    val userAgent: String = initPair.first
    @Volatile private var clientInfo: String = initPair.second
    private val clientInfoLock = Any()

    private val viewerHostOctet: Int = MovieBoxTvCrypto.randomHostOctet()
    private val spoofedIp: String = MovieBoxTvCrypto.spoofedIpForRegion(MovieBoxTvCrypto.DEFAULT_REGION, viewerHostOctet)
    private val bdRetryIp: String = "${MovieBoxTvCrypto.THROTTLE_RETRY_BD_PREFIX}.$viewerHostOctet"

    private val activeBaseIdx = AtomicInteger(0)
    private val activeTvBaseIdx = AtomicInteger(0)
    private val hostCooldowns = ConcurrentHashMap<String, Long>()
    private val unpacedHostCooldowns = ConcurrentHashMap<String, Long>()
    private val escalation = EscalationState()

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var session: Session? = null
    private val sessionLock = Any()
    @Volatile private var tvSession: Session? = null
    private val tvSessionLock = Any()

    @Volatile private var webBearer: Pair<Long, String>? = null
    private val webBearerLock = Any()

    private val playInfoCache = object : LinkedHashMap<String, Pair<Long, JSONObject>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JSONObject>>?) = size > 32
    }
    private val ugcUploadsCache = object : LinkedHashMap<String, JSONObject>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?) = size > 64
    }
    private val detailUrlCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 128
    }
    private val titleCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 128
    }

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun cacheDetailUrl(subjectId: String, detailUrl: String) {
        if (subjectId.isBlank() || detailUrl.isBlank()) return
        synchronized(detailUrlCache) { detailUrlCache[subjectId] = detailUrl }
    }

    fun cachedDetailUrl(subjectId: String): String? =
        synchronized(detailUrlCache) { detailUrlCache[subjectId] }

    fun cacheTitle(subjectId: String, title: String) {
        if (subjectId.isBlank() || title.isBlank()) return
        synchronized(titleCache) { titleCache[subjectId] = title }
    }

    fun cachedTitle(subjectId: String): String? =
        synchronized(titleCache) { titleCache[subjectId] }

    fun cachedUgcUpload(subjectId: String): JSONObject? =
        synchronized(ugcUploadsCache) { ugcUploadsCache[subjectId] }

    fun cacheUgcUpload(subjectId: String, upload: JSONObject) {
        synchronized(ugcUploadsCache) { ugcUploadsCache[subjectId] = upload }
    }

    fun cachedPlayInfo(key: String): JSONObject? {
        val fullKey = playInfoFullKey(key)
        synchronized(playInfoCache) {
            val entry = playInfoCache[fullKey] ?: return null
            if (System.currentTimeMillis() - entry.first < PLAY_INFO_CACHE_TTL_MS) {
                return entry.second
            }
            playInfoCache.remove(fullKey)
            return null
        }
    }

    fun cachePlayInfo(key: String, payload: JSONObject) {
        if (!isCacheablePlayInfo(payload)) return
        val fullKey = playInfoFullKey(key)
        synchronized(playInfoCache) {
            playInfoCache[fullKey] = System.currentTimeMillis() to payload
        }
    }

    private fun playInfoFullKey(baseKey: String): String {
        val tokPrefix = session?.token?.take(12) ?: "anon"
        return "$tokPrefix:${activeRegion()}:$baseKey"
    }

    private fun clearPlayInfoCache() {
        synchronized(playInfoCache) { playInfoCache.clear() }
    }

    private fun activeRegion(): String =
        escalation.activeFallbackRegion(System.currentTimeMillis()) ?: MovieBoxTvCrypto.DEFAULT_REGION

    private fun rotateDeviceId(rejectedClientInfo: String) {
        synchronized(clientInfoLock) {
            if (clientInfo != rejectedClientInfo) return
            val newId = MovieBoxTvCrypto.randomDeviceId()
            clientInfo = MovieBoxTvCrypto.replaceClientInfoDeviceId(clientInfo, newId)
            Log.w(TAG, "Upgrade notice detected, rotated device_id to ${newId.take(8)}")
        }
    }

    // ---- Endpoint classification helpers (helpers.rs) ----

    private fun stripQuery(pathAndQuery: String): String =
        pathAndQuery.substringBefore('?').substringBefore('#').trimEnd('/')

    private fun matchesSubjectApiEndpoint(pathAndQuery: String, endpoint: String): Boolean {
        val path = stripQuery(pathAndQuery)
        val needle = "/wefeed-mobile-bff/subject-api/$endpoint"
        val idx = path.indexOf(needle)
        if (idx < 0) return false
        val tail = path.substring(idx + needle.length)
        if (tail.isEmpty()) return true
        if (!tail.startsWith("/v")) return false
        val ver = tail.substring(2)
        return ver.isNotEmpty() && ver.all { it.isDigit() }
    }

    private fun isPlayInfoPath(p: String) = matchesSubjectApiEndpoint(p, "play-info")
    private fun isResourceListPath(p: String) = matchesSubjectApiEndpoint(p, "resource")
    private fun isLegacyResourceListPath(p: String): Boolean {
        val path = stripQuery(p)
        val needle = "/wefeed-mobile-bff/subject-api/resource"
        val idx = path.indexOf(needle)
        return idx >= 0 && idx + needle.length == path.length
    }
    private fun isResourcePositionPath(p: String) = matchesSubjectApiEndpoint(p, "resource-position")
    private fun limitsStreamsByLocation(p: String) = isPlayInfoPath(p) || isResourceListPath(p) || isResourcePositionPath(p)

    private fun valueCarriesUpgradeNotice(v: Any?): Boolean = when (v) {
        is String -> v.contains(UPGRADE_NOTICE_PATH, ignoreCase = true)
        is JSONArray -> (0 until v.length()).any { valueCarriesUpgradeNotice(v.opt(it)) }
        is JSONObject -> {
            var found = false
            val keys = v.keys()
            while (keys.hasNext()) {
                if (valueCarriesUpgradeNotice(v.opt(keys.next()))) {
                    found = true
                    break
                }
            }
            found
        }
        else -> false
    }

    private fun isRowWithoutLink(row: JSONObject?): Boolean {
        if (row == null || !row.has("resourceLink")) return false
        val v = row.opt("resourceLink")
        return v == null || v == JSONObject.NULL || v.toString().isEmpty()
    }

    private fun areLinksWithheld(pathAndQuery: String, data: JSONObject): Boolean {
        if (isPlayInfoPath(pathAndQuery)) {
            val payload = data.optJSONObject("data") ?: data
            val streams = payload.optJSONArray("streams") ?: payload.optJSONArray("streamList")
            return streams != null && streams.length() == 0
        }
        val rows = data.optJSONArray("list") ?: return false
        if (isResourcePositionPath(pathAndQuery)) {
            return rows.length() == 0 || isRowWithoutLink(rows.optJSONObject(0))
        }
        for (i in 0 until rows.length()) {
            if (isRowWithoutLink(rows.optJSONObject(i))) return true
        }
        return false
    }

    private fun isCdnThrottled(data: JSONObject): Boolean {
        val payload = data.optJSONObject("data") ?: data
        val raw = payload.opt("cdnThrottleLevel") ?: return false
        val level = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        return level > 0L
    }

    private fun hasEdgeCacheCookie(data: JSONObject): Boolean {
        val payload = data.optJSONObject("data") ?: data
        if (payload.optString("signCookie", "").contains("Edge-Cache-Cookie=")) return true
        val streams = payload.optJSONArray("streams") ?: payload.optJSONArray("streamList") ?: return false
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            if (s.optString("signCookie", "").contains("Edge-Cache-Cookie=")) return true
        }
        return false
    }

    private fun isUnpacedPlayInfo(data: JSONObject): Boolean {
        val payload = data.optJSONObject("data") ?: data
        val topCookie = payload.optString("signCookie", "")
        val streams = payload.optJSONArray("streams") ?: payload.optJSONArray("streamList") ?: return false
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            if (s.optString("format", "").equals("HLS", ignoreCase = true)) continue
            val cookie = s.optString("signCookie", "").trim().ifEmpty { topCookie }
            val mpd = MovieBoxTvProvider.resolveDashManifestFromPolicy(cookie) ?: continue
            val host = try { java.net.URI(mpd).host } catch (_: Throwable) { null }
            if (host != null && host.equals(UNPACED_CDN_HOST, ignoreCase = true)) return true
        }
        return false
    }

    fun shouldRaceUnpacedPlayInfo(payload: JSONObject): Boolean =
        hasEdgeCacheCookie(payload) && !isUnpacedPlayInfo(payload)

    private fun isCacheablePlayInfo(payload: JSONObject): Boolean {
        if (isCdnThrottled(payload)) return false
        if (MovieBoxTvProvider.placeholderStreamCount(payload) > 0) return false
        val data = payload.optJSONObject("data") ?: payload
        val streams = data.optJSONArray("streams") ?: data.optJSONArray("streamList") ?: return true
        if (streams.length() == 0) return false
        var allPreview = true
        for (i in 0 until streams.length()) {
            val url = streams.optJSONObject(i)?.optString("url", "").orEmpty()
            if (url.isNotEmpty() && !MovieBoxTvProvider.isPreviewStreamUrl(url)) {
                allPreview = false
                break
            }
        }
        return !allPreview
    }

    // ---- Session management (session.rs) ----

    private fun parseJwtClaims(token: String): Pair<String?, Long?> {
        val parts = token.split('.')
        if (parts.size < 2) return null to null
        val payloadB64 = parts[1]
        val bytes = try {
            Base64.getUrlDecoder().decode(payloadB64)
        } catch (_: Throwable) {
            try {
                val padded = payloadB64 + "=".repeat((4 - payloadB64.length % 4) % 4)
                Base64.getDecoder().decode(padded.replace('-', '+').replace('_', '/'))
            } catch (_: Throwable) {
                return null to null
            }
        }
        val obj = try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Throwable) { return null to null }
        val uid = listOf("userId", "uid", "sub").firstNotNullOfOrNull { k ->
            if (obj.isNull(k) || !obj.has(k)) null else obj.opt(k)?.toString()?.takeIf { it.isNotBlank() }
        }
        val exp = if (obj.isNull("exp") || !obj.has("exp")) null else when (val v = obj.opt("exp")) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
        return uid to exp
    }

    private fun buildSession(token: String, explicitUid: String?): Session {
        val (jwtUid, jwtExp) = parseJwtClaims(token)
        return Session(
            token = token,
            userId = explicitUid ?: jwtUid,
            expiresAtSec = jwtExp,
            createdAtSec = System.currentTimeMillis() / 1000L
        )
    }

    private fun loadPersistedSession(): Session? {
        val sp = prefs ?: return null
        val tok = sp.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val uid = sp.getString(KEY_UID, null)
        val exp = sp.getLong(KEY_EXP, -1L).takeIf { it > 0L }
        val created = sp.getLong(KEY_CREATED, 0L)
        return Session(tok, uid, exp, created).takeIf { it.isValid() }
    }

    private fun savePersistedSession(s: Session) {
        val sp = prefs ?: return
        sp.edit()
            .putString(KEY_TOKEN, s.token)
            .putString(KEY_UID, s.userId)
            .putLong(KEY_EXP, s.expiresAtSec ?: -1L)
            .putLong(KEY_CREATED, s.createdAtSec)
            .apply()
    }

    private fun clearPersistedSession() {
        prefs?.edit()?.clear()?.apply()
    }

    private fun absorbXUser(resp: Response) {
        val raw = resp.header("x-user") ?: return
        val json = try { JSONObject(raw) } catch (_: Throwable) { return }
        val token = json.optString("token", "").trim()
        if (token.isEmpty()) return
        val cur = session
        if (cur != null && cur.token == token) return
        val uid = listOf("uid", "userId").firstNotNullOfOrNull { k ->
            if (json.isNull(k) || !json.has(k)) null else json.opt(k)?.toString()?.takeIf { it.isNotBlank() }
        }
        val next = buildSession(token, uid)
        synchronized(sessionLock) {
            val current = session
            if (current?.expiresAtSec != null && next.expiresAtSec != null && next.expiresAtSec < current.expiresAtSec) {
                return
            }
            session = next
            savePersistedSession(next)
        }
    }

    fun ensureSession(): String {
        session?.takeIf { it.isValid() }?.let { return it.token }
        synchronized(sessionLock) {
            session?.takeIf { it.isValid() }?.let { return it.token }
            loadPersistedSession()?.let {
                session = it
                return it.token
            }
            val fresh = fetchFreshSession()
            session = fresh
            savePersistedSession(fresh)
            return fresh.token
        }
    }

    private fun fetchFreshSession(): Session {
        val path = "/wefeed-mobile-bff/user-api/visitor-login"
        val deadlineMs = System.currentTimeMillis() + REQUEST_DEADLINE_MS
        val overrides = baselineOverrides(path)
        val data = requestHostsWithOptions("POST", path, "{}", null, overrides, deadlineMs, null)
        val token = data.optString("token", "").trim()
        if (token.isEmpty()) throw IOException("MovieBox visitor-login returned no token")
        val uid = listOf("uid", "userId").firstNotNullOfOrNull { k ->
            if (data.isNull(k) || !data.has(k)) null else data.opt(k)?.toString()?.takeIf { it.isNotBlank() }
        }
        return buildSession(token, uid)
    }

    private fun invalidateIfMatches(sentToken: String) {
        synchronized(sessionLock) {
            if (session?.token == sentToken) {
                session = null
                clearPlayInfoCache()
                escalation.reset()
                clearPersistedSession()
            }
        }
    }

    private fun ensureTvSession(): String {
        tvSession?.takeIf { it.isValid() }?.let { return it.token }
        synchronized(tvSessionLock) {
            tvSession?.takeIf { it.isValid() }?.let { return it.token }
            val path = "/wefeed-tv-bff/user/visitor-login"
            val deadlineMs = System.currentTimeMillis() + REQUEST_DEADLINE_MS
            val overrides = baselineOverrides(path)
            val data = requestTvHosts("POST", path, "{}", null, overrides, deadlineMs)
            val token = data.optString("token", "").ifBlank {
                data.optJSONObject("data")?.optString("token", "").orEmpty()
            }.trim()
            if (token.isEmpty()) throw IOException("MovieBox TV visitor-login returned no token")
            val uid = listOf("uid", "userId").firstNotNullOfOrNull { k ->
                if (data.isNull(k) || !data.has(k)) null else data.opt(k)?.toString()?.takeIf { it.isNotBlank() }
            }
            val fresh = buildSession(token, uid)
            tvSession = fresh
            return fresh.token
        }
    }

    // ---- Host pool & overrides ----

    private fun orderedHosts(maxHosts: Int?): List<Pair<Int, String>> {
        val pool = CLASSIC_HOST_POOL
        val start = Math.floorMod(activeBaseIdx.get(), pool.size)
        val now = System.currentTimeMillis()
        val healthy = ArrayList<Pair<Int, String>>(pool.size)
        val cooling = ArrayList<Pair<Int, String>>()
        for (offset in pool.indices) {
            val idx = (start + offset) % pool.size
            val host = pool[idx]
            if ((hostCooldowns[host] ?: 0L) > now) {
                cooling.add(idx to host)
            } else {
                healthy.add(idx to host)
            }
        }
        healthy.addAll(cooling)
        return if (maxHosts != null && healthy.size > maxHosts) healthy.subList(0, maxHosts) else healthy
    }

    private fun baselineOverrides(pathAndQuery: String): HeaderOverrides {
        val fallbackRegion = escalation.activeFallbackRegion(System.currentTimeMillis())
        val carrier = if (isResourcePositionPath(pathAndQuery)) MovieBoxTvCrypto.DIRECT_FILE_CARRIER else null
        val verCode = if (isLegacyResourceListPath(pathAndQuery)) MovieBoxTvCrypto.LEGACY_LIST_VERSION_CODE else null
        return if (fallbackRegion != null) {
            HeaderOverrides(
                label = "region-fallback",
                forwardedFor = spoofedIp,
                carrierOverride = carrier,
                versionCodeOverride = verCode,
                region = fallbackRegion,
                sendRegionHeader = true
            )
        } else {
            HeaderOverrides(
                label = "Classic",
                forwardedFor = spoofedIp,
                carrierOverride = carrier,
                versionCodeOverride = verCode,
                region = MovieBoxTvCrypto.DEFAULT_REGION,
                sendRegionHeader = false
            )
        }
    }

    private fun linkProfileOverrides(pathAndQuery: String, region: String, profile: LinkProfile): HeaderOverrides {
        val isResPos = isResourcePositionPath(pathAndQuery)
        return HeaderOverrides(
            label = profile.label,
            forwardedFor = MovieBoxTvCrypto.WITHHELD_FORWARDED_FOR,
            viewerAddress = profile.viewerAddress(viewerHostOctet),
            withholdCarrier = !isResPos,
            carrierOverride = if (isResPos) MovieBoxTvCrypto.DIRECT_FILE_CARRIER else null,
            versionCodeOverride = if (isLegacyResourceListPath(pathAndQuery)) MovieBoxTvCrypto.LEGACY_LIST_VERSION_CODE else null,
            region = region,
            sendRegionHeader = false
        )
    }

    private fun throttleRetryBdOverrides(region: String, profile: LinkProfile): HeaderOverrides = HeaderOverrides(
        label = "throttle-retry-BD",
        forwardedFor = bdRetryIp,
        viewerAddress = profile.viewerAddress(viewerHostOctet),
        withholdCarrier = true,
        region = region,
        sendRegionHeader = false
    )

    // ---- Public API requests ----

    fun get(pathAndQuery: String): JSONObject = request("GET", pathAndQuery, null)

    fun post(pathAndQuery: String, body: JSONObject): JSONObject =
        request("POST", pathAndQuery, body.toString())

    fun getTv(pathAndQuery: String): JSONObject {
        val deadlineMs = System.currentTimeMillis() + REQUEST_DEADLINE_MS
        val overrides = baselineOverrides(pathAndQuery)
        for (attempt in 0..1) {
            val token = ensureTvSession()
            try {
                return requestTvHosts("GET", pathAndQuery, null, token, overrides, deadlineMs)
            } catch (e: ApiStatusException) {
                if (e.code == 401 && attempt == 0) {
                    synchronized(tvSessionLock) { tvSession = null }
                    continue
                }
                throw e
            }
        }
        throw IOException("MovieBox TV hosts exhausted")
    }

    private fun request(method: String, pathAndQuery: String, body: String?): JSONObject {
        val token = ensureSession()
        return try {
            dispatchRequest(method, pathAndQuery, body, token)
        } catch (e: ApiStatusException) {
            if (e.code == 401 || e.code == 403) {
                invalidateIfMatches(token)
                val fresh = ensureSession()
                dispatchRequest(method, pathAndQuery, body, fresh)
            } else {
                throw e
            }
        }
    }

    private fun dispatchRequest(method: String, pathAndQuery: String, body: String?, authToken: String): JSONObject {
        val deadlineMs = System.currentTimeMillis() + REQUEST_DEADLINE_MS
        val isSafe = method.equals("GET", true) || method.equals("HEAD", true)

        // Step 1: Baseline (or active region fallback)
        val baseline = baselineOverrides(pathAndQuery)
        val sentCi = clientInfo
        var data = requestHostsWithOptions(method, pathAndQuery, body, authToken, baseline, deadlineMs, null)

        // Step 2: Upgrade/deprecation notice -> rotate device_id once and retry
        if (isSafe && limitsStreamsByLocation(pathAndQuery) && !isLegacyResourceListPath(pathAndQuery) &&
            valueCarriesUpgradeNotice(data) && System.currentTimeMillis() < deadlineMs
        ) {
            rotateDeviceId(sentCi)
            try {
                data = requestHostsWithOptions(method, pathAndQuery, body, authToken, baseline, deadlineMs, ESCALATION_MAX_HOSTS)
            } catch (_: Throwable) {}
        }

        // Step 3: Withheld/empty links -> rotate LinkProfile candidates (withheld, NL, DE, ES)
        if (isSafe && limitsStreamsByLocation(pathAndQuery) && areLinksWithheld(pathAndQuery, data) &&
            System.currentTimeMillis() < deadlineMs
        ) {
            val region = activeRegion()
            val attempts = escalation.linkProfileAttemptOrder(System.currentTimeMillis())
            val withheldProfiles = ArrayList<LinkProfile>()
            var recovered = false
            for (profile in attempts) {
                if (System.currentTimeMillis() >= deadlineMs) break
                val ov = linkProfileOverrides(pathAndQuery, region, profile)
                val attemptCi = clientInfo
                val escalated = try {
                    requestHostsWithOptions(method, pathAndQuery, body, authToken, ov, deadlineMs, ESCALATION_MAX_HOSTS)
                } catch (_: Throwable) {
                    continue
                }
                var candidate = escalated
                if (valueCarriesUpgradeNotice(candidate) && System.currentTimeMillis() < deadlineMs) {
                    rotateDeviceId(attemptCi)
                    try {
                        candidate = requestHostsWithOptions(method, pathAndQuery, body, authToken, ov, deadlineMs, ESCALATION_MAX_HOSTS)
                    } catch (_: Throwable) {}
                }
                if (!areLinksWithheld(pathAndQuery, candidate)) {
                    escalation.recordLinkProfileSuccess(profile, withheldProfiles, System.currentTimeMillis())
                    data = candidate
                    recovered = true
                    break
                }
                withheldProfiles.add(profile)
            }
            if (!recovered && withheldProfiles.isNotEmpty()) {
                escalation.recordLinksWithheldEverywhere(withheldProfiles, System.currentTimeMillis())
            }
        }

        // Step 4: play-info cdnThrottleLevel > 0 -> retry with BD IP
        if (isSafe && isPlayInfoPath(pathAndQuery) && isCdnThrottled(data) && System.currentTimeMillis() < deadlineMs) {
            val bdOv = throttleRetryBdOverrides(activeRegion(), escalation.preferredLinkProfile)
            try {
                val retried = requestHostsWithOptions(method, pathAndQuery, body, authToken, bdOv, deadlineMs, ESCALATION_MAX_HOSTS)
                if (!isCdnThrottled(retried)) {
                    data = retried
                }
            } catch (_: Throwable) {}
        }

        return data
    }

    fun raceUnpacedPlayInfo(pathAndQuery: String): JSONObject? {
        val now = System.currentTimeMillis()
        val ready = CLASSIC_HOST_POOL.mapIndexedNotNull { idx, host ->
            if ((unpacedHostCooldowns[host] ?: 0L) <= now) idx to host else null
        }
        if (ready.size <= 1) return null
        val token = try { ensureSession() } catch (_: Throwable) { return null }
        val ov = linkProfileOverrides(pathAndQuery, activeRegion(), escalation.preferredLinkProfile)

        val cs: CompletionService<Triple<Int, String, JSONObject?>> = ExecutorCompletionService(racePool)
        val futures = ArrayList<Future<Triple<Int, String, JSONObject?>>>(ready.size)
        val unanswered = HashSet<String>(ready.size)
        for ((idx, host) in ready) {
            unanswered.add(host)
            futures.add(cs.submit(Callable {
                val url = "$host$pathAndQuery"
                try {
                    sendSingleHost("GET", url, null, token, ov, UNPACED_RACE_BUDGET_MS).use { resp ->
                        if (!resp.isSuccessful) {
                            Triple(idx, host, null)
                        } else {
                            absorbXUser(resp)
                            val parsed = parseResponse(resp)
                            if (isUnpacedPlayInfo(parsed)) Triple(idx, host, parsed) else Triple(idx, host, null)
                        }
                    }
                } catch (_: Throwable) {
                    Triple(idx, host, null)
                }
            }))
        }

        val deadline = System.currentTimeMillis() + UNPACED_RACE_BUDGET_MS
        var winner: JSONObject? = null
        try {
            while (unanswered.isNotEmpty()) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) break
                val fut = cs.poll(rem, TimeUnit.MILLISECONDS) ?: break
                val (idx, host, payload) = try { fut.get() } catch (_: Throwable) { continue }
                unanswered.remove(host)
                if (payload != null) {
                    unpacedHostCooldowns.remove(host)
                    activeBaseIdx.set(idx)
                    winner = payload
                    break
                } else {
                    unpacedHostCooldowns[host] = System.currentTimeMillis() + UNPACED_HOST_COOLDOWN_MS
                }
            }
        } finally {
            futures.forEach { it.cancel(true) }
            if (winner == null) {
                val until = System.currentTimeMillis() + UNPACED_HOST_COOLDOWN_MS
                for (host in unanswered) unpacedHostCooldowns[host] = until
            }
        }
        return winner
    }

    private fun sendSingleHost(
        method: String,
        url: String,
        body: String?,
        authToken: String?,
        overrides: HeaderOverrides,
        remainingMs: Long
    ): Response {
        val headers = MovieBoxTvCrypto.buildSignedHeaders(
            method = method,
            url = url,
            body = body,
            authToken = authToken,
            userAgent = userAgent,
            clientInfo = clientInfo,
            options = overrides.toSignedOptions()
        )
        val rb = Request.Builder().url(url)
        headers.forEach { (k, v) -> rb.header(k, v) }
        if (method.equals("POST", true)) {
            val bytes = (body ?: "").toByteArray(Charsets.UTF_8)
            rb.post(bytes.toRequestBody(null))
        } else {
            rb.get()
        }
        val timeoutMs = remainingMs.coerceIn(1500L, 12_000L)
        val callClient = apiClient.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        return callClient.newCall(rb.build()).execute()
    }

    private fun requestHostsWithOptions(
        method: String,
        pathAndQuery: String,
        body: String?,
        authToken: String?,
        overrides: HeaderOverrides,
        deadlineMs: Long,
        maxHosts: Int?
    ): JSONObject {
        val hostOrder = orderedHosts(maxHosts)
        val poolLen = CLASSIC_HOST_POOL.size
        var backoffMs = 50L
        var regionFallbackUsed = false

        for ((i, pair) in hostOrder.withIndex()) {
            val (idx, base) = pair
            val now = System.currentTimeMillis()
            if (now >= deadlineMs) throw IOException("MovieBox request deadline exceeded")
            if (i > 0) {
                val sleepMs = minOf(backoffMs, deadlineMs - now)
                if (sleepMs > 0L) try { Thread.sleep(sleepMs) } catch (_: InterruptedException) {}
                backoffMs = 50L
            }
            val rem = deadlineMs - System.currentTimeMillis()
            if (rem <= 0L) throw IOException("MovieBox request deadline exceeded")

            val url = "$base$pathAndQuery"
            try {
                sendSingleHost(method, url, body, authToken, overrides, rem).use { resp ->
                    absorbXUser(resp)
                    val code = resp.code
                    if (resp.isRedirect) {
                        activeBaseIdx.set((idx + 1) % poolLen)
                        return@use
                    }
                    if (code == 403) {
                        val errBody = resp.body?.string().orEmpty()
                        if (errBody.contains(REGION_BLOCK_MESSAGE) && !regionFallbackUsed) {
                            regionFallbackUsed = true
                            val nextReg = escalation.nextFallbackRegion(overrides.region, System.currentTimeMillis())
                            if (nextReg != null) {
                                val rem2 = deadlineMs - System.currentTimeMillis()
                                if (rem2 > 0L) {
                                    val retryOv = HeaderOverrides(
                                        label = "region-fallback",
                                        forwardedFor = spoofedIp,
                                        carrierOverride = overrides.carrierOverride,
                                        versionCodeOverride = overrides.versionCodeOverride,
                                        region = nextReg,
                                        sendRegionHeader = true
                                    )
                                    try {
                                        sendSingleHost(method, url, body, authToken, retryOv, rem2).use { r2 ->
                                            absorbXUser(r2)
                                            if (r2.isSuccessful) {
                                                activeBaseIdx.set(idx)
                                                hostCooldowns.remove(base)
                                                return parseResponse(r2)
                                            }
                                        }
                                    } catch (_: Throwable) {}
                                }
                            }
                            activeBaseIdx.set((idx + 1) % poolLen)
                            return@use
                        }
                        throw ApiStatusException(403)
                    }
                    if (code in RETRY_STATUS_CODES) {
                        hostCooldowns[base] = System.currentTimeMillis() + HOST_FAILURE_COOLDOWN_MS
                        activeBaseIdx.set((idx + 1) % poolLen)
                        if (code == 429) {
                            val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()
                            backoffMs = if (retryAfter != null) (retryAfter * 1000L).coerceAtMost(3000L) else 400L
                        }
                        return@use
                    }
                    activeBaseIdx.set(idx)
                    val parsed = parseResponse(resp)
                    hostCooldowns.remove(base)
                    return parsed
                }
            } catch (e: ApiStatusException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "MovieBox host $idx ($base) failed: ${e.message}")
                hostCooldowns[base] = System.currentTimeMillis() + HOST_FAILURE_COOLDOWN_MS
                activeBaseIdx.set((idx + 1) % poolLen)
            }
        }
        throw IOException("All MovieBox hosts exhausted")
    }

    private fun requestTvHosts(
        method: String,
        pathAndQuery: String,
        body: String?,
        authToken: String?,
        overrides: HeaderOverrides,
        deadlineMs: Long
    ): JSONObject {
        val pool = TV_HOST_POOL
        val start = Math.floorMod(activeTvBaseIdx.get(), pool.size)
        for (offset in pool.indices) {
            val idx = (start + offset) % pool.size
            val base = pool[idx]
            val rem = deadlineMs - System.currentTimeMillis()
            if (rem <= 0L) throw IOException("MovieBox TV deadline exceeded")
            val url = "$base$pathAndQuery"
            try {
                sendSingleHost(method, url, body, authToken, overrides, rem).use { resp ->
                    val code = resp.code
                    if (resp.isRedirect || code in TV_RETRY_STATUS_CODES) {
                        activeTvBaseIdx.set((idx + 1) % pool.size)
                        return@use
                    }
                    activeTvBaseIdx.set(idx)
                    return parseResponse(resp)
                }
            } catch (e: ApiStatusException) {
                if (e.code == 401) throw e
            } catch (e: Throwable) {
                Log.w(TAG, "MovieBox TV host $idx failed: ${e.message}")
                activeTvBaseIdx.set((idx + 1) % pool.size)
            }
        }
        throw IOException("All MovieBox TV hosts exhausted")
    }

    private fun parseResponse(resp: Response): JSONObject {
        if (!resp.isSuccessful) throw ApiStatusException(resp.code)
        val rawText = resp.body?.string().orEmpty()
        if (rawText.trim().equals("ok", ignoreCase = true)) {
            return JSONObject().put("ok", true)
        }
        val root = JSONObject(rawText)
        val code = when (val c = root.opt("code")) {
            is Number -> c.toInt()
            is String -> c.trim().toIntOrNull()
            else -> null
        }
        if (code == 401 || code == 403) {
            throw ApiStatusException(code)
        }
        return root.optJSONObject("data") ?: root
    }

    // ---- Guest-Bearer Web API (h5-api.aoneroom.com, website.rs) ----

    private fun fetchWebBearer(forceNew: Boolean): String? {
        if (!forceNew) {
            webBearer?.let { (ts, tok) ->
                if (System.currentTimeMillis() - ts < WEB_BEARER_TTL_MS && tok.isNotEmpty()) return tok
            }
        }
        synchronized(webBearerLock) {
            if (!forceNew) {
                webBearer?.let { (ts, tok) ->
                    if (System.currentTimeMillis() - ts < WEB_BEARER_TTL_MS && tok.isNotEmpty()) return tok
                }
            } else {
                webBearer = null
            }
            val req = Request.Builder()
                .url("$WEB_API$WEB_HOME_PATH")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("X-Client-Info", WEB_CLIENT_INFO)
                .header("X-Request-Lang", "en")
                .header("x-site-domain", "")
                .header("Referer", WEB_REFERER_ROOT)
                .header("Origin", WEB_ORIGIN)
                .header("User-Agent", WEB_USER_AGENT)
                .header("X-Client-Token", MovieBoxTvCrypto.webClientToken(System.currentTimeMillis()))
                .get()
                .build()
            return try {
                webClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val xUser = resp.header("x-user") ?: return@use null
                    val tok = JSONObject(xUser).optString("token", "").trim()
                    if (tok.isEmpty()) return@use null
                    webBearer = System.currentTimeMillis() to tok
                    tok
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun webApiRequestJson(pathWithQuery: String, detailPath: String? = null, postBody: JSONObject? = null): JSONObject? {
        var bearer = fetchWebBearer(false) ?: return null
        val referer = if (!detailPath.isNullOrBlank()) "$WEB_ORIGIN/detail/$detailPath" else WEB_REFERER_ROOT
        val url = "$WEB_API$pathWithQuery"
        for (attempt in 0..1) {
            val rb = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("X-Client-Info", WEB_CLIENT_INFO)
                .header("X-Request-Lang", "en")
                .header("x-site-domain", "")
                .header("Referer", referer)
                .header("Origin", WEB_ORIGIN)
                .header("User-Agent", WEB_USER_AGENT)
                .header("Authorization", "Bearer $bearer")
            if (postBody != null) {
                rb.header("Content-Type", "application/json;charset=UTF-8")
                rb.post(postBody.toString().toByteArray(Charsets.UTF_8).toRequestBody(null))
            } else {
                rb.header("Content-Type", "application/json")
                rb.get()
            }
            val (code, body) = try {
                webClient.newCall(rb.build()).execute().use { r -> r.code to r.body?.string().orEmpty() }
            } catch (_: Throwable) {
                return null
            }
            val unauthorized = code == 401 ||
                body.contains("JWT token has expired") ||
                body.contains("\"code\":401") || body.contains("\"code\": 401") ||
                body.contains("\"code\":441") || body.contains("\"code\": 441")
            if (unauthorized && attempt == 0) {
                bearer = fetchWebBearer(true) ?: return null
                continue
            }
            if (code !in 200..299) return null
            return try { JSONObject(body) } catch (_: Throwable) { null }
        }
        return null
    }
}
