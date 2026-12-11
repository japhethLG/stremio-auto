package io.github.stremioauto.server

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class PeerAddress(val host: String, val port: Int) {
    override fun toString(): String = "$host:$port"
}

class SourceStat(val url: String) {
    val numFound = AtomicInteger(0)
    val numFoundUniq = AtomicInteger(0)
    val numRequests = AtomicInteger(0)
}

/**
 * Discovers BitTorrent peers from HTTP/HTTPS trackers (BEP-3/23), UDP trackers (BEP-15),
 * DHT bootstrap nodes (BEP-5), and direct peer addresses.
 */
class PeerDiscovery(
    private val http: OkHttpClient,
    private val infoHashBytes: ByteArray,
    private val peerId: ByteArray,
    private val listenPort: Int,
    private val onPeerFound: (PeerAddress) -> Unit,
    private val shouldContinueDiscovery: () -> Boolean = { true },
) {
    private val trackerHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val sources = ConcurrentHashMap<String, SourceStat>()
    private val seenGlobal = ConcurrentHashMap.newKeySet<PeerAddress>()
    private val peerBackoffMs = ConcurrentHashMap<PeerAddress, Pair<Long, Long>>()
    private val scheduler = Executors.newScheduledThreadPool(8) { r ->
        Thread(r, "bt-discovery").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)
    private var periodicTask: ScheduledFuture<*>? = null

    val isRunning: Boolean get() = running.get()

    fun statsList(): List<SourceStat> = sources.values.toList()

    fun markPeerFailed(addr: PeerAddress) {
        val now = System.currentTimeMillis()
        val prevDelay = peerBackoffMs[addr]?.second ?: INITIAL_BACKOFF_MS
        val nextDelay = (prevDelay * 2L).coerceAtMost(MAX_BACKOFF_MS)
        peerBackoffMs[addr] = (now + prevDelay) to nextDelay
    }

    fun markPeerSucceeded(addr: PeerAddress) {
        peerBackoffMs.remove(addr)
    }

    fun isPeerBackedOff(addr: PeerAddress): Boolean {
        val b = peerBackoffMs[addr] ?: return false
        return System.currentTimeMillis() < b.first
    }

    fun addSources(rawSources: List<String>) {
        for (raw in rawSources) {
            val s = raw.trim()
            if (s.isEmpty()) continue
            val normalized = normalizeSource(s) ?: continue
            val stat = sources.computeIfAbsent(normalized) { SourceStat(it) }
            if (running.get()) {
                try {
                    scheduler.execute { querySource(normalized, stat) }
                } catch (_: RejectedExecutionException) {
                    // Discovery stopped concurrently
                }
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val snapshot = sources.entries.toList()
        for ((url, stat) in snapshot) {
            try {
                scheduler.execute { querySource(url, stat) }
            } catch (_: RejectedExecutionException) {
                return
            }
        }
        try {
            periodicTask = scheduler.scheduleAtFixedRate({
                if (!running.get() || !shouldContinueDiscovery()) return@scheduleAtFixedRate
                for ((url, stat) in sources.entries) {
                    if (!url.startsWith("peer:")) {
                        runCatching { querySource(url, stat) }
                    }
                }
            }, 25L, 30L, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
            // Discovery stopped concurrently
        }
    }

    fun announceStopped() {
        for ((url, _) in sources.entries) {
            if (url.startsWith("tracker:http://") || url.startsWith("tracker:https://")) {
                val trackerUrl = url.removePrefix("tracker:")
                runCatching { announceHttp(trackerUrl, event = "stopped") }
            }
        }
    }

    fun stop() {
        running.set(false)
        periodicTask?.cancel(true)
        periodicTask = null
        scheduler.shutdownNow()
    }

    private fun normalizeSource(raw: String): String? = when {
        raw.startsWith("peer:") -> raw
        raw.startsWith("dht:") -> raw
        raw.startsWith("tracker:") -> raw
        raw.startsWith("http://", ignoreCase = true) ||
            raw.startsWith("https://", ignoreCase = true) ||
            raw.startsWith("udp://", ignoreCase = true) -> "tracker:$raw"
        else -> null
    }

    private fun emitPeers(peers: List<PeerAddress>, stat: SourceStat) {
        val now = System.currentTimeMillis()
        for (p in peers) {
            if (p.port !in 1..65535) continue
            stat.numFound.incrementAndGet()
            if (seenGlobal.add(p)) {
                stat.numFoundUniq.incrementAndGet()
                onPeerFound(p)
            } else {
                val backoff = peerBackoffMs[p]
                if (backoff == null || now >= backoff.first) {
                    onPeerFound(p)
                }
            }
        }
    }

    private fun querySource(source: String, stat: SourceStat) {
        if (!running.get()) return
        stat.numRequests.incrementAndGet()
        runCatching {
            when {
                source.startsWith("peer:") -> {
                    val hp = source.removePrefix("peer:")
                    val colon = hp.lastIndexOf(':')
                    if (colon > 0) {
                        val host = hp.substring(0, colon)
                        val port = hp.substring(colon + 1).toIntOrNull() ?: return
                        emitPeers(listOf(PeerAddress(host, port)), stat)
                    }
                }
                source.startsWith("tracker:http://") || source.startsWith("tracker:https://") -> {
                    val url = source.removePrefix("tracker:")
                    val peers = announceHttp(url, event = "started")
                    emitPeers(peers, stat)
                }
                source.startsWith("tracker:udp://") -> {
                    val url = source.removePrefix("tracker:")
                    val peers = announceUdp(url)
                    emitPeers(peers, stat)
                }
                source.startsWith("dht:") -> {
                    queryDhtBootstrap { wavePeers ->
                        emitPeers(wavePeers, stat)
                    }
                }
            }
        }
    }

    private fun announceHttp(trackerUrl: String, event: String?): List<PeerAddress> {
        val sep = if ('?' in trackerUrl) '&' else '?'
        val encodedHash = EngineHelpers.urlEncodeRawBytes(infoHashBytes)
        val encodedPeer = EngineHelpers.urlEncodeRawBytes(peerId)
        val fullUrl = buildString {
            append(trackerUrl).append(sep)
            append("info_hash=").append(encodedHash)
            append("&peer_id=").append(encodedPeer)
            append("&port=").append(listenPort)
            append("&uploaded=0&downloaded=0&left=1000000&compact=1&numwant=50")
            if (!event.isNullOrBlank()) append("&event=").append(event)
        }
        val req = Request.Builder().url(fullUrl).get().build()
        trackerHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.bytes() ?: return emptyList()
            val dict = Bencode.decode(body) as? BValue.BDict ?: return emptyList()
            return parseTrackerPeers(dict["peers"])
        }
    }

    private fun announceUdp(trackerUrl: String): List<PeerAddress> {
        val uri = URI(trackerUrl)
        val host = uri.host ?: return emptyList()
        val port = if (uri.port > 0) uri.port else 80
        val addr = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } ?: return emptyList()
        val rng = Random()

        DatagramSocket().use { sock ->
            sock.soTimeout = 3000
            // 1. Connect request (BEP-15)
            val tx1 = rng.nextInt()
            val connectBuf = ByteBuffer.allocate(16)
                .putLong(0x41727101980L)
                .putInt(0) // action = connect
                .putInt(tx1)
                .array()
            sock.send(DatagramPacket(connectBuf, connectBuf.size, addr, port))

            val resp1 = ByteArray(64)
            val pkt1 = DatagramPacket(resp1, resp1.size)
            sock.receive(pkt1)
            if (pkt1.length < 16) return emptyList()
            val bb1 = ByteBuffer.wrap(resp1, 0, pkt1.length)
            if (bb1.int != 0 || bb1.int != tx1) return emptyList()
            val connId = bb1.long

            // 2. Announce request (BEP-15)
            val tx2 = rng.nextInt()
            val annBuf = ByteBuffer.allocate(98)
                .putLong(connId)
                .putInt(1) // action = announce
                .putInt(tx2)
                .put(infoHashBytes)
                .put(peerId)
                .putLong(0L) // downloaded
                .putLong(1_000_000L) // left
                .putLong(0L) // uploaded
                .putInt(2) // event = started
                .putInt(0) // IP = default
                .putInt(rng.nextInt()) // key
                .putInt(50) // num_want
                .putShort(listenPort.toShort())
                .array()
            sock.send(DatagramPacket(annBuf, annBuf.size, addr, port))

            val resp2 = ByteArray(2048)
            val pkt2 = DatagramPacket(resp2, resp2.size)
            sock.receive(pkt2)
            if (pkt2.length < 20) return emptyList()
            val bb2 = ByteBuffer.wrap(resp2, 0, pkt2.length)
            if (bb2.int != 1 || bb2.int != tx2) return emptyList()
            bb2.int // interval
            bb2.int // leechers
            bb2.int // seeders
            val peersLen = pkt2.length - 20
            val compact = ByteArray(peersLen)
            bb2.get(compact)
            return parseCompactPeers(compact)
        }
    }

    private data class DhtNode(
        val id: ByteArray,
        val addr: InetAddress,
        val port: Int,
    ) {
        val key: String get() = "${addr.hostAddress}:$port"
    }

    /** Iterative BEP-5 Kademlia DHT `get_peers` walk sorted by 160-bit XOR distance to [infoHashBytes]. */
    private fun queryDhtBootstrap(onWavePeers: (List<PeerAddress>) -> Unit): List<PeerAddress> {
        val routers = listOf(
            "router.bittorrent.com" to 6881,
            "dht.transmissionbt.com" to 6881,
            "router.utorrent.com" to 6881,
            "dht.aelitis.com" to 6881,
        )
        val resolved = routers.mapNotNull { (host, port) ->
            runCatching {
                val ip = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } ?: return@runCatching null
                ip to port
            }.getOrNull()
        }
        return queryDhtIterative(
            bootstrapAddresses = resolved,
            maxWaves = DHT_MAX_WAVES,
            maxDurationMs = DHT_MAX_DURATION_MS,
            onWavePeers = onWavePeers,
        )
    }

    /** Exposed for unit tests to verify multi-hop XOR-routed Kademlia convergence over loopback UDP. */
    internal fun queryDhtNodesForTest(
        bootstrapAddresses: List<Pair<InetAddress, Int>>,
        maxWaves: Int = DHT_MAX_WAVES,
        maxDurationMs: Long = 5_000L,
        onWavePeers: (List<PeerAddress>) -> Unit = {},
    ): List<PeerAddress> = queryDhtIterative(bootstrapAddresses, maxWaves, maxDurationMs, onWavePeers, checkRunning = false)

    private fun queryDhtIterative(
        bootstrapAddresses: List<Pair<InetAddress, Int>>,
        maxWaves: Int,
        maxDurationMs: Long,
        onWavePeers: (List<PeerAddress>) -> Unit,
        checkRunning: Boolean = true,
    ): List<PeerAddress> {
        if (bootstrapAddresses.isEmpty()) return emptyList()
        fun isStillActive(): Boolean = !checkRunning || running.get()
        val found = linkedSetOf<PeerAddress>()
        val nodeId = peerId.copyOf(20)
        val deadline = System.currentTimeMillis() + maxDurationMs
        val queriedKeys = HashSet<String>()
        val candidates = HashMap<String, DhtNode>()

        DatagramSocket().use { sock ->
            sock.soTimeout = 350

            fun sendGetPeers(addr: InetAddress, port: Int, tx: String) {
                val msg = Bencode.dictOf(
                    "t" to Bencode.bytes(tx),
                    "y" to Bencode.bytes("q"),
                    "q" to Bencode.bytes("get_peers"),
                    "a" to Bencode.dictOf(
                        "id" to Bencode.bytes(nodeId),
                        "info_hash" to Bencode.bytes(infoHashBytes),
                    ),
                )
                val data = Bencode.encode(msg)
                runCatching { sock.send(DatagramPacket(data, data.size, addr, port)) }
            }

            fun collectReplies(maxReplies: Int): List<PeerAddress> {
                val waveNewPeers = ArrayList<PeerAddress>()
                val buf = ByteArray(4096)
                var received = 0
                while (received < maxReplies && System.currentTimeMillis() < deadline && isStillActive()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        received++
                        runCatching {
                            val dict = Bencode.decode(buf.copyOf(pkt.length)) as? BValue.BDict ?: return@runCatching
                            val r = dict.getDict("r") ?: return@runCatching
                            r.getList("values")?.forEach { v ->
                                (v as? BValue.BBytes)?.bytes?.let { raw ->
                                    for (p in parseCompactPeers(raw)) {
                                        if (found.add(p)) waveNewPeers.add(p)
                                    }
                                }
                            }
                            r.getBytes("nodes")?.let { nodesBlob ->
                                var i = 0
                                while (i + 26 <= nodesBlob.size) {
                                    val nid = nodesBlob.copyOfRange(i, i + 20)
                                    val ip = InetAddress.getByAddress(nodesBlob.copyOfRange(i + 20, i + 24))
                                    val p = ((nodesBlob[i + 24].toInt() and 0xFF) shl 8) or (nodesBlob[i + 25].toInt() and 0xFF)
                                    if (p in 1..65535) {
                                        val node = DhtNode(nid, ip, p)
                                        if (node.key !in queriedKeys && node.key !in candidates) {
                                            candidates[node.key] = node
                                        }
                                    }
                                    i += 26
                                }
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    } catch (_: IOException) {
                        break
                    }
                }
                return waveNewPeers
            }

            // Wave 0: query bootstrap routers
            for ((idx, router) in bootstrapAddresses.withIndex()) {
                val key = "${router.first.hostAddress}:${router.second}"
                queriedKeys.add(key)
                sendGetPeers(router.first, router.second, "w0_$idx")
            }
            val w0Peers = collectReplies(maxOf(bootstrapAddresses.size * 2, 8))
            if (w0Peers.isNotEmpty()) onWavePeers(w0Peers)

            // Waves 1..maxWaves-1: iteratively query the ALPHA closest unqueried nodes by XOR distance
            for (wave in 1 until maxWaves) {
                if (!isStillActive() || System.currentTimeMillis() >= deadline || found.size >= DHT_TARGET_PEERS) break
                val sorted = candidates.values
                    .filter { it.key !in queriedKeys }
                    .sortedWith { a, b -> compareXorDistance(a.id, b.id, infoHashBytes) }
                if (sorted.isEmpty()) break

                // Trim candidate table to closest 64 to bound memory
                if (candidates.size > DHT_MAX_CANDIDATES) {
                    val keepKeys = sorted.take(DHT_MAX_CANDIDATES).mapTo(HashSet()) { it.key }
                    candidates.keys.retainAll(keepKeys)
                }

                val batch = sorted.take(DHT_ALPHA)
                for ((idx, node) in batch.withIndex()) {
                    queriedKeys.add(node.key)
                    sendGetPeers(node.addr, node.port, "w${wave}_$idx")
                }
                val wavePeers = collectReplies(batch.size * 2)
                if (wavePeers.isNotEmpty()) onWavePeers(wavePeers)
            }
        }
        return found.toList()
    }

    companion object {
        private const val INITIAL_BACKOFF_MS = 30_000L
        private const val MAX_BACKOFF_MS = 300_000L
        private const val DHT_MAX_WAVES = 6
        private const val DHT_ALPHA = 8
        private const val DHT_MAX_CANDIDATES = 64
        private const val DHT_TARGET_PEERS = 30
        private const val DHT_MAX_DURATION_MS = 6_000L

        internal fun compareXorDistance(idA: ByteArray, idB: ByteArray, target: ByteArray): Int {
            val len = minOf(idA.size, idB.size, target.size)
            for (i in 0 until len) {
                val da = (idA[i].toInt() xor target[i].toInt()) and 0xFF
                val db = (idB[i].toInt() xor target[i].toInt()) and 0xFF
                if (da != db) return da.compareTo(db)
            }
            return 0
        }

        fun parseTrackerPeers(peersVal: BValue?): List<PeerAddress> = when (peersVal) {
            is BValue.BBytes -> parseCompactPeers(peersVal.bytes)
            is BValue.BList -> peersVal.items.mapNotNull { item ->
                val d = item as? BValue.BDict ?: return@mapNotNull null
                val ip = d.getString("ip") ?: return@mapNotNull null
                val port = d.getLong("port")?.toInt() ?: return@mapNotNull null
                PeerAddress(ip, port)
            }
            else -> emptyList()
        }

        fun parseCompactPeers(bytes: ByteArray): List<PeerAddress> {
            val out = mutableListOf<PeerAddress>()
            var i = 0
            while (i + 6 <= bytes.size) {
                val ip = "${bytes[i].toInt() and 0xFF}.${bytes[i + 1].toInt() and 0xFF}.${bytes[i + 2].toInt() and 0xFF}.${bytes[i + 3].toInt() and 0xFF}"
                val port = ((bytes[i + 4].toInt() and 0xFF) shl 8) or (bytes[i + 5].toInt() and 0xFF)
                if (port > 0) out.add(PeerAddress(ip, port))
                i += 6
            }
            return out
        }
    }
}
