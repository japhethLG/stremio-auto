package io.github.stremioauto.server

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Manages one torrent swarm: metadata exchange (BEP-9), peer discovery, TCP peer wires
 * (outbound leeching + inbound seeding), piece assembly, and streaming priority scheduling.
 */
class TorrentEngine(
    val infoHashHex: String,
    private val cacheDir: File,
    http: OkHttpClient,
    initialMetainfo: TorrentMetainfo? = null,
    private val maxConnections: Int = 55,
    private val handshakeTimeoutMs: Int = 15_000,
    enableListener: Boolean = true,
    private val allowSeeding: Boolean = true,
    private val windowedStreamingProvider: () -> Boolean = { false },
    private val softSpeedLimitBytesPerSec: Long = 0L,
    private val targetFileIndex: Int? = null,
    private val customStorageDir: File? = null,
) {
    @Volatile var pinnedForDownload: Boolean = false
    @Volatile var pinnedFileIndex: Int? = targetFileIndex?.takeIf { it >= 0 }
    @Volatile var thermalThrottleFactor: Float = 1.0f
    val infoHashBytes: ByteArray = TorrentMetainfo.fromHex(infoHashHex)
    val peerId: ByteArray = generatePeerId()

    private val readyLock = ReentrantLock()
    private val readyCond = readyLock.newCondition()
    @Volatile var metainfo: TorrentMetainfo? = null
        private set
    @Volatile var pieceStore: PieceStore? = null
        private set

    // BEP-9 ut_metadata assembly
    private val metaLock = Any()
    private var expectedMetaSize = 0
    private val metaSlices = HashMap<Int, ByteArray>()

    // TCP listener for inbound peers (seeding & bidirectional interop)
    private val listenerSocket: ServerSocket? = if (enableListener) {
        runCatching { ServerSocket(0, 32, InetAddress.getByName("127.0.0.1")) }.getOrNull()
    } else null
    val listenPort: Int get() = listenerSocket?.localPort ?: 6881

    private val ioPool = Executors.newCachedThreadPool { r ->
        Thread(r, "bt-${infoHashHex.take(6)}").apply { isDaemon = true }
    }
    private val watchdogExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "bt-wd-${infoHashHex.take(6)}").apply { isDaemon = true }
    }
    private var watchdogFuture: ScheduledFuture<*>? = null
    private val closed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val connectionTries = AtomicInteger(0)
    private val totalDownloaded = AtomicLong(0L)
    private val totalUploaded = AtomicLong(0L)

    private val wires = CopyOnWriteArrayList<PeerWire>()
    private val connectingOrConnected = ConcurrentHashMap.newKeySet<PeerAddress>()
    private val knownPeers = ConcurrentHashMap.newKeySet<PeerAddress>()
    private val pendingPeers = ConcurrentLinkedQueue<PeerAddress>()
    private val pendingPeerSet = ConcurrentHashMap.newKeySet<PeerAddress>()
    private val dialLock = Any()

    // Streaming cursors & piece assembly
    private class StreamCursor(val fileStartPiece: Int, val fileEndPiece: Int, @Volatile var currentPiece: Int)
    private val cursors = CopyOnWriteArrayList<StreamCursor>()

    private class PieceBuffer(val index: Int, val totalLen: Int) {
        val data = ByteArray(totalLen)
        val blockCount = (totalLen + PeerWire.BLOCK_SIZE - 1) / PeerWire.BLOCK_SIZE
        val received = BooleanArray(blockCount)
        val requestedAt = LongArray(blockCount)
        var receivedCount = 0

        @Synchronized
        fun nextMissingBlock(nowMs: Long, retryMs: Long = 3500L): BlockRequest? {
            for (b in 0 until blockCount) {
                if (!received[b] && nowMs - requestedAt[b] > retryMs) {
                    requestedAt[b] = nowMs
                    val begin = b * PeerWire.BLOCK_SIZE
                    val len = minOf(PeerWire.BLOCK_SIZE, totalLen - begin)
                    return BlockRequest(index, begin, len)
                }
            }
            return null
        }

        @Synchronized
        fun putBlock(begin: Int, block: ByteArray): Boolean {
            if (begin % PeerWire.BLOCK_SIZE != 0) return false
            val b = begin / PeerWire.BLOCK_SIZE
            if (b !in 0 until blockCount) return false
            val expected = minOf(PeerWire.BLOCK_SIZE, totalLen - begin)
            if (block.size != expected) return false
            if (!received[b]) {
                block.copyInto(data, begin)
                received[b] = true
                receivedCount++
            }
            return receivedCount >= blockCount
        }
    }

    private val inProgressPieces = ConcurrentHashMap<Int, PieceBuffer>()
    private val pieceSchedulerLock = Any()

    val discovery: PeerDiscovery = PeerDiscovery(
        http = http,
        infoHashBytes = infoHashBytes,
        peerId = peerId,
        listenPort = listenPort,
        onPeerFound = { addr -> connectPeer(addr) },
        shouldContinueDiscovery = {
            !closed.get() && !paused.get() && wires.count { !it.peerChoking } < HEALTHY_PEER_TARGET
        },
    )

    private val wireCallbacks = object : PeerWire.Callbacks {
        override fun getRawInfoBytes(): ByteArray? = metainfo?.rawInfoBytes
        override fun getBitfieldBytes(): ByteArray? = pieceStore?.bitfieldBytes()
        override fun getPieceCount(): Int = metainfo?.pieceCount ?: 0

        override fun onMetadataSizeKnown(totalSize: Int) {
            synchronized(metaLock) {
                if (expectedMetaSize == 0 && totalSize in 1..(16 * 1024 * 1024)) {
                    expectedMetaSize = totalSize
                }
            }
        }

        override fun onMetadataPieceReceived(pieceIndex: Int, totalSize: Int, data: ByteArray) {
            if (metainfo != null || closed.get()) return
            if (totalSize !in 1..MAX_METADATA_BYTES) return
            var hashMismatch = false
            val assembled: ByteArray? = synchronized(metaLock) {
                if (metainfo != null) return@synchronized null
                if (expectedMetaSize == 0) expectedMetaSize = totalSize
                if (expectedMetaSize !in 1..MAX_METADATA_BYTES) {
                    expectedMetaSize = 0
                    metaSlices.clear()
                    return@synchronized null
                }
                val expectedPieces = (expectedMetaSize + PeerWire.METADATA_PIECE_SIZE - 1) / PeerWire.METADATA_PIECE_SIZE
                if (pieceIndex !in 0 until expectedPieces) return@synchronized null
                val expectedSliceLen = if (pieceIndex == expectedPieces - 1) {
                    expectedMetaSize - pieceIndex * PeerWire.METADATA_PIECE_SIZE
                } else {
                    PeerWire.METADATA_PIECE_SIZE
                }
                if (data.size != expectedSliceLen) return@synchronized null
                metaSlices[pieceIndex] = data
                if (metaSlices.size < expectedPieces) return@synchronized null
                val out = ByteArray(expectedMetaSize)
                for (i in 0 until expectedPieces) {
                    val slice = metaSlices[i] ?: return@synchronized null
                    slice.copyInto(out, i * PeerWire.METADATA_PIECE_SIZE)
                }
                if (!TorrentMetainfo.sha1(out).contentEquals(infoHashBytes)) {
                    metaSlices.clear()
                    expectedMetaSize = 0
                    hashMismatch = true
                    return@synchronized null
                }
                out
            }
            if (hashMismatch) {
                dispatchAsync {
                    for (w in wires) {
                        w.resetMetadataRequests()
                        w.requestMissingMetadata()
                    }
                }
                return
            }
            if (assembled != null) {
                val parsed = runCatching { TorrentMetainfo.fromInfoBytes(assembled) }.getOrNull() ?: return
                attachMetainfo(parsed)
            }
        }

        override fun readBlockForPeer(pieceIndex: Int, begin: Int, length: Int): ByteArray? {
            val block = pieceStore?.readBlock(pieceIndex, begin, length)
            if (block != null) totalUploaded.addAndGet(block.size.toLong())
            return block
        }

        override fun nextBlocksToRequest(wire: PeerWire, maxCount: Int): List<BlockRequest> =
            pickNextBlocks(wire, maxCount)

        override fun onBlockReceived(wire: PeerWire, pieceIndex: Int, begin: Int, data: ByteArray) {
            totalDownloaded.addAndGet(data.size.toLong())
            val store = pieceStore ?: return
            if (store.hasPiece(pieceIndex)) {
                inProgressPieces.remove(pieceIndex)
                return
            }
            val buf = inProgressPieces[pieceIndex] ?: return
            val completed = buf.putBlock(begin, data)
            if (completed) {
                inProgressPieces.remove(pieceIndex)
                if (store.putPiece(pieceIndex, buf.data)) {
                    dispatchAsync {
                        for (w in wires) w.sendHave(pieceIndex)
                    }
                }
            }
        }

        override fun onWireReady(wire: PeerWire) {
            discovery.markPeerSucceeded(wire.address)
            if (metainfo != null && !paused.get()) wire.ensureInterestedAndPump()
        }

        override fun onWireClosed(wire: PeerWire) {
            wires.remove(wire)
            connectingOrConnected.remove(wire.address)
            if (wire.downloaded == 0L && !closed.get()) {
                discovery.markPeerFailed(wire.address)
            }
            if (!closed.get() && !paused.get()) {
                dispatchAsync { drainPendingPeers() }
            }
        }

        override fun onPexPeersReceived(peers: List<PeerAddress>) {
            if (closed.get() || paused.get()) return
            for (p in peers) {
                if (p.port in 1..65535 && !discovery.isPeerBackedOff(p)) {
                    connectPeer(p)
                }
            }
        }
    }

    init {
        try {
            if (initialMetainfo != null) {
                attachMetainfo(initialMetainfo)
            }
            if (listenerSocket != null) {
                ioPool.execute { acceptInboundLoop(listenerSocket) }
            }
            watchdogFuture = watchdogExec.scheduleWithFixedDelay(
                { runCatching { tickWatchdog() } },
                1_000L,
                1_000L,
                TimeUnit.MILLISECONDS,
            )
        } catch (t: Throwable) {
            runCatching { listenerSocket?.close() }
            watchdogExec.shutdownNow()
            ioPool.shutdownNow()
            throw t
        }
    }

    private fun tickWatchdog() {
        if (closed.get() || paused.get()) return
        drainPendingPeers()
        val meta = metainfo
        if (meta == null) {
            for (w in wires) {
                if (w.handshakeCompleted && w.remoteUtMetadataId > 0) {
                    dispatchAsync { w.requestMissingMetadata() }
                }
            }
            return
        }
        val store = pieceStore ?: return
        if (store.isComplete()) return
        for (w in wires) {
            if (w.handshakeCompleted && !w.peerChoking) {
                dispatchAsync { w.pumpRequests() }
            }
        }
    }

    private fun dispatchAsync(task: () -> Unit) {
        if (closed.get()) return
        try {
            ioPool.execute {
                if (!closed.get()) runCatching(task)
            }
        } catch (_: RejectedExecutionException) {
            // Engine shutting down
        }
    }

    private fun acceptInboundLoop(server: ServerSocket) {
        while (!closed.get() && !server.isClosed) {
            try {
                val sock = server.accept()
                if (closed.get() || wires.size >= effectiveMaxConnections()) {
                    runCatching { sock.close() }
                    continue
                }
                val addr = PeerAddress(sock.inetAddress.hostAddress ?: "127.0.0.1", sock.port)
                val wire = PeerWire(
                    address = addr,
                    infoHashBytes = infoHashBytes,
                    localPeerId = peerId,
                    callbacks = wireCallbacks,
                    inboundSocket = sock,
                    handshakeTimeoutMs = handshakeTimeoutMs,
                    allowSeeding = allowSeeding,
                )
                wires.add(wire)
                try {
                    ioPool.execute { wire.runLoop() }
                } catch (_: RejectedExecutionException) {
                    wires.remove(wire)
                    wire.close()
                }
            } catch (_: Throwable) {
                if (closed.get()) break
            }
        }
    }

    private fun effectiveMaxConnections(): Int =
        (maxConnections * thermalThrottleFactor.coerceIn(0.25f, 1.0f)).toInt().coerceAtLeast(4)

    private fun attachMetainfo(meta: TorrentMetainfo) {
        val attached = readyLock.withLock {
            if (closed.get() || metainfo != null) return@withLock false
            val resolvedTargetIdx = when {
                targetFileIndex == null -> null
                targetFileIndex == -1 -> EngineHelpers.guessFileIdx(meta.files).takeIf { it in meta.files.indices }
                targetFileIndex in meta.files.indices -> targetFileIndex
                else -> null
            }
            if (resolvedTargetIdx != null && pinnedFileIndex == null) {
                pinnedFileIndex = resolvedTargetIdx
            }
            val store = PieceStore(
                metainfo = meta,
                cacheDir = cacheDir,
                targetFileIndex = resolvedTargetIdx,
                customDir = customStorageDir,
            )
            store.saveMetainfo(meta.rawInfoBytes)
            pieceStore = store
            metainfo = meta
            if (meta.trackers.isNotEmpty()) {
                discovery.addSources(meta.trackers.map { "tracker:$it" })
            }
            readyCond.signalAll()
            true
        }
        if (attached) {
            dispatchAsync {
                for (w in wires) w.notifyMetainfoAvailable()
            }
        }
    }

    fun addSources(sources: List<String>) {
        discovery.addSources(sources)
        discovery.start()
    }

    fun startDiscovery() {
        discovery.start()
    }

    val isPaused: Boolean get() = paused.get()

    fun setPaused(isPaused: Boolean) {
        val prev = paused.getAndSet(isPaused)
        if (prev && !isPaused && !closed.get()) {
            dispatchAsync {
                drainPendingPeers()
                for (w in wires) w.ensureInterestedAndPump()
            }
        }
    }

    /** Exposed for unit tests: broadcasts [peers] over BEP-11 ut_pex to all connected peers supporting PEX. */
    internal fun broadcastPexForTest(peers: List<PeerAddress>) {
        for (w in wires) {
            if (w.handshakeCompleted && w.remoteUtPexId > 0) {
                w.sendPexPeers(peers)
            }
        }
    }

    fun connectPeer(address: PeerAddress) {
        if (closed.get() || paused.get()) return
        if (address.port == listenPort && (address.host == "127.0.0.1" || address.host == "localhost")) return
        knownPeers.add(address)
        if (connectingOrConnected.contains(address)) return

        val shouldDialNow = synchronized(dialLock) {
            val established = wires.count { it.handshakeCompleted }
            val dialing = wires.count { !it.handshakeCompleted }
            if (established < effectiveMaxConnections() && dialing < MAX_CONCURRENT_DIALS) {
                connectingOrConnected.add(address)
            } else {
                false
            }
        }
        if (shouldDialNow) {
            dialPeerNow(address)
        } else if (pendingPeers.size < MAX_PENDING_PEERS && pendingPeerSet.add(address)) {
            pendingPeers.offer(address)
        }
    }

    private fun dialPeerNow(address: PeerAddress) {
        connectionTries.incrementAndGet()
        val wire = PeerWire(
            address = address,
            infoHashBytes = infoHashBytes,
            localPeerId = peerId,
            callbacks = wireCallbacks,
            inboundSocket = null,
            handshakeTimeoutMs = handshakeTimeoutMs,
            allowSeeding = allowSeeding,
        )
        wires.add(wire)
        try {
            ioPool.execute { wire.runLoop() }
        } catch (_: RejectedExecutionException) {
            wires.remove(wire)
            connectingOrConnected.remove(address)
            wire.close()
        }
    }

    private fun drainPendingPeers() {
        if (closed.get() || paused.get() || pendingPeers.isEmpty()) return
        val maxConn = effectiveMaxConnections()
        val toDial = ArrayList<PeerAddress>()
        val toEvict = ArrayList<PeerWire>()

        synchronized(dialLock) {
            var established = wires.count { it.handshakeCompleted }
            var dialing = wires.count { !it.handshakeCompleted }

            // If full of established peers but short on unchoked seeders, evict up to 2 stale choked peers
            if (established >= maxConn && pendingPeers.isNotEmpty()) {
                val unchoked = wires.count { it.handshakeCompleted && !it.peerChoking }
                if (unchoked < HEALTHY_PEER_TARGET) {
                    val now = System.currentTimeMillis()
                    val stale = wires.filter {
                        it.handshakeCompleted &&
                            it.peerChoking &&
                            it.downloaded == 0L &&
                            it.connectedAtMs > 0L &&
                            now - it.connectedAtMs > CHOKED_EVICT_AGE_MS
                    }.take(2)
                    toEvict.addAll(stale)
                    established = (established - stale.size).coerceAtLeast(0)
                }
            }

            while (established + toDial.size < maxConn && dialing + toDial.size < MAX_CONCURRENT_DIALS) {
                val next = pendingPeers.poll() ?: break
                pendingPeerSet.remove(next)
                if (discovery.isPeerBackedOff(next)) continue
                if (connectingOrConnected.add(next)) {
                    toDial.add(next)
                }
            }
        }

        for (stale in toEvict) stale.close()
        for (addr in toDial) dialPeerNow(addr)
    }

    /** Populates all pieces locally so this engine acts as a full seeder on [listenPort]. */
    fun seedLocal(meta: TorrentMetainfo, contiguousBytes: ByteArray) {
        attachMetainfo(meta)
        pieceStore?.seedFromContiguousBytes(contiguousBytes)
    }

    fun awaitMetadata(timeoutMs: Long = 30_000L): TorrentMetainfo {
        metainfo?.let { return it }
        val deadline = System.currentTimeMillis() + timeoutMs
        readyLock.withLock {
            while (!closed.get() && metainfo == null) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) throw IllegalStateException("Timed out waiting for torrent metadata ($infoHashHex)")
                readyCond.await(minOf(rem, 250L), TimeUnit.MILLISECONDS)
            }
            return metainfo ?: throw IllegalStateException("Engine closed before metadata ready")
        }
    }

    private fun pickNextBlocks(wire: PeerWire, maxCount: Int): List<BlockRequest> {
        if (closed.get() || paused.get()) return emptyList()
        val meta = metainfo ?: return emptyList()
        val store = pieceStore ?: return emptyList()
        if (store.isComplete()) return emptyList()

        val windowedOnly = !pinnedForDownload && windowedStreamingProvider()
        val activeCursors = cursors.toList()
        if (windowedOnly && activeCursors.isEmpty()) return emptyList()

        val pinnedTargetFile = pinnedFileIndex?.let { idx -> meta.files.getOrNull(idx) }
        val pinnedRange = pinnedTargetFile?.let { meta.filePieceRange(it) }
        if (pinnedRange != null && !pinnedRange.isEmpty() && store.isRangeComplete(pinnedRange)) {
            return emptyList()
        }

        // Optional soft speed cap (and thermal throttling)
        val effectiveSpeedCap = when {
            softSpeedLimitBytesPerSec <= 0L -> 0L
            thermalThrottleFactor < 0.99f -> (softSpeedLimitBytesPerSec * thermalThrottleFactor.coerceIn(0.25f, 1.0f)).toLong().coerceAtLeast(256 * 1024L)
            else -> softSpeedLimitBytesPerSec
        }
        if (effectiveSpeedCap > 0L) {
            val shouldThrottle = if (activeCursors.isNotEmpty()) {
                val minCursor = activeCursors.minByOrNull { it.currentPiece }
                if (minCursor != null) {
                    val aheadPieces = (BUFFER_THROTTLE_MIN_BYTES / meta.pieceLength.coerceAtLeast(1)).coerceAtLeast(4)
                    val checkStart = minCursor.currentPiece.coerceIn(minCursor.fileStartPiece, minCursor.fileEndPiece)
                    val checkEnd = minOf(minCursor.fileEndPiece, checkStart + aheadPieces - 1)
                    val neededAhead = (checkEnd - checkStart + 1).coerceAtLeast(1)
                    store.verifiedCountInRange(checkStart, checkEnd) >= neededAhead
                } else false
            } else {
                thermalThrottleFactor < 0.99f
            }
            if (shouldThrottle) {
                val totalDown = wires.sumOf { it.downloadSpeed() }
                if (totalDown > effectiveSpeedCap) return emptyList()
            }
        }

        val now = System.currentTimeMillis()
        val out = mutableListOf<BlockRequest>()

        synchronized(pieceSchedulerLock) {
            val windowPieces = if (windowedOnly) {
                (WINDOW_BYTES / meta.pieceLength.coerceAtLeast(1)).coerceIn(16, 128)
            } else {
                32
            }

            // Build prioritized piece list: active stream cursors (current + lookahead + first/last)
            val priorityPieces = LinkedHashSet<Int>()
            for (c in activeCursors) {
                val cur = c.currentPiece.coerceIn(c.fileStartPiece, c.fileEndPiece)
                priorityPieces.add(cur)
                priorityPieces.add(c.fileStartPiece)
                priorityPieces.add(c.fileEndPiece)
                val aheadEnd = minOf(c.fileEndPiece, cur + windowPieces)
                for (p in cur..aheadEnd) priorityPieces.add(p)
            }

            // In full-buffer / pinned-download mode, fill remaining missing pieces (scoped to pinned file when set)
            if (!windowedOnly && priorityPieces.size < 64) {
                val needed = 64 - priorityPieces.size
                val extra = if (pinnedRange != null && !pinnedRange.isEmpty()) {
                    priorityPieces.add(pinnedRange.first)
                    priorityPieces.add(pinnedRange.last)
                    store.nextMissingPiecesInRange(pinnedRange, needed)
                } else {
                    store.nextMissingPieces(0, needed)
                }
                for (p in extra) priorityPieces.add(p)
            }

            // Cap concurrent PieceBuffers in RAM so 4-16 MiB HD/4K pieces cannot cause OOM
            val maxBuffers = (MAX_IN_PROGRESS_BYTES / meta.pieceLength.coerceAtLeast(1)).coerceIn(2, 32)
            if (inProgressPieces.size > maxBuffers) {
                val it = inProgressPieces.keys.iterator()
                while (it.hasNext() && inProgressPieces.size > maxBuffers) {
                    val k = it.next()
                    if (k !in priorityPieces) it.remove()
                }
            }

            val urgentPieces = HashSet<Int>()
            for (c in activeCursors) {
                val cur = c.currentPiece.coerceIn(c.fileStartPiece, c.fileEndPiece)
                urgentPieces.add(cur)
                urgentPieces.add((cur + 1).coerceAtMost(c.fileEndPiece))
                urgentPieces.add(c.fileStartPiece)
                urgentPieces.add(c.fileEndPiece)
            }

            for (pieceIdx in priorityPieces) {
                if (out.size >= maxCount) break
                if (!wire.hasPiece(pieceIdx) || store.hasPiece(pieceIdx)) continue
                val existing = inProgressPieces[pieceIdx]
                if (existing == null && inProgressPieces.size >= maxBuffers) continue
                val buf = existing ?: inProgressPieces.computeIfAbsent(pieceIdx) {
                    PieceBuffer(pieceIdx, meta.pieceSize(pieceIdx))
                }
                val retryMs = if (pieceIdx in urgentPieces) URGENT_BLOCK_RETRY_MS else NORMAL_BLOCK_RETRY_MS
                while (out.size < maxCount) {
                    val req = buf.nextMissingBlock(now, retryMs) ?: break
                    out.add(req)
                }
            }
        }
        return out
    }

    private fun prioritizePiece(pieceIdx: Int) {
        dispatchAsync {
            for (w in wires) w.ensureInterestedAndPump()
        }
    }

    /**
     * Opens a streaming [InputStream] covering [startByte]..[endByte] (inclusive) within [file].
     * Automatically prioritizes the file's first/last pieces and sliding sequential window.
     */
    fun openStream(file: TorrentFileEntry, startByte: Long, endByte: Long): InputStream {
        val meta = metainfo ?: throw IllegalStateException("Metadata not ready")
        val store = pieceStore ?: throw IllegalStateException("PieceStore not ready")
        val range = meta.filePieceRange(file)
        val startPiece = if (range.isEmpty()) 0 else ((file.offset + startByte) / meta.pieceLength).toInt().coerceIn(range)
        val cursor = if (range.isEmpty()) null else StreamCursor(range.first, range.last, startPiece).also {
            cursors.add(it)
            prioritizePiece(startPiece)
        }

        return object : InputStream() {
            private var filePos = startByte
            private val limitEnd = endByte
            private var streamClosed = false

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (streamClosed || filePos > limitEnd) return -1
                val remaining = (limitEnd - filePos + 1L).coerceAtMost(len.toLong()).toInt()
                if (remaining <= 0) return -1
                val globalOffset = file.offset + filePos
                val curPiece = (globalOffset / meta.pieceLength).toInt()
                cursor?.currentPiece = curPiece
                val chunk = store.readBlocking(globalOffset, remaining, timeoutMs = 35_000L) { needed ->
                    cursor?.currentPiece = needed
                    prioritizePiece(needed)
                } ?: return -1
                chunk.copyInto(b, off, 0, chunk.size)
                filePos += chunk.size
                return chunk.size
            }

            override fun close() {
                if (!streamClosed) {
                    streamClosed = true
                    cursor?.let { cursors.remove(it) }
                }
            }
        }
    }

    /** Exact parity with server.js `getStatistics(e, idx)`. */
    fun statsJson(fileIdx: Int? = null, guessedFileIdx: Int? = null): JsonObject {
        val meta = metainfo
        val store = pieceStore
        val activeWires = wires.toList()
        val unchoked = activeWires.filter { !it.peerChoking }
        val totalDownSpeed = activeWires.sumOf { it.downloadSpeed() }
        val totalUpSpeed = activeWires.sumOf { it.uploadSpeed() }

        return buildJsonObject {
            put("infoHash", infoHashHex)
            put("name", meta?.name)
            put("peers", activeWires.size)
            put("unchoked", unchoked.size)
            put("queued", (knownPeers.size - activeWires.size).coerceAtLeast(0))
            put("unique", knownPeers.size)
            put("connectionTries", connectionTries.get())
            put("swarmPaused", paused.get())
            put("swarmConnections", activeWires.size)
            put("swarmSize", knownPeers.size)
            if (fileIdx != null) {
                put("wires", JsonNull)
            } else {
                putJsonArray("wires") {
                    for (w in unchoked) {
                        addJsonObject {
                            put("requests", w.inFlight.size)
                            put("address", w.address.toString())
                            put("amInterested", w.amInterested)
                            put("isSeeder", w.isSeeder())
                            put("downSpeed", w.downloadSpeed())
                            put("upSpeed", w.uploadSpeed())
                        }
                    }
                }
            }
            if (meta != null) {
                putJsonArray("files") {
                    for (f in meta.files) {
                        addJsonObject {
                            put("name", f.name)
                            put("path", f.path)
                            put("length", f.length)
                            put("offset", f.offset)
                        }
                    }
                }
            } else {
                put("files", JsonNull)
            }
            put("downloaded", totalDownloaded.get())
            put("uploaded", totalUploaded.get())
            put("downloadSpeed", totalDownSpeed)
            put("uploadSpeed", totalUpSpeed)
            putJsonArray("sources") {
                for (s in discovery.statsList()) {
                    addJsonObject {
                        put("url", s.url)
                        put("numFound", s.numFound.get())
                        put("numFoundUniq", s.numFoundUniq.get())
                        put("numRequests", s.numRequests.get())
                    }
                }
            }
            put("peerSearchRunning", discovery.isRunning)
            if (fileIdx != null && meta != null && store != null && fileIdx in meta.files.indices) {
                val f = meta.files[fileIdx]
                put("streamLen", f.length)
                put("streamName", f.name)
                put("streamProgress", store.streamProgress(f))
            }
            if (guessedFileIdx != null) {
                put("guessedFileIdx", guessedFileIdx)
            }
        }
    }

    fun hasActiveCursors(): Boolean = cursors.isNotEmpty()

    fun resolveFileIndex(requestedIdx: Int?): Int? {
        val meta = metainfo ?: return null
        return when {
            requestedIdx == null || requestedIdx < 0 -> EngineHelpers.guessFileIdx(meta.files).takeIf { it in meta.files.indices }
            requestedIdx in meta.files.indices -> requestedIdx
            else -> null
        }
    }

    fun isFileComplete(fileIdx: Int): Boolean {
        val meta = metainfo ?: return false
        val store = pieceStore ?: return false
        val file = meta.files.getOrNull(fileIdx) ?: return false
        val range = meta.filePieceRange(file)
        return range.isEmpty() || store.isRangeComplete(range)
    }

    fun fileProgress(fileIdx: Int): Pair<Long, Long>? {
        val meta = metainfo ?: return null
        val store = pieceStore ?: return null
        val file = meta.files.getOrNull(fileIdx) ?: return null
        return store.verifiedBytesInFile(file) to file.length
    }

    fun currentDownloadSpeed(): Long = wires.sumOf { it.downloadSpeed() }

    fun unchokedPeerCount(): Int = wires.count { !it.peerChoking }

    fun exportCompletedFile(fileIdx: Int, destFile: File): Boolean {
        val meta = metainfo ?: return false
        val store = pieceStore ?: return false
        val file = meta.files.getOrNull(fileIdx) ?: return false
        return store.exportFileTo(file, destFile)
    }

    fun destroy(deleteCache: Boolean = true) {
        val storeToClose: PieceStore? = readyLock.withLock {
            if (!closed.compareAndSet(false, true)) return
            readyCond.signalAll()
            pieceStore.also { pieceStore = null }
        }
        discovery.stop()
        watchdogFuture?.cancel(true)
        watchdogFuture = null
        watchdogExec.shutdownNow()
        runCatching { listenerSocket?.close() }
        for (w in wires.toList()) w.close()
        wires.clear()
        pendingPeers.clear()
        pendingPeerSet.clear()
        cursors.clear()
        inProgressPieces.clear()
        storeToClose?.close(deleteFiles = deleteCache)
        ioPool.shutdownNow()
    }

    companion object {
        private const val MAX_METADATA_BYTES = 16 * 1024 * 1024
        private const val MAX_IN_PROGRESS_BYTES = 32 * 1024 * 1024
        private const val WINDOW_BYTES = 48 * 1024 * 1024
        private const val BUFFER_THROTTLE_MIN_BYTES = 16 * 1024 * 1024
        private const val HEALTHY_PEER_TARGET = 10
        private const val MAX_CONCURRENT_DIALS = 24
        private const val MAX_PENDING_PEERS = 500
        private const val CHOKED_EVICT_AGE_MS = 12_000L
        private const val URGENT_BLOCK_RETRY_MS = 1_800L
        private const val NORMAL_BLOCK_RETRY_MS = 3_500L
        private val rng = SecureRandom()
        fun generatePeerId(): ByteArray {
            val prefix = "-SA0100-".toByteArray(Charsets.US_ASCII)
            val rest = ByteArray(12)
            rng.nextBytes(rest)
            for (i in rest.indices) {
                val c = (rest[i].toInt() and 0x7F) % 36
                rest[i] = (if (c < 10) '0'.code + c else 'a'.code + c - 10).toByte()
            }
            return prefix + rest
        }
    }
}
