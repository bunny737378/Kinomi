package wot.kairo.provider.data

data class MainPageRef(
    val name: String,
    val data: String,
    val horizontalImages: Boolean = false
)

data class MediaCardItem(
    val title: String,
    val url: String,
    val apiName: String,
    val apiKey: String = "",
    val posterUrl: String?,
    val posterHeaders: Map<String, String> = emptyMap(),
    val type: String = "",
    val shortType: String = "",
    val quality: String? = null,
    val score: String? = null,
    val year: Int? = null,
    val hasSub: Boolean = false,
    val hasDub: Boolean = false,
    val subEpisodes: Int? = null,
    val dubEpisodes: Int? = null,
    val episodeCount: Int? = null,
    val isHorizontal: Boolean = false
)

data class HomeSection(
    val id: String,
    val title: String,
    val items: List<MediaCardItem>,
    val isHorizontal: Boolean = false,
    val mainPageRef: MainPageRef? = null,
    val hasNext: Boolean = false
)

data class ProviderSearchGroup(
    val providerKey: String,
    val displayName: String,
    val apiName: String,
    val items: List<MediaCardItem>,
    val hasMore: Boolean = false
)

data class MetaActorItem(
    val name: String,
    val role: String?,
    val imageUrl: String?
)

data class MetaEpisodeItem(
    val number: Int?,
    val season: Int?,
    val title: String,
    val data: String,
    val posterUrl: String?,
    val description: String?,
    val score: String?,
    val runTime: Int?,
    val airDateMs: Long?,
    val hasSub: Boolean = false,
    val hasDub: Boolean = false,
    val subData: String? = null,
    val dubData: String? = null
)

data class MetaSeasonGroup(
    val seasonNumber: Int,
    val displayName: String,
    val episodes: List<MetaEpisodeItem>
)

data class MetaUiData(
    val title: String,
    val url: String,
    val apiName: String,
    val apiKey: String,
    val sourceDisplayName: String,
    val typeLabel: String,
    val isMovieLike: Boolean,
    val movieDataUrl: String? = null,
    val posterUrl: String?,
    val backgroundUrl: String?,
    val logoUrl: String?,
    val posterHeaders: Map<String, String>,
    val year: Int?,
    val score: String?,
    val durationMinutes: Int?,
    val contentRating: String?,
    val showStatus: String?,
    val plot: String,
    val tags: List<String>,
    val actors: List<MetaActorItem>,
    val recommendations: List<MediaCardItem>,
    val comingSoon: Boolean,
    val seasons: List<MetaSeasonGroup> = emptyList(),
    val hasAnySub: Boolean = false,
    val hasAnyDub: Boolean = false,
    val dubStatusMap: Map<String, List<MetaSeasonGroup>>,
    val defaultDubKey: String
)

data class SubtitleTrackItem(
    val id: String,
    val label: String,
    val language: String,
    val url: String,
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap()
)

data class SkipSegmentInfo(
    val type: String,
    val label: String,
    val startMs: Long,
    val endMs: Long
)

data class StreamServerItem(
    val id: String,
    val name: String,
    val source: String,
    val url: String,
    val qualityLabel: String,
    val audioTag: String? = null,
    val typeBadge: String = "STREAM",
    val extraInfo: String? = null,
    val subtitleCount: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
    val subtitles: List<SubtitleTrackItem> = emptyList(),
    val sizeBytes: Long? = null,
    val languages: List<String> = emptyList(),
    val fullTitle: String? = null,
    val seeders: Int? = null,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String> = emptyList()
)
