package io.github.stremioauto.server

import java.io.File
import java.io.RandomAccessFile
import java.util.BitSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Contiguous disk-backed piece store for one torrent.
 * Verifies every piece against its SHA-1 hash, supports concurrent blocking streaming reads,
 * and serves piece blocks to remote peers when seeding.
 */
class PieceStore(
    val metainfo: TorrentMetainfo,
    private val cacheDir: File,
) {
    private val lock = ReentrantLock()
    private val pieceAvailable = lock.newCondition()
    private val dir = File(cacheDir, metainfo.infoHashHex).apply { mkdirs() }
    private val dataFile = File(dir, "data.bin")
    private val raf = RandomAccessFile(dataFile, "rw")
    private val verified = BitSet(metainfo.pieceCount)
    @Volatile private var closed = false

    init {
        try {
            if (metainfo.totalLength > 0L) {
                raf.setLength(metainfo.totalLength)
            }
        } catch (t: Throwable) {
            runCatching { raf.close() }
            throw t
        }
    }

    fun hasPiece(index: Int): Boolean = lock.withLock {
        index in 0 until metainfo.pieceCount && verified.get(index)
    }

    fun isComplete(): Boolean = lock.withLock {
        verified.cardinality() >= metainfo.pieceCount
    }

    fun verifiedCount(): Int = lock.withLock { verified.cardinality() }

    /** Returns up to [maxCount] missing piece indices >= [startFrom] in a single lock acquisition. */
    fun nextMissingPieces(startFrom: Int, maxCount: Int): List<Int> = lock.withLock {
        if (closed || maxCount <= 0) return emptyList()
        val out = ArrayList<Int>(minOf(maxCount, 64))
        var p = verified.nextClearBit(startFrom.coerceAtLeast(0))
        while (p < metainfo.pieceCount && out.size < maxCount) {
            out.add(p)
            p = verified.nextClearBit(p + 1)
        }
        out
    }

    /** Counts verified pieces within [startPiece]..[endPieceInclusive] in a single lock acquisition. */
    fun verifiedCountInRange(startPiece: Int, endPieceInclusive: Int): Int = lock.withLock {
        if (closed || metainfo.pieceCount <= 0) return 0
        val s = startPiece.coerceIn(0, metainfo.pieceCount - 1)
        val e = endPieceInclusive.coerceIn(s, metainfo.pieceCount - 1)
        var count = 0
        var p = verified.nextSetBit(s)
        while (p >= 0 && p <= e) {
            count++
            p = verified.nextSetBit(p + 1)
        }
        count
    }

    fun bitfieldBytes(): ByteArray = lock.withLock {
        val byteLen = (metainfo.pieceCount + 7) / 8
        val out = ByteArray(byteLen)
        for (i in 0 until metainfo.pieceCount) {
            if (verified.get(i)) {
                out[i / 8] = (out[i / 8].toInt() or (1 shl (7 - (i % 8)))).toByte()
            }
        }
        out
    }

    /** Exact parity with server.js getStatistics streamProgress. */
    fun streamProgress(file: TorrentFileEntry): Double {
        if (file.length <= 0L) return 1.0
        val range = metainfo.filePieceRange(file)
        if (range.isEmpty()) return 1.0
        val available = lock.withLock {
            var count = 0
            for (p in range) if (verified.get(p)) count++
            count
        }
        val filePieces = kotlin.math.ceil(file.length.toDouble() / metainfo.pieceLength.toDouble()).toInt().coerceAtLeast(1)
        return (available.toDouble() / filePieces.toDouble()).coerceIn(0.0, 1.0)
    }

    fun putPiece(index: Int, data: ByteArray): Boolean {
        if (index !in 0 until metainfo.pieceCount) return false
        val expectedLen = metainfo.pieceSize(index)
        if (data.size != expectedLen) return false
        val actualHash = TorrentMetainfo.sha1(data)
        if (!actualHash.contentEquals(metainfo.pieceHashes[index])) return false

        lock.withLock {
            if (closed) return false
            if (!verified.get(index)) {
                raf.seek(index.toLong() * metainfo.pieceLength.toLong())
                raf.write(data)
                verified.set(index)
            }
            pieceAvailable.signalAll()
        }
        return true
    }

    /** Seeds all pieces from contiguous backing bytes (concatenation of torrent files). */
    fun seedFromContiguousBytes(allBytes: ByteArray) {
        require(allBytes.size.toLong() == metainfo.totalLength) {
            "Expected ${metainfo.totalLength} bytes, got ${allBytes.size}"
        }
        lock.withLock {
            if (closed) return
            raf.seek(0L)
            raf.write(allBytes)
            for (i in 0 until metainfo.pieceCount) {
                val start = i * metainfo.pieceLength
                val len = metainfo.pieceSize(i)
                val hash = TorrentMetainfo.sha1(allBytes.copyOfRange(start, start + len))
                require(hash.contentEquals(metainfo.pieceHashes[i])) {
                    "Seed data hash mismatch at piece $i"
                }
                verified.set(i)
            }
            pieceAvailable.signalAll()
        }
    }

    fun readBlock(pieceIndex: Int, begin: Int, length: Int): ByteArray? = lock.withLock {
        if (closed || pieceIndex !in 0 until metainfo.pieceCount || !verified.get(pieceIndex)) return null
        val pSize = metainfo.pieceSize(pieceIndex)
        if (begin < 0 || length <= 0 || length > MAX_BLOCK_REQUEST_BYTES || begin > pSize || length > pSize - begin) {
            return null
        }
        val buf = ByteArray(length)
        raf.seek(pieceIndex.toLong() * metainfo.pieceLength.toLong() + begin.toLong())
        raf.readFully(buf)
        buf
    }

    /**
     * Reads up to [maxLen] bytes starting at [globalOffset], waiting up to [timeoutMs]
     * for the piece containing [globalOffset] to become verified.
     */
    fun readBlocking(
        globalOffset: Long,
        maxLen: Int,
        timeoutMs: Long,
        onNeedPiece: (Int) -> Unit,
    ): ByteArray? {
        if (globalOffset < 0L || globalOffset >= metainfo.totalLength || maxLen <= 0) return null
        val pieceIdx = (globalOffset / metainfo.pieceLength).toInt()
        if (pieceIdx !in 0 until metainfo.pieceCount) return null
        val offsetInPiece = (globalOffset % metainfo.pieceLength).toInt()
        val pieceLen = metainfo.pieceSize(pieceIdx)
        val toRead = minOf(maxLen, pieceLen - offsetInPiece)
        if (toRead <= 0) return null

        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            lock.withLock {
                if (closed) return null
                if (verified.get(pieceIdx)) {
                    val buf = ByteArray(toRead)
                    raf.seek(globalOffset)
                    raf.readFully(buf)
                    return buf
                }
            }
            onNeedPiece(pieceIdx)
            lock.withLock {
                if (closed) return null
                if (verified.get(pieceIdx)) {
                    val buf = ByteArray(toRead)
                    raf.seek(globalOffset)
                    raf.readFully(buf)
                    return buf
                }
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return null
                pieceAvailable.await(minOf(remaining, 250L), TimeUnit.MILLISECONDS)
            }
        }
    }

    fun close(deleteFiles: Boolean) {
        lock.withLock {
            if (closed) return
            closed = true
            runCatching { raf.close() }
            pieceAvailable.signalAll()
        }
        if (deleteFiles) {
            runCatching { dir.deleteRecursively() }
        }
    }

    companion object {
        const val MAX_BLOCK_REQUEST_BYTES = 128 * 1024
    }
}
