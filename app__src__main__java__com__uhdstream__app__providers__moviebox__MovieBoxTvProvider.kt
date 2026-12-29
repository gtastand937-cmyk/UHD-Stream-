package com.uhdstream.app.providers.moviebox

import android.util.Log
import com.uhdstream.app.providers.ProviderHttp
import com.uhdstream.app.providers.ProviderHub
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/**
 * Full MovieBox provider ported from MovieBox-Tv
 * (providers/moviebox/mod.rs, adapt.rs, legacy.rs, ugc.rs, website.rs).
 *
 * Uses signed mobile BFF APIs (search/v2, subject-api/get, play-info/v2, resource/v2,
 * resource-position/v2->v1), legacy v1 + UGC direct-file recovery, H5 & guest-Bearer
 * web fallbacks, TV BFF fallback, and mobile/web caption endpoints.
 */
object MovieBoxTvProvider {
    private const val TAG = "MovieBoxTvProvider"

    private const val H5_WEB_BASE = "https://h5.aoneroom.com"
    private const val H5_WEB_REFERER_ROOT = "https://h5.aoneroom.com/"
    private const val H5_WEB_DETAIL_PATH = "/wefeed-h5-bff/web/subject/detail"
    private const val WEB_PLAY_PATH = "/wefeed-h5api-bff/subject/play"
    private const val WEB_CAPTION_PATH = "/wefeed-h5api-bff/subject/caption"
    private const val WEB_SEARCH_PATH = "/wefeed-h5api-bff/subject/search"

    private const val LEGACY_RESOURCE_LIST_PATH = "/wefeed-mobile-bff/subject-api/resource"
    private const val UPLOAD_OF_SUBJECT_PATH = "/wefeed-mobile-bff/ugc/video/first-by-subject"
    private const val UPLOAD_DOWNLOADS_PATH = "/wefeed-mobile-bff/ugc/video/download"
    private const val UPLOAD_COLLECTION_DOWNLOADS_PATH = "/wefeed-mobile-bff/ugc/collection/download-list"
    private const val UGC_PAGE_SIZE = 50
    private const val EPISODES_PER_SEASON = 1_000_000L

    private const val SEARCH_CACHE_MS = 10 * 60 * 1000L

