package io.github.stremioauto

import io.github.stremioauto.server.PeerAddress
import io.github.stremioauto.server.PeerDiscovery
import io.github.stremioauto.server.PieceStore
import io.github.stremioauto.server.TorrentEngine
import io.github.stremioauto.server.TorrentMetainfo
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

class PerformanceOptimizationTest {
    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    private fun randomBytes(size: Int, seed: Long = 42L): ByteArray =
        ByteArray(size).also { Random(seed).nextBytes(it) }

    @Test
    fun pieceStoreNextMissingPiecesAndVerifiedRangeMatchState() {
        val data = randomBytes(16_384 * 10, seed = 7L)
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "range-test.bin",
            files = listOf("range-test.bin" to data),
            pieceLength = 16_384,
        )
        val dir = tempDir("ps-opt")
        val store = PieceStore(meta, dir)
        try {
            assertEquals(listOf(0, 1, 2, 3), store.nextMissingPieces(0, 4))
            assertEquals(0, store.verifiedCountInRange(0, 9))

            // Verify pieces 0, 1, 2, 5
            for (idx in listOf(0, 1, 2, 5)) {
                val slice = data.copyOfRange(idx * 16_384, (idx + 1) * 16_384)
                assertTrue(store.putPiece(idx, slice))
            }

            assertEquals(listOf(3, 4, 6, 7), store.nextMissingPieces(0, 4))
            assertEquals(listOf(6, 7, 8, 9), store.nextMissingPieces(6, 10))
            assertEquals(3, store.verifiedCountInRange(0, 4))
            assertEquals(4, store.verifiedCountInRange(0, 9))
        } finally {
            store.close(deleteFiles = true)
            dir.deleteRecursively()
        }
    }

    @Test
    fun windowedModeSkipsBackgroundDownloadsAndStreamsActiveCursor() {
        val data = randomBytes(16_384 * 6, seed = 99L)
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "windowed.mp4",
            files = listOf("windowed.mp4" to data),
            pieceLength = 16_384,
        )
        val seedDir = tempDir("bt-seed-win")
        val leechDir = tempDir("bt-leech-win")
        val http = OkHttpClient()
        val seeder = TorrentEngine(meta.infoHashHex, seedDir, http, initialMetainfo = meta)
        val windowedFlag = AtomicBoolean(true)
        val leecher = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = leechDir,
            http = http,
            initialMetainfo = meta,
            allowSeeding = false,
            windowedStreamingProvider = { windowedFlag.get() },
        )
        try {
            seeder.seedLocal(meta, data)
            leecher.connectPeer(PeerAddress("127.0.0.1", seeder.listenPort))

            // Wait briefly for handshake/unchoke; with windowed=true and NO active cursor, 0 pieces should download
            Thread.sleep(600)
            assertEquals("Windowed mode must not download pieces without an active stream cursor", 0, leecher.pieceStore?.verifiedCount())

            // Now open an active stream on the file -> pieces download smoothly
            leecher.openStream(meta.files[0], 0L, 16_383L).use { stream ->
                val out = ByteArray(16_384)
                var read = 0
                while (read < out.size) {
                    val n = stream.read(out, read, out.size - read)
                    if (n < 0) break
                    read += n
                }
                assertEquals(16_384, read)
                assertTrue(out.contentEquals(data.copyOfRange(0, 16_384)))
            }
        } finally {
            leecher.destroy(deleteCache = true)
            seeder.destroy(deleteCache = true)
            seedDir.deleteRecursively()
            leechDir.deleteRecursively()
        }
    }

    @Test
    fun pauseHaltsDownloadsAndAllowSeedingFalseChokesRemoteLeechers() {
        val data = randomBytes(16_384 * 4, seed = 123L)
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "pause-choke.mp4",
            files = listOf("pause-choke.mp4" to data),
            pieceLength = 16_384,
        )
        val dirA = tempDir("bt-a")
        val dirB = tempDir("bt-b")
        val http = OkHttpClient()
        // Seeder with allowSeeding = false must keep remote peers choked
        val chokedSeeder = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = dirA,
            http = http,
            initialMetainfo = meta,
            allowSeeding = false,
        )
        val leecher = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = dirB,
            http = http,
            initialMetainfo = meta,
        )
        try {
            chokedSeeder.seedLocal(meta, data)
            leecher.setPaused(true)
            assertTrue(leecher.isPaused)
            leecher.connectPeer(PeerAddress("127.0.0.1", chokedSeeder.listenPort))
            Thread.sleep(400)
            assertEquals(0, leecher.pieceStore?.verifiedCount())

            // Unpause leecher, still choked by allowSeeding=false seeder -> 0 pieces downloaded
            leecher.setPaused(false)
            assertFalse(leecher.isPaused)
            leecher.connectPeer(PeerAddress("127.0.0.1", chokedSeeder.listenPort))
            Thread.sleep(500)
            assertEquals("Peer with allowSeeding=false must not upload blocks", 0, leecher.pieceStore?.verifiedCount())
        } finally {
            leecher.destroy(deleteCache = true)
            chokedSeeder.destroy(deleteCache = true)
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun peerDiscoveryRespectsBackoffAfterPeerFailure() {
        val found = mutableListOf<PeerAddress>()
        val discovery = PeerDiscovery(
            http = OkHttpClient(),
            infoHashBytes = ByteArray(20) { 1 },
            peerId = TorrentEngine.generatePeerId(),
            listenPort = 6881,
            onPeerFound = { found.add(it) },
            shouldContinueDiscovery = { false },
        )
        try {
            val addr = PeerAddress("198.51.100.1", 51413)
            discovery.start()
            discovery.addSources(listOf("peer:${addr.host}:${addr.port}"))
            Thread.sleep(200)
            assertEquals(1, found.size)

            // Mark peer failed -> subsequent re-emission within backoff window is suppressed
            discovery.markPeerFailed(addr)
            discovery.addSources(listOf("peer:${addr.host}:${addr.port}"))
            Thread.sleep(200)
            assertEquals("Failed peer should not be re-dialed during backoff", 1, found.size)

            // Marking peer succeeded clears backoff
            discovery.markPeerSucceeded(addr)
            discovery.addSources(listOf("peer:${addr.host}:${addr.port}"))
            Thread.sleep(200)
            assertEquals(2, found.size)
        } finally {
            discovery.stop()
        }
    }
}
