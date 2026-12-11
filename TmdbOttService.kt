package com.moviebox.app.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Minimal TMDB metadata service used by the MX Player provider to enrich titles
 * with a star rating. Kept independent of AnyFilm's Compose UI and data models.
 */
object TmdbOttService {
    private val client = OkHttpClient.Builder()
        .dns(AppDohDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // API keys are carried over from the supplied AnyFilm provider reference.
    private val apiKeys = listOf(
        "15d2ea6d0dc1d476efbca3eba2b9bbfb",
        "3e20e76d6d210b6cb128d17d233b64dc",
        "203f18d6bdc16a8e9a1fa73a6c6da6bc"
    )

    private val ratingCache = ConcurrentHashMap<String, String>()

    suspend fun fetchStarRating(title: String, isTv: Boolean): String? = withContext(Dispatchers.IO) {
        val cleanTitle = title.replace(Regex("\\[.*?\\]|\\(.*?\\)"), "").trim()
        if (cleanTitle.isBlank()) return@withContext null

        val cacheKey = "${if (isTv) "tv" else "movie"}_${cleanTitle.lowercase(Locale.ROOT)}"
        ratingCache[cacheKey]?.let { return@withContext it.ifBlank { null } }

        val encoded = URLEncoder.encode(cleanTitle, "UTF-8")
        val endpoint = if (isTv) "search/tv" else "search/movie"
        var responseJson: String? = null

        for (key in apiKeys) {
            val url = "https://api.themoviedb.org/3/$endpoint?api_key=$key&query=$encoded&language=en-US&page=1"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "UHD-Stream/1.0")
                .build()
            responseJson = try {
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) response.body?.string() else null
                }
            } catch (_: Exception) {
                null
            }
            if (responseJson != null) break
        }

        val json = responseJson ?: return@withContext null
        try {
            val results = JSONObject(json).optJSONArray("results") ?: return@withContext null
            val first = results.optJSONObject(0) ?: return@withContext null
            val voteAverage = first.optDouble("vote_average", 0.0)
            val rating = if (voteAverage > 0.0) String.format(Locale.US, "%.1f", voteAverage) else ""
            ratingCache[cacheKey] = rating
            rating.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }
}
