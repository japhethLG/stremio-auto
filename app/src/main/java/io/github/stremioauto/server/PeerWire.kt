package io.github.stremioauto.server

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class BlockRequest(val pieceIndex: Int, val begin: Int, val length: Int)

/**
 * Single BitTorrent TCP peer connection implementing BEP-3, BEP-10 (Extension Protocol),
 * and BEP-9 (ut_metadata) for both leeching and seeding.
 */
class PeerWire(
    val address: PeerAddress,
    private val infoHashBytes: ByteArray,
    private val localPeerId: ByteArray,
    private val callbacks: Callbacks,
    private val inboundSocket: Socket? = null,
    private val handshakeTimeoutMs: Int = 10_000,
    private val allowSeeding: Boolean = true,
) {
    interface Callbacks {
        fun getRawInfoBytes(): ByteArray?
        fun getBitfieldBytes(): ByteArray?
        fun getPieceCount(): Int
        fun onMetadataSizeKnown(totalSize: Int)
        fun onMetadataPieceReceived(pieceIndex: Int, totalSize: Int, data: ByteArray)
        fun readBlockForPeer(pieceIndex: Int, begin: Int, length: Int): ByteArray?
        fun nextBlocksToRequest(wire: PeerWire, maxCount: Int): List<BlockRequest>
        fun onBlockReceived(wire: PeerWire, pieceIndex: Int, begin: Int, data: ByteArray)
        fun onWireReady(wire: PeerWire)
        fun onWireClosed(wire: PeerWire)
        fun onPexPeersReceived(peers: List<PeerAddress>) {}
    }

    private val writeLock = Any()
    private val socketLock = Any()
    private val speedLock = Any()
    private val closed = AtomicBoolean(false)
    @Volatile private var socket: Socket? = inboundSocket
    @Volatile private var out: DataOutputStream? = null

    val createdAtMs: Long = System.currentTimeMillis()
    @Volatile var handshakeCompleted: Boolean = false
        private set
    @Volatile var connectedAtMs: Long = 0L
        private set
    @Volatile var lastBlockAtMs: Long = 0L
        private set

    @Volatile var peerChoking: Boolean = true
        private set
    @Volatile var amChoking: Boolean = true
        private set
    @Volatile var amInterested: Boolean = false
        private set
    @Volatile var peerInterested: Boolean = false
        private set
    @Volatile var remoteSupportsExt: Boolean = false
        private set
    @Volatile var remoteUtMetadataId: Int = 0
        private set
    @Volatile var remoteUtPexId: Int = 0
        private set
    @Volatile var remoteMetadataSize: Int = 0
        private set

    private val peerPieces = BitSet()
    val inFlight = ConcurrentHashMap<BlockRequest, Long>()
    private val metadataRequested = ConcurrentHashMap.newKeySet<Int>()
    @Volatile private var lastMetaRequestAtMs: Long = 0L

    private val downloadedBytes = AtomicLong(0L)
    private val uploadedBytes = AtomicLong(0L)
    private val downBucketSec = LongArray(SPEED_WINDOW_BUCKETS)
    private val downBucketBytes = LongArray(SPEED_WINDOW_BUCKETS)
    private val upBucketSec = LongArray(SPEED_WINDOW_BUCKETS)
    private val upBucketBytes = LongArray(SPEED_WINDOW_BUCKETS)

    val downloaded: Long get() = downloadedBytes.get()
    val uploaded: Long get() = uploadedBytes.get()
    val isClosed: Boolean get() = closed.get()

    private fun recordSpeedBytes(bucketSec: LongArray, bucketBytes: LongArray, bytes: Long) {
        val sec = System.currentTimeMillis() / 1000L
        val slot = (sec % SPEED_WINDOW_BUCKETS).toInt()
        synchronized(speedLock) {
            if (bucketSec[slot] != sec) {
                bucketSec[slot] = sec
                bucketBytes[slot] = bytes
            } else {
                bucketBytes[slot] += bytes
            }
        }
    }

    private fun computeRollingSpeed(bucketSec: LongArray, bucketBytes: LongArray): Long {
        val nowSec = System.currentTimeMillis() / 1000L
        var total = 0L
        var activeSpan = 1L
        synchronized(speedLock) {
            var oldest = nowSec
            for (i in 0 until SPEED_WINDOW_BUCKETS) {
                val s = bucketSec[i]
                if (s > 0L && nowSec - s in 0L until SPEED_WINDOW_SEC) {
                    total += bucketBytes[i]
                    if (s < oldest) oldest = s
                }
            }
            activeSpan = (nowSec - oldest + 1L).coerceIn(1L, SPEED_WINDOW_SEC)
        }
        return total / activeSpan
    }

    fun downloadSpeed(): Long = computeRollingSpeed(downBucketSec, downBucketBytes)

    fun uploadSpeed(): Long = computeRollingSpeed(upBucketSec, upBucketBytes)

    fun hasPiece(index: Int): Boolean = synchronized(peerPieces) { peerPieces.get(index) }

    fun isSeeder(): Boolean {
        val total = callbacks.getPieceCount()
        if (total <= 0) return false
        return synchronized(peerPieces) { peerPieces.cardinality() >= total }
    }

    fun runLoop() {
        var activeSocket: Socket? = null
        try {
            val s = synchronized(socketLock) {
                if (closed.get()) {
                    runCatching { inboundSocket?.close() }
                    return
                }
                val created = inboundSocket ?: Socket()
                socket = created
                created
            }
            activeSocket = s
            if (inboundSocket == null) {
                val connectTimeout = minOf(handshakeTimeoutMs, MAX_CONNECT_TIMEOUT_MS).coerceAtLeast(1_000)
                s.connect(InetSocketAddress(address.host, address.port), connectTimeout)
            }
            if (closed.get()) return
            s.tcpNoDelay = true
            s.soTimeout = handshakeTimeoutMs

            val input = DataInputStream(BufferedInputStream(s.getInputStream(), 65536))
            val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 65536))
            out = output

            if (inboundSocket != null) {
                if (!readHandshake(input)) return
                sendHandshake(output)
            } else {
                sendHandshake(output)
                if (!readHandshake(input)) return
            }

            handshakeCompleted = true
            connectedAtMs = System.currentTimeMillis()
            s.soTimeout = 60_000
            if (remoteSupportsExt) {
                sendExtendedHandshake()
            }
            sendInitialBitfieldAndUnchoke()
            callbacks.onWireReady(this)

            var idleTimeouts = 0
            while (!closed.get()) {
                val len = try {
                    input.readInt().also { idleTimeouts = 0 }
                } catch (_: SocketTimeoutException) {
                    idleTimeouts++
                    if (idleTimeouts >= 3) break
                    sendKeepAlive()
                    continue
                }
                if (len == 0) continue // keep-alive
                if (len < 0 || len > 4 * 1024 * 1024) break
                val msgId = input.readUnsignedByte()
                val payloadLen = len - 1
                val payload = ByteArray(payloadLen)
                if (payloadLen > 0) input.readFully(payload)
                handleMessage(msgId, payload)
            }
        } catch (_: Throwable) {
            // Peer disconnected or timed out
        } finally {
            runCatching { activeSocket?.close() }
            close()
        }
    }

    private fun sendKeepAlive() {
        val output = out ?: return
        synchronized(writeLock) {
            if (closed.get()) return
            output.writeInt(0)
            output.flush()
        }
    }

    private fun sendHandshake(output: DataOutputStream) {
        val buf = ByteArray(68)
        buf[0] = 19
        PROTOCOL_BYTES.copyInto(buf, 1)
        buf[25] = 0x10 // BEP-10 Extension Protocol bit
        infoHashBytes.copyInto(buf, 28)
        localPeerId.copyInto(buf, 48)
        synchronized(writeLock) {
            output.write(buf)
            output.flush()
        }
    }

    private fun readHandshake(input: DataInputStream): Boolean {
        val pstrlen = input.readUnsignedByte()
        if (pstrlen != 19) return false
        val pstr = ByteArray(19)
        input.readFully(pstr)
        if (!pstr.contentEquals(PROTOCOL_BYTES)) return false
        val reserved = ByteArray(8)
        input.readFully(reserved)
        val remoteHash = ByteArray(20)
        input.readFully(remoteHash)
        val remotePeerId = ByteArray(20)
        input.readFully(remotePeerId)
        if (!remoteHash.contentEquals(infoHashBytes)) return false
        if (remotePeerId.contentEquals(localPeerId)) return false // self-connection
        remoteSupportsExt = (reserved[5].toInt() and 0x10) != 0
        return true
    }

    private fun sendExtendedHandshake() {
        val map = LinkedHashMap<String, BValue>()
        map["m"] = Bencode.dictOf(
            "ut_metadata" to Bencode.int(LOCAL_UT_METADATA_ID),
            "ut_pex" to Bencode.int(LOCAL_UT_PEX_ID),
        )
        callbacks.getRawInfoBytes()?.let { raw ->
            map["metadata_size"] = Bencode.int(raw.size)
        }
        val payload = Bencode.encode(BValue.BDict(map))
        sendExtended(0, payload)
    }

    /** Sends a BEP-11 ut_pex message advertising compact IPv4 [added] peers to this remote peer. */
    fun sendPexPeers(added: List<PeerAddress>) {
        if (closed.get() || remoteUtPexId <= 0 || added.isEmpty()) return
        val compact = ByteArrayOutputStream(added.size * 6)
        for (p in added) {
            if (p.port !in 1..65535) continue
            val parts = p.host.split('.')
            if (parts.size != 4) continue
            val octets = parts.mapNotNull { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it !in 0..255 }) continue
            for (o in octets) compact.write(o)
            compact.write((p.port ushr 8) and 0xFF)
            compact.write(p.port and 0xFF)
        }
        val bytes = compact.toByteArray()
        if (bytes.isEmpty()) return
        val payload = Bencode.encode(Bencode.dictOf("added" to BValue.BBytes(bytes)))
        runCatching { sendExtended(remoteUtPexId, payload) }
    }

    private fun sendInitialBitfieldAndUnchoke() {
        val bf = callbacks.getBitfieldBytes()
        if (bf != null && bf.any { it.toInt() != 0 }) {
            sendMessage(MSG_BITFIELD, bf)
        }
        if (allowSeeding) {
            amChoking = false
            sendMessage(MSG_UNCHOKE, EMPTY)
        }
    }

    private fun handleMessage(msgId: Int, payload: ByteArray) {
        when (msgId) {
            MSG_CHOKE -> {
                peerChoking = true
                inFlight.clear()
            }
            MSG_UNCHOKE -> {
                peerChoking = false
                pumpRequests()
            }
            MSG_INTERESTED -> {
                peerInterested = true
                if (allowSeeding && amChoking) {
                    amChoking = false
                    sendMessage(MSG_UNCHOKE, EMPTY)
                }
            }
            MSG_NOT_INTERESTED -> {
                peerInterested = false
            }
            MSG_HAVE -> {
                if (payload.size >= 4) {
                    val idx = readInt(payload, 0)
                    val pieceCount = callbacks.getPieceCount()
                    val maxAllowed = if (pieceCount > 0) pieceCount else MAX_PIECES
                    if (idx in 0 until maxAllowed) {
                        synchronized(peerPieces) { peerPieces.set(idx) }
                        ensureInterestedAndPump()
                    }
                }
            }
            MSG_BITFIELD -> {
                val maxBytes = (MAX_PIECES + 7) / 8
                if (payload.size <= maxBytes) {
                    val pieceCount = callbacks.getPieceCount()
                    val maxBits = if (pieceCount > 0) pieceCount else MAX_PIECES
                    synchronized(peerPieces) {
                        for (byteIdx in payload.indices) {
                            val b = payload[byteIdx].toInt() and 0xFF
                            for (bit in 0 until 8) {
                                val pieceIdx = byteIdx * 8 + bit
                                if (pieceIdx >= maxBits) break
                                if ((b and (1 shl (7 - bit))) != 0) {
                                    peerPieces.set(pieceIdx)
                                }
                            }
                        }
                    }
                    ensureInterestedAndPump()
                }
            }
            MSG_REQUEST -> {
                if (allowSeeding && payload.size >= 12 && !amChoking) {
                    val idx = readInt(payload, 0)
                    val begin = readInt(payload, 4)
                    val length = readInt(payload, 8)
                    if (begin >= 0 && length in 1..MAX_BLOCK_REQUEST_BYTES) {
                        val block = callbacks.readBlockForPeer(idx, begin, length)
                        if (block != null) {
                            val msg = ByteArray(8 + block.size)
                            writeInt(msg, 0, idx)
                            writeInt(msg, 4, begin)
                            block.copyInto(msg, 8)
                            sendMessage(MSG_PIECE, msg)
                            uploadedBytes.addAndGet(block.size.toLong())
                            recordSpeedBytes(upBucketSec, upBucketBytes, block.size.toLong())
                        }
                    }
                }
            }
            MSG_PIECE -> {
                if (payload.size > 8) {
                    val idx = readInt(payload, 0)
                    val begin = readInt(payload, 4)
                    val block = payload.copyOfRange(8, payload.size)
                    inFlight.remove(BlockRequest(idx, begin, block.size))
                    lastBlockAtMs = System.currentTimeMillis()
                    downloadedBytes.addAndGet(block.size.toLong())
                    recordSpeedBytes(downBucketSec, downBucketBytes, block.size.toLong())
                    callbacks.onBlockReceived(this, idx, begin, block)
                    pumpRequests()
                }
            }
            MSG_EXTENDED -> {
                if (payload.isNotEmpty()) {
                    val extId = payload[0].toInt() and 0xFF
                    val body = payload.copyOfRange(1, payload.size)
                    handleExtended(extId, body)
                }
            }
        }
    }

    private fun handleExtended(extId: Int, body: ByteArray) {
        if (extId == 0) {
            val dict = runCatching { Bencode.decode(body) as? BValue.BDict }.getOrNull() ?: return
            val m = dict.getDict("m")
            remoteUtMetadataId = m?.getLong("ut_metadata")?.toInt() ?: 0
            remoteUtPexId = m?.getLong("ut_pex")?.toInt() ?: 0
            remoteMetadataSize = dict.getLong("metadata_size")?.toInt() ?: 0
            if (remoteMetadataSize > 0) {
                callbacks.onMetadataSizeKnown(remoteMetadataSize)
                if (callbacks.getRawInfoBytes() == null && remoteUtMetadataId > 0) {
                    requestMissingMetadata()
                }
            }
            return
        }
        if (extId == LOCAL_UT_PEX_ID) {
            val dict = runCatching { Bencode.decode(body) as? BValue.BDict }.getOrNull() ?: return
            val added = dict.getBytes("added") ?: return
            val peers = PeerDiscovery.parseCompactPeers(added)
            if (peers.isNotEmpty()) {
                callbacks.onPexPeersReceived(peers)
            }
            return
        }
        if (extId == LOCAL_UT_METADATA_ID) {
            val decoded = runCatching { Bencode.decodeDetailed(body, 0) }.getOrNull() ?: return
            val dict = decoded.value as? BValue.BDict ?: return
            val msgType = dict.getLong("msg_type")?.toInt() ?: return
            val piece = dict.getLong("piece")?.toInt() ?: return
            when (msgType) {
                0 -> { // request from remote peer
                    if (remoteUtMetadataId <= 0) return
                    val raw = callbacks.getRawInfoBytes()
                    if (raw == null) {
                        val reject = Bencode.encode(Bencode.dictOf("msg_type" to Bencode.int(2), "piece" to Bencode.int(piece)))
                        sendExtended(remoteUtMetadataId, reject)
                        return
                    }
                    val startLong = piece.toLong() * METADATA_PIECE_SIZE.toLong()
                    if (startLong < 0L || startLong >= raw.size.toLong()) {
                        val reject = Bencode.encode(Bencode.dictOf("msg_type" to Bencode.int(2), "piece" to Bencode.int(piece)))
                        sendExtended(remoteUtMetadataId, reject)
                        return
                    }
                    val start = startLong.toInt()
                    val end = minOf(start + METADATA_PIECE_SIZE, raw.size)
                    val header = Bencode.encode(
                        Bencode.dictOf(
                            "msg_type" to Bencode.int(1),
                            "piece" to Bencode.int(piece),
                            "total_size" to Bencode.int(raw.size),
                        ),
                    )
                    val full = ByteArrayOutputStream(header.size + (end - start))
                    full.write(header)
                    full.write(raw, start, end - start)
                    sendExtended(remoteUtMetadataId, full.toByteArray())
                }
                1 -> { // data from remote peer
                    val totalSize = dict.getLong("total_size")?.toInt() ?: remoteMetadataSize
                    if (totalSize > 0 && decoded.consumedBytes < body.size) {
                        val slice = body.copyOfRange(decoded.consumedBytes, body.size)
                        callbacks.onMetadataPieceReceived(piece, totalSize, slice)
                    }
                }
            }
        }
    }

    fun resetMetadataRequests() {
        metadataRequested.clear()
    }

    fun requestMissingMetadata() {
        if (remoteUtMetadataId <= 0 || remoteMetadataSize <= 0 || callbacks.getRawInfoBytes() != null) return
        val now = System.currentTimeMillis()
        if (metadataRequested.isNotEmpty() && now - lastMetaRequestAtMs > 5_000L) {
            metadataRequested.clear()
        }
        val totalPieces = (remoteMetadataSize + METADATA_PIECE_SIZE - 1) / METADATA_PIECE_SIZE
        var sentAny = false
        for (i in 0 until totalPieces) {
            if (metadataRequested.add(i)) {
                val req = Bencode.encode(Bencode.dictOf("msg_type" to Bencode.int(0), "piece" to Bencode.int(i)))
                sendExtended(remoteUtMetadataId, req)
                sentAny = true
            }
        }
        if (sentAny) lastMetaRequestAtMs = now
    }

    fun notifyMetainfoAvailable() {
        if (remoteSupportsExt && !closed.get()) {
            runCatching { sendExtendedHandshake() }
        }
        ensureInterestedAndPump()
    }

    fun sendHave(pieceIndex: Int) {
        if (closed.get()) return
        val buf = ByteArray(4)
        writeInt(buf, 0, pieceIndex)
        runCatching { sendMessage(MSG_HAVE, buf) }
    }

    fun ensureInterestedAndPump() {
        if (closed.get()) return
        if (callbacks.getPieceCount() <= 0) return
        if (!amInterested) {
            amInterested = true
            runCatching { sendMessage(MSG_INTERESTED, EMPTY) }
        }
        if (!peerChoking) {
            pumpRequests()
        }
    }

    fun pumpRequests() {
        if (closed.get() || peerChoking || callbacks.getPieceCount() <= 0) return
        // Prune stale in-flight requests (> 4s)
        val now = System.currentTimeMillis()
        for ((req, ts) in inFlight.entries) {
            if (now - ts > 4000L) inFlight.remove(req)
        }
        val capacity = MAX_PIPELINE - inFlight.size
        if (capacity <= 0) return
        val toRequest = callbacks.nextBlocksToRequest(this, capacity)
        if (toRequest.isEmpty()) return
        for (req in toRequest) {
            inFlight[req] = now
            val buf = ByteArray(12)
            writeInt(buf, 0, req.pieceIndex)
            writeInt(buf, 4, req.begin)
            writeInt(buf, 8, req.length)
            runCatching { sendMessage(MSG_REQUEST, buf) }
        }
    }

    private fun sendExtended(extId: Int, data: ByteArray) {
        val payload = ByteArray(1 + data.size)
        payload[0] = extId.toByte()
        data.copyInto(payload, 1)
        sendMessage(MSG_EXTENDED, payload)
    }

    private fun sendMessage(msgId: Int, payload: ByteArray) {
        val output = out ?: return
        synchronized(writeLock) {
            if (closed.get()) return
            output.writeInt(1 + payload.size)
            output.writeByte(msgId)
            if (payload.isNotEmpty()) output.write(payload)
            output.flush()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        inFlight.clear()
        val s = synchronized(socketLock) { socket }
        runCatching { s?.close() }
        callbacks.onWireClosed(this)
    }

    companion object {
        private val PROTOCOL_BYTES = "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
        private val EMPTY = ByteArray(0)
        private const val LOCAL_UT_METADATA_ID = 1
        private const val LOCAL_UT_PEX_ID = 2
        private const val MAX_CONNECT_TIMEOUT_MS = 4_000
        private const val SPEED_WINDOW_SEC = 4L
        private const val SPEED_WINDOW_BUCKETS = 5
        const val METADATA_PIECE_SIZE = 16384
        const val BLOCK_SIZE = 16384
        const val MAX_BLOCK_REQUEST_BYTES = PieceStore.MAX_BLOCK_REQUEST_BYTES
        private const val MAX_PIECES = 262_144
        private const val MAX_PIPELINE = 48

        private const val MSG_CHOKE = 0
        private const val MSG_UNCHOKE = 1
        private const val MSG_INTERESTED = 2
        private const val MSG_NOT_INTERESTED = 3
        private const val MSG_HAVE = 4
        private const val MSG_BITFIELD = 5
        private const val MSG_REQUEST = 6
        private const val MSG_PIECE = 7
        private const val MSG_EXTENDED = 20

        private fun readInt(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

        private fun writeInt(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 24).toByte()
            b[off + 1] = (v ushr 16).toByte()
            b[off + 2] = (v ushr 8).toByte()
            b[off + 3] = v.toByte()
        }
    }
}
