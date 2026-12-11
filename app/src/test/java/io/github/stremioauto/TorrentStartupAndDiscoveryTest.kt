package io.github.stremioauto

import io.github.stremioauto.server.BValue
import io.github.stremioauto.server.Bencode
import io.github.stremioauto.server.PeerAddress
import io.github.stremioauto.server.PeerDiscovery
import io.github.stremioauto.server.StremioServer
import io.github.stremioauto.server.TorrentEngine
import io.github.stremioauto.server.TorrentMetainfo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

class TorrentStartupAndDiscoveryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun deadPeersDoNotStarveQueuedSeederAndPendingQueueDrainsAutomatically() {
        val data = ByteArray(16_384 * 6).also { Random(42).nextBytes(it) }
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "queued-drain.mp4",
            files = listOf("queued-drain.mp4" to data),
            pieceLength = 16_384,
        )
        val http = OkHttpClient()
        val seeder = TorrentEngine(meta.infoHashHex, tmp.newFolder("seed_q"), http, initialMetainfo = meta)
        // Small established cap (4) so flooding 15 dead ports forces the real seeder into pendingPeers
        val leecher = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = tmp.newFolder("leech_q"),
            http = http,
            initialMetainfo = meta,
            maxConnections = 4,
            handshakeTimeoutMs = 2_000,
            allowSeeding = false,
        )
        try {
            seeder.seedLocal(meta, data)

            // Allocate and immediately close 15 loopback ports so connects fail cleanly with ECONNREFUSED
            val deadPorts = (1..15).map {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            }
            for (port in deadPorts) {
                leecher.connectPeer(PeerAddress("127.0.0.1", port))
            }
            // Real seeder arrives AFTER the 15 dead peers
            leecher.connectPeer(PeerAddress("127.0.0.1", seeder.listenPort))

            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline && leecher.pieceStore?.isComplete() != true) {
                Thread.sleep(50)
            }
            assertTrue("Leecher should drain pendingPeers after dead dials fail and finish downloading", leecher.pieceStore?.isComplete() == true)
        } finally {
            leecher.destroy(deleteCache = true)
            seeder.destroy(deleteCache = true)
        }
    }

    @Test
    fun utPexBootstrapsLiveSeederFromChokedRelayPeer() {
        val data = ByteArray(16_384 * 4).also { Random(77).nextBytes(it) }
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "pex-test.mp4",
            files = listOf("pex-test.mp4" to data),
            pieceLength = 16_384,
        )
        val http = OkHttpClient()
        // Peer A has 0 pieces and allowSeeding = false (choked); only introduces Seeder B via BEP-11 ut_pex!
        val relayPeerA = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = tmp.newFolder("relay_a"),
            http = http,
            initialMetainfo = meta,
            allowSeeding = false,
        )
        val seederB = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = tmp.newFolder("seeder_b"),
            http = http,
            initialMetainfo = meta,
            allowSeeding = true,
        )
        val leecher = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = tmp.newFolder("leech_pex"),
            http = http,
            initialMetainfo = meta,
            allowSeeding = false,
        )
        try {
            seederB.seedLocal(meta, data)
            // Connect leecher ONLY to relayPeerA
            leecher.connectPeer(PeerAddress("127.0.0.1", relayPeerA.listenPort))

            // Wait for handshake + BEP-10 extended handshake between leecher and relayPeerA
            Thread.sleep(400)
            // Relay Peer A sends BEP-11 ut_pex advertising Seeder B!
            relayPeerA.broadcastPexForTest(listOf(PeerAddress("127.0.0.1", seederB.listenPort)))

            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline && leecher.pieceStore?.isComplete() != true) {
                Thread.sleep(50)
            }
            assertTrue("Leecher should discover Seeder B via ut_pex and complete download", leecher.pieceStore?.isComplete() == true)
        } finally {
            leecher.destroy(deleteCache = true)
            relayPeerA.destroy(deleteCache = true)
            seederB.destroy(deleteCache = true)
        }
    }

    @Test
    fun iterativeXorDistanceDhtConvergesAcrossThreeHopsToFindPeers() {
        val targetHash = ByteArray(20) { 0xAA.toByte() }
        val expectedPeer = PeerAddress("203.0.113.42", 51413)

        // Build 3 local UDP mock DHT nodes with progressively smaller XOR distance to targetHash:
        // Node 1 (bootstrap): far from targetHash -> returns Node 2 + decoy far node
        // Node 2 (hop 1): closer -> returns Node 3
        // Node 3 (hop 2): closest -> returns `values = [expectedPeer]`!
        val node3Id = targetHash.copyOf().apply { this[19] = (this[19].toInt() xor 0x01).toByte() }
        val node2Id = targetHash.copyOf().apply { this[10] = (this[10].toInt() xor 0x0F).toByte() }
        val decoyId = targetHash.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        val node1Id = ByteArray(20) { 0x11 }

        val node3 = MockDhtNode(node3Id, peersToReturn = listOf(expectedPeer))
        val node2 = MockDhtNode(node2Id, nodesToReturn = listOf(node3Id to node3.port))
        val decoy = MockDhtNode(decoyId)
        val node1 = MockDhtNode(node1Id, nodesToReturn = listOf(decoyId to decoy.port, node2Id to node2.port))

        val discovery = PeerDiscovery(
            http = OkHttpClient(),
            infoHashBytes = targetHash,
            peerId = TorrentEngine.generatePeerId(),
            listenPort = 6881,
            onPeerFound = {},
        )
        try {
            val waveEmitted = mutableListOf<PeerAddress>()
            val found = discovery.queryDhtNodesForTest(
                bootstrapAddresses = listOf(InetAddress.getByName("127.0.0.1") to node1.port),
                maxWaves = 6,
                maxDurationMs = 5_000L,
                onWavePeers = { waveEmitted.addAll(it) },
            )
            assertTrue("Expected DHT iterative walk to find $expectedPeer, got $found", expectedPeer in found)
            assertTrue("Expected immediate wave callback emission", expectedPeer in waveEmitted)
        } finally {
            discovery.stop()
            node1.close()
            node2.close()
            node3.close()
            decoy.close()
        }
    }

    @Test
    fun watchdogUnstallsWireAfterTransientSpeedThrottle() {
        val data = ByteArray(16_384 * 8).also { Random(1234).nextBytes(it) }
        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "watchdog-throttle.mp4",
            files = listOf("watchdog-throttle.mp4" to data),
            pieceLength = 16_384,
        )
        val http = OkHttpClient()
        val seeder = TorrentEngine(meta.infoHashHex, tmp.newFolder("seed_wd"), http, initialMetainfo = meta)
        // Very tight soft speed limit + thermalThrottleFactor < 1 so pickNextBlocks transiently returns emptyList()
        val leecher = TorrentEngine(
            infoHashHex = meta.infoHashHex,
            cacheDir = tmp.newFolder("leech_wd"),
            http = http,
            initialMetainfo = meta,
            allowSeeding = false,
            softSpeedLimitBytesPerSec = 64 * 1024L,
        ).apply {
            thermalThrottleFactor = 0.5f
        }
        try {
            seeder.seedLocal(meta, data)
            leecher.connectPeer(PeerAddress("127.0.0.1", seeder.listenPort))

            val deadline = System.currentTimeMillis() + 12_000L
            while (System.currentTimeMillis() < deadline && leecher.pieceStore?.isComplete() != true) {
                Thread.sleep(100)
            }
            assertTrue("1s watchdog must re-pump throttled wire until complete", leecher.pieceStore?.isComplete() == true)

            val out = ByteArray(data.size)
            leecher.openStream(meta.files[0], 0L, data.size - 1L).use { inp ->
                var pos = 0
                while (pos < out.size) {
                    val n = inp.read(out, pos, out.size - pos)
                    assertTrue(n > 0)
                    pos += n
                }
            }
            assertArrayEquals(data, out)
        } finally {
            leecher.destroy(deleteCache = true)
            seeder.destroy(deleteCache = true)
        }
    }

    @Test
    fun stremioServerAlwaysMergesDefaultTrackersAndDhtAlongsideAddonTrackers() {
        val fakeDefaults = listOf("tracker:udp://127.0.0.1:19991/announce")
        val srv = StremioServer(
            cacheRoot = tmp.newFolder("srv_merge"),
            preferredPorts = listOf(0),
            defaultTrackers = fakeDefaults,
            enableDhtFallback = true,
        )
        srv.start()
        try {
            val ih = "11223344556677889900aabbccddeeff00112233"
            val eng = srv.getOrCreatePinnedEngine(
                infoHashLower = ih,
                fileIdx = 0,
                sources = listOf("tracker:udp://127.0.0.1:19992/announce"),
                storageDir = tmp.newFolder("pin_merge"),
            )
            val urls = eng.discovery.statsList().map { it.url }.toSet()
            assertTrue("Should keep addon tracker, got $urls", "tracker:udp://127.0.0.1:19992/announce" in urls)
            assertTrue("Should merge default trackers even when addon trackers exist, got $urls", "tracker:udp://127.0.0.1:19991/announce" in urls)
            assertTrue("Should always include DHT fallback, got $urls", "dht:$ih" in urls)
            assertEquals(3, urls.size)
        } finally {
            srv.close()
        }
    }

    /** Minimal loopback BEP-5 UDP responder returning `nodes` and/or `values`. */
    private class MockDhtNode(
        private val nodeId: ByteArray,
        private val nodesToReturn: List<Pair<ByteArray, Int>> = emptyList(),
        private val peersToReturn: List<PeerAddress> = emptyList(),
    ) : Closeable {
        private val sock = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int get() = sock.localPort

        private val thread = Thread({
            val buf = ByteArray(2048)
            while (running.get() && !sock.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                    val dict = Bencode.decode(buf.copyOf(pkt.length)) as? BValue.BDict ?: continue
                    val tx = dict.getBytes("t") ?: continue
                    val rMap = LinkedHashMap<String, BValue>()
                    rMap["id"] = BValue.BBytes(nodeId)
                    if (nodesToReturn.isNotEmpty()) {
                        val blob = ByteArray(nodesToReturn.size * 26)
                        nodesToReturn.forEachIndexed { idx, (nid, p) ->
                            val off = idx * 26
                            nid.copyInto(blob, off, 0, 20)
                            blob[off + 20] = 127
                            blob[off + 21] = 0
                            blob[off + 22] = 0
                            blob[off + 23] = 1
                            blob[off + 24] = ((p ushr 8) and 0xFF).toByte()
                            blob[off + 25] = (p and 0xFF).toByte()
                        }
                        rMap["nodes"] = BValue.BBytes(blob)
                    }
                    if (peersToReturn.isNotEmpty()) {
                        val list = peersToReturn.map { p ->
                            val parts = p.host.split('.').map { it.toInt() }
                            BValue.BBytes(
                                byteArrayOf(
                                    parts[0].toByte(),
                                    parts[1].toByte(),
                                    parts[2].toByte(),
                                    parts[3].toByte(),
                                    ((p.port ushr 8) and 0xFF).toByte(),
                                    (p.port and 0xFF).toByte(),
                                ),
                            )
                        }
                        rMap["values"] = BValue.BList(list)
                    }
                    val resp = Bencode.encode(
                        Bencode.dictOf(
                            "t" to BValue.BBytes(tx),
                            "y" to Bencode.bytes("r"),
                            "r" to BValue.BDict(rMap),
                        ),
                    )
                    sock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "mock-dht").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            running.set(false)
            runCatching { sock.close() }
            runCatching { thread.join(500) }
        }
    }
}
