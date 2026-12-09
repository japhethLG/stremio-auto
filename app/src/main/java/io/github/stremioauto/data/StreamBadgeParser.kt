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

enum class StreamSortMode(val id: String, val label: String) {
    DEFAULT("default", "Default"),
    QUALITY("quality", "Quality"),
    SEEDERS("seeds", "Seeds"),
    SIZE("size", "Size"),
}

data class ParsedStreamCard(
    val resolution: String?,
    val resolutionRank: Int,
    val hdr: String?,
    val codec: String?,
    val audio: String?,
    val sizeLabel: String?,
    val sizeBytes: Long,
    val seeders: Int?,
    val origin: String?,
    val debridTag: String?,
    val sourceLabel: String,
    val isOfflineTorrent: Boolean,
    val cleanTitle: String,
    val cleanSubtitle: String?,
)

/**
 * Extracts concise, color-coded quality/codec/audio/size/seeder/source metadata
 * and clean display titles/subtitles from Stremio addon stream objects.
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
    private val ORIGIN_RE = Regex("""⚙️?\s*([^\n👤💾⚙️⚡|·/]+?)(?:\s*(?:👤|💾|⚙️|⚡|\||$))""")
    private val DEBRID_RE = Regex("""(?i)(?:\[|\b)((?:RD|AD|PM|TB|DL|OC|ED|PK)\+)(?:\]|\b)""")
    private val META_FRAGMENT_RE = Regex(
        """(?i)(?:👤|👥)\s*\d+|💾\s*\d+(?:\.\d+)?\s*(?:gb|mb|gib|mib)|⚙️?\s*[^\n👤💾]+""",
    )
    private val WHITESPACE_RUN_RE = Regex("""\s{2,}""")
    private val GENERIC_NAME_RE = Regex("""(?i)^(?:\[?[A-Z]{2}\+?\]?\s*)?(?:torrentio|comet|mediafusion|knightcrawler|annatar|jackettio|stremthru|peerflix|tpb\+?|orion|debridio|zilean)?(?:[\s·|:\-/\n]+(?:4k|2160p|1080p|720p|480p|uhd|hd|sd|hdr10\+?|hdr|dv|dovi|cam|ts|hdrip|web-?dl|bluray|remux|⚡|\+))*[\s·|:\-/\n]*$""")

    fun parse(stream: StreamItem, serverReachable: Boolean): List<StreamBadge> {
        val text = combinedText(stream)
        val badges = mutableListOf<StreamBadge>()

        detectResolution(text)?.let { (label, _) ->
            badges.add(StreamBadge(label, StreamBadgeKind.RESOLUTION))
        }
        detectHdr(text)?.let { badges.add(StreamBadge(it, StreamBadgeKind.HDR)) }
        detectCodec(text)?.let { badges.add(StreamBadge(it, StreamBadgeKind.CODEC)) }
        detectAudio(text)?.let { badges.add(StreamBadge(it, StreamBadgeKind.AUDIO)) }
        detectSize(text)?.let { (label, _) -> badges.add(StreamBadge(label, StreamBadgeKind.SIZE)) }
        detectSeeders(text)?.let { badges.add(StreamBadge("👤 $it", StreamBadgeKind.SEEDERS)) }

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

    fun parseCard(
        stream: StreamItem,
        addonName: String = "",
        serverReachable: Boolean = true,
    ): ParsedStreamCard {
        val text = combinedText(stream)
        val resPair = detectResolution(text)
        val hdr = detectHdr(text)
        val codec = detectCodec(text)
        val audio = detectAudio(text)
        val sizePair = detectSize(text)
        val seeders = detectSeeders(text)
        val origin = detectOrigin(text)
        val debridTag = detectDebrid(text)
        val offline = stream.isTorrent && !serverReachable

        val sourceLabel = when {
            offline -> "Server offline"
            debridTag != null -> debridTag
            stream.isTorrent -> "P2P"
            !stream.behaviorHints?.proxyHeaders?.request.isNullOrEmpty() -> "Proxy"
            else -> "Direct"
        }

        val (cleanTitle, cleanSubtitle) = extractCleanTitleAndSubtitle(stream, addonName)

        return ParsedStreamCard(
            resolution = resPair?.first,
            resolutionRank = resPair?.second ?: 0,
            hdr = hdr,
            codec = codec,
            audio = audio,
            sizeLabel = sizePair?.first,
            sizeBytes = sizePair?.second ?: 0L,
            seeders = seeders,
            origin = origin,
            debridTag = debridTag,
            sourceLabel = sourceLabel,
            isOfflineTorrent = offline,
            cleanTitle = cleanTitle,
            cleanSubtitle = cleanSubtitle,
        )
    }

    fun sortComparator(mode: StreamSortMode): Comparator<ParsedStreamCard> = when (mode) {
        StreamSortMode.DEFAULT -> Comparator { _, _ -> 0 }
        StreamSortMode.QUALITY -> compareByDescending<ParsedStreamCard> { it.resolutionRank }
            .thenByDescending { if (it.hdr != null) 1 else 0 }
            .thenByDescending { it.seeders ?: -1 }
            .thenByDescending { it.sizeBytes }
        StreamSortMode.SEEDERS -> compareByDescending<ParsedStreamCard> { it.seeders ?: -1 }
            .thenByDescending { it.resolutionRank }
            .thenByDescending { it.sizeBytes }
        StreamSortMode.SIZE -> compareByDescending<ParsedStreamCard> { it.sizeBytes }
            .thenByDescending { it.resolutionRank }
            .thenByDescending { it.seeders ?: -1 }
    }

    private fun combinedText(stream: StreamItem): String = listOfNotNull(
        stream.name,
        stream.title,
        stream.description,
        stream.behaviorHints?.filename,
    ).joinToString("\n")

    private fun detectResolution(text: String): Pair<String, Int>? = when {
        RES_4K.containsMatchIn(text) -> "4K" to 2160
        RES_1080.containsMatchIn(text) -> "1080p" to 1080
        RES_720.containsMatchIn(text) -> "720p" to 720
        RES_480.containsMatchIn(text) -> "480p" to 480
        else -> null
    }

    private fun detectHdr(text: String): String? = when {
        HDR_DV.containsMatchIn(text) -> "DV"
        HDR_10_PLUS.containsMatchIn(text) -> "HDR10+"
        HDR_GEN.containsMatchIn(text) -> "HDR"
        else -> null
    }

    private fun detectCodec(text: String): String? = when {
        CODEC_AV1.containsMatchIn(text) -> "AV1"
        CODEC_HEVC.containsMatchIn(text) -> "HEVC"
        CODEC_H264.containsMatchIn(text) -> "H.264"
        else -> null
    }

    private fun detectAudio(text: String): String? = when {
        AUDIO_ATMOS.containsMatchIn(text) -> "Atmos"
        AUDIO_TRUEHD.containsMatchIn(text) -> "TrueHD"
        AUDIO_DTS.containsMatchIn(text) -> "DTS"
        AUDIO_DDP.containsMatchIn(text) -> "DD+"
        AUDIO_AC3.containsMatchIn(text) -> "AC3"
        else -> AUDIO_CH.find(text)?.groupValues?.get(1)
    }

    private fun detectSize(text: String): Pair<String, Long>? {
        val m = SIZE_RE.find(text) ?: return null
        val numStr = m.groupValues[1]
        val value = numStr.toDoubleOrNull() ?: return null
        val isGb = m.groupValues[2].lowercase() in setOf("gb", "gib")
        val unit = if (isGb) "GB" else "MB"
        val bytes = if (isGb) (value * 1024.0 * 1024.0 * 1024.0).toLong() else (value * 1024.0 * 1024.0).toLong()
        return "$numStr $unit" to bytes
    }

    private fun detectSeeders(text: String): Int? =
        SEEDERS_RE.find(text)?.groupValues?.get(1)?.toIntOrNull()

    private fun detectOrigin(text: String): String? {
        val raw = ORIGIN_RE.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val cleaned = raw.trimEnd('·', '|', '-', ' ', ',')
        if (cleaned.isBlank()) return null
        return if (cleaned.length > 18) cleaned.take(17) + "…" else cleaned
    }

    private fun detectDebrid(text: String): String? {
        DEBRID_RE.find(text)?.let { return it.groupValues[1].uppercase() }
        if (text.contains("⚡")) return "Cached"
        return null
    }

    private fun cleanMetadataLine(raw: String): String {
        val stripped = META_FRAGMENT_RE.replace(raw, " ")
            .replace("⚡", " ")
            .replace(WHITESPACE_RUN_RE, " ")
            .trim()
            .trim('·', '|', '-', '/', '•', ' ')
        return stripped
    }

    private fun extractCleanTitleAndSubtitle(
        stream: StreamItem,
        addonName: String,
    ): Pair<String, String?> {
        val rawName = stream.name?.trim().orEmpty()
        val collapsedName = rawName.lines()
            .map { cleanMetadataLine(it) }
            .filter { it.isNotBlank() }
            .joinToString(" · ")

        val rawDetail = (stream.description?.takeIf { it.isNotBlank() }
            ?: stream.title?.takeIf { it.isNotBlank() }
            ?: stream.behaviorHints?.filename)
            .orEmpty()

        val detailLines = rawDetail.lines()
            .map { cleanMetadataLine(it) }
            .filter { it.isNotBlank() }

        val firstDetail = detailLines.firstOrNull()
        val secondDetail = detailLines.drop(1).joinToString(" · ").ifBlank { null }

        val nameIsGenericAddonLabel = collapsedName.isBlank() ||
            GENERIC_NAME_RE.matches(rawName.trim()) ||
            (addonName.isNotBlank() && collapsedName.equals(addonName.trim(), ignoreCase = true))

        val title: String
        val subtitle: String?
        if (nameIsGenericAddonLabel && !firstDetail.isNullOrBlank()) {
            title = firstDetail
            subtitle = secondDetail
                ?: collapsedName.takeIf { it.isNotBlank() && !it.equals(title, ignoreCase = true) && !it.equals(addonName.trim(), ignoreCase = true) }
        } else if (collapsedName.isNotBlank()) {
            title = collapsedName
            val candidateSub = detailLines.joinToString(" · ").ifBlank { null }
            subtitle = candidateSub?.takeIf { !it.equals(title, ignoreCase = true) }
        } else if (!firstDetail.isNullOrBlank()) {
            title = firstDetail
            subtitle = secondDetail
        } else {
            title = stream.displayName
            subtitle = null
        }

        return title to subtitle
    }
}
