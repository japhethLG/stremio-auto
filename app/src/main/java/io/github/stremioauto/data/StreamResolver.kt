package io.github.stremioauto.data

import java.net.URLEncoder

data class Playable(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val needsServer: Boolean = false,
    val mimeTypeHint: String? = null,
)

object StreamResolver {
    fun resolve(stream: StreamItem, serverUrl: String): Playable? {
        if (stream.isUnsupportedExternal) return null
        val headers = stream.behaviorHints?.proxyHeaders?.request.orEmpty()

        val directUrl = stream.url?.takeIf { it.isNotBlank() }
        if (directUrl != null) {
            return Playable(
                url = directUrl,
                headers = headers,
                needsServer = false,
                mimeTypeHint = mimeHintFor(directUrl),
            )
        }

        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return null
        val idx = stream.fileIdx ?: -1
        val base = serverUrl.trim().trimEnd('/')
        val trackers = stream.sources
            .filter { it.startsWith("tracker:") }
            .map { it.removePrefix("tracker:").trim() }
            .filter { it.isNotEmpty() }
        val query = if (trackers.isEmpty()) {
            ""
        } else {
            "?" + trackers.joinToString("&") { tr ->
                "tr=${URLEncoder.encode(tr, "UTF-8")}"
            }
        }
        val torrentUrl = "$base/$hash/$idx$query"
        return Playable(
            url = torrentUrl,
            headers = headers,
            needsServer = true,
            mimeTypeHint = null,
        )
    }

    fun mimeHintFor(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") || ".m3u8" in url.lowercase() -> "application/x-mpegURL"
            path.endsWith(".mpd") -> "application/dash+xml"
            else -> null
        }
    }

    fun subtitleMimeType(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".vtt") -> "text/vtt"
            path.endsWith(".ass") || path.endsWith(".ssa") -> "text/x-ssa"
            else -> "application/x-subrip"
        }
    }

    /**
     * Pick the next episode's stream for autoplay:
     * 1) Same behaviorHints.bingeGroup as the finished episode.
     * 2) Otherwise, first playable stream from the same addon.
     * 3) Otherwise, first playable stream across any addon.
     */
    fun pickNextStream(
        groups: List<AddonStreams>,
        preferredBingeGroup: String?,
        preferredAddonId: String?,
    ): Pair<AddonStreams, StreamItem>? {
        val playableGroups = groups.mapNotNull { group ->
            val valid = group.streams.filter { !it.isUnsupportedExternal && (!it.url.isNullOrBlank() || !it.infoHash.isNullOrBlank()) }
            if (valid.isEmpty()) null else group.copy(streams = valid)
        }
        if (playableGroups.isEmpty()) return null

        if (!preferredBingeGroup.isNullOrBlank()) {
            for (group in playableGroups) {
                val match = group.streams.firstOrNull { it.behaviorHints?.bingeGroup == preferredBingeGroup }
                if (match != null) return group to match
            }
        }
        if (!preferredAddonId.isNullOrBlank()) {
            val sameAddon = playableGroups.firstOrNull { it.addon.manifest.id == preferredAddonId }
            if (sameAddon != null) return sameAddon to sameAddon.streams.first()
        }
        val first = playableGroups.first()
        return first to first.streams.first()
    }
}
