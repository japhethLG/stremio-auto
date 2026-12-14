package io.github.stremioauto.data

data class AutoPickPrefs(
    val maxResolution: Int = 1080, // 0 = Any (4K), 1080, 720
    val maxSizeGb: Int = 0, // 0 = Any
    val preferDebrid: Boolean = true,
    val minSeeders: Int = 5,
)

data class RankedStream(
    val addonName: String,
    val addonId: String?,
    val stream: StreamItem,
    val parsed: ParsedStreamCard,
    val score: Int,
)

/**
 * Ranks available addon streams according to user quality, size, Debrid/direct, and seeder rules.
 * Used for One-Tap Auto-Pick Play, Auto-Failover backup stream lists, and Road Trip batch downloads.
 */
object StreamAutoPicker {
    private const val BYTES_PER_GB = 1024L * 1024L * 1024L

    fun rank(
        groups: List<AddonStreams>,
        prefs: AutoPickPrefs,
        serverReachable: Boolean = true,
        downloadableOnly: Boolean = false,
    ): List<RankedStream> {
        val candidates = mutableListOf<RankedStream>()
        for (group in groups) {
            val addonName = group.addon.manifest.name
            val addonId = group.addon.manifest.id
            for (stream in group.streams) {
                if (stream.isUnsupportedExternal) continue
                if (stream.url.isNullOrBlank() && stream.infoHash.isNullOrBlank()) continue
                if (downloadableOnly) {
                    val u = stream.url?.lowercase().orEmpty()
                    val isHttp = u.startsWith("http://") || u.startsWith("https://")
                    if (!isHttp && stream.infoHash.isNullOrBlank()) continue
                }
                val parsed = StreamBadgeParser.parseCard(stream, addonName, serverReachable)
                if (parsed.isOfflineTorrent) continue
                val score = scoreStream(stream, parsed, prefs)
                candidates.add(RankedStream(addonName, addonId, stream, parsed, score))
            }
        }
        return candidates.sortedWith(
            compareByDescending<RankedStream> { it.score }
                .thenByDescending { it.parsed.seeders ?: -1 }
                .thenByDescending { it.parsed.resolutionRank },
        )
    }

    fun buildFallbackRefs(
        ranked: List<RankedStream>,
        chosenStreamJson: String,
        maxCount: Int = 4,
    ): List<FallbackStreamRef> {
        val out = ArrayList<FallbackStreamRef>(maxCount)
        val seen = HashSet<String>().apply { add(chosenStreamJson) }
        for (cand in ranked) {
            if (out.size >= maxCount) break
            val raw = cand.stream.rawJsonString()
            if (seen.add(raw)) {
                out.add(
                    FallbackStreamRef(
                        streamJson = raw,
                        addonName = cand.addonName,
                        addonId = cand.addonId,
                    ),
                )
            }
        }
        return out
    }

    private fun scoreStream(
        stream: StreamItem,
        parsed: ParsedStreamCard,
        prefs: AutoPickPrefs,
    ): Int {
        var score = 0
        val isDirectHttp = !stream.url.isNullOrBlank()
        val isDebrid = !parsed.debridTag.isNullOrBlank()

        // 1. Resolution cap (soft filter: strong penalty if above maxResolution so we still have fallbacks)
        val res = parsed.resolutionRank
        if (prefs.maxResolution > 0 && res > prefs.maxResolution) {
            score -= 400
        } else {
            score += when (res) {
                2160 -> 260
                1080 -> 220
                720 -> 150
                480 -> 80
                else -> 120
            }
        }

        // 2. Max size cap (soft filter)
        if (prefs.maxSizeGb > 0 && parsed.sizeBytes > 0L) {
            val maxBytes = prefs.maxSizeGb.toLong() * BYTES_PER_GB
            if (parsed.sizeBytes > maxBytes) {
                score -= 350
            } else {
                score += 40
            }
        }

        // 3. Debrid / Direct HTTP preference
        if (prefs.preferDebrid) {
            if (isDebrid) score += 260
            else if (isDirectHttp) score += 180
        } else {
            if (isDebrid) score += 80
        }

        // 4. P2P seeder threshold & health bonus
        if (stream.isTorrent) {
            val seeds = parsed.seeders
            if (seeds != null) {
                if (prefs.minSeeders > 0 && seeds < prefs.minSeeders) {
                    score -= 300
                } else {
                    score += minOf(seeds, 120)
                }
            }
        }

        // 5. Light penalty for unknown gigantic files (> 25 GB) when no explicit size cap
        if (prefs.maxSizeGb == 0 && parsed.sizeBytes > 25L * BYTES_PER_GB) {
            score -= 60
        }

        return score
    }
}
