package io.github.stremioauto

import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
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
 * End-to-end Android 15 emulator test proving real BitTorrent playback through the bundled
 * pure-Kotlin Stremio streaming server (`BuiltInServerController` + `StremioServer`):
 * - Local loopback BEP-3/23 HTTP tracker + `TorrentEngine` seeder with real MP4 fixtures
 * - Torrent rows are NOT greyed out when `useBuiltInServer = true`
 * - Magnet-only BEP-9 `ut_metadata` + BEP-3 piece streaming plays `sample.mp4` in Media3 with real rendered video frames
 * - `fileIdx = null` (`-1` auto-selection via `GuessFileIdx`) selects `long_1080p_lowbitrate.mp4` and supports HTTP `206` Range seek (+10s double-tap)
 */
@RunWith(AndroidJUnit4::class)
class BuiltInTorrentE2E {
    private lateinit var fake: FakeStremio
    private var harness: CarHarness? = null
    private var tracker: LoopbackTracker? = null
    private var seeder: TorrentEngine? = null
    private var seederDir: File? = null

    @Before
    fun setUp() {
        fake = FakeStremio()
        E2E.configureFake(fake, useBuiltInServer = true)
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
        BuiltInServerController.stop()
        fake.close()
    }

    @Test
    fun streamsRealMultiFileTorrentAndRangeSeeksViaBuiltInServer() {
        val testAssets = E2E.inst.context.assets
        val readmeBytes = "Built-in Stremio server E2E fixture\n".toByteArray(Charsets.UTF_8)
        val sampleBytes = testAssets.open("media/sample.mp4").use { it.readBytes() }
        val longBytes = testAssets.open("media/long_1080p_lowbitrate.mp4").use { it.readBytes() }

        val trk = LoopbackTracker().also { tracker = it }
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "e2e-torrent-pack",
            files = listOf(
                "readme.txt" to readmeBytes,
                "sample.mp4" to sampleBytes,
                "long_1080p_lowbitrate.mp4" to longBytes,
            ),
            pieceLength = 32_768,
            trackers = listOf(trk.announceUrl),
        )
        val dir = File(E2E.targetCtx.cacheDir, "e2e-seeder-${System.currentTimeMillis()}").also {
            it.mkdirs()
            seederDir = it
        }
        val seed = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = dir,
            http = OkHttpClient(),
            initialMetainfo = meta,
        ).also { seeder = it }
        seed.seedLocal(meta, readmeBytes + sampleBytes + longBytes)
        trk.registerPeer(meta.infoHashHex, seed.listenPort)

        val trackerSource = "tracker:${trk.announceUrl}"
        fake.extraMovieStreams = listOf(
            buildJsonObject {
                put("name", "Built-In Torrent Sample")
                put("title", "P2P · sample.mp4 (fileIdx=1)")
                put("infoHash", meta.infoHashHex)
                put("fileIdx", 1)
                putJsonArray("sources") { add(trackerSource) }
            },
            buildJsonObject {
                put("name", "Built-In Torrent Auto Long")
                put("title", "P2P · Auto-select largest MP4 (fileIdx=-1)")
                put("infoHash", meta.infoHashHex)
                putJsonArray("sources") { add(trackerSource) }
            },
        )

        val h = CarHarness(800, 480, 160).also { harness = it }

        // Open the movie: its streams are listed on the detail page
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(timeoutMs = 15_000L, desc = "built-in torrent stream rows visible and enabled") {
            val row0 = E2E.findByTag(h.host.rootView, "stream:0")
            val row1 = E2E.findByTag(h.host.rootView, "stream:1")
            row0 != null && row1 != null && row0.alpha >= 0.99f && row1.alpha >= 0.99f
        }

        // Verify built-in server is running and torrent rows are NOT greyed out
        val builtInUrl = BuiltInServerController.activeBaseUrl()
        assertNotNull("Built-in StremioServer should be active", builtInUrl)
        assertEquals(1.0f, E2E.callOnMain { E2E.findByTag(h.host.rootView, "stream:0")!!.alpha }, 0.01f)
        assertEquals(1.0f, E2E.callOnMain { E2E.findByTag(h.host.rootView, "stream:1")!!.alpha }, 0.01f)

        // 1. Play sample.mp4 (explicit fileIdx=1) via built-in server -> verify STATE_READY & non-blank video frame
        h.clickTag("stream:0")
        E2E.waitUntil(timeoutMs = 25_000L, desc = "built-in torrent sample.mp4 READY") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer && p.playbackState == Player.STATE_READY && p.lastError == null
        }
        val playable0 = E2E.callOnMain { h.host.player?.currentPlayable }
        assertNotNull(playable0)
        assertTrue(
            "Expected stream URL to point at built-in server ($builtInUrl), got ${playable0!!.url}",
            playable0.url.startsWith("$builtInUrl/${meta.infoHashHex}/1"),
        )
        // Pause briefly mid-clip so the 1.02s video frame stays on screen while we capture it
        Thread.sleep(250)
        E2E.runOnMain { h.host.player?.pause() }
        h.shot("car-builtin-torrent", assertNonBlank = true)
        assertNull(E2E.callOnMain { h.host.player?.lastError })

        // Back to Streams
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(desc = "returned to streams") {
            !h.host.inPlayer && E2E.findByTag(h.host.rootView, "stream:1") != null
        }

        // 2. Play fileIdx=null (-1 auto-selection -> long_1080p_lowbitrate.mp4, 362.77s) + HTTP 206 Range seek
        h.clickTag("stream:1")
        E2E.waitUntil(timeoutMs = 25_000L, desc = "built-in torrent -1 auto-selected long MP4 READY") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer && p.playbackState == Player.STATE_READY && p.durationMs > 300_000L && p.lastError == null
        }
        val playable1 = E2E.callOnMain { h.host.player?.currentPlayable }
        assertNotNull(playable1)
        assertTrue(
            "Expected -1 auto-select URL at built-in server, got ${playable1!!.url}",
            playable1.url.startsWith("$builtInUrl/${meta.infoHashHex}/-1"),
        )

        val posBefore = E2E.callOnMain { h.host.player!!.positionMs }
        // Double-tap right half -> +10s seek (issues HTTP 206 Range request to built-in StremioServer)
        E2E.runOnMain { h.host.scale(600f, 240f, 2f) }
        E2E.waitUntil(timeoutMs = 15_000L, desc = "torrent Range seek jumped forward >= 7s") {
            val p = h.host.player ?: return@waitUntil false
            p.positionMs >= posBefore + 7_000L && p.lastError == null
        }
        assertNull(E2E.callOnMain { h.host.player?.lastError })
    }

    /** Minimal raw-socket BEP-3/23 loopback HTTP tracker preserving binary info_hash bytes. */
    private class LoopbackTracker : Closeable {
        private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "e2e-tracker").apply { isDaemon = true }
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
