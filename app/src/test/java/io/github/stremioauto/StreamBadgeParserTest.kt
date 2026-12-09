package io.github.stremioauto

import io.github.stremioauto.data.BehaviorHints
import io.github.stremioauto.data.ProxyHeaders
import io.github.stremioauto.data.StreamBadgeKind
import io.github.stremioauto.data.StreamBadgeParser
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamSortMode
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun parseCardExtractsTorrentioMetadataAndStripsEmojiNoise() {
        val s = stream(
            url = null,
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            name = "Torrentio\n4k DV",
            title = "The.Matrix.1999.2160p.UHD.BluRay.HEVC.Atmos.mkv\n👤 142 💾 12.4 GB ⚙️ YTS",
        )
        val card = StreamBadgeParser.parseCard(s, addonName = "Torrentio", serverReachable = true)
        assertEquals("4K", card.resolution)
        assertEquals(2160, card.resolutionRank)
        assertEquals("DV", card.hdr)
        assertEquals("HEVC", card.codec)
        assertEquals("Atmos", card.audio)
        assertEquals("12.4 GB", card.sizeLabel)
        assertTrue("Expected sizeBytes > 12GB, got ${card.sizeBytes}", card.sizeBytes > 12_000_000_000L)
        assertEquals(142, card.seeders)
        assertEquals("YTS", card.origin)
        assertEquals("P2P", card.sourceLabel)
        assertFalse(card.isOfflineTorrent)
        assertEquals("The.Matrix.1999.2160p.UHD.BluRay.HEVC.Atmos.mkv", card.cleanTitle)
        assertFalse("cleanTitle must not contain raw emoji", card.cleanTitle.contains("👤"))
        assertFalse("cleanSubtitle must not contain raw emoji", card.cleanSubtitle.orEmpty().contains("💾"))
        assertFalse("cleanSubtitle must not contain tracker gear", card.cleanSubtitle.orEmpty().contains("⚙️"))
    }

    @Test
    fun parseCardDetectsDebridAndPreservesSimpleDirectStreamTitles() {
        val rd = stream(
            url = "https://debrid.example/video.mkv",
            name = "[RD+] Torrentio\n1080p",
            title = "Inception.2010.1080p.BluRay.x264.mkv\n💾 8.2 GB ⚙️ 1337x",
        )
        val rdCard = StreamBadgeParser.parseCard(rd, addonName = "Torrentio", serverReachable = true)
        assertEquals("RD+", rdCard.debridTag)
        assertEquals("RD+", rdCard.sourceLabel)
        assertEquals("1080p", rdCard.resolution)
        assertEquals("1337x", rdCard.origin)
        assertEquals("Inception.2010.1080p.BluRay.x264.mkv", rdCard.cleanTitle)

        val simple = stream(
            url = "https://example.com/sample.mp4",
            name = "Direct MP4 · 1080p",
            title = "Reliable direct HTTP stream",
        )
        val simpleCard = StreamBadgeParser.parseCard(simple, addonName = "Addon A", serverReachable = true)
        assertEquals("Direct MP4 · 1080p", simpleCard.cleanTitle)
        assertEquals("Reliable direct HTTP stream", simpleCard.cleanSubtitle)
        assertEquals("Direct", simpleCard.sourceLabel)
        assertNull(simpleCard.origin)
    }

    @Test
    fun sortComparatorOrdersByQualitySeedersAndSize() {
        val c4k = StreamBadgeParser.parseCard(
            stream(name = "4K", title = "A\n👤 50 💾 18.0 GB"),
        )
        val c1080HighSeeds = StreamBadgeParser.parseCard(
            stream(name = "1080p", title = "B\n👤 420 💾 3.5 GB"),
        )
        val c720Small = StreamBadgeParser.parseCard(
            stream(name = "720p", title = "C\n👤 10 💾 900 MB"),
        )

        val list = listOf(c720Small, c1080HighSeeds, c4k)
        assertEquals(listOf("4K", "1080p", "720p"), list.sortedWith(StreamBadgeParser.sortComparator(StreamSortMode.QUALITY)).map { it.resolution })
        assertEquals(listOf(420, 50, 10), list.sortedWith(StreamBadgeParser.sortComparator(StreamSortMode.SEEDERS)).map { it.seeders })
        assertEquals(listOf("18.0 GB", "3.5 GB", "900 MB"), list.sortedWith(StreamBadgeParser.sortComparator(StreamSortMode.SIZE)).map { it.sizeLabel })
    }
}
