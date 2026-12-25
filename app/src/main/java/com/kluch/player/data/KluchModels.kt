package com.kluch.player.data

enum class KluchThemeId(val title: String) {
    CLASSIC("Классика"),
    NIGHT("Ночь"),
    SUNSET("Закат"),
    WINTER("Зима")
}


data class WavePreset(
    val id: String,
    val title: String,
    val genre: String?,
    val nightCalm: Boolean,
    val soundcloudEnabled: Boolean
)

data class SearchTrackCandidate(
    val title: String,
    val artist: String,
    val genre: String,
    val durationMs: Long,
    val source: String,
    val streamUrl: String?,
    val pageUrl: String? = null,
    val artworkUrl: String?,
    val bitrateKbps: Int,
    val isFullStream: Boolean,
    val isLocalOrDownloaded: Boolean = false,
    val localUri: String? = null,
    val scoreBonus: Int = 0
)

data class SourceStatusReport(
    val activeSources: List<String> = emptyList(),
    val lastError: String = ""
)

data class SearchBatchResult(
    val tracks: List<SearchTrackCandidate>,
    val status: SourceStatusReport
)
