package io.github.stremioauto

import io.github.stremioauto.data.AddonDescriptor
import io.github.stremioauto.data.AddonStreams
import io.github.stremioauto.data.AutoPickPrefs
import io.github.stremioauto.data.CatalogDescriptor
import io.github.stremioauto.data.CatalogRef
import io.github.stremioauto.data.FallbackStreamRef
import io.github.stremioauto.data.Manifest
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.SkipIntroClient
import io.github.stremioauto.data.StreamAutoPicker
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.server.SubtitlesConverter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartFeaturesTest {
    private fun addon(id: String, name: String) = AddonDescriptor(
        transportUrl = "https://example.com/$id/manifest.json",
        manifest = Manifest(id = id, name = name),
    )

    private fun streamItem(
        url: String? = null,
        infoHash: String? = null,
        name: String? = null,
        title: String? = null,
    ): StreamItem {
        val raw = buildJsonObject {
            url?.let { put("url", it) }
            infoHash?.let { put("infoHash", it) }
            name?.let { put("name", it) }
            title?.let { put("title", it) }
        }
        return StreamItem(raw = raw, url = url, infoHash = infoHash, name = name, title = title)
    }

    @Test
    fun streamAutoPickerHonorsResolutionSizeDebridSeedersAndDownloadableOnly() {
        val rd1080 = streamItem(
            url = "https://rd.example/movie-1080p.mkv",
            name = "[RD+] Torrentio\n1080p",
            title = "Movie.2026.1080p.WEB-DL.mkv\n💾 3.2 GB",
        )
        val rd4kWebDl = streamItem(
            url = "https://rd.example/movie-4k-webdl.mkv",
            name = "[RD+] Torrentio\n4K DV",
            title = "Movie.2026.2160p.WEB-DL.mkv\n💾 14.5 GB",
        )
        val rd4kHuge = streamItem(
            url = "https://rd.example/movie-4k-remux.mkv",
            name = "[RD+] Torrentio\n4K DV",
            title = "Movie.2026.2160p.REMUX.mkv\n💾 48.0 GB",
        )
        val hls1080 = streamItem(
            url = "https://cdn.example/master.m3u8",
            name = "CDN 1080p HLS",
            title = "1080p HLS Stream",
        )
        val p2pHealthy = streamItem(
            infoHash = "1111111111111111111111111111111111111111",
            name = "Torrentio 1080p",
            title = "Movie.1080p.mkv\n👤 95 💾 2.1 GB",
        )
        val p2pDead = streamItem(
            infoHash = "2222222222222222222222222222222222222222",
            name = "Torrentio 1080p",
            title = "Movie.1080p.mkv\n👤 1 💾 2.0 GB",
        )

        val groups = listOf(
            AddonStreams(addon("a", "Torrentio"), listOf(rd4kHuge, p2pDead, hls1080, rd4kWebDl, p2pHealthy, rd1080)),
        )

        // Max 1080p + max 5 GB + preferDebrid + minSeeders=5 -> RD+ 1080p (3.2 GB) wins over 4K & P2P
        val ranked = StreamAutoPicker.rank(
            groups = groups,
            prefs = AutoPickPrefs(maxResolution = 1080, maxSizeGb = 5, preferDebrid = true, minSeeders = 5),
        )
        assertEquals(rd1080.url, ranked.first().stream.url)
        assertTrue(
            "Healthy P2P should outrank 1-seeder P2P",
            ranked.indexOfFirst { it.stream.infoHash == p2pHealthy.infoHash } <
                ranked.indexOfFirst { it.stream.infoHash == p2pDead.infoHash },
        )

        // Fallback refs exclude the chosen stream and preserve ranked order
        val fallbacks = StreamAutoPicker.buildFallbackRefs(ranked, chosenStreamJson = rd1080.rawJsonString(), maxCount = 3)
        assertEquals(3, fallbacks.size)
        assertTrue(fallbacks.none { it.streamJson == rd1080.rawJsonString() })

        // Downloadable-only now allows HLS (.m3u8) streams; with 4K allowed, 14.5 GB 4K WEB-DL beats both 1080p and 48 GB REMUX
        val downloadable = StreamAutoPicker.rank(
            groups = groups,
            prefs = AutoPickPrefs(maxResolution = 0, maxSizeGb = 0, preferDebrid = true, minSeeders = 0),
            downloadableOnly = true,
        )
        assertTrue(downloadable.any { it.stream.url?.contains(".m3u8") == true })
        assertEquals(rd4kWebDl.url, downloadable.first().stream.url)
        assertTrue(
            "Reasonable 4K WEB-DL should outrank gigantic 48 GB REMUX",
            downloadable.indexOfFirst { it.stream.url == rd4kWebDl.url } <
                downloadable.indexOfFirst { it.stream.url == rd4kHuge.url },
        )

        // When streaming server is unreachable, P2P torrents are excluded from auto-pick
        val noServer = StreamAutoPicker.rank(
            groups = groups,
            prefs = AutoPickPrefs(),
            serverReachable = false,
        )
        assertTrue(noServer.none { it.stream.isTorrent })
    }

    @Test
    fun skipIntroClientParsesIntroDbAndAniSkipOverHttpAndHandlesErrors() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            val client = SkipIntroClient(
                http = OkHttpClient(),
                introDbBase = base,
                aniSkipBase = base,
            )

            // 1. IntroDB IMDb series lookup
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "recap": {"start_ms": 0, "end_ms": 22000},
                      "intro": {"start_sec": 30.5, "end_sec": 115.0},
                      "outro": {"start_ms": 2400000, "end_ms": 2460000}
                    }
                    """.trimIndent(),
                ),
            )
            val imdbSegs = client.fetchSegments("tt0903747", "tt0903747:1:2")
            assertEquals(3, imdbSegs.size)
            assertEquals("Recap", imdbSegs[0].label)
            assertEquals(0L, imdbSegs[0].startMs)
            assertEquals(22_000L, imdbSegs[0].endMs)
            assertEquals("Intro", imdbSegs[1].label)
            assertEquals(30_500L, imdbSegs[1].startMs)
            assertEquals(115_000L, imdbSegs[1].endMs)
            assertEquals("Credits", imdbSegs[2].label)

            // 2. AniSkip MAL lookup
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "found": true,
                      "results": [
                        {"skipType": "op", "interval": {"startTime": 80.0, "endTime": 170.0}},
                        {"skipType": "ed", "interval": {"startTime": 1300.0, "endTime": 1390.0}},
                        {"skipType": "op", "interval": {"startTime": 10.0, "endTime": 11.0}}
                      ]
                    }
                    """.trimIndent(),
                ),
            )
            val animeSegs = client.fetchSegments("mal:5114", "mal:5114:3")
            assertEquals(2, animeSegs.size)
            assertEquals("Intro", animeSegs[0].label)
            assertEquals(80_000L, animeSegs[0].startMs)
            assertEquals(170_000L, animeSegs[0].endMs)
            assertEquals("Credits", animeSegs[1].label)

            // 3. HTTP 404 returns emptyList silently
            server.enqueue(MockResponse().setResponseCode(404))
            assertTrue(client.fetchSegments("tt0903747", "tt0903747:5:16").isEmpty())

            // 4. Plain movie ID returns emptyList without hitting network
            val reqBefore = server.requestCount
            assertTrue(client.fetchSegments("tt1000001", "tt1000001").isEmpty())
            assertEquals(reqBefore, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun settingsAppliesCustomHomeRowOrderHiddenRowsAndReset() {
        val settings = Settings(FakeSharedPreferences())
        val a = addon("addon.a", "Addon A")
        val refs = listOf(
            CatalogRef(a, CatalogDescriptor(type = "movie", id = "top", name = "Popular Movies")),
            CatalogRef(a, CatalogDescriptor(type = "series", id = "top", name = "Popular Series")),
            CatalogRef(a, CatalogDescriptor(type = "movie", id = "featured", name = "Featured")),
            CatalogRef(a, CatalogDescriptor(type = "movie", id = "new", name = "New")),
        )

        // Default preserves original order
        assertEquals(refs.map { it.key }, settings.applyHomeRowPreferences(refs).map { it.key })

        // Hide "Popular Series", reorder "Featured" before "Popular Movies", keep unseen "New" at the end
        settings.hiddenHomeRows = setOf(refs[1].key)
        settings.homeRowOrder = listOf(refs[2].key, refs[0].key)

        val applied = settings.applyHomeRowPreferences(refs)
        assertEquals(listOf(refs[2].key, refs[0].key, refs[3].key), applied.map { it.key })

        // Reset restores all rows in original order
        settings.resetHomeRowPreferences()
        assertEquals(refs.map { it.key }, settings.applyHomeRowPreferences(refs).map { it.key })
    }

    @Test
    fun subtitlesConverterShiftsPositiveAndNegativeOffsetsAndPlayRequestRoundTripsFallbacks() {
        val srt = """
            1
            00:00:00,400 --> 00:00:02,000
            Opening line

            2
            00:00:05,000 --> 00:00:07,500
            Second line
        """.trimIndent()

        val plus750 = SubtitlesConverter.convert(srt, toVtt = true, offsetMs = 750L)
        assertNotNull(plus750)
        assertTrue(plus750!!.startsWith("WEBVTT"))
        assertTrue(plus750.contains("00:00:01.150 --> 00:00:02.750"))
        assertTrue(plus750.contains("00:00:05.750 --> 00:00:08.250"))

        val minus500 = SubtitlesConverter.convert(srt, toVtt = true, offsetMs = -500L)
        assertNotNull(minus500)
        // Clamped cleanly at 00:00:00.000
        assertTrue(minus500!!.contains("00:00:00.000 --> 00:00:01.500"))
        assertTrue(minus500.contains("00:00:04.500 --> 00:00:07.000"))

        val req = PlayRequest(
            metaId = "tt1000001",
            type = "movie",
            videoId = "tt1000001",
            name = "Test Movie",
            streamJson = """{"url":"https://primary/v.mp4"}""",
            addonName = "Primary",
            fallbackStreams = listOf(
                FallbackStreamRef("""{"url":"https://backup/v.mp4"}""", "Backup Addon", "addon.b"),
            ),
        )
        val decoded = PlayRequest.fromJson(req.toJson())
        assertEquals(req, decoded)
    }
}
