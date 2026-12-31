package com.uhdstream.app.providers

import android.util.Base64
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** PikaShow catalogue adapter. Only explicit direct media URLs are exposed to the player. */
object PikaShowProvider {
    private const val BASE = "https://manoda.co"
    private const val API_KEY = "picashow-api-secret-key"
    private const val CHANNEL = "pikashow"
    private val gaid = UUID.randomUUID().toString()
    private val uuid = UUID.randomUUID().toString()
    private val lock = Any()
    private val cache = mutableMapOf<String, Pair<Long, List<JSONObject>>>()
    private const val CACHE_MS = 10 * 60 * 1000L

    private fun sha256(s: String): String = MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun signature(path: String, timestamp: Long): String {
        val canonical = "GET\n$path\n$timestamp\n"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(API_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(canonical.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun fetch(section: String): List<JSONObject> {
        synchronized(lock) {
            val old = cache[section]
            if (old != null && System.currentTimeMillis() - old.first < CACHE_MS) return old.second
        }
        val path = "/v1/api/videos"
        val ts = System.currentTimeMillis() / 1000L
        val url = "$BASE$path?type=$section&channel=$CHANNEL"
        val req = Request.Builder().url(url)
            .header("User-Agent", "Pikashow/2611111 (Android; Channel/pikashow; gaid/$gaid); Uuid/$uuid")
            .header("X-API-Key", API_KEY)
            .header("X-Timestamp", ts.toString())
            .header("X-Signature", signature(path, ts))
            .header("Accept", "application/json")
            .build()
        val body = ProviderHttp.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("PikaShow catalogue HTTP ${r.code}")
            r.body?.string().orEmpty()
        }
        val root = JSONObject(body)
        val data = root.optJSONObject("data") ?: root
        val records = data.optJSONArray("records") ?: data.optJSONArray("videos") ?: JSONArray()
        val list = ArrayList<JSONObject>(records.length())
        for (i in 0 until records.length()) records.optJSONObject(i)?.let { list.add(it) }
        synchronized(lock) { cache[section] = System.currentTimeMillis() to list }
        return list
    }

    private fun directLinks(record: JSONObject): JSONArray {
        val out = JSONArray()
        val links = record.optJSONArray("clientUrls") ?: JSONArray()
        for (i in 0 until links.length()) {
            val item = links.optJSONObject(i) ?: continue
            val raw = item.optString("url").trim()
            if (isDirectMedia(raw)) out.put(JSONObject().put("url", raw).put("label", item.optString("label", "PikaShow")))
        }
        return out
    }

    private fun isDirectMedia(raw: String): Boolean = try {
        val u = URL(raw)
        val p = u.path.lowercase()
        u.protocol == "https" && (p.endsWith(".m3u8") || p.endsWith(".mpd") || p.endsWith(".mp4") || p.endsWith(".mkv") || p.endsWith(".webm"))
    } catch (_: Throwable) { false }

    fun search(title: String, year: String, isTv: Int): List<Hit> {
        val sections = if (isTv == 1) listOf("series") else if (isTv == 0) listOf("bollywood", "hollywood", "main_page") else listOf("main_page", "bollywood", "hollywood", "series")
        val result = mutableListOf<Hit>()
        val seen = hashSetOf<String>()
        for (section in sections) {
            for (r in fetch(section)) {
                val name = r.optString("t").trim()
                if (name.isBlank() || !ProviderHub.looseTitleMatches(title, name, year, r.optString("y"))) continue
                val recordIsTv = section == "series"
                if (isTv >= 0 && (isTv == 1) != recordIsTv) continue
                val id = r.optString("so")
                if (id.isBlank() || !seen.add(id)) continue
                val links = directLinks(r)
                result += Hit(id, name, r.optString("y"), recordIsTv, r.optString("c"), links.toString())
                if (result.size >= 8) return result
            }
        }
        return result
    }

    fun streams(detailPath: String): List<Src> {
        val arr = JSONArray(detailPath)
        val out = mutableListOf<Src>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val url = item.optString("url")
            if (!isDirectMedia(url)) continue
            val label = item.optString("label", "PikaShow")
            val quality = Regex("(?i)(2160|1080|720|480)p?").find(label)?.groupValues?.get(1) ?: ""
            out += Src(url = url, quality = quality, name = "PikaShow $label", langs = "Original")
        }
        if (out.isEmpty()) throw IllegalStateException("No direct authorized media URL was listed for this title")
        return out
    }
}
