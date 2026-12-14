package io.github.stremioauto.offline

import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
import kotlinx.serialization.Serializable

@Serializable
enum class DownloadStatus {
    QUEUED,
    PREPARING,
    DOWNLOADING,
    PAUSED,
    WAITING_FOR_WIFI,
    STALLED,
    LINK_EXPIRED,
    COMPLETED,
    FAILED,
}

@Serializable
enum class DownloadSourceKind {
    TORRENT,
    HTTP,
    HLS,
}

@Serializable
data class OfflineSubtitle(
    val id: String,
    val lang: String,
    val label: String,
    val localPath: String,
    val mimeType: String,
)

@Serializable
data class DownloadRecord(
    val id: String,
    val metaId: String,
    val videoId: String,
    val type: String,
    val name: String,
    val episodeLabel: String? = null,
    val sourceKind: DownloadSourceKind,
    val status: DownloadStatus,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val streamJson: String,
    val addonName: String,
    val addonId: String? = null,
    val badgeSummary: String = "",
    val fileName: String = "",
    val mediaPath: String? = null,
    val posterPath: String? = null,
    val backdropPath: String? = null,
    val metaPath: String? = null,
    val remotePoster: String? = null,
    val subtitles: List<OfflineSubtitle> = emptyList(),
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sourceUrl: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val allowCellularOnce: Boolean = false,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
    val seriesVideos: List<SeriesVideoRef> = emptyList(),
) {
    val progressFraction: Float
        get() = when {
            status == DownloadStatus.COMPLETED -> 1f
            totalBytes > 0L -> (bytesDownloaded.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            else -> 0f
        }

    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)

    val isActive: Boolean
        get() = status == DownloadStatus.DOWNLOADING || status == DownloadStatus.PREPARING

    val isTerminal: Boolean
        get() = status == DownloadStatus.COMPLETED

    val isPlayablePartial: Boolean
        get() = sourceKind != DownloadSourceKind.HLS && (
            status == DownloadStatus.DOWNLOADING ||
                status == DownloadStatus.PAUSED ||
                status == DownloadStatus.WAITING_FOR_WIFI ||
                status == DownloadStatus.STALLED ||
                status == DownloadStatus.QUEUED
            )

    fun toPlayRequest(startPositionMs: Long = 0L): PlayRequest = PlayRequest(
        metaId = metaId,
        type = type,
        videoId = videoId,
        name = name,
        poster = posterPath?.let { "file://$it" } ?: remotePoster,
        episodeLabel = episodeLabel,
        streamJson = streamJson,
        addonName = addonName,
        addonId = addonId,
        startPositionMs = startPositionMs,
        seriesVideos = seriesVideos,
    )
}

sealed class DownloadStartResult {
    data class Started(val record: DownloadRecord) : DownloadStartResult()
    data class AlreadyExists(val record: DownloadRecord) : DownloadStartResult()
    data class NeedsCellularConfirm(val estimatedBytes: Long) : DownloadStartResult()
    data class NeedsReplaceConfirm(val existing: DownloadRecord) : DownloadStartResult()
    data class InsufficientSpace(val neededBytes: Long, val availableBytes: Long) : DownloadStartResult()
    data class Unsupported(val reason: String) : DownloadStartResult()
}

fun formatBytesShort(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(java.util.Locale.US, "%.1f GB", bytes / gb)
        bytes >= mb -> String.format(java.util.Locale.US, "%.0f MB", bytes / mb)
        bytes >= kb -> String.format(java.util.Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}
