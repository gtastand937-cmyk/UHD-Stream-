package com.uhdstream.app.providers.bdix

import com.uhdstream.app.providers.Hit
import com.uhdstream.app.providers.ProviderHttp
import com.uhdstream.app.providers.ProviderHttp.str
import com.uhdstream.app.providers.ReleaseInfo
import com.uhdstream.app.providers.Src
import org.json.JSONObject

/**
 * CircleFTP (BDIX) – direct-file provider, ported from MovieBox-Tv (moviebox/src/providers/bdix/circleftp).
 * The server is only reachable from Bangladeshi (BDIX) ISPs, so it simply returns nothing elsewhere.
 */
object CircleFtpProvider {
    private const val API = "http://new.circleftp.net:5000/api"
    private const val UPLOADS = "http://new.circleftp.net:5000/uploads/"
    private const val CACHE_MS = 60_000L

    @Volatile private var cached: Triple<String, Long, JSONObject>? = null

    private fun post(id: String): JSONObject {
        cached?.let { (cid, ts, json) -> if (cid == id && System.currentTimeMillis() - ts < CACHE_MS) return json }
        val json = ProviderHttp.getJson("$API/posts/${ProviderHttp.enc(id)}")
        cached = Triple(id, System.currentTimeMillis(), json)
        return json
    }

    fun search(query: String): List<Hit> {
        if (query.isBlank()) return emptyList()
        val posts = ProviderHttp.getJson("$API/posts?searchTerm=${ProviderHttp.enc(query.trim())}&order=desc").optJSONArray("posts")
            ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until posts.length()) {
            val p = posts.optJSONObject(i) ?: continue
            val id = str(p, "id")
            if (id.isBlank()) continue
            val title = str(p, "title").ifBlank { str(p, "name") }.ifBlank { "Unknown" }
            val img = str(p, "image").ifBlank { str(p, "imageSm") }
            out.add(Hit(id, ReleaseInfo.cleanTitle(title), str(p, "year").take(4), str(p, "type") == "series",
                if (img.isBlank()) "" else UPLOADS + img))
        }
        return out
    }

    fun streams(id: String, isTv: Boolean, season: Int, episode: Int): List<Src> {
        val json = post(id)
        val title = str(json, "title")
        val qualityText = str(json, "quality").ifBlank { "HD" }
        val quality = ReleaseInfo.resolution(qualityText)
        val lang = ReleaseInfo.audio(title)

        val link = if (json.optString("type") == "series" || isTv) {
            val s = json.optJSONArray("content")?.optJSONObject((season - 1).coerceAtLeast(0))
            s?.optJSONArray("episodes")?.optJSONObject((episode - 1).coerceAtLeast(0))?.let { str(it, "link") }.orEmpty()
        } else str(json, "content")
        if (link.isBlank()) return emptyList()

        val file = link.substringAfterLast('/').let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        return listOf(Src(link, quality, "CircleFTP ${file}".trim(), lang, ProviderHttp.humanSize(ProviderHttp.contentLength(link))))
    }
}
