package io.github.stremioauto.data

enum class StreamBadgeKind {
    RESOLUTION,
    HDR,
    CODEC,
    AUDIO,
    SIZE,
    SEEDERS,
    SOURCE,
    WARNING,
}

data class StreamBadge(
    val label: String,
    val kind: StreamBadgeKind,
)

/**
 * Extracts concise, color-coded quality/codec/audio/size/seeder/source pills
 * from Stremio addon stream metadata (name, title, description, filename).
 */
object StreamBadgeParser {
    private val RES_4K = Regex("""(?i)\b(4k|2160p|uhd)\b""")
    private val RES_1080 = Regex("""(?i)\b1080p?\b""")
    private val RES_720 = Regex("""(?i)\b720p?\b""")
    private val RES_480 = Regex("""(?i)\b(480p|sd)\b""")

    private val HDR_DV = Regex("""(?i)(dolby\s*vision|\bdv\b|\bdovi\b)""")
    private val HDR_10_PLUS = Regex("""(?i)\bhdr10\+""")
    private val HDR_GEN = Regex("""(?i)\b(hdr10|hdr)\b""")

    private val CODEC_AV1 = Regex("""(?i)\bav1\b""")
    private val CODEC_HEVC = Regex("""(?i)\b(hevc|h\.?265|x265)\b""")
    private val CODEC_H264 = Regex("""(?i)\b(h\.?264|x264|avc)\b""")

    private val AUDIO_ATMOS = Regex("""(?i)\batmos\b""")
    private val AUDIO_TRUEHD = Regex("""(?i)\btruehd\b""")
    private val AUDIO_DTS = Regex("""(?i)\bdts(?:-hd|\s*ma|\s*x)?\b""")
    private val AUDIO_DDP = Regex("""(?i)\b(ddp|dd\+|e-?ac-?3|eac3)\b""")
    private val AUDIO_AC3 = Regex("""(?i)\b(ac-?3|dd5\.1)\b""")
    private val AUDIO_CH = Regex("""\b(7\.1|5\.1)\b""")

    private val SIZE_RE = Regex("""(?i)\b(\d+(?:\.\d+)?)\s*(gb|mb|gib|mib)\b""")
    private val SEEDERS_RE = Regex("""(?i)(?:👤|👥|\bS:|seeds?:?)\s*(\d+)""")

    fun parse(stream: StreamItem, serverReachable: Boolean): List<StreamBadge> {
        val text = listOfNotNull(
            stream.name,
            stream.title,
            stream.description,
            stream.behaviorHints?.filename,
        ).joinToString(" ")

        val badges = mutableListOf<StreamBadge>()

        // 1. Resolution
        when {
            RES_4K.containsMatchIn(text) -> badges.add(StreamBadge("4K", StreamBadgeKind.RESOLUTION))
            RES_1080.containsMatchIn(text) -> badges.add(StreamBadge("1080p", StreamBadgeKind.RESOLUTION))
            RES_720.containsMatchIn(text) -> badges.add(StreamBadge("720p", StreamBadgeKind.RESOLUTION))
            RES_480.containsMatchIn(text) -> badges.add(StreamBadge("480p", StreamBadgeKind.RESOLUTION))
        }

        // 2. HDR
        when {
            HDR_DV.containsMatchIn(text) -> badges.add(StreamBadge("DV", StreamBadgeKind.HDR))
            HDR_10_PLUS.containsMatchIn(text) -> badges.add(StreamBadge("HDR10+", StreamBadgeKind.HDR))
            HDR_GEN.containsMatchIn(text) -> badges.add(StreamBadge("HDR", StreamBadgeKind.HDR))
        }

        // 3. Video codec
        when {
            CODEC_AV1.containsMatchIn(text) -> badges.add(StreamBadge("AV1", StreamBadgeKind.CODEC))
            CODEC_HEVC.containsMatchIn(text) -> badges.add(StreamBadge("HEVC", StreamBadgeKind.CODEC))
            CODEC_H264.containsMatchIn(text) -> badges.add(StreamBadge("H.264", StreamBadgeKind.CODEC))
        }

        // 4. Audio
        when {
            AUDIO_ATMOS.containsMatchIn(text) -> badges.add(StreamBadge("Atmos", StreamBadgeKind.AUDIO))
            AUDIO_TRUEHD.containsMatchIn(text) -> badges.add(StreamBadge("TrueHD", StreamBadgeKind.AUDIO))
            AUDIO_DTS.containsMatchIn(text) -> badges.add(StreamBadge("DTS", StreamBadgeKind.AUDIO))
            AUDIO_DDP.containsMatchIn(text) -> badges.add(StreamBadge("DD+", StreamBadgeKind.AUDIO))
            AUDIO_AC3.containsMatchIn(text) -> badges.add(StreamBadge("AC3", StreamBadgeKind.AUDIO))
            else -> AUDIO_CH.find(text)?.let { m ->
                badges.add(StreamBadge(m.groupValues[1], StreamBadgeKind.AUDIO))
            }
        }

        // 5. File size
        SIZE_RE.find(text)?.let { m ->
            val num = m.groupValues[1]
            val unit = when (m.groupValues[2].lowercase()) {
                "gib", "gb" -> "GB"
                else -> "MB"
            }
            badges.add(StreamBadge("$num $unit", StreamBadgeKind.SIZE))
        }

        // 6. Seeders
        SEEDERS_RE.find(text)?.let { m ->
            badges.add(StreamBadge("👤 ${m.groupValues[1]}", StreamBadgeKind.SEEDERS))
        }

        // 7. Source (always included if space permits, or replaces last secondary badge)
        val sourceBadge = when {
            stream.isTorrent && !serverReachable -> StreamBadge("Server offline", StreamBadgeKind.WARNING)
            stream.isTorrent -> StreamBadge("P2P", StreamBadgeKind.SOURCE)
            !stream.behaviorHints?.proxyHeaders?.request.isNullOrEmpty() -> StreamBadge("Proxy", StreamBadgeKind.SOURCE)
            else -> StreamBadge("Direct", StreamBadgeKind.SOURCE)
        }

        return if (badges.size < 6) {
            badges + sourceBadge
        } else {
            badges.take(5) + sourceBadge
        }
    }
}
