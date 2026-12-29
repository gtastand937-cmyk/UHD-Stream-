package com.uhdstream.app.providers.castle

data class SeasonInfo(
    val season: Int,
    val episodeList: List<EpisodeInfo> = emptyList(),
    val resolutions: List<Int> = emptyList(),
    val resolutionEpCounts: Map<String, Int> = emptyMap()
)

data class EpisodeInfo(
    val episode: Int,
    val title: String = "",
    val duration: String = "",
    val stillPath: String = ""
)

data class CastMember(
    val name: String,
    val role: String = "",
    val avatar: String = ""
)

data class MovieSubject(
    val id: String,
    val name: String,
    val poster: String,
    val description: String = "",
    val rating: String? = null,
    val year: String? = null,
    val genres: List<String> = emptyList(),
    val isTvShow: Boolean = false,
    val totalSeasons: Int = 1,
    val duration: String? = null,
    val cast: List<CastMember> = emptyList(),
    val dubs: List<String> = emptyList(),
    val seasonList: List<SeasonInfo> = emptyList(),
    val resourceDetectors: List<ResourceDetector> = emptyList(),
    val blurHash: String? = null,
    val averageHue: String? = null,
    val backdrop: String? = null
)

data class Episode(
    val episodeId: String,
    val title: String,
    val episodeNumber: Int,
    val seasonNumber: Int,
    val duration: String = "45 min",
    val stillPath: String = ""
)

data class ResourceDetector(
    val resourceId: String,
    val name: String
)

data class PlayInfo(
    val streamList: List<StreamItem> = emptyList(),
    val subTitleList: List<SubtitleItem> = emptyList()
)

data class StreamItem(
    val quality: String, // 720p, 1080p, 4K
    val url: String,
    val size: String = "1.2 GB",
    val cookie: String = ""
)

data class SubtitleItem(
    val language: String,
    val url: String,
    val format: String = "vtt"
)

data class CategorySection(
    val title: String = "",
    val type: String = "SUBJECTS_MOVIE",
    val items: List<MovieSubject> = emptyList(),
    val deepLink: String = "",
    val rankingListId: String = ""
)