    private val pool = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "moviebox-tv-io").apply { isDaemon = true }
    }

    private val searchCache = object : LinkedHashMap<String, Pair<Long, List<Found>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<Found>>>?) = size > 40
    }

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

    data class Result(val streams: JSONArray, val subtitles: JSONArray)

    private data class Candidate(
        val id: String,
        val title: String,
        val year: String,
        val isTv: Boolean,
        val poster: String
    )

    private data class DubInfo(
        val id: String,
        val language: String,
        val detailPath: String
    )

    private data class DetailInfo(
        val subjectId: String,
        val title: String,
        val year: String,
        val isTv: Boolean,
        val poster: String,
        val detailPath: String,
        val dubs: List<DubInfo>
    )

    private data class ReleaseItem(
        val url: String,
        val name: String,
        val resolution: Int,
        val codec: String?,
        val sizeBytes: Long?,
        val durationSecs: Long?,
        val headers: Map<String, String>,
        val resourceId: String?,
        val formatHint: String = ""
    )

    private data class SubItem(val url: String, val lan: String, val lanName: String)

    // ---- Helpers ----

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun normKey(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    private fun jsonId(obj: JSONObject?, vararg keys: String): String {
        if (obj == null) return ""
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k)
            val s = when (v) {
                is Number -> v.toLong().toString()
                is String -> v.trim()
                else -> v?.toString()?.trim().orEmpty()
            }
            if (s.isNotEmpty()) return s
        }
        return ""
    }

    private fun jsonLong(obj: JSONObject?, vararg keys: String): Long? {
        if (obj == null) return null
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            when (val v = obj.opt(k)) {
                is Number -> return v.toLong()
                is String -> {
                    val t = v.trim()
                    t.toLongOrNull()?.let { return it }
                    t.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { return it.toLong() }
                }
            }
        }
        return null
    }

    private fun extract4DigitYear(raw: String): String {
        val m = Regex("(19|20)\\d{2}").find(raw)
        return m?.value ?: raw.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }.orEmpty()
    }

    private fun yearMatches(wanted: String, actual: String): Boolean {
        val a = wanted.take(4).toIntOrNull() ?: return true
        val b = actual.take(4).toIntOrNull() ?: return true
        return kotlin.math.abs(a - b) <= 1
    }

    private fun isSafeHttpUrl(url: String): Boolean {
        val t = url.trim()
        if (t.isEmpty() || t.length > 4096) return false
        return try {
            val u = URI(t)
            val scheme = u.scheme?.lowercase(Locale.US)
            (scheme == "https" || scheme == "http") && !u.host.isNullOrBlank() && u.userInfo == null
        } catch (_: Throwable) {
            false
        }
    }

    fun isPreviewStreamUrl(url: String): Boolean = try {
        URI(url).path?.startsWith("/preview/") == true
    } catch (_: Throwable) {
        false
    }

    private fun lowStreamTierHeight(url: String): Long? {
        return try {
            val path = URI(url).path ?: return null
            if (!path.startsWith("/low/")) return null
            val rest = path.removePrefix("/low/")
            val digits = rest.takeWhile { it.isDigit() }
            if (digits.isEmpty() || !rest.substring(digits.length).startsWith("p/")) null
            else digits.toLongOrNull()?.takeIf { it > 0L }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isLowTierStreamUrl(url: String): Boolean = lowStreamTierHeight(url) != null

    fun placeholderStreamCount(payload: JSONObject): Int {
        val data = payload.optJSONObject("data") ?: payload
        val streams = data.optJSONArray("streams") ?: return 0
        var count = 0
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val url = ProviderHttp.str(s, "url")
            if (url.isNotEmpty() && MovieBoxFilter.isTrap(url, jsonLong(s, "duration"), jsonLong(s, "size"))) {
                count++
            }
        }
        return count
    }

    // ---- DASH policy resolver (adapt.rs) ----

    private fun toDashMpd(urlStr: String): String? {
        val base = urlStr.trim().trimEnd('*').trimEnd('/')
        if (base.isEmpty() || !(base.startsWith("http://") || base.startsWith("https://")) || !isSafeHttpUrl(base)) {
            return null
        }
        if (base.split('/').any { it == "hls" }) return null
        val afterScheme = base.removePrefix("https://").removePrefix("http://")
        val slash = afterScheme.indexOf('/')
        if (slash <= 0) return null
        val hostPart = afterScheme.substring(0, slash)
        val pathPart = afterScheme.substring(slash + 1)
        if (!hostPart.contains('.') || pathPart.isEmpty()) return null
        if (base.endsWith(".mpd")) return base
        val lastSeg = base.substringAfterLast('/')
        if (lastSeg.contains('.')) return null
        return "$base/index.mpd"
    }

    private fun statementRenditionHeight(resource: String): Long {
        var best = 0L
        val valid = setOf(2160L, 1440L, 1080L, 720L, 480L, 360L, 240L)
        for (token in resource.split(Regex("[^0-9]+"))) {
            val v = token.toLongOrNull() ?: continue
            if (v in valid && v > best) best = v
        }
        return best
    }

    private fun decodeB64Padded(raw: String): ByteArray? {
        val pad = (4 - raw.length % 4) % 4
        val padded = if (pad > 0) raw + "=".repeat(pad) else raw
        return try {
            Base64.getDecoder().decode(padded)
        } catch (_: Throwable) {
            null
        }
    }

    fun resolveDashManifestFromPolicy(signCookie: String): String? {
        if (signCookie.isBlank()) return null
        for (part in signCookie.split(';')) {
            val trimmed = part.trim()
            val urlPrefixIdx = trimmed.indexOf("urlprefix=")
            if (urlPrefixIdx >= 0) {
                val prefixPart = trimmed.substring(urlPrefixIdx + "urlprefix=".length)
                val b64Token = prefixPart.substringBefore(':').trim()
                val normalized = b64Token.replace('-', '+').replace('_', '/')
                val decoded = decodeB64Padded(normalized)
                if (decoded != null) {
                    val urlStr = String(decoded, Charsets.UTF_8)
                    toDashMpd(urlStr)?.let { return it }
                }
            }
            if (trimmed.startsWith("CloudFront-Policy=")) {
                val policyRaw = trimmed.removePrefix("CloudFront-Policy=").trim()
                val normalized = policyRaw.replace('-', '+').replace('_', '=').replace('~', '/')
                val decoded = decodeB64Padded(normalized) ?: continue
                val json = try { JSONObject(String(decoded, Charsets.UTF_8)) } catch (_: Throwable) { continue }
                val statements = json.optJSONArray("Statement") ?: continue
                var bestHeight = -1L
                var bestMpd: String? = null
                for (i in 0 until statements.length()) {
                    val st = statements.optJSONObject(i) ?: continue
                    val res = ProviderHttp.str(st, "Resource")
                    val mpd = toDashMpd(res) ?: continue
                    val h = statementRenditionHeight(res)
                    if (bestMpd == null || h > bestHeight) {
                        bestHeight = h
                        bestMpd = mpd
                    }
                }
                if (bestMpd != null) return bestMpd
            }
        }
        return null
    }

    private fun detailPathFromDetailUrl(detailUrl: String?): String? {
        val raw = detailUrl?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val after = when {
            raw.contains("/detail/") -> raw.substringAfter("/detail/")
            !raw.contains("://") && !raw.contains('/') -> raw
            else -> raw.substringAfterLast('/')
        }
        val path = after.substringBefore('?').substringBefore('#').trim('/')
        if (path.isEmpty() || path.length > 240) return null
        val ok = path.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        return if (ok) path else null
    }

    private fun extractDetailUrl(payload: JSONObject?): String? {
        val root = payload?.optJSONObject("data") ?: payload ?: return null
        val subject = root.optJSONObject("subject") ?: root
        return ProviderHttp.str(subject, "detailUrl").ifBlank {
            ProviderHttp.str(subject, "detailPath").ifBlank {
                ProviderHttp.str(root, "detailUrl").ifBlank { ProviderHttp.str(root, "detailPath") }
            }
        }.trim().ifBlank { null }
    }

    private fun extractSubjectTitle(payload: JSONObject?): String? {
        val root = payload?.optJSONObject("data") ?: payload ?: return null
        val subject = root.optJSONObject("subject") ?: root
        return ProviderHttp.str(subject, "title").ifBlank {
            ProviderHttp.str(subject, "name").ifBlank {
                ProviderHttp.str(root, "title").ifBlank { ProviderHttp.str(root, "name") }
            }
        }.trim().ifBlank { null }
    }

    // ---- Search ----

    private fun parseSearchSubjects(payload: JSONObject): List<Candidate> {
        val data = payload.optJSONObject("data") ?: payload
        val results = data.optJSONArray("results")
        val subjects = results?.optJSONObject(0)?.optJSONArray("subjects")
            ?: data.optJSONArray("list")
            ?: payload.optJSONArray("list")
            ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (i in 0 until subjects.length()) {
            val s = subjects.optJSONObject(i) ?: continue
            val id = jsonId(s, "subjectId", "id")
            if (id.isEmpty()) continue
            val title = ProviderHttp.str(s, "title").ifBlank { ProviderHttp.str(s, "name") }
            if (title.isBlank()) continue
            val stype = jsonLong(s, "subjectType", "stype") ?: 1L
            val year = extract4DigitYear(
                ProviderHttp.str(s, "releaseDate").ifBlank {
                    ProviderHttp.str(s, "year").ifBlank { ProviderHttp.str(s, "releaseInfo") }
                }
            )
            val poster = s.optJSONObject("cover")?.let { ProviderHttp.str(it, "url") }?.ifBlank { null }
                ?: ProviderHttp.str(s, "coverUrl").ifBlank { ProviderHttp.str(s, "poster") }
            out.add(Candidate(id, title, year, stype == 2L, poster))
        }
        return out
    }

    private fun fetchDetailInfo(subjectId: String): DetailInfo? {
        val json = MovieBoxTvClient.get("/wefeed-mobile-bff/subject-api/get?subjectId=${enc(subjectId)}")
        val subject = json.optJSONObject("subject") ?: json
        val id = jsonId(subject, "subjectId", "id").ifBlank { subjectId }
        val title = ProviderHttp.str(subject, "title").ifBlank { ProviderHttp.str(subject, "name") }
        val stype = jsonLong(subject, "subjectType", "stype") ?: 1L
        val year = extract4DigitYear(
            ProviderHttp.str(subject, "releaseDate").ifBlank { ProviderHttp.str(subject, "year") }
        )
        val poster = subject.optJSONObject("cover")?.let { ProviderHttp.str(it, "url") }?.ifBlank { null }
            ?: ProviderHttp.str(subject, "coverUrl")
        val mainDetailUrl = extractDetailUrl(json)
        val mainDetailPath = detailPathFromDetailUrl(mainDetailUrl).orEmpty()
        if (mainDetailPath.isNotEmpty()) MovieBoxTvClient.cacheDetailUrl(id, mainDetailPath)
        if (title.isNotBlank()) MovieBoxTvClient.cacheTitle(id, title)

        val dubs = ArrayList<DubInfo>()
        val dubArr = subject.optJSONArray("dubs")
        if (dubArr != null) {
            for (i in 0 until dubArr.length()) {
                val d = dubArr.optJSONObject(i) ?: continue
                val dId = jsonId(d, "subjectId", "id")
                if (dId.isEmpty()) continue
                val lang = ProviderHttp.str(d, "lanName").ifBlank {
                    ProviderHttp.str(d, "language").ifBlank {
                        ProviderHttp.str(d, "lang").ifBlank { "Original" }
                    }
                }
                val dPath = detailPathFromDetailUrl(
                    ProviderHttp.str(d, "detailPath").ifBlank { ProviderHttp.str(d, "detailUrl") }
                ) ?: mainDetailPath
                if (dPath.isNotEmpty()) MovieBoxTvClient.cacheDetailUrl(dId, dPath)
                if (title.isNotBlank()) MovieBoxTvClient.cacheTitle(dId, title)
                dubs.add(DubInfo(dId, lang, dPath))
            }
        }
        if (dubs.isEmpty()) {
            dubs.add(DubInfo(id, "Original", mainDetailPath))
        }
        return DetailInfo(id, title, year, stype == 2L, poster, mainDetailPath, dubs.distinctBy { it.id })
    }

    fun search(title: String, year: String, isTv: Int): List<Found> {
        require(title.isNotBlank()) { "MovieBox search title is empty" }
        val cacheKey = "${normKey(title)}|${year.take(4)}|$isTv"
        synchronized(searchCache) {
            searchCache[cacheKey]?.let { if (System.currentTimeMillis() - it.first < SEARCH_CACHE_MS) return it.second }
        }

        val queries = listOf(title.trim(), title.split(Regex("\\s[-\\u2013\\u2014]\\s|:")).first().trim())
            .filter { it.length >= 2 }.distinct()
        var candidates: List<Candidate> = emptyList()
        for (q in queries) {
            val body = JSONObject()
                .put("keyword", q)
                .put("page", 1)
                .put("perPage", 15)
                .put("subjectType", 0)
            val payload = MovieBoxTvClient.post("/wefeed-mobile-bff/subject-api/search/v2", body)
            candidates = parseSearchSubjects(payload).filter { c ->
                val clean = MovieBoxTvCrypto.cleanMovieBoxTitle(c.title)
                (ProviderHub.looseTitleMatches(title, c.title, year, c.year) ||
                    ProviderHub.looseTitleMatches(title, clean, year, c.year)) &&
                    yearMatches(year, c.year) &&
                    (isTv < 0 || (isTv == 1) == c.isTv)
            }.take(5)
            if (candidates.isNotEmpty()) break
        }
        if (candidates.isEmpty()) return emptyList()

        val futures = candidates.map { c ->
            pool.submit(Callable {
                try { fetchDetailInfo(c.id) } catch (e: Throwable) {
                    Log.w(TAG, "MovieBox detail lookup failed for ${c.id}: ${e.message}")
                    null
                }
            })
        }

        val result = ArrayList<Found>()
        for ((cand, fut) in candidates.zip(futures)) {
            val detail = try { fut.get(12, TimeUnit.SECONDS) } catch (_: Throwable) { fut.cancel(true); null }
            if (detail == null) {
                MovieBoxTvClient.cacheTitle(cand.id, cand.title)
                result.add(Found(cand.id, cand.title, cand.year, cand.isTv, cand.poster, "", "Original"))
                continue
            }
            val cleanTitle = MovieBoxTvCrypto.cleanMovieBoxTitle(detail.title.ifBlank { cand.title })
            if (!(ProviderHub.looseTitleMatches(title, detail.title.ifBlank { cand.title }, year, detail.year.ifBlank { cand.year }) ||
                    ProviderHub.looseTitleMatches(title, cleanTitle, year, detail.year.ifBlank { cand.year })) ||
                !yearMatches(year, detail.year.ifBlank { cand.year }) ||
                (isTv >= 0 && (isTv == 1) != detail.isTv)
            ) continue

            for (dub in detail.dubs) {
                val alt = if (detail.subjectId != dub.id) detail.subjectId to detail.detailPath
                else detail.dubs.firstOrNull { it.id != dub.id }?.let { it.id to it.detailPath }
                result.add(
                    Found(
                        id = dub.id,
                        title = detail.title.ifBlank { cand.title },
                        year = detail.year.ifBlank { cand.year },
                        isTv = detail.isTv,
                        poster = detail.poster.ifBlank { cand.poster },
                        detailPath = dub.detailPath.ifBlank { detail.detailPath },
                        language = dub.language,
                        fallbackId = alt?.first.orEmpty(),
                        fallbackPath = alt?.second.orEmpty()
                    )
                )
            }
        }

        val out = result.distinctBy { it.id }.take(12)
        if (out.isNotEmpty()) {
            synchronized(searchCache) { searchCache[cacheKey] = System.currentTimeMillis() to out }
        }
        return out
    }

    // ---- Stream Resolution ----

    private fun getPlayInfo(subjectId: String, season: Int, episode: Int): JSONObject {
        val cacheKey = "$subjectId:$season:$episode"
        MovieBoxTvClient.cachedPlayInfo(cacheKey)?.let { return it }
        val path = if (season == 0 && episode == 0) {
            "/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=${enc(subjectId)}&isVip=true"
        } else {
            "/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=${enc(subjectId)}&se=$season&ep=$episode&isVip=true"
        }
        var payload = MovieBoxTvClient.get(path)
        if (MovieBoxTvClient.shouldRaceUnpacedPlayInfo(payload)) {
            MovieBoxTvClient.raceUnpacedPlayInfo(path)?.let { payload = it }
        }
        MovieBoxTvClient.cachePlayInfo(cacheKey, payload)
        return payload
    }

    private fun episodeResourcePath(subjectId: String, season: Int, episode: Int, resolution: Int = 0): String {
        val eid = enc(subjectId)
        return if (season == 0 && episode == 0) {
            "/wefeed-mobile-bff/subject-api/resource/v2?subjectId=$eid&page=1&perPage=20&all=0&startPosition=1&endPosition=1&pagerMode=2&resolution=$resolution&isVip=true"
        } else {
            "/wefeed-mobile-bff/subject-api/resource/v2?subjectId=$eid&page=1&perPage=20&all=0&startPosition=1&endPosition=1&pagerMode=2&resolution=$resolution&se=$season&epFrom=$episode&epTo=$episode&isVip=true"
        }
    }

    private fun resourcePagePath(subjectId: String, season: Int, episode: Int, page: Int): String {
        val eid = enc(subjectId)
        return if (season == 0 && episode == 0) {
            "/wefeed-mobile-bff/subject-api/resource?subjectId=$eid&page=$page&perPage=20&host=moviebox.ph"
        } else {
            "/wefeed-mobile-bff/subject-api/resource?subjectId=$eid&se=$season&ep=$episode&page=$page&perPage=20&host=moviebox.ph"
        }
    }

    private fun resourcePositionQuery(subjectId: String, resourceId: String, failedUrl: String): String =
        "subjectId=${enc(subjectId)}&resourceId=${enc(resourceId)}&failUrl=${enc(failedUrl)}&failCode=404&resourceNum=0&isVip=true"

    private fun resourcePositionHasUsableLink(payload: JSONObject): Boolean {
        val data = payload.optJSONObject("data") ?: payload
        val first = data.optJSONArray("list")?.optJSONObject(0) ?: return false
        val link = ProviderHttp.str(first, "resourceLink").ifBlank { ProviderHttp.str(first, "url") }
        return link.isNotEmpty() && !MovieBoxFilter.isDeprecationNotice(link)
    }

    private fun getResourcePosition(subjectId: String, resourceId: String, failedUrl: String): JSONObject? {
        val q = resourcePositionQuery(subjectId, resourceId, failedUrl)
        val v2 = try { MovieBoxTvClient.get("/wefeed-mobile-bff/subject-api/resource-position/v2?$q") } catch (_: Throwable) { null }
        if (v2 != null && resourcePositionHasUsableLink(v2)) return v2
        val v1 = try { MovieBoxTvClient.get("/wefeed-mobile-bff/subject-api/resource-position?$q") } catch (_: Throwable) { null }
        return v1 ?: v2
    }

    private fun extractEpisodeRows(payload: JSONObject, season: Int, episode: Int, expectedRes: Int?): MutableList<JSONObject> {
        val data = payload.optJSONObject("data") ?: payload
        val list = data.optJSONArray("list") ?: return mutableListOf()
        val out = ArrayList<JSONObject>()
        for (i in 0 until list.length()) {
            val row = list.optJSONObject(i) ?: continue
            val rowSe = jsonLong(row, "se")?.toInt()
            val rowEp = jsonLong(row, "ep")?.toInt()
            val seOk = (season == 0 && episode == 0) || rowSe == null || rowSe == season
            val epOk = (season == 0 && episode == 0) || rowEp == null || rowEp == episode
            val resOk = expectedRes == null || jsonLong(row, "resolution")?.toInt() == expectedRes
            if (seOk && epOk && resOk) {
                out.add(JSONObject(row.toString()))
            }
        }
        return out
    }

    private fun missingCollectionResolutions(payload: JSONObject, existing: List<JSONObject>): List<Int> {
        val data = payload.optJSONObject("data") ?: payload
        val cols = data.optJSONArray("collectionResolutions") ?: return emptyList()
        val present = existing.mapNotNull { jsonLong(it, "resolution")?.toInt() }.filter { it > 0 }.toSet()
        val missing = ArrayList<Int>()
        for (i in 0 until cols.length()) {
            val res = jsonLong(cols.optJSONObject(i), "resolution")?.toInt() ?: continue
            if (res > 0 && res !in present && res !in missing) missing.add(res)
        }
        return missing
    }

    // ---- Legacy v1 + UGC missing-link recovery (legacy.rs + ugc.rs) ----

    private fun isMissingLink(row: JSONObject): Boolean {
        val raw = ProviderHttp.str(row, "resourceLink")
        val unusable = raw.isEmpty() || MovieBoxFilter.isDeprecationNotice(raw)
        return unusable && (jsonLong(row, "size") ?: 0L) > 0L
    }

    private fun hasResourceId(row: JSONObject): Boolean {
        val rid = jsonId(row, "resourceId")
        return rid.isNotEmpty() && rid != "0"
    }

    private fun legacyFillMissingLinks(subjectId: String, rows: List<JSONObject>): Set<Int> {
        val missing = rows.indices.filter { isMissingLink(rows[it]) }.sortedWith(
            compareBy({ jsonLong(rows[it], "se") ?: 0L }, { jsonLong(rows[it], "resolution") ?: 0L }, { jsonLong(rows[it], "ep") ?: 0L })
        )
        if (missing.isEmpty()) return emptySet()

        val filled = HashSet<Int>()
        var listedKey: Pair<Long, Long>? = null
        var lastEp = 0L
        var listed: List<JSONObject> = emptyList()

        for (idx in missing) {
            val row = rows[idx]
            val se = jsonLong(row, "se") ?: 0L
            val res = jsonLong(row, "resolution") ?: 0L
            val ep = jsonLong(row, "ep") ?: 0L
            if (listedKey != (se to res) || ep > lastEp) {
                val toEp = ep + 19L
                listedKey = se to res
                lastEp = toEp
                val path = "$LEGACY_RESOURCE_LIST_PATH?subjectId=${enc(subjectId)}&page=1&perPage=20&all=0&pagerMode=2&resolution=$res&se=$se&epFrom=$ep&epTo=$toEp&isVip=true"
                listed = try {
                    val data = MovieBoxTvClient.get(path)
                    val arr = data.optJSONArray("list")
                    if (arr != null) (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } else emptyList()
                } catch (_: Throwable) {
                    emptyList()
                }
            }
            val targetSize = jsonLong(row, "size") ?: 0L
            for (cand in listed) {
                val link = ProviderHttp.str(cand, "resourceLink")
                if (link.isEmpty() || MovieBoxFilter.isDeprecationNotice(link) || !hasResourceId(cand)) continue
                if ((jsonLong(cand, "se") ?: 0L) == se &&
                    (jsonLong(cand, "ep") ?: 0L) == ep &&
                    (jsonLong(cand, "resolution") ?: 0L) == res &&
                    (jsonLong(cand, "size") ?: 0L) == targetSize
                ) {
                    val rid = jsonId(cand, "resourceId")
                    if (rid.isNotEmpty()) {
                        row.put("resourceId", rid)
                        row.put("resourceLink", link)
                        filled.add(idx)
                        break
                    }
                }
            }
        }
        return filled
    }

    private fun episodeKey(se: Long, ep: Long): Long = se * EPISODES_PER_SEASON + ep

    private fun parseEpisodeTitleKey(epTitle: String): Long? {
        if (!epTitle.startsWith("S")) return null
        val rest = epTitle.substring(1)
        val idx = rest.indexOf("EP")
        if (idx <= 0) return null
        val seStr = rest.substring(0, idx)
        val epStr = rest.substring(idx + 2)
        if (seStr.isEmpty() || epStr.isEmpty() || !seStr.all(Char::isDigit) || !epStr.all(Char::isDigit)) return null
        val se = seStr.toLongOrNull() ?: return null
        val ep = epStr.toLongOrNull() ?: return null
        return episodeKey(se, ep)
    }

    private fun ugcFillFrom(row: JSONObject, upload: JSONObject): Boolean {
        val resolution = jsonLong(row, "resolution") ?: return false
        val size = jsonLong(row, "size") ?: return false
        val resources = upload.optJSONArray("resources") ?: return false
        for (i in 0 until resources.length()) {
            val r = resources.optJSONObject(i) ?: continue
            val rRes = jsonLong(r, "resolutions")
            val rSize = jsonLong(r, "size")
            val id = jsonId(r, "id")
            val url = ProviderHttp.str(r, "url").trim()
            if (rRes == resolution && rSize == size && id.isNotEmpty() && url.isNotEmpty()) {
                row.put("resourceId", id)
                row.put("resourceLink", url)
                return true
            }
        }
        return false
    }

    private fun ugcFillMissingLinks(subjectId: String, rows: List<JSONObject>): Set<Int> {
        val missing = rows.indices.filter { isMissingLink(rows[it]) }
        if (missing.isEmpty()) return emptySet()

        val upload = MovieBoxTvClient.cachedUgcUpload(subjectId) ?: try {
            val u = MovieBoxTvClient.get("$UPLOAD_OF_SUBJECT_PATH?subjectId=${enc(subjectId)}")
            if (jsonId(u, "ugcVideoId").isEmpty()) return emptySet()
            MovieBoxTvClient.cacheUgcUpload(subjectId, u)
            u
        } catch (_: Throwable) {
            return emptySet()
        }

        val collectionId = upload.optJSONObject("belongToCollection")?.let { jsonId(it, "collectionId") }.orEmpty()
        val filled = HashSet<Int>()

        if (collectionId.isNotEmpty()) {
            val pages = HashMap<Int, List<JSONObject>>()
            fun getPage(page: Int): List<JSONObject> = pages.getOrPut(page) {
                val p = MovieBoxTvClient.get("$UPLOAD_COLLECTION_DOWNLOADS_PATH?collectionId=${enc(collectionId)}&page=$page&perPage=$UGC_PAGE_SIZE")
                val arr = p.optJSONArray("items")
                if (arr != null) (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } else emptyList()
            }
            val firstPayload = try {
                MovieBoxTvClient.get("$UPLOAD_COLLECTION_DOWNLOADS_PATH?collectionId=${enc(collectionId)}&page=1&perPage=$UGC_PAGE_SIZE")
            } catch (_: Throwable) { return emptySet() }
            val firstArr = firstPayload.optJSONArray("items")
            pages[1] = if (firstArr != null) (0 until firstArr.length()).mapNotNull { firstArr.optJSONObject(it) } else emptyList()
            val totalCount = jsonLong(firstPayload.optJSONObject("pager"), "totalCount")?.toInt() ?: 0
            val pageCount = ((totalCount + UGC_PAGE_SIZE - 1) / UGC_PAGE_SIZE).coerceAtLeast(1)

            fun findEpisode(targetKey: Long): JSONObject? {
                var low = 1
                var high = pageCount
                while (low <= high) {
                    val mid = low + (high - low) / 2
                    val items = try { getPage(mid) } catch (_: Throwable) { return null }
                    if (items.isEmpty()) return null
                    val firstKey = parseEpisodeTitleKey(ProviderHttp.str(items.first(), "epTitle")) ?: return null
                    val lastKey = parseEpisodeTitleKey(ProviderHttp.str(items.last(), "epTitle")) ?: return null
                    when {
                        targetKey < firstKey -> if (mid <= 1) return null else high = mid - 1
                        targetKey > lastKey -> low = mid + 1
                        else -> return items.firstOrNull { parseEpisodeTitleKey(ProviderHttp.str(it, "epTitle")) == targetKey }
                    }
                }
                return null
            }

            var seasonCounts: List<Pair<Long, Long>>? = null
            fun cumulativeOffset(targetSeason: Long): Long {
                if (targetSeason <= 1L) return 0L
                if (seasonCounts == null) {
                    val parsed = ArrayList<Pair<Long, Long>>()
                    try {
                        val sp = MovieBoxTvClient.get("/wefeed-mobile-bff/subject-api/season-info/v2?subjectId=${enc(subjectId)}")
                        val d = sp.optJSONObject("data") ?: sp
                        val arr = d.optJSONArray("seasons") ?: d.optJSONArray("seasonList") ?: d.optJSONArray("list")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val s = arr.optJSONObject(i) ?: continue
                                val sn = jsonLong(s, "se", "seasonNumber", "season") ?: 0L
                                val maxEp = jsonLong(s, "maxEp", "max_ep", "allEp") ?: 0L
                                if (sn > 0L && maxEp > 0L) parsed.add(sn to maxEp)
                            }
                        }
                    } catch (_: Throwable) {}
                    seasonCounts = parsed
                }
                return seasonCounts.orEmpty().filter { it.first in 1L until targetSeason }.sumOf { it.second }
            }

            for (idx in missing) {
                val se = jsonLong(rows[idx], "se") ?: 0L
                val ep = jsonLong(rows[idx], "ep") ?: 0L
                var epObj = findEpisode(episodeKey(se, ep))
                if (epObj == null && se > 1L && ep > 0L) {
                    val offset = cumulativeOffset(se)
                    if (offset > 0L) epObj = findEpisode(episodeKey(1L, offset + ep))
                }
                if (epObj != null && ugcFillFrom(rows[idx], epObj)) {
                    filled.add(idx)
                }
            }
        } else {
            val uploadId = jsonId(upload, "ugcVideoId")
            if (uploadId.isNotEmpty()) {
                val items = try {
                    val d = MovieBoxTvClient.get("$UPLOAD_DOWNLOADS_PATH?ugcVideoId=${enc(uploadId)}")
                    val arr = d.optJSONArray("items")
                    if (arr != null) (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } else emptyList()
                } catch (_: Throwable) { emptyList() }
                for (idx in missing) {
                    if (items.any { ugcFillFrom(rows[idx], it) }) filled.add(idx)
                }
            }
        }
        return filled
    }

    // ---- Website fallback (H5 + guest-Bearer h5-api.aoneroom.com, website.rs) ----

    private fun fetchH5DetailPath(subjectId: String): String? {
        val url = "$H5_WEB_BASE$H5_WEB_DETAIL_PATH?subjectId=${enc(subjectId)}"
        val json = try {
            ProviderHttp.getJson(url, mapOf(
                "User-Agent" to MovieBoxH5.MOBILE_UA,
                "Accept" to "application/json",
                "Referer" to H5_WEB_REFERER_ROOT,
                "X-No-High-Risk-Restrict" to "1"
            ))
        } catch (_: Throwable) { null } ?: return null
        return detailPathFromDetailUrl(extractDetailUrl(json))
    }

    private fun webSearchDetailPath(subjectId: String, title: String): String? {
        val clean = title.trim()
        if (clean.isEmpty()) return null
        val noTags = clean.replace(Regex("\\[[^\\]]*\\]|\\([^)]*\\)"), " ").replace(Regex("\\s+"), " ").trim()
        val keywords = listOf(clean, noTags).filter { it.isNotEmpty() }.distinct()
        for (kw in keywords) {
            val body = JSONObject().put("keyword", kw).put("page", 1).put("perPage", 24).put("subjectType", 0)
            val resp = MovieBoxTvClient.webApiRequestJson(WEB_SEARCH_PATH, null, body) ?: continue
            val data = resp.optJSONObject("data") ?: continue
            val items = data.optJSONArray("items") ?: data.optJSONArray("list") ?: continue
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (jsonId(item, "subjectId", "id") != subjectId) continue
                val dp = detailPathFromDetailUrl(ProviderHttp.str(item, "detailPath").ifBlank { ProviderHttp.str(item, "detailUrl") })
                if (dp != null) return dp
            }
        }
        return null
    }

    private fun resolveDetailPath(subjectId: String, detailUrlHint: String?, titleHint: String?): String? {
        MovieBoxTvClient.cachedDetailUrl(subjectId)?.let { detailPathFromDetailUrl(it) }?.let { return it }
        detailPathFromDetailUrl(detailUrlHint)?.let {
            MovieBoxTvClient.cacheDetailUrl(subjectId, it)
            return it
        }
        fetchH5DetailPath(subjectId)?.let {
            MovieBoxTvClient.cacheDetailUrl(subjectId, it)
            return it
        }
        val title = titleHint?.takeIf { it.isNotBlank() } ?: MovieBoxTvClient.cachedTitle(subjectId)
        if (!title.isNullOrBlank()) {
            webSearchDetailPath(subjectId, title)?.let {
                MovieBoxTvClient.cacheDetailUrl(subjectId, it)
                return it
            }
        }
        return null
    }

    private fun fetchWebsiteFallback(
        subjectId: String,
        season: Int,
        episode: Int,
        detailUrlHint: String?,
        titleHint: String?
    ): Pair<List<ReleaseItem>, List<SubItem>> {
        val detailPath = resolveDetailPath(subjectId, detailUrlHint, titleHint) ?: return emptyList<ReleaseItem>() to emptyList()

        // 1. Token-free h5.aoneroom.com (play -> download)
        try {
            MovieBoxH5.fetch(subjectId, season, episode, detailPath)?.let { h5 ->
                val headers = mapOf(
                    "Referer" to MovieBoxH5.CDN_REFERER,
                    "User-Agent" to MovieBoxH5.MOBILE_UA
                )
                val releases = h5.streams.map { w ->
                    val codecTag = if (w.codec.isNullOrBlank()) "" else " (${w.codec})"
                    ReleaseItem(
                        url = w.url,
                        name = "MovieBox H5 ${w.quality}$codecTag",
                        resolution = w.resolution,
                        codec = w.codec,
                        sizeBytes = w.sizeBytes,
                        durationSecs = w.durationSecs,
                        headers = headers,
                        resourceId = w.id.ifBlank { null }
                    )
                }
                val subs = parseSubJsonArray(h5.subs)
                if (releases.isNotEmpty()) return releases to subs
            }
        } catch (e: Throwable) {
            Log.d(TAG, "H5 web fallback failed: ${e.message}")
        }

        // 2. Guest-Bearer h5-api.aoneroom.com/wefeed-h5api-bff/subject/play
        val playPath = "$WEB_PLAY_PATH?subjectId=${enc(subjectId)}&se=$season&ep=$episode&detailPath=${enc(detailPath)}&streamSignType=1"
        val playJson = MovieBoxTvClient.webApiRequestJson(playPath, detailPath) ?: return emptyList<ReleaseItem>() to emptyList()
        val data = playJson.optJSONObject("data") ?: playJson
        if (!data.optBoolean("hasResource", true) || data.optBoolean("limited") || data.optBoolean("vipLocked")) {
            return emptyList<ReleaseItem>() to emptyList()
        }
        val webStreams = MovieBoxFilter.parse(data.optJSONArray("streams"), season, episode, listOf("url", "playUrl", "src"), true)
        if (webStreams.isEmpty()) return emptyList<ReleaseItem>() to emptyList()

        val webHeaders = mapOf(
            "Referer" to MovieBoxTvClient.WEB_REFERER_ROOT,
            "Origin" to MovieBoxTvClient.WEB_ORIGIN,
            "User-Agent" to MovieBoxTvClient.MEDIA_USER_AGENT
        )
        val releases = webStreams.map { w ->
            val codecTag = if (w.codec.isNullOrBlank()) "" else " (${w.codec})"
            ReleaseItem(
                url = w.url,
                name = "MovieBox Web ${w.quality}$codecTag",
                resolution = w.resolution,
                codec = w.codec,
                sizeBytes = w.sizeBytes,
                durationSecs = w.durationSecs,
                headers = webHeaders,
                resourceId = w.id.ifBlank { null }
            )
        }
        val subs = ArrayList<SubItem>()
        val firstId = webStreams.firstOrNull()?.id.orEmpty()
        if (firstId.isNotEmpty()) {
            val capPath = "$WEB_CAPTION_PATH?subjectId=${enc(subjectId)}&id=${enc(firstId)}"
            MovieBoxTvClient.webApiRequestJson(capPath, detailPath)?.let { capJson ->
                subs.addAll(parseCaptions(capJson))
            }
        }
        return releases to subs
    }

    // ---- JSON -> ReleaseItem adapters (adapt.rs) ----

    private fun parsePlayInfoReleases(payload: JSONObject, season: Int, episode: Int): List<ReleaseItem> {
        val data = payload.optJSONObject("data") ?: payload
        val rawTitle = ProviderHttp.str(data, "title").ifBlank { "MovieBox" }
        val streams = data.optJSONArray("streams")
            ?: data.optJSONArray("streamList")
            ?: data.optJSONArray("resources")
            ?: return emptyList()
        val topCookie = ProviderHttp.str(data, "signCookie")
        val out = ArrayList<ReleaseItem>()

        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val streamId = jsonId(s, "id", "streamId").ifBlank { null }
            val formatType = ProviderHttp.str(s, "format").ifBlank { "MP4" }
            val codec = ProviderHttp.str(s, "codecName").ifBlank { ProviderHttp.str(s, "codec") }.ifBlank { null }
            val sizeBytes = jsonLong(s, "size")?.takeIf { it > 0L }
            val durSecs = jsonLong(s, "duration")?.takeIf { it > 0L }
            val signCookie = ProviderHttp.str(s, "signCookie").trim().ifEmpty { topCookie }
            val streamUrl = ProviderHttp.str(s, "url").ifBlank { ProviderHttp.str(s, "resourceLink") }

            val playableUrl = resolveDashManifestFromPolicy(signCookie) ?: run {
                if (MovieBoxFilter.isTrap(streamUrl, durSecs, sizeBytes)) null
                else if (isSafeHttpUrl(streamUrl)) streamUrl
                else null
            } ?: continue

            val headers = LinkedHashMap<String, String>()
            headers["Referer"] = MovieBoxTvCrypto.STREAM_REFERER
            headers["User-Agent"] = MovieBoxTvClient.userAgent
            if (signCookie.isNotEmpty()) {
                val cleanCookie = signCookie.trimEnd(';').split(';').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("; ")
                if (cleanCookie.isNotEmpty()) headers["Cookie"] = cleanCookie
            }

            val resStr = ProviderHttp.str(s, "resolutions").ifBlank { ProviderHttp.str(data, "displayResolutions") }
            val parsedRes = resStr.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.distinct().sortedDescending()
            val ownRes = ProviderHttp.str(s, "resolutions").split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.maxOrNull() ?: 0
            val isDash = playableUrl.substringBefore('?').lowercase(Locale.US).endsWith(".mpd") || formatType.equals("DASH", true)

            val imax = MovieBoxTvCrypto.hasImaxTag(rawTitle) ||
                MovieBoxTvCrypto.hasImaxTag(ProviderHttp.str(s, "title")) ||
                MovieBoxTvCrypto.hasImaxTag(ProviderHttp.str(s, "fileName"))
            val imaxTag = if (imax) " IMAX" else ""
            val codecDisp = codec ?: formatType

            if (isDash && parsedRes.isNotEmpty()) {
                val highest = parsedRes.first().toDouble()
                for (res in parsedRes) {
                    val scaledSize = sizeBytes?.let { total ->
                        if (highest > 0.0 && res.toDouble() < highest) {
                            val scale = (res.toDouble() / highest).pow(1.6).coerceIn(0.15, 1.0)
                            (total.toDouble() * scale).toLong()
                        } else total
                    }
                    out.add(
                        ReleaseItem(
                            url = playableUrl,
                            name = "MovieBox$imaxTag ${res}p $codecDisp".trim(),
                            resolution = res,
                            codec = codec,
                            sizeBytes = scaledSize,
                            durationSecs = durSecs,
                            headers = headers,
                            resourceId = streamId,
                            formatHint = "DASH"
                        )
                    )
                }
            } else {
                val res = if (ownRes > 0) ownRes else (parsedRes.firstOrNull() ?: 0)
                val qTag = if (res > 0) "${res}p " else ""
                out.add(
                    ReleaseItem(
                        url = playableUrl,
                        name = "MovieBox$imaxTag $qTag$codecDisp".trim(),
                        resolution = res,
                        codec = codec,
                        sizeBytes = sizeBytes,
                        durationSecs = durSecs,
                        headers = headers,
                        resourceId = streamId,
                        formatHint = formatType
                    )
                )
            }
        }
        return out
    }

    private fun parseDetectorReleases(details: JSONObject, season: Int, episode: Int): List<ReleaseItem> {
        val data = details.optJSONObject("data") ?: details
        val detectors = data.optJSONArray("resourceDetectors") ?: return emptyList()
        val title = ProviderHttp.str(data, "title")
        val items = ArrayList<JSONObject>()
        for (i in 0 until detectors.length()) {
            val det = detectors.optJSONObject(i) ?: continue
            val resList = det.optJSONArray("resolutionList")
            if (resList != null && resList.length() > 0) {
                for (j in 0 until resList.length()) {
                    resList.optJSONObject(j)?.let { items.add(it) }
                }
                continue
            }
            val dlUrl = ProviderHttp.str(det, "downloadUrl")
            if (dlUrl.isEmpty()) continue
            val obj = JSONObject()
                .put("title", title)
                .put("resourceLink", dlUrl)
                .put("se", season)
                .put("ep", episode)
            if (det.has("firstSize")) obj.put("size", det.opt("firstSize"))
            if (det.has("codecName")) obj.put("codecName", det.opt("codecName"))
            if (det.has("resourceId")) obj.put("resourceId", det.opt("resourceId"))
            Regex("(\\d{3,4})[pP]").find(ProviderHttp.str(det, "resourceLink"))?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                obj.put("resolution", it)
            }
            items.add(obj)
        }
        val headers = mapOf("User-Agent" to MovieBoxTvClient.userAgent)
        val out = ArrayList<ReleaseItem>()
        for (item in items) {
            val se = jsonLong(item, "se")?.toInt() ?: 0
            val ep = jsonLong(item, "ep")?.toInt() ?: 0
            if (se != season || ep != episode) continue
            val link = ProviderHttp.str(item, "resourceLink").ifBlank { ProviderHttp.str(item, "url") }
            if (!isSafeHttpUrl(link) || MovieBoxFilter.isDeprecationNotice(link)) continue
            val res = jsonLong(item, "resolution")?.toInt() ?: 0
            val codec = ProviderHttp.str(item, "codecName").ifBlank { ProviderHttp.str(item, "codec") }.ifBlank { null }
            val size = jsonLong(item, "size")?.takeIf { it > 0L }
            val qTag = if (res > 0) "${res}p" else "Direct"
            val cTag = if (codec != null) " ($codec)" else ""
            out.add(
                ReleaseItem(
                    url = link,
                    name = "MovieBox $qTag$cTag",
                    resolution = res,
                    codec = codec,
                    sizeBytes = size,
                    durationSecs = jsonLong(item, "duration")?.takeIf { it > 0L },
                    headers = headers,
                    resourceId = jsonId(item, "resourceId", "id").ifBlank { null }
                )
            )
        }
        return out
    }

    private fun parsePlayInfoMeta(payload: JSONObject): Triple<Long?, Long?, Long> {
        val data = payload.optJSONObject("data") ?: payload
        var previewSecs: Long? = null
        var lowHeight: Long? = null
        var maxDur = 0L
        for (key in listOf("streams", "streamList", "resources")) {
            val arr = data.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val url = ProviderHttp.str(item, "url").ifBlank { ProviderHttp.str(item, "resourceLink") }
                val dur = jsonLong(item, "duration")?.takeIf { it > 0L }
                val size = jsonLong(item, "size")?.takeIf { it > 0L }
                if (previewSecs == null && isPreviewStreamUrl(url) && dur != null) previewSecs = dur
                if (lowHeight == null) lowStreamTierHeight(url)?.let { lowHeight = it }
                if (!MovieBoxFilter.isTrap(url, dur, size) && dur != null && dur > maxDur) maxDur = dur
            }
        }
        return Triple(previewSecs, lowHeight, maxDur)
    }

    private fun extractStreamIds(payload: JSONObject?): List<String> {
        val data = payload?.optJSONObject("data") ?: payload ?: return emptyList()
        val ids = ArrayList<String>()
        for (key in listOf("streamList", "streams")) {
            val arr = data.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val sid = jsonId(arr.optJSONObject(i), "id", "streamId")
                if (sid.isNotEmpty() && sid != "0" && sid !in ids) ids.add(sid)
            }
        }
        return ids
    }

    private fun parseCaptions(payload: JSONObject?): List<SubItem> {
        if (payload == null) return emptyList()
        val root = payload.optJSONObject("data") ?: payload
        val entries = ArrayList<JSONObject>()
        for (key in listOf("extCaptions", "subTitleList", "captions")) {
            val a = root.optJSONArray(key) ?: payload.optJSONArray(key) ?: continue
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { entries.add(it) }
        }
        val seen = HashSet<String>()
        val out = ArrayList<SubItem>()
        for (cap in entries) {
            val url = ProviderHttp.str(cap, "url").ifBlank { ProviderHttp.str(cap, "subUrl") }.trim()
            if (url.isEmpty() || url.contains("aa348f2541d13ffe") || !isSafeHttpUrl(url)) continue
            val size = jsonLong(cap, "size") ?: 0L
            if (size in 1..50) continue
            val lan = ProviderHttp.str(cap, "lan").ifBlank {
                ProviderHttp.str(cap, "lang").ifBlank { ProviderHttp.str(cap, "language").ifBlank { "und" } }
            }.trim()
            val lanName = ProviderHttp.str(cap, "lanName").ifBlank {
                ProviderHttp.str(cap, "language").ifBlank {
                    ProviderHttp.str(cap, "name").ifBlank { lan }
                }
            }.trim()
            if (lanName.equals("in", ignoreCase = true) && size <= 100L) continue
            if (seen.add(url)) out.add(SubItem(url, lan, lanName))
        }
        return out
    }

    private fun parseSubJsonArray(arr: JSONArray): List<SubItem> {
        val out = ArrayList<SubItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = ProviderHttp.str(o, "url")
            if (url.isNotBlank()) {
                out.add(SubItem(url, ProviderHttp.str(o, "lan").ifBlank { "und" }, ProviderHttp.str(o, "lanName").ifBlank { "Subtitle" }))
            }
        }
        return out
    }

    private fun isHevc(r: ReleaseItem): Boolean {
        val c = r.codec?.lowercase(Locale.US).orEmpty()
        if ("265" in c || "hevc" in c || "hvc1" in c) return true
        val n = r.name.lowercase(Locale.US)
        return "h.265" in n || "h265" in n || "x265" in n || "hevc" in n
    }

    fun streams(subjectId: String, isTv: Int, season: Int, episode: Int, detailPathHint: String): Result {
        require(subjectId.isNotBlank()) { "MovieBox subject ID is missing" }
        val se = if (isTv == 1) season.coerceAtLeast(1) else 0
        val ep = if (isTv == 1) episode.coerceAtLeast(1) else 0

        // Parallel fetch: details, play-info/v2, resource/v2
        val detailsFut = pool.submit(Callable {
            try { MovieBoxTvClient.get("/wefeed-mobile-bff/subject-api/get?subjectId=${enc(subjectId)}") }
            catch (e: Throwable) { Log.w(TAG, "details failed: ${e.message}"); null }
        })
        val playInfoFut = pool.submit(Callable {
            try { getPlayInfo(subjectId, se, ep) to null }
            catch (e: Throwable) { Log.w(TAG, "play-info failed: ${e.message}"); null to e }
        })
        val resourcesFut = pool.submit(Callable {
            try { MovieBoxTvClient.get(episodeResourcePath(subjectId, se, ep)) }
            catch (e: Throwable) { Log.w(TAG, "resource/v2 failed: ${e.message}"); null }
        })

        val detailsJson = try { detailsFut.get(15, TimeUnit.SECONDS) } catch (_: Throwable) { null }
        val (playInfoJson, playInfoErr) = try { playInfoFut.get(16, TimeUnit.SECONDS) } catch (e: Throwable) { null to e }
        val resourcesJson = try { resourcesFut.get(15, TimeUnit.SECONDS) } catch (_: Throwable) { null }

        val detailUrl = extractDetailUrl(detailsJson) ?: detailPathHint.ifBlank { null }
        val subjectTitle = extractSubjectTitle(detailsJson) ?: MovieBoxTvClient.cachedTitle(subjectId)
        val detectorReleases = if (detailsJson != null) parseDetectorReleases(detailsJson, se, ep) else emptyList()

        val playInfoReleases = ArrayList<ReleaseItem>()
        val allSubs = ArrayList<SubItem>()
        var placeholders = 0
        var previewSeconds: Long? = null
        var lowStreamHeight: Long? = null
        var maxMobileDuration = 0L

        if (playInfoJson != null) {
            placeholders += placeholderStreamCount(playInfoJson)
            val (pSecs, lHeight, mDur) = parsePlayInfoMeta(playInfoJson)
            previewSeconds = pSecs
            lowStreamHeight = lHeight
            maxMobileDuration = mDur
            playInfoReleases.addAll(parsePlayInfoReleases(playInfoJson, se, ep))
            allSubs.addAll(parseCaptions(playInfoJson))
        }

        val items: MutableList<JSONObject> = if (resourcesJson != null) {
            val rows = extractEpisodeRows(resourcesJson, se, ep, null)
            val missingRes = missingCollectionResolutions(resourcesJson, rows)
            if (missingRes.isNotEmpty()) {
                val extraFuts = missingRes.map { res ->
                    pool.submit(Callable {
                        try {
                            val extra = MovieBoxTvClient.get(episodeResourcePath(subjectId, se, ep, res))
                            extractEpisodeRows(extra, se, ep, res)
                        } catch (_: Throwable) { emptyList<JSONObject>() }
                    })
                }
                for (f in extraFuts) {
                    try { rows.addAll(f.get(10, TimeUnit.SECONDS)) } catch (_: Throwable) {}
                }
            }
            rows
        } else if (detectorReleases.isEmpty() && playInfoReleases.isEmpty()) {
            val page = ((ep - 1).coerceAtLeast(0) / 20) + 1
            try {
                val fallbackRes = MovieBoxTvClient.get(resourcePagePath(subjectId, se, ep, page))
                extractEpisodeRows(fallbackRes, se, ep, null)
            } catch (_: Throwable) { mutableListOf() }
        } else {
            mutableListOf()
        }

        // Concurrently run website fallback (H5 + guest-Bearer) and legacy/UGC recovery
        val webFut = pool.submit(Callable {
            try { fetchWebsiteFallback(subjectId, se, ep, detailUrl, subjectTitle) }
            catch (_: Throwable) { emptyList<ReleaseItem>() to emptyList<SubItem>() }
        })
        val recoveryFut = pool.submit(Callable {
            val legacyFilled = try { legacyFillMissingLinks(subjectId, items) } catch (_: Throwable) { emptySet() }
            val ugcFilled = try { ugcFillMissingLinks(subjectId, items) } catch (_: Throwable) { emptySet() }
            legacyFilled to ugcFilled
        })

        val (webReleases, webSubs) = try { webFut.get(15, TimeUnit.SECONDS) } catch (_: Throwable) { emptyList<ReleaseItem>() to emptyList<SubItem>() }
        val (legacyFilled, ugcFilled) = try { recoveryFut.get(15, TimeUnit.SECONDS) } catch (_: Throwable) { recoveryFut.cancel(true); emptySet<Int>() to emptySet<Int>() }
        allSubs.addAll(webSubs)

        val recoveredDirect = ArrayList<ReleaseItem>()
        for ((idx, row) in items.withIndex()) {
            val rowSe = jsonLong(row, "se")?.toInt()
            val rowEp = jsonLong(row, "ep")?.toInt()
            if ((se != 0 || ep != 0) && ((rowSe != null && rowSe != se) || (rowEp != null && rowEp != ep))) continue

            var link = ProviderHttp.str(row, "resourceLink").ifBlank { ProviderHttp.str(row, "url") }
            var sizeBytes = jsonLong(row, "size")?.takeIf { it > 0L }
            val res = jsonLong(row, "resolution")?.toInt() ?: 0
            val codec = ProviderHttp.str(row, "codecName").ifBlank { ProviderHttp.str(row, "codec") }.ifBlank { null }
            val rid = jsonId(row, "resourceId", "id").ifBlank { null }
            val durSecs = jsonLong(row, "duration")?.takeIf { it > 0L }

            val isNotice = MovieBoxFilter.isDeprecationNotice(link)
            if ((link.isEmpty() || isNotice) && idx !in legacyFilled && idx !in ugcFilled) {
                if (isNotice) placeholders++
                if (rid != null && rid != "0") {
                    val posPayload = getResourcePosition(subjectId, rid, link)
                    val list = (posPayload?.optJSONObject("data") ?: posPayload)?.optJSONArray("list")
                    if (list != null) {
                        for (j in 0 until list.length()) {
                            val cand = list.optJSONObject(j) ?: continue
                            if (jsonId(cand, "resourceId", "id") != rid) continue
                            val candLink = ProviderHttp.str(cand, "resourceLink").ifBlank { ProviderHttp.str(cand, "url") }
                            if (isSafeHttpUrl(candLink) && !MovieBoxFilter.isDeprecationNotice(candLink)) {
                                link = candLink
                                jsonLong(cand, "size")?.takeIf { it > 0L }?.let { sizeBytes = it }
                                break
                            }
                        }
                    }
                }
            }

            if (isSafeHttpUrl(link) && !MovieBoxFilter.isDeprecationNotice(link)) {
                val qTag = if (res > 0) "${res}p" else "Direct"
                val cTag = if (codec != null) " ($codec)" else ""
                recoveredDirect.add(
                    ReleaseItem(
                        url = link,
                        name = "MovieBox $qTag$cTag",
                        resolution = res,
                        codec = codec,
                        sizeBytes = sizeBytes,
                        durationSecs = durSecs,
                        headers = mapOf("User-Agent" to MovieBoxTvClient.userAgent),
                        resourceId = rid
                    )
                )
            }
        }

        recoveredDirect.addAll(webReleases)

        // TV BFF fallback when mobile + H5 returned no full-length stream or only a <=960s preview
        val hasFullRecovered = recoveredDirect.any { it.durationSecs == null || it.durationSecs > 960L }
        val mobileHasPreview = playInfoReleases.any { isPreviewStreamUrl(it.url) || isLowTierStreamUrl(it.url) }
        val needTvBff = !hasFullRecovered && (playInfoReleases.isEmpty() || maxMobileDuration in 1L..960L || mobileHasPreview)
        if (needTvBff) {
            try {
                val tvPath = "/wefeed-tv-bff/subject/play-info/v2?subjectId=${enc(subjectId)}&se=$se&ep=$ep&vipLevel=1&isVip=true"
                val tvPayload = MovieBoxTvClient.getTv(tvPath)
                val (_, _, tvMaxDur) = parsePlayInfoMeta(tvPayload)
                val tvReleases = parsePlayInfoReleases(tvPayload, se, ep)
                if (tvReleases.isNotEmpty()) {
                    val replacesPreview = maxMobileDuration in 1L..960L && tvMaxDur > maxMobileDuration + 120L
                    if (replacesPreview) playInfoReleases.clear()
                    if (replacesPreview || playInfoReleases.isEmpty() || recoveredDirect.isEmpty()) {
                        recoveredDirect.addAll(tvReleases)
                    }
                    allSubs.addAll(parseCaptions(tvPayload))
                }
            } catch (e: Throwable) {
                Log.d(TAG, "TV BFF fallback failed: ${e.message}")
            }
        }

        // Drop preview / low-tier mobile streams when longer/taller direct streams exist
        val hasLongerDirect = if (previewSeconds != null) {
            recoveredDirect.any { (it.durationSecs ?: 0L) > previewSeconds } || (detectorReleases.isNotEmpty() && previewSeconds > 0L)
        } else {
            recoveredDirect.isNotEmpty() || detectorReleases.isNotEmpty()
        }
        if (hasLongerDirect) {
            playInfoReleases.removeAll { isPreviewStreamUrl(it.url) }
        }
        if (lowStreamHeight != null) {
            val hasTaller = (recoveredDirect + detectorReleases).any { it.resolution.toLong() > lowStreamHeight }
            if (hasTaller) {
                playInfoReleases.removeAll { isLowTierStreamUrl(it.url) }
            }
        }

        // Deduplicate by base URL, preferring Cookie-bearing mirrors
        val merged = ArrayList<ReleaseItem>()
        val seenBase = HashMap<String, Int>()
        for (rel in playInfoReleases + detectorReleases + recoveredDirect) {
            val base = rel.url.substringBefore('?')
            val existingIdx = seenBase[base]
            if (existingIdx == null) {
                seenBase[base] = merged.size
                merged.add(rel)
            } else {
                val existingHasCookie = merged[existingIdx].headers.keys.any { it.equals("Cookie", true) }
                val newHasCookie = rel.headers.keys.any { it.equals("Cookie", true) }
                if (newHasCookie && !existingHasCookie) {
                    merged[existingIdx] = rel
                }
            }
        }

        if (merged.isEmpty()) {
            if (placeholders > 0) {
                throw IllegalStateException("MovieBox is serving a placeholder clip instead of this title")
            }
            throw IllegalStateException(playInfoErr?.message ?: "MovieBox returned no playable streams")
        }

        // Sort: non-preview, non-low-tier, highest resolution, H.264 before HEVC, largest size
        merged.sortWith(
            compareBy<ReleaseItem> { isPreviewStreamUrl(it.url) }
                .thenBy { isLowTierStreamUrl(it.url) }
                .thenByDescending { it.resolution }
                .thenBy { isHevc(it) }
                .thenByDescending { it.sizeBytes ?: 0L }
        )

        // Fetch mobile captions on demand if none were returned inline
        if (allSubs.isEmpty()) {
            val streamId = extractStreamIds(playInfoJson).firstOrNull() ?: merged.firstOrNull { !it.resourceId.isNullOrBlank() }?.resourceId
            if (!streamId.isNullOrBlank()) {
                try {
                    val sc = MovieBoxTvClient.get("/wefeed-mobile-bff/subject-api/get-stream-captions?subjectId=${enc(subjectId)}&streamId=${enc(streamId)}")
                    allSubs.addAll(parseCaptions(sc))
                } catch (_: Throwable) {}
                if (allSubs.isEmpty()) {
                    try {
                        val ec = MovieBoxTvClient.get("/wefeed-mobile-bff/subject-api/get-ext-captions?subjectId=${enc(subjectId)}&resourceId=${enc(streamId)}")
                        allSubs.addAll(parseCaptions(ec))
                    } catch (_: Throwable) {}
                }
            }
        }

        val streamsArr = JSONArray()
        for (r in merged.take(16)) {
            val clean = r.url.substringBefore('?').lowercase(Locale.ROOT)
            val fmt = when {
                r.formatHint.equals("HLS", true) || r.formatHint.equals("M3U8", true) || clean.endsWith(".m3u8") -> "HLS"
                r.formatHint.equals("DASH", true) || r.formatHint.equals("MPD", true) || clean.endsWith(".mpd") -> "DASH"
                else -> "MP4"
            }
            val headersJson = JSONObject()
            r.headers.forEach { (k, v) -> headersJson.put(k, v) }
            streamsArr.put(
                JSONObject()
                    .put("url", r.url)
                    .put("format", fmt)
                    .put("resolutions", if (r.resolution > 0) r.resolution.toString() else "")
                    .put("name", r.name)
                    .put("headers", headersJson)
                    .put("langs", "")
                    .put("size", ProviderHttp.humanSize(r.sizeBytes))
            )
        }

        val subsArr = JSONArray()
        val seenSubUrls = HashSet<String>()
        for (s in allSubs) {
            if (seenSubUrls.add(s.url)) {
                subsArr.put(JSONObject().put("url", s.url).put("lan", s.lan).put("lanName", s.lanName))
            }
        }

        return Result(streamsArr, subsArr)
    }
}
