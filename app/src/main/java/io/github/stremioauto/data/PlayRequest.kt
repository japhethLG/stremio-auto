package io.github.stremioauto.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class PlayRequest(
    val metaId: String,
    val type: String,
    val videoId: String,
    val name: String,
    val poster: String? = null,
    val episodeLabel: String? = null,
    val streamJson: String,
    val addonName: String,
    val addonId: String? = null,
    val startPositionMs: Long = 0L,
    val seriesVideos: List<SeriesVideoRef> = emptyList(),
    val fallbackStreams: List<FallbackStreamRef> = emptyList(),
) {
    fun streamItem(): StreamItem? = StreamItem.fromRawJson(streamJson)

    fun nextEpisode(): SeriesVideoRef? {
        if (seriesVideos.isEmpty()) return null
        val idx = seriesVideos.indexOfFirst { it.videoId == videoId }
        if (idx < 0 || idx + 1 >= seriesVideos.size) return null
        return seriesVideos[idx + 1]
    }

    fun toJson(): String = stremioJson.encodeToString(this)

    companion object {
        fun fromJson(raw: String?): PlayRequest? = raw?.let {
            runCatching { stremioJson.decodeFromString<PlayRequest>(it) }.getOrNull()
        }
    }
}

@Serializable
data class SeriesVideoRef(
    val videoId: String,
    val episodeLabel: String,
)

@Serializable
data class FallbackStreamRef(
    val streamJson: String,
    val addonName: String,
    val addonId: String? = null,
)
