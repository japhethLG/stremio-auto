package io.github.stremioauto.server

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.BitSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Disk-backed piece store for one torrent.
 *
 * Supports two backing modes:
 * - Full-torrent mode (`targetFileIndex == null`): contiguous `data.bin` across all files.
 * - File-scoped mode (`targetFileIndex != null`): `media.part` sized strictly to the selected
 *   [TorrentFileEntry] so downloading one episode from a multi-file season pack uses only that
 *   episode's disk space.
 *
 * Uses positional [FileChannel] reads/writes outside the state lock so disk writes never stall
 * concurrent playback reads or piece scheduling, and persists `state.bitfield` + `info.bencode`
 * for lossless resumption across restarts.
 */
class PieceStore(
    val metainfo: TorrentMetainfo,
    private val cacheDir: File,
    val targetFileIndex: Int? = null,
    customDir: File? = null,
) {
    private val lock = ReentrantLock()
    private val pieceAvailable = lock.newCondition()
    private val persistLock = Any()

    val dir: File = (customDir ?: File(cacheDir, metainfo.infoHashHex)).apply { mkdirs() }
    val targetFile: TorrentFileEntry? = targetFileIndex?.let { idx ->
        metainfo.files.getOrNull(idx)
    }

    val backingFile: File = if (targetFile != null) File(dir, "media.part") else File(dir, "data.bin")
    private val bitfieldFile = File(dir, STATE_BITFIELD_FILE)
    private val raf = RandomAccessFile(backingFile, "rw")
    private val channel: FileChannel = raf.channel
    private val verified = BitSet(metainfo.pieceCount)
    @Volatile private var closed = false
    @Volatile private var unpersistedCount = 0
    @Volatile private var lastPersistMs = System.currentTimeMillis()

    init {
        try {
            val expectedLen = targetFile?.length ?: metainfo.totalLength
            if (expectedLen > 0L && raf.length() != expectedLen) {
                raf.setLength(expectedLen)
            }
            loadBitfieldIfPresent()
        } catch (t: Throwable) {
            runCatching { raf.close() }
            throw t
        }
    }

    private fun loadBitfieldIfPresent() {
        if (!bitfieldFile.isFile) return
        val expectedBytes = (metainfo.pieceCount + 7) / 8
        val raw = runCatching { bitfieldFile.readBytes() }.getOrNull() ?: return
        if (raw.size != expectedBytes) return
        for (i in 0 until metainfo.pieceCount) {
            val b = raw[i / 8].toInt() and 0xFF
            if ((b and (1 shl (7 - (i % 8)))) != 0) {
                verified.set(i)
            }
        }
    }

    fun hasPiece(index: Int): Boolean = lock.withLock {
        index in 0 until metainfo.pieceCount && verified.get(index)
    }

    fun isComplete(): Boolean = lock.withLock {
        val tf = targetFile
        if (tf != null) {
            val r = metainfo.filePieceRange(tf)
            if (r.isEmpty()) true else isRangeCompleteLocked(r)
        } else {
            verified.cardinality() >= metainfo.pieceCount
        }
    }

    fun isRangeComplete(range: IntRange): Boolean = lock.withLock {
        if (range.isEmpty()) return true
        isRangeCompleteLocked(range)
    }

    private fun isRangeCompleteLocked(range: IntRange): Boolean {
        val firstMissing = verified.nextClearBit(range.first.coerceAtLeast(0))
        return firstMissing > range.last || firstMissing >= metainfo.pieceCount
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

    /** Returns up to [maxCount] missing piece indices within [range] in a single lock acquisition. */
    fun nextMissingPiecesInRange(range: IntRange, maxCount: Int): List<Int> = lock.withLock {
        if (closed || maxCount <= 0 || range.isEmpty()) return emptyList()
        val start = range.first.coerceIn(0, metainfo.pieceCount)
        val end = range.last.coerceAtMost(metainfo.pieceCount - 1)
        if (start > end) return emptyList()
        val out = ArrayList<Int>(minOf(maxCount, 64))
        var p = verified.nextClearBit(start)
        while (p <= end && out.size < maxCount) {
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
        bitfieldBytesLocked()
    }

    private fun bitfieldBytesLocked(): ByteArray {
        val byteLen = (metainfo.pieceCount + 7) / 8
        val out = ByteArray(byteLen)
        for (i in 0 until metainfo.pieceCount) {
            if (verified.get(i)) {
                out[i / 8] = (out[i / 8].toInt() or (1 shl (7 - (i % 8)))).toByte()
            }
        }
        return out
    }

    fun saveBitfieldNow() {
        val bytes = lock.withLock {
            if (closed) return
            bitfieldBytesLocked()
        }
        synchronized(persistLock) {
            runCatching {
                val tmp = File(dir, "$STATE_BITFIELD_FILE.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(bitfieldFile)) {
                    bitfieldFile.writeBytes(bytes)
                    tmp.delete()
                }
            }
            unpersistedCount = 0
            lastPersistMs = System.currentTimeMillis()
        }
    }

    fun saveMetainfo(rawInfoBytes: ByteArray) {
        synchronized(persistLock) {
            runCatching {
                val dest = File(dir, INFO_BENCODE_FILE)
                if (dest.isFile && dest.length() == rawInfoBytes.size.toLong()) return
                val tmp = File(dir, "$INFO_BENCODE_FILE.tmp")
                tmp.writeBytes(rawInfoBytes)
                if (!tmp.renameTo(dest)) {
                    dest.writeBytes(rawInfoBytes)
                    tmp.delete()
                }
            }
        }
    }

    /** Exact parity with server.js getStatistics streamProgress. */
    fun streamProgress(file: TorrentFileEntry): Double {
        if (file.length <= 0L) return 1.0
        val range = metainfo.filePieceRange(file)
        if (range.isEmpty()) return 1.0
        val available = verifiedCountInRange(range.first, range.last)
        val filePieces = kotlin.math.ceil(file.length.toDouble() / metainfo.pieceLength.toDouble()).toInt().coerceAtLeast(1)
        return (available.toDouble() / filePieces.toDouble()).coerceIn(0.0, 1.0)
    }

    /** Exact verified byte count belonging to [file]. */
    fun verifiedBytesInFile(file: TorrentFileEntry): Long {
        if (file.length <= 0L) return 0L
        val range = metainfo.filePieceRange(file)
        if (range.isEmpty()) return 0L
        val fileStart = file.offset
        val fileEnd = file.offset + file.length
        var total = 0L
        lock.withLock {
            var p = verified.nextSetBit(range.first)
            while (p >= 0 && p <= range.last) {
                val pStart = p.toLong() * metainfo.pieceLength.toLong()
                val pEnd = pStart + metainfo.pieceSize(p).toLong()
                val overlapStart = maxOf(fileStart, pStart)
                val overlapEnd = minOf(fileEnd, pEnd)
                if (overlapEnd > overlapStart) {
                    total += (overlapEnd - overlapStart)
                }
                p = verified.nextSetBit(p + 1)
            }
        }
        return total.coerceAtMost(file.length)
    }

    fun putPiece(index: Int, data: ByteArray): Boolean {
        if (closed || index !in 0 until metainfo.pieceCount) return false
        val expectedLen = metainfo.pieceSize(index)
        if (data.size != expectedLen) return false
        if (hasPiece(index)) return true
        val actualHash = TorrentMetainfo.sha1(data)
        if (!actualHash.contentEquals(metainfo.pieceHashes[index])) return false

        val pieceGlobalStart = index.toLong() * metainfo.pieceLength.toLong()
        val tf = targetFile
        try {
            if (tf != null) {
                val fileStart = tf.offset
                val fileEnd = tf.offset + tf.length
                val pieceGlobalEnd = pieceGlobalStart + data.size.toLong()
                val overlapStart = maxOf(fileStart, pieceGlobalStart)
                val overlapEnd = minOf(fileEnd, pieceGlobalEnd)
                if (overlapEnd > overlapStart) {
                    val dataOff = (overlapStart - pieceGlobalStart).toInt()
                    val len = (overlapEnd - overlapStart).toInt()
                    writeAllAt(overlapStart - fileStart, data, dataOff, len)
                }
            } else {
                writeAllAt(pieceGlobalStart, data, 0, data.size)
            }
        } catch (_: Throwable) {
            return false
        }

        var newlyVerified = false
        lock.withLock {
            if (closed) return false
            if (!verified.get(index)) {
                verified.set(index)
                newlyVerified = true
            }
            pieceAvailable.signalAll()
        }
        if (newlyVerified) {
            val count = ++unpersistedCount
            val now = System.currentTimeMillis()
            if (count >= PERSIST_PIECE_INTERVAL || now - lastPersistMs >= PERSIST_TIME_MS || isComplete()) {
                saveBitfieldNow()
            }
        }
        return true
    }

    /** Seeds all pieces from contiguous backing bytes (concatenation of torrent files). */
    fun seedFromContiguousBytes(allBytes: ByteArray) {
        require(targetFile == null) { "seedFromContiguousBytes is only supported in full-torrent mode" }
        require(allBytes.size.toLong() == metainfo.totalLength) {
            "Expected ${metainfo.totalLength} bytes, got ${allBytes.size}"
        }
        if (closed) return
        writeAllAt(0L, allBytes, 0, allBytes.size)
        lock.withLock {
            if (closed) return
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

    fun readBlock(pieceIndex: Int, begin: Int, length: Int): ByteArray? {
        if (targetFile != null) return null
        val ok = lock.withLock {
            !closed && pieceIndex in 0 until metainfo.pieceCount && verified.get(pieceIndex)
        }
        if (!ok) return null
        val pSize = metainfo.pieceSize(pieceIndex)
        if (begin < 0 || length <= 0 || length > MAX_BLOCK_REQUEST_BYTES || begin > pSize || length > pSize - begin) {
            return null
        }
        val offset = pieceIndex.toLong() * metainfo.pieceLength.toLong() + begin.toLong()
        return runCatching { readExactAt(offset, length) }.getOrNull()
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
        val tf = targetFile
        if (tf != null && (globalOffset < tf.offset || globalOffset >= tf.offset + tf.length)) {
            return null
        }
        val pieceIdx = (globalOffset / metainfo.pieceLength).toInt()
        if (pieceIdx !in 0 until metainfo.pieceCount) return null
        val offsetInPiece = (globalOffset % metainfo.pieceLength).toInt()
        val pieceLen = metainfo.pieceSize(pieceIdx)
        val maxInFile = if (tf != null) ((tf.offset + tf.length) - globalOffset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else maxLen
        val toRead = minOf(maxLen, pieceLen - offsetInPiece, maxInFile)
        if (toRead <= 0) return null

        val filePos = if (tf != null) globalOffset - tf.offset else globalOffset
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val ready = lock.withLock {
                if (closed) return null
                verified.get(pieceIdx)
            }
            if (ready) {
                return runCatching { readExactAt(filePos, toRead) }.getOrNull()
            }
            onNeedPiece(pieceIdx)
            val readyAfterWait = lock.withLock {
                if (closed) return null
                if (verified.get(pieceIdx)) {
                    true
                } else {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) return null
                    pieceAvailable.await(minOf(remaining, 250L), TimeUnit.MILLISECONDS)
                    !closed && verified.get(pieceIdx)
                }
            }
            if (readyAfterWait) {
                return runCatching { readExactAt(filePos, toRead) }.getOrNull()
            }
        }
    }

    /**
     * Exports a verified [file] to [destFile] and closes this store.
     * Uses an O(1) atomic rename whenever the backing file already contains only [file],
     * falling back to `FileChannel.transferTo` for multi-file full-torrent stores.
     */
    fun exportFileTo(file: TorrentFileEntry, destFile: File): Boolean {
        val range = metainfo.filePieceRange(file)
        if (!range.isEmpty() && !isRangeComplete(range)) return false

        destFile.parentFile?.mkdirs()
        val exactWholeBacking = (targetFile != null && targetFile.index == file.index) ||
            (targetFile == null && metainfo.files.size == 1 && file.offset == 0L && file.length == metainfo.totalLength)

        if (exactWholeBacking) {
            runCatching { channel.force(false) }
            close(deleteFiles = false)
            if (destFile.exists()) destFile.delete()
            if (backingFile.renameTo(destFile)) {
                runCatching { bitfieldFile.delete() }
                runCatching { File(dir, INFO_BENCODE_FILE).delete() }
                return true
            }
            // Cross-mount fallback
            val ok = copySlice(backingFile, 0L, file.length, destFile)
            if (ok) {
                runCatching { backingFile.delete() }
                runCatching { bitfieldFile.delete() }
                runCatching { File(dir, INFO_BENCODE_FILE).delete() }
            }
            return ok
        }

        // Multi-file full-torrent data.bin -> extract only the selected file's slice
        runCatching { channel.force(false) }
        val ok = copySlice(backingFile, file.offset, file.length, destFile)
        close(deleteFiles = ok)
        return ok
    }

    private fun copySlice(srcFile: File, offset: Long, length: Long, destFile: File): Boolean {
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        return try {
            RandomAccessFile(srcFile, "r").channel.use { srcCh ->
                FileOutputStream(tmp).channel.use { dstCh ->
                    var pos = offset
                    var rem = length
                    while (rem > 0L) {
                        val moved = srcCh.transferTo(pos, minOf(rem, 8L * 1024L * 1024L), dstCh)
                        if (moved <= 0L) break
                        pos += moved
                        rem -= moved
                    }
                    if (rem != 0L) return false
                    dstCh.force(false)
                }
            }
            if (destFile.exists()) destFile.delete()
            tmp.renameTo(destFile)
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun writeAllAt(fileOffset: Long, data: ByteArray, dataOffset: Int, length: Int) {
        val buf = ByteBuffer.wrap(data, dataOffset, length)
        var pos = fileOffset
        while (buf.hasRemaining()) {
            val n = channel.write(buf, pos)
            if (n <= 0) throw java.io.IOException("Short channel write at $pos")
            pos += n
        }
    }

    private fun readExactAt(fileOffset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        val buf = ByteBuffer.wrap(out)
        var pos = fileOffset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n < 0) throw java.io.EOFException("Unexpected EOF at $pos")
            pos += n
        }
        return out
    }

    fun close(deleteFiles: Boolean) {
        if (!deleteFiles) {
            saveBitfieldNow()
        }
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
        private const val PERSIST_PIECE_INTERVAL = 8
        private const val PERSIST_TIME_MS = 4_000L
        const val STATE_BITFIELD_FILE = "state.bitfield"
        const val INFO_BENCODE_FILE = "info.bencode"

        fun loadMetainfo(dir: File): TorrentMetainfo? {
            val f = File(dir, INFO_BENCODE_FILE)
            if (!f.isFile) return null
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
            return runCatching { TorrentMetainfo.fromInfoBytes(bytes) }.getOrNull()
        }
    }
}
