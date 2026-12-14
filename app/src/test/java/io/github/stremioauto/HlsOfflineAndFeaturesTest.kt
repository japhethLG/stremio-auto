package io.github.stremioauto

import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.SkipSegment
import io.github.stremioauto.offline.DownloadRecord
import io.github.stremioauto.offline.DownloadSourceKind
import io.github.stremioauto.offline.DownloadStatus
import io.github.stremioauto.offline.DownloadStore
import io.github.stremioauto.offline.HlsOfflineStore
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class HlsOfflineAndFeaturesTest {
    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test
    fun masterPlaylistSelectsVariantUnderCapDownloadsSeparateAudioAndRewritesLocalMaster() {
        val server = MockWebServer()
        val requestedPaths = mutableListOf<String>()
        val vidSeg0 = ByteArray(1024) { 0x11 }
        val vidSeg1 = ByteArray(1536) { 0x22 }
        val audSeg0 = ByteArray(512) { 0x33 }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                synchronized(requestedPaths) { requestedPaths.add(p) }
                return when (p) {
                    "/master.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a1",NAME="Spanish",LANGUAGE="es",DEFAULT=NO,URI="audio/es.m3u8"
                        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a1",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="audio/en.m3u8"
                        #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,AUDIO="a1"
                        video/720p.m3u8
                        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="a1"
                        video/1080p.m3u8
                        """.trimIndent(),
                    )
                    "/video/720p.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXTINF:4.0,
                        seg0.ts
                        #EXTINF:4.0,
                        seg1.ts
                        #EXT-X-ENDLIST
                        """.trimIndent(),
                    )
                    "/video/seg0.ts" -> MockResponse().setBody(Buffer().write(vidSeg0))
                    "/video/seg1.ts" -> MockResponse().setBody(Buffer().write(vidSeg1))
                    "/audio/en.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXTINF:4.0,
                        en0.aac
                        #EXT-X-ENDLIST
                        """.trimIndent(),
                    )
                    "/audio/en0.aac" -> MockResponse().setBody(Buffer().write(audSeg0))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val dir = tempDir("hls-master")
        try {
            val done = CountDownLatch(1)
            val resultFile = AtomicReference<File?>()
            val resultBytes = AtomicReference<Long>()
            val err = AtomicReference<String?>()

            val store = HlsOfflineStore(
                dir = dir,
                initialUrl = server.url("/master.m3u8").toString(),
                initialHeaders = mapOf("X-Custom" to "ok"),
                http = OkHttpClient(),
                maxResolution = 720,
                preferredAudioLang = "en",
                onCompleted = { file, bytes ->
                    resultFile.set(file)
                    resultBytes.set(bytes)
                    done.countDown()
                },
                onFailed = { msg ->
                    err.set(msg)
                    done.countDown()
                },
            )
            store.startWorker()
            assertTrue("HLS master download timed out (err=${err.get()})", done.await(15, TimeUnit.SECONDS))
            assertEquals(null, err.get())

            val masterFile = resultFile.get()
            assertNotNull(masterFile)
            assertTrue(masterFile!!.isFile)
            val masterText = masterFile.readText()
            assertTrue(masterText.contains("""URI="audio/index.m3u8""""))
            assertTrue(masterText.contains("video/index.m3u8"))
            assertTrue(requestedPaths.contains("/video/720p.m3u8"))
            assertFalse("Should not request 1080p when maxResolution=720", requestedPaths.contains("/video/1080p.m3u8"))
            assertTrue(requestedPaths.contains("/audio/en.m3u8"))
            assertFalse(requestedPaths.contains("/audio/es.m3u8"))

            val expectedMinBytes = (vidSeg0.size + vidSeg1.size + audSeg0.size).toLong()
            assertTrue("Expected totalBytes >= $expectedMinBytes, got ${resultBytes.get()}", (resultBytes.get() ?: 0L) >= expectedMinBytes)

            // Verify DownloadStore.usedSpaceBytes() sums the full hls/ directory instead of just index.m3u8
            val dlRoot = tempDir("dl-store-hls")
            try {
                val dlStore = DownloadStore(dlRoot)
                val rec = DownloadRecord(
                    id = "hls1",
                    metaId = "tt1",
                    videoId = "tt1",
                    type = "movie",
                    name = "HLS Movie",
                    sourceKind = DownloadSourceKind.HLS,
                    status = DownloadStatus.COMPLETED,
                    bytesDownloaded = resultBytes.get() ?: 0L,
                    totalBytes = resultBytes.get() ?: 0L,
                    streamJson = """{"url":"https://example.com/master.m3u8"}""",
                    addonName = "Addon",
                    mediaPath = masterFile.absolutePath,
                )
                dlStore.upsert(rec)
                assertTrue(
                    "usedSpaceBytes should include all HLS segments, got ${dlStore.usedSpaceBytes()}",
                    dlStore.usedSpaceBytes() >= expectedMinBytes,
                )
            } finally {
                dlRoot.deleteRecursively()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aes128KeyMapByteRangeResumeAndExpiryHandledCleanly() {
        val server = MockWebServer()
        val keyBytes = ByteArray(16) { (it + 1).toByte() }
        val packedFile = ByteArray(400) { (it % 251).toByte() }
        val seg0Fetches = AtomicInteger(0)
        var expireNext = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (expireNext) {
                    return MockResponse().setResponseCode(410)
                }
                return when (path) {
                    "/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:7
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-KEY:METHOD=AES-128,URI="keys/k.bin",IV=0x00000000000000000000000000000001
                        #EXT-X-MAP:URI="packed.mp4",BYTERANGE="100@0"
                        #EXTINF:4.0,
                        #EXT-X-BYTERANGE:150@100
                        packed.mp4
                        #EXTINF:4.0,
                        #EXT-X-BYTERANGE:150
                        packed.mp4
                        #EXT-X-ENDLIST
                        """.trimIndent(),
                    )
                    "/keys/k.bin" -> MockResponse().setBody(Buffer().write(keyBytes))
                    "/packed.mp4" -> {
                        val range = request.getHeader("Range").orEmpty().removePrefix("bytes=")
                        val (s, e) = range.split('-').map { it.toInt() }
                        if (s == 100) seg0Fetches.incrementAndGet()
                        MockResponse()
                            .setResponseCode(206)
                            .setBody(Buffer().write(packedFile, s, e - s + 1))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val dir = tempDir("hls-aes")
        try {
            // 1. Pre-seed seg_00000.mp4 on disk to simulate resuming after pause -> must NOT re-download seg0
            val hlsDir = File(dir, "hls").apply { mkdirs() }
            val preseededSeg0 = File(hlsDir, "seg_00000.mp4")
            preseededSeg0.writeBytes(packedFile.copyOfRange(100, 250))

            val done = CountDownLatch(1)
            val playlistRef = AtomicReference<File?>()
            val errRef = AtomicReference<String?>()
            val store = HlsOfflineStore(
                dir = dir,
                initialUrl = server.url("/index.m3u8").toString(),
                initialHeaders = emptyMap(),
                http = OkHttpClient(),
                onCompleted = { f, _ ->
                    playlistRef.set(f)
                    done.countDown()
                },
                onFailed = { m ->
                    errRef.set(m)
                    done.countDown()
                },
            )
            store.startWorker()
            assertTrue("HLS AES/ByteRange download timed out (err=${errRef.get()})", done.await(15, TimeUnit.SECONDS))
            assertEquals(null, errRef.get())

            assertEquals("Resumed segment seg_00000.mp4 should be skipped", 0, seg0Fetches.get())
            assertArrayEquals(keyBytes, File(hlsDir, "key_0.bin").readBytes())
            assertArrayEquals(packedFile.copyOfRange(0, 100), File(hlsDir, "init_0.mp4").readBytes())
            assertArrayEquals(packedFile.copyOfRange(250, 400), File(hlsDir, "seg_00001.mp4").readBytes())

            val rewritten = playlistRef.get()!!.readText()
            assertTrue(rewritten.contains("""#EXT-X-KEY:METHOD=AES-128,URI="key_0.bin",IV=0x00000000000000000000000000000001"""))
            assertTrue(rewritten.contains("""#EXT-X-MAP:URI="init_0.mp4""""))
            assertFalse("Rewritten playlist must strip EXT-X-BYTERANGE", rewritten.contains("#EXT-X-BYTERANGE"))
            assertTrue(rewritten.contains("seg_00000.mp4"))
            assertTrue(rewritten.contains("seg_00001.mp4"))

            // 2. HTTP 410 triggers onLinkExpired(410)
            expireNext = true
            val expiredLatch = CountDownLatch(1)
            val expiredCode = AtomicInteger(0)
            val dirExp = tempDir("hls-exp")
            try {
                HlsOfflineStore(
                    dir = dirExp,
                    initialUrl = server.url("/index.m3u8").toString(),
                    initialHeaders = emptyMap(),
                    http = OkHttpClient(),
                    onLinkExpired = { code ->
                        expiredCode.set(code)
                        expiredLatch.countDown()
                    },
                ).startWorker()
                assertTrue(expiredLatch.await(10, TimeUnit.SECONDS))
                assertEquals(410, expiredCode.get())
            } finally {
                dirExp.deleteRecursively()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsLiveAndDrmHlsStreamsWithClearMessages() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/live.m3u8" -> MockResponse().setBody(
                    """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:4
                    #EXTINF:4.0,
                    seg0.ts
                    """.trimIndent(),
                )
                "/drm.m3u8" -> MockResponse().setBody(
                    """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:4
                    #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://fairplay"
                    #EXTINF:4.0,
                    seg0.ts
                    #EXT-X-ENDLIST
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val d1 = tempDir("hls-live")
        val d2 = tempDir("hls-drm")
        try {
            val l1 = CountDownLatch(1)
            val m1 = AtomicReference<String?>()
            HlsOfflineStore(d1, server.url("/live.m3u8").toString(), emptyMap(), OkHttpClient(), onFailed = {
                m1.set(it)
                l1.countDown()
            }).startWorker()
            assertTrue(l1.await(10, TimeUnit.SECONDS))
            assertTrue("Expected live rejection message, got ${m1.get()}", m1.get().orEmpty().contains("Live", ignoreCase = true))

            val l2 = CountDownLatch(1)
            val m2 = AtomicReference<String?>()
            HlsOfflineStore(d2, server.url("/drm.m3u8").toString(), emptyMap(), OkHttpClient(), onFailed = {
                m2.set(it)
                l2.countDown()
            }).startWorker()
            assertTrue(l2.await(10, TimeUnit.SECONDS))
            assertTrue("Expected DRM rejection message, got ${m2.get()}", m2.get().orEmpty().contains("DRM", ignoreCase = true))
        } finally {
            server.shutdown()
            d1.deleteRecursively()
            d2.deleteRecursively()
        }
    }

    @Test
    fun searchHistoryDedupsOrdersCapsIgnoresUrlsAndClears() {
        val settings = Settings(FakeSharedPreferences())
        assertTrue(settings.searchHistory().isEmpty())

        // Blank & addon URLs are ignored
        settings.addSearchHistory("   ")
        settings.addSearchHistory("https://torrentio.strem.fun/manifest.json")
        settings.addSearchHistory("stremio://example.com/manifest.json")
        assertTrue(settings.searchHistory().isEmpty())

        // Newest first + case-insensitive deduplication
        settings.addSearchHistory("Dune")
        settings.addSearchHistory("Matrix")
        settings.addSearchHistory("dune")
        assertEquals(listOf("dune", "Matrix"), settings.searchHistory())

        // Single remove
        settings.removeSearchHistory("MATRIX")
        assertEquals(listOf("dune"), settings.searchHistory())

        // Cap at 12 items
        for (i in 1..15) settings.addSearchHistory("Query $i")
        val list = settings.searchHistory()
        assertEquals(Settings.MAX_SEARCH_HISTORY, list.size)
        assertEquals("Query 15", list.first())

        // Clear all
        settings.clearSearchHistory()
        assertTrue(settings.searchHistory().isEmpty())
    }

    @Test
    fun skipSegmentAutoSkippableMatchesOnlyIntrosAndRecaps() {
        assertTrue(SkipSegment("intro", "Intro", 0L, 30_000L).isAutoSkippable)
        assertTrue(SkipSegment("recap", "Recap", 0L, 20_000L).isAutoSkippable)
        assertTrue(SkipSegment("op", "Intro", 0L, 90_000L).isAutoSkippable)
        assertTrue(SkipSegment("mixed-op", "Intro", 0L, 90_000L).isAutoSkippable)

        assertFalse(SkipSegment("outro", "Credits", 1200_000L, 1260_000L).isAutoSkippable)
        assertFalse(SkipSegment("ed", "Credits", 1200_000L, 1290_000L).isAutoSkippable)
        assertFalse(SkipSegment("mixed-ed", "Credits", 1200_000L, 1290_000L).isAutoSkippable)
    }
}
