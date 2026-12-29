package com.uhdstream.app.providers

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** One playable source returned by a native provider. ProviderHub turns it into the JSON the player expects. */
data class Src(
    val url: String,
    val quality: String = "",
    val name: String = "",
    val langs: String = "",
    val size: String = "",
    val headers: Map<String, String> = emptyMap()
)

/** One search hit from a native provider. */
data class Hit(
    val id: String,
    val title: String,
    val year: String,
    val isTv: Boolean,
    val poster: String = "",
    val detailPath: String = "",
    val lang: String = "Original"
)

/** Shared HTTP helpers for the native providers (DoH first, system DNS fallback via [AppDohDns]). */
object ProviderHttp {
    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(AppDohDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val b = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
        headers.forEach { (k, v) -> b.header(k, v) }
        client.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} from ${r.request.url.host}")
            return r.body?.string().orEmpty()
        }
    }

    fun getJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject = JSONObject(get(url, headers))

    /** Content-Length of a direct file, or null when the server does not say within [timeoutMs]. */
    fun contentLength(url: String, timeoutMs: Long = 1200): Long? = try {
        val c = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        c.newCall(Request.Builder().url(url).head().header("User-Agent", BROWSER_UA).build()).execute().use { r ->
            r.header("Content-Length")?.toLongOrNull()
        }
    } catch (_: Throwable) { null }

    fun humanSize(bytes: Long?): String {
        if (bytes == null || bytes <= 0) return ""
        val gb = bytes / 1_073_741_824.0
        return if (gb >= 1) String.format(java.util.Locale.US, "%.2f GB", gb)
        else String.format(java.util.Locale.US, "%.0f MB", bytes / 1_048_576.0)
    }

    /** JSONObject.optString returns the text "null" for JSON null; this returns "" instead. */
    fun str(o: JSONObject?, key: String): String =
        if (o == null || o.isNull(key)) "" else o.optString(key, "")
}

/** Quality / language / codec sniffing from release names (shared by the BDIX-style providers). */
object ReleaseInfo {
    fun resolution(text: String): String {
        val t = text.lowercase()
        return when {
            "2160p" in t || "4k" in t -> "2160"
            "1080p" in t -> "1080"
            "720p" in t -> "720"
            "480p" in t -> "480"
            else -> ""
        }
    }

    fun audio(text: String): String {
        val t = text.lowercase()
        return when {
            "hindi" in t -> "Hindi"
            "bengali" in t || "bangla" in t -> "Bengali"
            "tamil" in t -> "Tamil"
            "telugu" in t -> "Telugu"
            "dual" in t -> "Dual Audio"
            "multi" in t -> "Multi Audio"
            "english" in t -> "English"
            else -> ""
        }
    }

    /** "Dune: Part Two (2024) 1080p" -> "Dune: Part Two". */
    fun cleanTitle(raw: String): String {
        var t = raw.trim()
        val paren = t.lastIndexOf('(')
        if (paren > 0 && Regex("""\((19|20)\d{2}\)""").containsMatchIn(t.substring(paren))) t = t.substring(0, paren).trim()
        val tail = listOf(" 2160p", " 1080p", " 720p", " 480p", " 4k", " hd", " hdrip", " webrip", " hdcam")
        val low = t.lowercase()
        tail.firstOrNull { low.endsWith(it) }?.let { t = t.dropLast(it.length).trim() }
        return t
    }
}
