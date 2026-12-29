package com.uhdstream.app.providers.moviebox

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.TreeMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic signing, client-info generation, and title normalization ported
 * verbatim from MovieBox-Tv (providers/moviebox/crypto.rs + title.rs).
 */
object MovieBoxTvCrypto {
    private val DEFAULT_SECRET_BYTES: ByteArray = byteArrayOf(
        0xef.toByte(), 0xa8.toByte(), 0x91.toByte(), 0x97.toByte(), 0x4e.toByte(),
        0xec.toByte(), 0xd3.toByte(), 0x14.toByte(), 0x8d.toByte(), 0xf6.toByte(),
        0x3a.toByte(), 0xa6.toByte(), 0x11.toByte(), 0x60.toByte(), 0x2d.toByte(),
        0xef.toByte(), 0xd1.toByte(), 0x01.toByte(), 0x25.toByte(), 0x9b.toByte(),
        0xa5.toByte(), 0x21.toByte(), 0x02.toByte(), 0x2c.toByte(), 0x57.toByte(),
        0xae.toByte(), 0x05.toByte(), 0x66.toByte(), 0xbd.toByte(), 0x8e.toByte()
    )

    private const val SIGNATURE_BODY_MAX_BYTES = 102_400
    private const val STOCK_CERT_SHA256 = "03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410"
    private const val BUILD_TAG_SALT = "oneroom"
    private const val BUILD_TAG_INFO_KEY = "X-Client-Build"
    private const val CARRIER_INFO_KEY = "sp_code"
    private const val REGION_INFO_KEY = "region"
    private const val VERSION_CODE_INFO_KEY = "version_code"

    const val MOVIEBOX_APP_ID = "4U01pxRu278GqCZKY9"
    const val MOVIEBOX_VERSION_NAME = "4.0.04.1127.03"
    const val MOVIEBOX_VERSION_CODE = 50020139
    const val MOVIEBOX_PLAY_INFO_M_VERSION = "4.0.04"
    const val MOVIEBOX_SIGN_VERSION = "2.0"
    const val PLAYBACK_USER_AGENT = "okhttp/4.12.0"
    const val DEFAULT_REGION = "US"
    const val DEFAULT_LANG = "en"
    const val STREAM_REFERER = "https://sportslive.wine"

    const val WITHHELD_FORWARDED_FOR = "unknown"
    const val DIRECT_FILE_CARRIER = "21403"
    const val LEGACY_LIST_VERSION_CODE = 50020121
    const val THROTTLE_RETRY_BD_PREFIX = "114.130.128"

    private val rng = SecureRandom()

    data class SignedHeaderOptions(
        val forwardedFor: String,
        val viewerAddress: String? = null,
        val withholdCarrier: Boolean = false,
        val carrierOverride: String? = null,
        val versionCodeOverride: Int? = null,
        val region: String = DEFAULT_REGION,
        val lang: String = DEFAULT_LANG,
        val sendRegionHeader: Boolean = false,
        val extendedHeaders: Boolean = false
    )

    fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    private fun buildTagStamp(tsMs: Long, randPart: Int): String {
        return "${tsMs / 1000}${String.format(Locale.US, "%03d", tsMs % 1000)}000$randPart"
    }

    fun generateXClientBuild(tsMs: Long): String {
        val stamp = buildTagStamp(tsMs, rng.nextInt(1000))
        val hash = md5Hex("$STOCK_CERT_SHA256$BUILD_TAG_SALT$stamp".toByteArray(Charsets.UTF_8))
        return "$stamp.$hash-"
    }

    fun generateXClientToken(tsMs: Long): String {
        val tsStr = tsMs.toString()
        val hash = md5Hex(tsStr.reversed().toByteArray(Charsets.UTF_8))
        return "$tsStr,$hash"
    }

    fun webClientToken(nowMs: Long): String {
        val seconds = (nowMs / 1000L).toString()
        val hash = md5Hex(seconds.reversed().toByteArray(Charsets.UTF_8))
        return "$seconds,$hash"
    }

