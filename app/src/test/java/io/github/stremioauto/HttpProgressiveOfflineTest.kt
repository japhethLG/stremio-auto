package io.github.stremioauto

import io.github.stremioauto.offline.ByteRangeMap
import io.github.stremioauto.offline.ByteSpan
import io.github.stremioauto.offline.DownloadStore
import io.github.stremioauto.offline.HttpProgressiveStore
import io.github.stremioauto.offline.PromotableHttpSession
import okhttp3.OkHttpClient
import okhttp3.Request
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HttpProgressiveOfflineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun byteRangeMapMergesIntervalsFindsGapsAndRoundTripsJson() {
        val map = ByteRangeMap()
        map.add(100, 200)
        map.add(300, 400)
        map.add(200, 300) // bridges [100, 400)
        assertEquals(listOf(ByteSpan(100, 400)), map.snapshot())
        assertEquals(300L, map.totalCoveredBytes())
        assertEquals(250L, map.availableFrom(150))
        assertEquals(ByteSpan(0, 100), map.firstMissingRange(0, 500))
        assertEquals(ByteSpan(400, 500), map.firstMissingRange(100, 500))
        assertFalse(map.isComplete(500))

        map.add(0, 100)
        map.add(400, 500)
        assertTrue(map.isComplete(500))

        val restored = ByteRangeMap.fromJson(map.toJson())
        assertTrue(restored.isComplete(500))
    }

    @Test
    fun watchWhileDownloadingAndSeekAheadRepositionsAndCompletesAtomically() {
        val payload = ByteArray(256 * 1024).also { Random(7).nextBytes(it) }
        val server = MockWebServer()
        server.dispatcher = rangeDispatcher(payload)
        server.start()
        try {
            val dir = tmp.newFolder("http_dl")
            val completedLatch = CountDownLatch(1)
            var finalOut: File? = null
            val store = HttpProgressiveStore(
                dir = dir,
                destFileName = "media.mp4",
                initialTotalLength = payload.size.toLong(),
                initialAcceptRanges = true,
                initialUrl = server.url("/movie.mp4").toString(),
                initialHeaders = emptyMap(),
                http = OkHttpClient(),
                onCompleted = { f ->
                    finalOut = f
                    completedLatch.countDown()
                },
            )
            // Retain reader just like HttpProgressiveDataSource so rename waits until reader closes
            store.retainReader()
            store.startWorker()

            // Simulate user seeking ahead to offset 180 KiB immediately while downloading
            val seekOffset = 180 * 1024
            val readBuf = ByteArray(16 * 1024)
            var got = 0
            while (got < readBuf.size) {
                val n = store.readBlocking((seekOffset + got).toLong(), readBuf, got, readBuf.size - got, timeoutMs = 10_000L)
                assertTrue("Expected positive read at seekOffset+$got", n > 0)
                got += n
            }
            assertArrayEquals(
                "Seek-ahead read must match exact payload bytes",
                payload.copyOfRange(seekOffset, seekOffset + readBuf.size),
                readBuf,
            )
            // Release playback reader -> allows final atomic rename once all bytes complete
            store.releaseReader()

            assertTrue("Download should complete", completedLatch.await(15, TimeUnit.SECONDS))
            val doneFile = finalOut
            assertNotNull(doneFile)
            assertTrue(doneFile!!.isFile)
            assertArrayEquals(payload, doneFile.readBytes())
            assertFalse("media.part should be renamed away", store.partFile.exists())
            assertFalse("ranges.json should be cleaned up", store.rangesFile.exists())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun midWatchPromotableHttpTeesLiveBytesWithoutDuplicateDownloadAndBackfillsPrefix() {
        val payload = ByteArray(192 * 1024).also { Random(99).nextBytes(it) }
        val requestedRanges = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestedRanges.add(request.getHeader("Range") ?: "FULL")
                return rangeResponse(payload, request)
            }
        }
        server.start()
        try {
            val url = server.url("/debrid.mp4").toString()
            val dlDir = tmp.newFolder("midwatch_http")
            val client = OkHttpClient()

            // 1. Stream first 40% with PromotableHttpSession unpromoted -> 0 disk files created
            val session = PromotableHttpSession(url, emptyMap())
            val promoteAt = (payload.size * 40) / 100 // ~76.8 KiB
            val streamed = ByteArray(payload.size)
            val completedLatch = CountDownLatch(1)
            val backfillAllowed = AtomicBoolean(false)
            val isPlaying = AtomicBoolean(true)
            var finalFile: File? = null
            var store: HttpProgressiveStore? = null

            client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                assertTrue(resp.isSuccessful)
                session.totalLength = resp.header("Content-Length")?.toLongOrNull() ?: payload.size.toLong()
                session.acceptRanges = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                val inp = resp.body!!.byteStream()

                var pos = 0
                while (pos < promoteAt) {
                    val n = inp.read(streamed, pos, minOf(8192, promoteAt - pos))
                    assertTrue(n > 0)
                    session.teeBytes(pos.toLong(), streamed, pos, n) // no-op while unpromoted
                    pos += n
                    session.currentOffset.set(pos.toLong())
                }
                // Verify zero files written while unpromoted!
                assertEquals(0, dlDir.listFiles()?.size ?: 0)

                // 2. Tap "Download" mid-watch at offset `pos`!
                val promoted = HttpProgressiveStore(
                    dir = dlDir,
                    destFileName = "media.mp4",
                    initialTotalLength = session.totalLength,
                    initialAcceptRanges = session.acceptRanges,
                    initialUrl = session.resolvedUrl,
                    initialHeaders = session.requestHeaders,
                    http = client,
                    onCompleted = { f ->
                        finalFile = f
                        completedLatch.countDown()
                    },
                )
                store = promoted
                promoted.setMidWatchTeeState(
                    active = true,
                    startOffset = session.currentOffset.get(),
                    bufferedAhead = { if (backfillAllowed.get()) 30_000L else 5_000L },
                    isPlaying = { isPlaying.get() },
                )
                session.attach(promoted)
                promoted.startWorker()

                // Continue reading remaining 60% [pos..EOF] on the SAME live stream with 0 restart!
                while (pos < payload.size) {
                    val n = inp.read(streamed, pos, minOf(8192, payload.size - pos))
                    assertTrue("Live playback read must continue uninterrupted", n > 0)
                    session.teeBytes(pos.toLong(), streamed, pos, n)
                    pos += n
                    session.currentOffset.set(pos.toLong())
                }
            }
            assertArrayEquals("Live streamed playback bytes must be 100% intact", payload, streamed)

            // While playback was active with low buffer, worker should NOT have duplicated [promoteAt..EOF]
            assertEquals(
                "Only initial GET should have been made before backfill allowed",
                1,
                requestedRanges.size,
            )

            // 3. Playback finishes/detaches -> releases reader & allows backfill of [0..promoteAt)
            isPlaying.set(false)
            backfillAllowed.set(true)
            session.detach()
            store!!.setMidWatchTeeState(active = false)

            assertTrue("Mid-watch download should finalize cleanly", completedLatch.await(15, TimeUnit.SECONDS))
            val doneFile = finalFile
            assertNotNull(doneFile)
            assertArrayEquals("Final offline file must match exact original payload", payload, doneFile!!.readBytes())
            // Verify backfill only requested the missing prefix [0..promoteAt-1] (never re-downloaded [promoteAt..EOF]!)
            assertTrue(
                "Expected prefix Range backfill request starting at bytes=0-, got $requestedRanges",
                requestedRanges.drop(1).all { it.startsWith("bytes=0-") },
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun midWatchCancelDetachesTeeWithoutInterruptingPlayback() {
        val payload = ByteArray(96 * 1024).also { Random(11).nextBytes(it) }
        val server = MockWebServer()
        server.dispatcher = rangeDispatcher(payload)
        server.start()
        try {
            val url = server.url("/cancel.mp4").toString()
            val dlDir = tmp.newFolder("cancel_http")
            val client = OkHttpClient()
            val session = PromotableHttpSession(url, emptyMap())

            val out = ByteArray(payload.size)
            client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                val inp = resp.body!!.byteStream()
                var pos = 0
                while (pos < 24 * 1024) {
                    val n = inp.read(out, pos, minOf(4096, 24 * 1024 - pos))
                    pos += n
                }
                val store = HttpProgressiveStore(
                    dir = dlDir,
                    destFileName = "media.mp4",
                    initialTotalLength = payload.size.toLong(),
                    initialAcceptRanges = true,
                    initialUrl = url,
                    initialHeaders = emptyMap(),
                    http = client,
                )
                session.attach(store)
                while (pos < 48 * 1024) {
                    val n = inp.read(out, pos, minOf(4096, 48 * 1024 - pos))
                    session.teeBytes(pos.toLong(), out, pos, n)
                    pos += n
                }
                assertTrue(store.bytesDownloaded() > 0L)

                // User cancels mid-watch -> detach & close store; playback continues seamlessly!
                session.detach()
                store.close(deletePartFiles = true)

                while (pos < payload.size) {
                    val n = inp.read(out, pos, minOf(4096, payload.size - pos))
                    assertTrue(n > 0)
                    session.teeBytes(pos.toLong(), out, pos, n) // no-op after detach
                    pos += n
                }
            }
            assertArrayEquals(payload, out)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun http410LinkExpiryPreservesPartialDataAndEmitsExpiredCallback() {
        val payload = ByteArray(128 * 1024).also { Random(5).nextBytes(it) }
        val reqNum = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (reqNum.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("Content-Range", "bytes 0-32767/${payload.size}")
                        .setBody(Buffer().write(payload, 0, 32_768))
                } else {
                    MockResponse().setResponseCode(410)
                }
            }
        }
        server.start()
        try {
            val dir = tmp.newFolder("expired_http")
            val expiredCode = AtomicInteger(0)
            val latch = CountDownLatch(1)
            val store = HttpProgressiveStore(
                dir = dir,
                destFileName = "media.mp4",
                initialTotalLength = payload.size.toLong(),
                initialAcceptRanges = true,
                initialUrl = server.url("/expiring.mp4").toString(),
                initialHeaders = emptyMap(),
                http = OkHttpClient(),
                onLinkExpired = { code ->
                    expiredCode.set(code)
                    latch.countDown()
                },
            )
            store.startWorker()
            assertTrue("Expected LINK_EXPIRED callback", latch.await(10, TimeUnit.SECONDS))
            assertEquals(410, expiredCode.get())
            store.close(deletePartFiles = false)
            assertTrue("media.part must be preserved on 410 expiry", store.partFile.isFile)
            assertTrue("ranges.json must be preserved on 410 expiry", store.rangesFile.isFile)
            assertEquals(32_768L, ByteRangeMap.fromJson(store.rangesFile.readText()).totalCoveredBytes())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun downloadStorePreFlightSpaceCheckGuardsOvercommitAndStorageLimit() {
        val dir = tmp.newFolder("space_store")
        val gb = 1024L * 1024L * 1024L
        val store = DownloadStore(dir) { (2L * gb) to (20L * gb) }

        assertTrue(store.checkSpaceAvailable(500L * 1024L * 1024L, storageLimitBytes = 0L).ok)
        val tooBig = store.checkSpaceAvailable(1500L * 1024L * 1024L, storageLimitBytes = 0L)
        assertFalse("Should reject download exceeding free space minus floor", tooBig.ok)
        assertEquals(1L * gb, tooBig.availableBytes)

        val overCap = store.checkSpaceAvailable(400L * 1024L * 1024L, storageLimitBytes = 300L * 1024L * 1024L)
        assertFalse("Should enforce user storage limit", overCap.ok)
        assertEquals(300L * 1024L * 1024L, overCap.availableBytes)
    }

    private fun rangeDispatcher(payload: ByteArray) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse = rangeResponse(payload, request)
    }

    private fun rangeResponse(payload: ByteArray, request: RecordedRequest): MockResponse {
        val range = request.getHeader("Range")
        if (request.method == "HEAD") {
            return MockResponse()
                .setResponseCode(200)
                .addHeader("Accept-Ranges", "bytes")
                .addHeader("Content-Length", payload.size)
        }
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").split('-')
            val start = spec[0].toLongOrNull() ?: 0L
            val end = spec.getOrNull(1)?.toLongOrNull()?.coerceAtMost(payload.size - 1L) ?: (payload.size - 1L)
            val len = (end - start + 1L).toInt().coerceAtLeast(0)
            return MockResponse()
                .setResponseCode(206)
                .addHeader("Accept-Ranges", "bytes")
                .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                .addHeader("Content-Length", len)
                .setBody(Buffer().write(payload, start.toInt(), len))
        }
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Accept-Ranges", "bytes")
            .addHeader("Content-Length", payload.size)
            .setBody(Buffer().write(payload))
    }
}
