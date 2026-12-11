package io.github.stremioauto

import android.content.Intent
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.offline.DownloadStatus
import io.github.stremioauto.server.BValue
import io.github.stremioauto.server.Bencode
import io.github.stremioauto.server.BuiltInServerController
import io.github.stremioauto.server.TorrentEngine
import io.github.stremioauto.server.TorrentMetainfo
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end Android 15 emulator tests for Offline Viewing, Watch-While-Downloading,
 * and Mid-Watch Download Promotion (both Direct HTTP and Built-in P2P Torrents) across
 * Android Auto (`CarHarness`) and Phone (`PhonePlayerActivity`).
 */
@RunWith(AndroidJUnit4::class)
class OfflinePlaybackE2E {
    private lateinit var fake: FakeStremio
    private var harness: CarHarness? = null
    private var tracker: LoopbackTracker? = null
    private var seeder: TorrentEngine? = null
    private var seederDir: File? = null

    @Before
    fun setUp() {
        fake = FakeStremio()
        E2E.configureFake(fake, useBuiltInServer = true)
        E2E.runOnMain {
            val app = AppGraph.get(E2E.targetCtx)
            app.downloads.clearAll()
            // Allow download tests to run even if emulator lacks Wi-Fi capability
            app.settings.downloadWifiOnly = false
        }
    }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
        seeder?.destroy(deleteCache = true)
        seeder = null
        seederDir?.deleteRecursively()
        seederDir = null
        tracker?.close()
        tracker = null
        E2E.runOnMain {
            runCatching { AppGraph.get(E2E.targetCtx).downloads.clearAll() }
        }
        BuiltInServerController.stop()
        fake.close()
    }

    @Test
    fun offlineHttpDownloadPlaysWithServerShutDownOnCarAndPhone() {
        fake.extraMovieStreams = listOf(
            buildJsonObject {
                put("name", "Direct HTTP 1080p")
                put("title", "sample.mp4 · 1080p · Direct")
                put("url", fake.url("/media/sample.mp4"))
            },
        )
        val h = CarHarness(800, 480, 160).also { harness = it }

        // 1. Open movie detail -> tap download button on stream:0
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "download button on stream:0 visible") {
            E2E.findByTag(h.host.rootView, "stream:download:0") != null
        }
        h.clickTag("stream:download:0")

        val app = E2E.callOnMain { AppGraph.get(E2E.targetCtx) }
        E2E.waitUntil(timeoutMs = 20_000L, desc = "HTTP download reaches COMPLETED", onMain = false) {
            app.downloads.findCompleted(FakeStremio.MOVIE_ID) != null
        }
        val completed = app.downloads.findCompleted(FakeStremio.MOVIE_ID)!!
        assertNotNull("Expected local mediaPath", completed.mediaPath)
        assertTrue("Expected offline file on disk", File(completed.mediaPath!!).isFile)

        // 2. Shut down FakeStremio completely -> 100% zero network!
        fake.close()

        // 3. Open Library -> Downloads tab on Car and play offline!
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(desc = "car rail visible") { E2E.findByTag(h.host.rootView, "rail:library") != null }
        h.clickTag("rail:library")
        E2E.waitUntil(desc = "library Downloads segment visible") {
            E2E.findByTag(h.host.rootView, "library:tab_downloads") != null
        }
        h.clickTag("library:tab_downloads")
        E2E.waitUntil(desc = "completed download row visible") {
            E2E.findByTag(h.host.rootView, "download:play:${completed.id}") != null
        }
        h.shot("car-downloads-tab")
        h.clickTag("download:play:${completed.id}")

        E2E.waitUntil(timeoutMs = 15_000L, desc = "offline file plays on Car with server closed") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer &&
                p.isPlayingOffline &&
                (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) &&
                p.lastError == null
        }
        Thread.sleep(200)
        E2E.runOnMain { h.host.player?.pause() }
        h.shot("car-offline-playback")
        assertNull(E2E.callOnMain { h.host.player?.lastError })

        // Close CarHarness and verify PhonePlayerActivity also plays offline with zero network!
        h.close()
        harness = null

        val phoneIntent = Intent(E2E.targetCtx, PhonePlayerActivity::class.java).apply {
            putExtra(PhonePlayerActivity.EXTRA_PLAY_REQUEST, completed.toPlayRequest(0L).toJson())
        }
        ActivityScenario.launch<PhonePlayerActivity>(phoneIntent).use { scenario ->
            E2E.waitUntil(timeoutMs = 15_000L, desc = "offline file plays on Phone with server closed", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val p = act.player
                    ok = p.isPlayingOffline &&
                        (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) &&
                        p.lastError == null
                }
                ok
            }
        }
    }

    @Test
    fun midWatchHttpPromotionContinuesUninterruptedAndPlaysOffline() {
        fake.extraMovieStreams = listOf(
            buildJsonObject {
                put("name", "Debrid Long Stream 1080p")
                put("title", "long_1080p_lowbitrate.mp4 · 1080p · RD+")
                put("url", fake.url("/media/long_1080p_lowbitrate.mp4"))
            },
        )
        val h = CarHarness(800, 480, 160).also { harness = it }
        val app = E2E.callOnMain { AppGraph.get(E2E.targetCtx) }

        // 1. Start streaming long MP4 normally (NOT downloaded yet)
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        h.clickTag("stream:0")
        E2E.waitUntil(timeoutMs = 20_000L, desc = "long HTTP stream READY") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer && p.playbackState == Player.STATE_READY && p.lastError == null
        }
        assertTrue("Should not be playing offline before promotion", E2E.callOnMain { !h.host.player!!.isPlayingOffline })

        // 2. Tap center to reveal overlay, then tap Download pill mid-watch!
        E2E.runOnMain { h.host.playerPage?.showOverlayTemporarily() }
        E2E.waitUntil(desc = "player:download_btn visible") {
            E2E.findByTag(h.host.rootView, "player:download_btn") != null
        }
        h.shot("car-player-midwatch-before")
        h.clickTag("player:download_btn")

        E2E.waitUntil(timeoutMs = 10_000L, desc = "activeDownloadId set on player") {
            h.host.player?.activeDownloadId != null && h.host.player?.lastError == null
        }
        // Playback continues without error!
        assertNull(E2E.callOnMain { h.host.player?.lastError })

        // Exit player -> promoted HTTP store finishes full download in background
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(timeoutMs = 25_000L, desc = "promoted HTTP download finishes to COMPLETED", onMain = false) {
            app.downloads.findCompleted(FakeStremio.MOVIE_ID) != null
        }

        // 3. Shut down server completely and verify promoted file plays offline!
        fake.close()
        val rec = app.downloads.findCompleted(FakeStremio.MOVIE_ID)!!
        E2E.runOnMain { h.host.play(rec.toPlayRequest(0L)) }
        E2E.waitUntil(timeoutMs = 15_000L, desc = "promoted HTTP file plays offline") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer && p.isPlayingOffline && p.playbackState == Player.STATE_READY && p.lastError == null
        }
        assertNull(E2E.callOnMain { h.host.player?.lastError })
    }

    @Test
    fun midWatchBuiltInTorrentPromotionSurvivesPlaybackStopAndPlaysOffline() {
        val testAssets = E2E.inst.context.assets
        val sampleBytes = testAssets.open("media/sample.mp4").use { it.readBytes() }
        val trk = LoopbackTracker().also { tracker = it }
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "midwatch-torrent",
            files = listOf("sample.mp4" to sampleBytes),
            pieceLength = 32_768,
            trackers = listOf(trk.announceUrl),
        )
        val dir = File(E2E.targetCtx.cacheDir, "e2e-dl-seeder-${System.currentTimeMillis()}").also {
            it.mkdirs()
            seederDir = it
        }
        val seed = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = dir,
            http = OkHttpClient(),
            initialMetainfo = meta,
        ).also { seeder = it }
        seed.seedLocal(meta, sampleBytes)
        trk.registerPeer(meta.infoHashHex, seed.listenPort)

        fake.extraMovieStreams = listOf(
            buildJsonObject {
                put("name", "Built-In Torrent Mid-Watch")
                put("title", "P2P · sample.mp4")
                put("infoHash", meta.infoHashHex)
                put("fileIdx", 0)
                putJsonArray("sources") { add("tracker:${trk.announceUrl}") }
            },
        )
        val h = CarHarness(800, 480, 160).also { harness = it }
        val app = E2E.callOnMain { AppGraph.get(E2E.targetCtx) }

        // 1. Start playing torrent via built-in server
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        h.clickTag("stream:0")
        E2E.waitUntil(timeoutMs = 25_000L, desc = "built-in torrent stream READY") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer && (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) && p.lastError == null
        }
        E2E.runOnMain { h.host.player?.pause() }

        // 2. Tap Download pill mid-watch -> pins torrent engine in place!
        E2E.runOnMain { h.host.playerPage?.showOverlayTemporarily() }
        E2E.waitUntil(desc = "player:download_btn visible for torrent") {
            E2E.findByTag(h.host.rootView, "player:download_btn") != null
        }
        h.clickTag("player:download_btn")
        E2E.waitUntil(timeoutMs = 10_000L, desc = "torrent download record created", onMain = false) {
            app.downloads.findByVideoId(FakeStremio.MOVIE_ID).isNotEmpty()
        }

        // 3. Exit player -> pinned torrent must NOT be killed by onPlaybackStopped and must reach COMPLETED!
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(timeoutMs = 25_000L, desc = "pinned torrent finishes to COMPLETED", onMain = false) {
            app.downloads.findCompleted(FakeStremio.MOVIE_ID) != null
        }
        val completed = app.downloads.findCompleted(FakeStremio.MOVIE_ID)!!
        assertEquals(DownloadStatus.COMPLETED, completed.status)

        // 4. Shut down seeder, tracker, built-in server, AND FakeStremio -> 100% offline playback!
        seeder?.destroy(deleteCache = true)
        seeder = null
        tracker?.close()
        tracker = null
        BuiltInServerController.stop()
        fake.close()

        E2E.runOnMain { h.host.play(completed.toPlayRequest(0L)) }
        E2E.waitUntil(timeoutMs = 15_000L, desc = "offline torrent file plays with server & peers gone") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer &&
                p.isPlayingOffline &&
                (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) &&
                p.lastError == null
        }
        assertNull(E2E.callOnMain { h.host.player?.lastError })
    }

    /** Minimal raw-socket BEP-3/23 loopback HTTP tracker (matches BuiltInTorrentE2E). */
    private class LoopbackTracker : Closeable {
        private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "e2e-dl-tracker").apply { isDaemon = true }
        }
        private val swarms = ConcurrentHashMap<String, CopyOnWriteArraySet<Int>>()

        val announceUrl: String get() = "http://127.0.0.1:${server.localPort}/announce"

        init {
            pool.execute {
                while (running.get() && !server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    pool.execute { handle(sock) }
                }
            }
        }

        fun registerPeer(infoHashHex: String, peerPort: Int) {
            swarms.computeIfAbsent(infoHashHex.lowercase()) { CopyOnWriteArraySet() }.add(peerPort)
        }

        private fun handle(sock: Socket) {
            sock.use { s ->
                runCatching {
                    s.soTimeout = 5000
                    val inp = BufferedInputStream(s.getInputStream())
                    val line = readLine(inp) ?: return
                    while (true) {
                        val hdr = readLine(inp) ?: break
                        if (hdr.isEmpty()) break
                    }
                    val target = line.split(' ').getOrNull(1) ?: return
                    val query = target.substringAfter('?', "")
                    val rawParams = parseRawQuery(query)
                    val ihHex = rawParams["info_hash"]?.let { TorrentMetainfo.toHex(it) }?.lowercase()
                    val peerPort = rawParams["port"]?.toString(Charsets.US_ASCII)?.toIntOrNull()
                    val ports = if (ihHex != null) {
                        val set = swarms.computeIfAbsent(ihHex) { CopyOnWriteArraySet() }
                        if (peerPort != null && peerPort in 1..65535) set.add(peerPort)
                        set.toList()
                    } else emptyList()

                    val peersBytes = ByteArray(ports.size * 6)
                    for ((i, p) in ports.withIndex()) {
                        val off = i * 6
                        peersBytes[off] = 127
                        peersBytes[off + 1] = 0
                        peersBytes[off + 2] = 0
                        peersBytes[off + 3] = 1
                        peersBytes[off + 4] = ((p ushr 8) and 0xFF).toByte()
                        peersBytes[off + 5] = (p and 0xFF).toByte()
                    }
                    val body = Bencode.encode(
                        BValue.BDict(
                            linkedMapOf(
                                "complete" to BValue.BInt(ports.size.toLong()),
                                "incomplete" to BValue.BInt(0),
                                "interval" to BValue.BInt(5),
                                "peers" to BValue.BBytes(peersBytes),
                            ),
                        ),
                    )
                    val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    val out = s.getOutputStream()
                    out.write(header.toByteArray(Charsets.ISO_8859_1))
                    out.write(body)
                    out.flush()
                }
            }
        }

        private fun readLine(inp: BufferedInputStream): String? {
            val baos = ByteArrayOutputStream()
            while (true) {
                val b = inp.read()
                if (b < 0) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
                if (b == '\n'.code) return baos.toString("ISO-8859-1").trimEnd('\r')
                baos.write(b)
            }
        }

        private fun parseRawQuery(query: String): Map<String, ByteArray> {
            val out = LinkedHashMap<String, ByteArray>()
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                out[pair.substring(0, eq)] = percentDecodeRaw(pair.substring(eq + 1))
            }
            return out
        }

        private fun percentDecodeRaw(s: String): ByteArray {
            val baos = ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        baos.write(hex)
                        i += 3
                        continue
                    }
                }
                baos.write(if (c == '+') ' '.code else c.code and 0xFF)
                i++
            }
            return baos.toByteArray()
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }
}