    fun isPlaybackEndpointUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return path.endsWith("/wefeed-mobile-bff/subject-api/play-info") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/play-info/v2") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource/v2") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource-position") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource-position/v2")
    }

    fun sortedQueryString(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return ""
        val size = parsed.querySize
        if (size == 0) return ""
        val params = TreeMap<String, MutableList<String>>()
        for (i in 0 until size) {
            val k = parsed.queryParameterName(i)
            val v = parsed.queryParameterValue(i) ?: ""
            params.getOrPut(k) { ArrayList() }.add(v)
        }
        val parts = ArrayList<String>(size)
        for ((k, values) in params) {
            for (v in values) {
                parts.add("$k=$v")
            }
        }
        return parts.joinToString("&")
    }

    fun buildCanonicalString(
        method: String,
        accept: String?,
        contentType: String?,
        url: String,
        body: String?,
        timestampMs: Long
    ): String {
        val parsed = url.toHttpUrlOrNull()
        val canonicalUrl = if (parsed != null) {
            val path = parsed.encodedPath
            val query = sortedQueryString(url)
            if (query.isEmpty()) path else "$path?$query"
        } else {
            url
        }

        val bodyBytes = body?.toByteArray(Charsets.UTF_8)
        val bodyHash: String
        val bodyLength: String
        if (bodyBytes != null) {
            bodyLength = bodyBytes.size.toString()
            val slice = if (bodyBytes.size > SIGNATURE_BODY_MAX_BYTES) {
                bodyBytes.copyOf(SIGNATURE_BODY_MAX_BYTES)
            } else {
                bodyBytes
            }
            bodyHash = md5Hex(slice)
        } else {
            bodyLength = ""
            bodyHash = ""
        }

        return "${method.uppercase(Locale.US)}\n${accept.orEmpty()}\n${contentType.orEmpty()}\n$bodyLength\n$timestampMs\n$bodyHash\n$canonicalUrl"
    }

    fun generateXTrSignature(
        method: String,
        accept: String?,
        contentType: String?,
        url: String,
        body: String?,
        timestampMs: Long
    ): String {
        val canonical = buildCanonicalString(method, accept, contentType, url, body, timestampMs)
        return try {
            val mac = Mac.getInstance("HmacMD5")
            mac.init(SecretKeySpec(DEFAULT_SECRET_BYTES, "HmacMD5"))
            val raw = mac.doFinal(canonical.toByteArray(Charsets.UTF_8))
            val sigB64 = Base64.getEncoder().encodeToString(raw)
            "$timestampMs|2|$sigB64"
        } catch (_: Throwable) {
            "$timestampMs|2|"
        }
    }

    private fun clientInfoWithOverrides(
        clientInfo: String,
        tag: String,
        withholdCarrier: Boolean,
        carrierOverride: String?,
        versionCodeOverride: Int?,
        region: String,
        isPlaybackEndpoint: Boolean
    ): String {
        val obj = try {
            JSONObject(clientInfo)
        } catch (_: Throwable) {
            return clientInfo
        }
        obj.put(BUILD_TAG_INFO_KEY, tag)
        if (region.isNotEmpty()) {
            obj.put(REGION_INFO_KEY, region)
        }
        if (isPlaybackEndpoint) {
            obj.put("brand", "")
        }
        when {
            carrierOverride != null -> obj.put(CARRIER_INFO_KEY, carrierOverride)
            withholdCarrier || isPlaybackEndpoint -> obj.put(CARRIER_INFO_KEY, "")
        }
        if (versionCodeOverride != null) {
            obj.put(VERSION_CODE_INFO_KEY, versionCodeOverride)
        }
        return obj.toString()
    }

    fun buildSignedHeaders(
        method: String,
        url: String,
        body: String?,
        authToken: String?,
        userAgent: String,
        clientInfo: String,
        options: SignedHeaderOptions
    ): Map<String, String> {
        val ts = System.currentTimeMillis()
        val accept = "application/json"
        val contentType = "application/json"
        val clientToken = generateXClientToken(ts)
        val signature = generateXTrSignature(method, accept, contentType, url, body, ts)
        val buildTag = generateXClientBuild(ts)
        val effectiveRegion = options.region.ifBlank { DEFAULT_REGION }
        val effectiveLang = options.lang.ifBlank { DEFAULT_LANG }
        val isPlayback = isPlaybackEndpointUrl(url)
        val mergedClientInfo = clientInfoWithOverrides(
            clientInfo = clientInfo,
            tag = buildTag,
            withholdCarrier = options.withholdCarrier,
            carrierOverride = options.carrierOverride,
            versionCodeOverride = options.versionCodeOverride,
            region = effectiveRegion,
            isPlaybackEndpoint = isPlayback
        )
        val mVersion = if (url.contains("/play-info")) MOVIEBOX_PLAY_INFO_M_VERSION else MOVIEBOX_VERSION_NAME
        val effectiveUa = if (isPlayback) PLAYBACK_USER_AGENT else userAgent

        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = effectiveUa
        headers["Accept"] = accept
        headers["Content-Type"] = contentType
        headers["Connection"] = "keep-alive"

        if (options.extendedHeaders) {
            headers["appid"] = MOVIEBOX_APP_ID
            headers["region"] = effectiveRegion
            headers["lang"] = effectiveLang
            headers["os"] = "android"
        } else if (options.sendRegionHeader) {
            headers["region"] = effectiveRegion
        }

        headers["x-client-token"] = clientToken
        headers["x-tr-signature"] = signature
        headers["x-client-build"] = buildTag
        headers["x-client-info"] = mergedClientInfo
        headers["x-client-status"] = "0"

        if (isPlayback) {
            headers["x-play-mode"] = "2"
            headers["x-family-mode"] = "0"
            headers["x-idle-data"] = "1"
        }
        if (options.extendedHeaders) {
            if (!isPlayback) headers["x-play-mode"] = "2"
            headers["x-m-version"] = mVersion
            headers["x-sign-version"] = MOVIEBOX_SIGN_VERSION
            headers["x-timestamp"] = ts.toString()
        }

        headers["x-forwarded-for"] = options.forwardedFor
        if (!options.viewerAddress.isNullOrBlank()) {
            headers["cloudfront-viewer-address"] = options.viewerAddress
        }
        if (!authToken.isNullOrBlank()) {
            headers["Authorization"] = "Bearer $authToken"
        }
        return headers
    }

    fun generateClientInfoAndUa(region: String = DEFAULT_REGION): Pair<String, String> {
        val androidVersions = arrayOf(
            "11" to "RP1A.200720.011",
            "12" to "SP1A.210812.016",
            "13" to "TQ2A.230405.003",
            "13" to "TQ3A.230805.001",
            "14" to "UP1A.231005.007",
            "14" to "AP2A.240805.005",
            "15" to "AP3A.241005.015"
        )
        val devices = arrayOf(
            "SM-S918B" to "Samsung",
            "SM-A546E" to "Samsung",
            "SM-M346B" to "Samsung",
            "Pixel 7" to "Google",
            "Pixel 8" to "Google",
            "CPH2449" to "OnePlus",
            "NE2215" to "OnePlus",
            "23049PCD8G" to "Xiaomi",
            "23078RKD5C" to "Redmi",
            "22101316G" to "Redmi",
            "2311DRK48G" to "POCO",
            "A065" to "Nothing",
            "RMX3741" to "realme",
            "XT2343-2" to "motorola"
        )
        val networkTypes = arrayOf("NETWORK_WIFI", "NETWORK_MOBILE")
        val timezones = arrayOf("Asia/Kolkata", "Asia/Shanghai", "Asia/Tokyo", "America/New_York", "Europe/London")

        val android = androidVersions[rng.nextInt(androidVersions.size)]
        val device = devices[rng.nextInt(devices.size)]
        val network = networkTypes[rng.nextInt(networkTypes.size)]
        val timezone = timezones[rng.nextInt(timezones.size)]
        val gaid = randomUuid()
        val deviceId = randomDeviceId()
        val safeRegion = region.trim().uppercase(Locale.US).takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } } ?: DEFAULT_REGION

        val userAgent = "com.community.oneroom/$MOVIEBOX_VERSION_CODE (Linux; U; Android ${android.first}; en_US; ${device.first}; Build/${android.second}; Cronet/135.0.7012.3)"
        val clientInfo = JSONObject()
            .put("package_name", "com.community.oneroom")
            .put("version_name", MOVIEBOX_VERSION_NAME)
            .put("version_code", MOVIEBOX_VERSION_CODE)
            .put("os", "android")
            .put("os_version", android.first)
            .put("install_ch", "ps")
            .put("device_id", deviceId)
            .put("install_store", "ps")
            .put("gaid", gaid)
            .put("brand", device.second)
            .put("model", device.first)
            .put("system_language", "en")
            .put("net", network)
            .put("region", safeRegion)
            .put("timezone", timezone)
            .put("sp_code", "40401")
            .put("X-Play-Mode", "2")
            .toString()
        return userAgent to clientInfo
    }

    private fun randomHex(len: Int): String {
        val hex = "0123456789abcdef"
        val sb = StringBuilder(len)
        repeat(len) { sb.append(hex[rng.nextInt(16)]) }
        return sb.toString()
    }

    private fun randomUuid(): String =
        "${randomHex(8)}-${randomHex(4)}-${randomHex(4)}-${randomHex(4)}-${randomHex(12)}"

    fun randomDeviceId(): String = randomHex(32)

    fun replaceClientInfoDeviceId(clientInfo: String, newDeviceId: String): String {
        return try {
            JSONObject(clientInfo).put("device_id", newDeviceId).toString()
        } catch (_: Throwable) {
            clientInfo
        }
    }

    fun randomHostOctet(): Int = 1 + rng.nextInt(254)

    fun countryIpPrefix(region: String): String? = when (region.trim().uppercase(Locale.US)) {
        "AE" -> "94.204.0"
        "AR" -> "186.136.0"
        "AU" -> "1.144.0"
        "BD" -> "114.130.128"
        "BE" -> "109.136.0"
        "BR" -> "179.144.0"
        "CA" -> "9.96.0"
        "CH" -> "85.4.0"
        "CL" -> "191.116.0"
        "CO" -> "181.144.0"
        "DE" -> "53.128.0"
        "DK" -> "80.164.0"
        "EG" -> "156.176.0"
        "ES" -> "83.48.0"
        "FI" -> "91.156.0"
        "FR" -> "86.224.0"
        "GB", "UK" -> "25.128.0"
        "HK" -> "113.254.0"
        "ID" -> "39.224.0"
        "IE" -> "34.248.0"
        "IN" -> "117.224.0"
        "IT" -> "79.16.0"
        "JP" -> "133.64.0"
        "KE" -> "105.56.0"
        "KR" -> "121.160.0"
        "MX" -> "189.160.0"
        "MY" -> "175.140.0"
        "NG" -> "105.120.0"
        "NL" -> "145.112.0"
        "NO" -> "84.212.0"
        "NZ" -> "122.60.0"
        "PH" -> "49.148.0"
        "PK" -> "39.48.0"
        "PL" -> "83.16.0"
        "PT" -> "85.244.0"
        "RO" -> "92.84.0"
        "SA" -> "188.52.0"
        "SE" -> "78.72.0"
        "SG" -> "13.214.0"
        "TH" -> "171.100.0"
        "TR" -> "78.168.0"
        "TW" -> "120.112.0"
        "US" -> "29.0.0"
        "VN" -> "14.176.0"
        "ZA" -> "41.16.0"
        else -> null
    }

    fun spoofedIpForRegion(region: String, hostOctet: Int): String {
        val prefix = countryIpPrefix(region)
        if (prefix != null) {
            return "$prefix.${hostOctet.coerceIn(1, 254)}"
        }
        val prefixes = arrayOf(
            "103.241", "49.36", "117.195", "106.198", "122.162",
            "157.32", "182.70", "103.58", "27.60", "59.90"
        )
        val p = prefixes[rng.nextInt(prefixes.size)]
        return "$p.${1 + rng.nextInt(253)}.${1 + rng.nextInt(253)}"
    }

    /** True when "IMAX" appears as its own word (so "Climax" does not match). */
    fun hasImaxTag(text: String): Boolean {
        return text.split(Regex("[^A-Za-z0-9]+")).any { it.equals("imax", ignoreCase = true) }
    }

    /** Ported from MovieBox-Tv title.rs: strips [Hindi], (Dub), S01, 1080p suffixes. */
    fun cleanMovieBoxTitle(rawTitle: String): String {
        var title = rawTitle.trim()
        if (title.isEmpty()) return ""
        while (title.startsWith("[")) {
            val closePos = title.indexOf(']')
            if (closePos > 0) {
                val rem = title.substring(closePos + 1).trim()
                if (rem.isNotEmpty()) title = rem else break
            } else break
        }
        val bracketPos = title.indexOf('[')
        if (bracketPos > 0) title = title.substring(0, bracketPos).trim()

        val parenPos = title.indexOf('(')
        if (parenPos > 0) {
            val inside = title.substring(parenPos + 1).substringBefore(')').trim()
            val yearNum = inside.toIntOrNull()
            val isYear = inside.length == 4 && yearNum != null && yearNum in 1900..2099
            if (!isYear) title = title.substring(0, parenPos).trim()
        }

        val dashPos = title.lastIndexOf(" - ")
        if (dashPos > 0) {
            val suffix = title.substring(dashPos + 3).lowercase(Locale.US)
            val tags = listOf(
                "hindi", "tamil", "telugu", "kannada", "malayalam", "bengali", "marathi",
                "punjabi", "gujarati", "urdu", "english", "spanish", "french", "german",
                "italian", "japanese", "korean", "chinese", "russian", "portuguese",
                "turkish", "arabic", "dub", "audio", "multi", "season"
            )
            val isSeasonShort = suffix.startsWith("s") && suffix.length > 1 && suffix.drop(1).all { it.isDigit() || it == '-' }
            if (tags.any { it in suffix } || isSeasonShort) {
                title = title.substring(0, dashPos).trim()
            }
        }

        val sIdx = title.lastIndexOf(" S")
        if (sIdx > 0) {
            val suffix = title.substring(sIdx + 2)
            if (suffix.isNotEmpty() && suffix[0].isDigit() && suffix.all { it.isDigit() || it == '-' || it == 'S' }) {
                title = title.substring(0, sIdx).trim()
            }
        }

        val seasonWordIdx = title.lowercase(Locale.US).lastIndexOf(" season ")
        if (seasonWordIdx > 0) {
            title = title.substring(0, seasonWordIdx).trim()
        }

        for (sep in charArrayOf('_', ' ', '.', '-')) {
            val pos = title.lastIndexOf(sep)
            if (pos > 0) {
                val suffix = title.substring(pos + 1)
                if ((suffix.endsWith('p') || suffix.endsWith('P')) && suffix.length > 1) {
                    val num = suffix.dropLast(1).toIntOrNull()
                    if (num != null && num in 144..8640) {
                        title = title.substring(0, pos).trim()
                    }
                }
            }
        }

        val cleaned = title.trimEnd('-', ':', '_', '.', ' ').trim()
        return cleaned.ifEmpty { rawTitle.trim() }
    }
}
