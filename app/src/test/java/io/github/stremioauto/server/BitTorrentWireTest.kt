package io.github.stremioauto.server

import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal in-process BEP-3/BEP-23 HTTP tracker for loopback BitTorrent tests.
 * Parses the raw HTTP request line directly so arbitrary binary percent-encoded
 * 20-byte `info_hash` values are never mangled by UTF-8 decoding.
 */
class LocalHttpTracker : Closeable {
    private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "local-tracker").apply { isDaemon = true }
    }
    private val swarms = ConcurrentHashMap<String, CopyOnWriteArraySet<Int>>()

    val port: Int get() = server.localPort
    val announceUrl: String get() = "http://127.0.0.1:$port/announce"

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

    fun clearPeers(infoHashHex: String) {
        swarms[infoHashHex.lowercase()]?.clear()
    }

    fun peersFor(infoHashHex: String): Set<Int> =
        swarms[infoHashHex.lowercase()]?.toSet().orEmpty()

    private fun handle(sock: Socket) {
        sock.use { s ->
            runCatching {
                s.soTimeout = 5000
                val inp = BufferedInputStream(s.getInputStream())
                val line = readLine(inp) ?: return
                // Drain HTTP headers before closing so TCP never sends RST to the client
                while (true) {
                    val hdr = readLine(inp) ?: break
                    if (hdr.isEmpty()) break
                }
                val target = line.split(' ').getOrNull(1) ?: return
                val query = target.substringAfter('?', "")
                val rawParams = parseRawQuery(query)

                val ihBytes = rawParams["info_hash"]
                val peerPort = rawParams["port"]?.toString(Charsets.US_ASCII)?.toIntOrNull()
                val event = rawParams["event"]?.toString(Charsets.US_ASCII)
                val compact = rawParams["compact"]?.toString(Charsets.US_ASCII) != "0"

                val ihHex = ihBytes?.let { TorrentMetainfo.toHex(it) }?.lowercase()
                val ports = if (ihHex != null) {
                    val set = swarms.computeIfAbsent(ihHex) { CopyOnWriteArraySet() }
                    if (peerPort != null && peerPort in 1..65535) {
                        if (event == "stopped") set.remove(peerPort) else set.add(peerPort)
                    }
                    set.toList()
                } else {
                    emptyList()
                }

                val body = if (compact) {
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
                    Bencode.encode(
                        BValue.BDict(
                            linkedMapOf(
                                "complete" to BValue.BInt(ports.size.toLong()),
                                "incomplete" to BValue.BInt(0),
                                "interval" to BValue.BInt(2),
                                "peers" to BValue.BBytes(peersBytes),
                            ),
                        ),
                    )
                } else {
                    Bencode.encode(
                        BValue.BDict(
                            linkedMapOf(
                                "interval" to BValue.BInt(2),
                                "peers" to BValue.BList(
                                    ports.map { p ->
                                        BValue.BDict(
                                            linkedMapOf(
                                                "ip" to BValue.BBytes("127.0.0.1".toByteArray()),
                                                "port" to BValue.BInt(p.toLong()),
                                            ),
                                        )
                                    },
                                ),
                            ),
                        ),
                    )
                }

                val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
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
        if (query.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, ByteArray>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq)
            val v = percentDecodeRaw(pair.substring(eq + 1))
            out[k] = v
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

class BitTorrentWireTest {

    @Test
    fun magnetOnlyLeecherFetchesMetadataAndMultiFileRangesFromSeederOverLoopback() {
        val dir = Files.createTempDirectory("bt-wire-test").toFile()
        val http = OkHttpClient()
        val tracker = LocalHttpTracker()

        val fileA = ByteArray(11_000) { ((it * 31 + 5) and 0xFF).toByte() }
        val fileB = ByteArray(120_000) { ((it * 17 + 99) and 0xFF).toByte() }
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "bundle",
            files = listOf("a.bin" to fileA, "dir/b.mp4" to fileB),
            pieceLength = 32_768,
            trackers = listOf(tracker.announceUrl),
        )

        val seeder = TorrentEngine(meta.infoHashHex, File(dir, "seeder"), http, initialMetainfo = meta)
        val leecher = TorrentEngine(meta.infoHashHex, File(dir, "leecher"), http, initialMetainfo = null)
        try {
            seeder.seedLocal(meta, fileA + fileB)
            tracker.registerPeer(meta.infoHashHex, seeder.listenPort)

            // Leecher has ONLY infoHash + tracker URL (tests BEP-3 tracker + BEP-10/BEP-9 ut_metadata)
            leecher.addSources(listOf("tracker:${tracker.announceUrl}"))
            val fetchedMeta = leecher.awaitMetadata(timeoutMs = 15_000L)
            assertEquals(meta.infoHashHex, fetchedMeta.infoHashHex)
            assertEquals(2, fetchedMeta.files.size)

            // Seek straight into middle of fileB (crosses piece boundary)
            val sliceStart = 50_000L
            val sliceEnd = 95_000L
            val gotSlice = leecher.openStream(fetchedMeta.files[1], sliceStart, sliceEnd).use { it.readBytes() }
            assertArrayEquals(fileB.copyOfRange(sliceStart.toInt(), sliceEnd.toInt() + 1), gotSlice)

            // Read full fileA
            val gotA = leecher.openStream(fetchedMeta.files[0], 0L, fileA.size - 1L).use { it.readBytes() }
            assertArrayEquals(fileA, gotA)
        } finally {
            leecher.destroy(deleteCache = true)
            seeder.destroy(deleteCache = true)
            tracker.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pieceStoreRejectsCorruptedPieceSha1() {
        val dir = Files.createTempDirectory("bt-corrupt-test").toFile()
        val data = ByteArray(40_000) { (it and 0xFF).toByte() }
        val (_, meta) = TorrentMetainfo.createTorrentBytes("f.bin", listOf("f.bin" to data), pieceLength = 16_384)
        val store = PieceStore(meta, dir)
        try {
            val badPiece = data.copyOfRange(0, 16_384).also { it[100] = (it[100].toInt() xor 0xFF).toByte() }
            assertFalse(store.putPiece(0, badPiece))
            assertFalse(store.hasPiece(0))

            assertTrue(store.putPiece(0, data.copyOfRange(0, 16_384)))
            assertTrue(store.hasPiece(0))
            // Overflow / oversized block requests must return null without OOM
            org.junit.Assert.assertNull(store.readBlock(0, 1, Int.MAX_VALUE))
            org.junit.Assert.assertNull(store.readBlock(0, 0, PieceStore.MAX_BLOCK_REQUEST_BYTES + 1))
        } finally {
            store.close(deleteFiles = true)
            dir.deleteRecursively()
        }
    }
}
