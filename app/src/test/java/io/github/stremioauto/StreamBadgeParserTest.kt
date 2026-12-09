package io.github.stremioauto

import io.github.stremioauto.data.BehaviorHints
import io.github.stremioauto.data.ProxyHeaders
import io.github.stremioauto.data.StreamBadgeKind
import io.github.stremioauto.data.StreamBadgeParser
import io.github.stremioauto.data.StreamItem
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamBadgeParserTest {
    private fun stream(
        url: String? = "https://example.com/v.mp4",
        infoHash: String? = null,
        name: String? = null,
        title: String? = null,
        description: String? = null,
        filename: String? = null,
        proxyHeaders: Map<String, String>? = null,
    ) = StreamItem(
        raw = buildJsonObject {},
        url = url,
        infoHash = infoHash,
        name = name,
        title = title,
        description = description,
        behaviorHints = BehaviorHints(
            filename = filename,
            proxyHeaders = proxyHeaders?.let { ProxyHeaders(request = it) },
        ),
    )

    @Test
    fun parses4kDvHevcAtmosSizeSeedersAndP2p() {
        val s = stream(
            url = null,
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            name = "Torrentio 4K DV",
            title = "Movie.2026.2160p.HEVC.Atmos.mkv\n👤 142 💾 12.4 GB",
        )
        val badges = StreamBadgeParser.parse(s, serverReachable = true)
        val labels = badges.map { it.label }
        assertTrue("Expected 4K in $labels", "4K" in labels)
        assertTrue("Expected DV in $labels", "DV" in labels)
        assertTrue("Expected HEVC in $labels", "HEVC" in labels)
        assertTrue("Expected Atmos in $labels", "Atmos" in labels)
        assertTrue("Expected 12.4 GB in $labels", "12.4 GB" in labels)
        assertEquals("P2P", badges.last().label)
        assertEquals(StreamBadgeKind.SOURCE, badges.last().kind)
        assertTrue("Should cap to at most 6 badges", badges.size <= 6)
    }

    @Test
    fun parsesDirect1080pHdrDtsAndOfflineTorrentWarning() {
        val direct = stream(
            name = "Addon A · 1080p HDR10+",
            title = "DTS-HD 5.1 · 850 MB",
        )
        val directLabels = StreamBadgeParser.parse(direct, serverReachable = true).map { it.label }
        assertEquals(listOf("1080p", "HDR10+", "DTS", "850 MB", "Direct"), directLabels)

        val proxied = stream(
            name = "720p H264 AC3",
            proxyHeaders = mapOf("Authorization" to "Bearer tok"),
        )
        val proxyLabels = StreamBadgeParser.parse(proxied, serverReachable = true).map { it.label }
        assertEquals(listOf("720p", "H.264", "AC3", "Proxy"), proxyLabels)

        val offline = stream(
            url = null,
            infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            name = "Torrent 1080p",
            title = "seeds: 35",
        )
        val offlineBadges = StreamBadgeParser.parse(offline, serverReachable = false)
        assertTrue(offlineBadges.any { it.label == "👤 35" && it.kind == StreamBadgeKind.SEEDERS })
        assertEquals("Server offline", offlineBadges.last().label)
        assertEquals(StreamBadgeKind.WARNING, offlineBadges.last().kind)
    }
}
