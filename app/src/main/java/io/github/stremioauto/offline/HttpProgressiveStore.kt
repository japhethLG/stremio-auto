package io.github.stremioauto.offline

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Single-source-of-truth progressive HTTP file store backed by positional [FileChannel] I/O and
 * a persisted [ByteRangeMap] (`ranges.json`).
 *
 * Powers both:
 * 1. Watch-while-downloading (Priority 0 head+tail, Priority 1 playhead lookahead, Priority 2 fill).
 * 2. Zero-restart mid-watch HTTP promotion: [PromotableHttpDataSource] tees live bytes `[P..EOF]`
 *    directly into this store via [writeRangeFromTee], while the single-connection worker gently
 *    backfills `[0..P)` only when ExoPlayer has ample buffer headroom or playback is paused/stopped.
 */
class HttpProgressiveStore(
    val dir: File,
    val destFileName: String,
    initialTotalLength: Long,
    initialAcceptRanges: Boolean,
    initialUrl: String,
    initialHeaders: Map<String, String>,
    private val http: OkHttpClient,
    private val onProgress: (bytesDownloaded: Long, totalBytes: Long, speedBps: Long) -> Unit = { _, _, _ -> },
    private val onCompleted: (finalFile: File) -> Unit = {},
    private val onLinkExpired: (httpCode: Int) -> Unit = {},
    private val onFailed: (message: String) -> Unit = {},
) {
    private val lock = ReentrantLock()
    private val dataAvailable = lock.newCondition()
    private val persistLock = Any()

    val partFile = File(dir, "media.part")
    val rangesFile = File(dir, "ranges.json")
    val finalFile = File(dir, destFileName)

    @Volatile var totalLength: Long = initialTotalLength
        private set
    @Volatile var acceptRanges: Boolean = initialAcceptRanges
        private set
    @Volatile var url: String = initialUrl
        private set
    @Volatile var headers: Map<String, String> = initialHeaders
        private set

    val rangeMap: ByteRangeMap

    private val raf: RandomAccessFile
    private val channel: FileChannel
    private val closed = AtomicBoolean(false)
    private val completed = AtomicBoolean(false)
    private val workerRunning = AtomicBoolean(false)
    private val workerPaused = AtomicBoolean(false)
    private val currentCall = AtomicReference<Call?>(null)
    @Volatile private var workerThread: Thread? = null

    // Playback / mid-watch coordination
    private val activeReaders = AtomicInteger(0)
    private val activeReadCursor = AtomicLong(-1L)
    private val workerFetchPos = AtomicLong(-1L)
    @Volatile private var midWatchTeeActive: Boolean = false
    @Volatile private var midWatchTeeStartOffset: Long = 0L
    private val midWatchTeeCursor = AtomicLong(0L)
    @Volatile private var bufferedAheadProvider: () -> Long = { Long.MAX_VALUE }
    @Volatile private var isPlayingProvider: () -> Boolean = { false }
    @Volatile var thermalThrottleFactor: Float = 1.0f

    // Speed & checkpoint tracking
    private val bytesSincePersist = AtomicLong(0L)
    @Volatile private var lastPersistMs = System.currentTimeMillis()
    @Volatile private var lastProgressEmitMs = 0L
    private val speedWindowBytes = AtomicLong(0L)
    @Volatile private var speedWindowStartMs = System.currentTimeMillis()
    @Volatile var currentSpeedBps: Long = 0L
        private set

    init {
        dir.mkdirs()
        rangeMap = if (rangesFile.isFile) {
            ByteRangeMap.fromJson(runCatching { rangesFile.readText() }.getOrDefault(""))
        } else {
            ByteRangeMap()
        }
        raf = RandomAccessFile(partFile, "rw")
        channel = raf.channel
        if (totalLength > 0L && raf.length() < totalLength) {
            runCatching { raf.setLength(totalLength) }
        }
    }

    fun isClosed(): Boolean = closed.get()

    fun isCompleted(): Boolean = completed.get()

    fun retainReader() {
        activeReaders.incrementAndGet()
    }

    fun releaseReader() {
        val rem = activeReaders.decrementAndGet().coerceAtLeast(0)
        if (rem == 0) {
            maybeFinalizeIfComplete()
        }
    }

    fun bytesDownloaded(): Long = rangeMap.totalCoveredBytes().let {
        if (totalLength > 0L) it.coerceAtMost(totalLength) else it
    }

    fun availableFrom(offset: Long): Long = rangeMap.availableFrom(offset)

    fun updateSource(newUrl: String, newHeaders: Map<String, String>) {
        url = newUrl
        headers = newHeaders
    }

    fun setMidWatchTeeState(
        active: Boolean,
        startOffset: Long = midWatchTeeStartOffset,
        bufferedAhead: () -> Long = { Long.MAX_VALUE },
        isPlaying: () -> Boolean = { false },
    ) {
        midWatchTeeActive = active
        if (active) {
            midWatchTeeStartOffset = startOffset
            midWatchTeeCursor.set(startOffset)
            bufferedAheadProvider = bufferedAhead
            isPlayingProvider = isPlaying
        } else {
            bufferedAheadProvider = { Long.MAX_VALUE }
            isPlayingProvider = { false }
            wakeWorker()
        }
    }

    fun setActiveReadCursor(offset: Long) {
        val prev = activeReadCursor.getAndSet(offset)
        if (offset >= 0L) {
            val workerPos = workerFetchPos.get()
            // If user sought outside the worker's current neighborhood and data isn't local yet, reposition now!
            if (availableFrom(offset) == 0L && (workerPos < 0L || offset < workerPos || offset > workerPos + REPOSITION_THRESHOLD_BYTES)) {
                currentCall.get()?.cancel()
                wakeWorker()
            } else if (prev < 0L) {
                wakeWorker()
            }
        }
    }

    /** Writes live bytes teed from [PromotableHttpDataSource] directly to disk at [offset]. */
    @Throws(IOException::class)
    fun writeRangeFromTee(offset: Long, data: ByteArray, dataOffset: Int, length: Int) {
        if (length <= 0 || closed.get() || completed.get()) return
        writeRangeInternal(offset, data, dataOffset, length)
        val end = offset + length
        midWatchTeeCursor.accumulateAndGet(end) { a, b -> maxOf(a, b) }
        maybeFinalizeIfComplete()
    }

    private fun writeRangeInternal(offset: Long, data: ByteArray, dataOffset: Int, length: Int) {
        val buf = ByteBuffer.wrap(data, dataOffset, length)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.write(buf, pos)
            if (n <= 0) throw IOException("Short FileChannel write at $pos")
            pos += n
        }
        rangeMap.add(offset, offset + length)
        lock.withLock { dataAvailable.signalAll() }

        val now = System.currentTimeMillis()
        val wBytes = speedWindowBytes.addAndGet(length.toLong())
        val elapsed = now - speedWindowStartMs
        if (elapsed >= 1000L) {
            currentSpeedBps = (wBytes * 1000L) / elapsed.coerceAtLeast(1L)
            speedWindowBytes.set(0L)
            speedWindowStartMs = now
        }
        val unpersisted = bytesSincePersist.addAndGet(length.toLong())
        if (unpersisted >= PERSIST_BYTES_INTERVAL || now - lastPersistMs >= PERSIST_TIME_MS) {
            saveRangesNow()
        }
        if (now - lastProgressEmitMs >= PROGRESS_EMIT_MS) {
            lastProgressEmitMs = now
            onProgress(bytesDownloaded(), totalLength, currentSpeedBps)
        }
    }

    /** Non-blocking local read of already-downloaded bytes starting at [offset]. */
    fun readLocalAvailable(offset: Long, dst: ByteArray, dstOffset: Int, maxLen: Int): Int {
        if (closed.get() || maxLen <= 0) return -1
        if (totalLength > 0L && offset >= totalLength) return -1
        val avail = rangeMap.availableFrom(offset)
        if (avail <= 0L) return 0
        val toRead = minOf(maxLen.toLong(), avail).toInt()
        return readExactAt(offset, dst, dstOffset, toRead)
    }

    /**
     * Blocking read for [HttpProgressiveDataSource] (watch-while-downloading):
     * updates the active playback cursor so Priority 1 stays ahead of playback.
     */
    fun readBlocking(offset: Long, dst: ByteArray, dstOffset: Int, maxLen: Int, timeoutMs: Long = 30_000L): Int {
        if (closed.get() || maxLen <= 0) return -1
        if (totalLength > 0L && offset >= totalLength) return -1
        setActiveReadCursor(offset)

        val deadline = System.currentTimeMillis() + timeoutMs
        while (!closed.get()) {
            val local = readLocalAvailable(offset, dst, dstOffset, maxLen)
            if (local > 0) return local
            if (totalLength > 0L && offset >= totalLength) return -1
            if (completed.get()) return -1
            if (workerPaused.get() && !midWatchTeeActive) return -1

            lock.withLock {
                if (closed.get()) return -1
                if (rangeMap.availableFrom(offset) > 0L) return@withLock
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) return -1
                dataAvailable.await(minOf(rem, 250L), TimeUnit.MILLISECONDS)
            }
        }
        return -1
    }

    private fun readExactAt(fileOffset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
        val buf = ByteBuffer.wrap(dst, dstOffset, length)
        var pos = fileOffset
        var totalRead = 0
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n < 0) break
            pos += n
            totalRead += n
        }
        return if (totalRead == 0) -1 else totalRead
    }

    fun startWorker() {
        if (closed.get() || completed.get()) return
        workerPaused.set(false)
        if (!workerRunning.compareAndSet(false, true)) {
            wakeWorker()
            return
        }
        val t = Thread({ runWorkerLoop() }, "http-dl-${dir.name.take(8)}").apply { isDaemon = true }
        workerThread = t
        t.start()
    }

    fun pauseWorker() {
        workerPaused.set(true)
        currentCall.getAndSet(null)?.cancel()
        wakeWorker()
        saveRangesNow()
    }

    private fun wakeWorker() {
        lock.withLock { dataAvailable.signalAll() }
    }

    private fun runWorkerLoop() {
        var consecutiveErrors = 0
        try {
            while (!closed.get() && !completed.get() && !workerPaused.get()) {
                // Probe total length if unknown
                if (totalLength <= 0L) {
                    val probed = probeHead()
                    if (probed == ProbeResult.EXPIRED) return
                    if (probed == ProbeResult.FAILED) {
                        if (++consecutiveErrors >= MAX_RETRIES) {
                            onFailed("Unable to reach stream URL")
                            return
                        }
                        sleepInterruptible(1000L * consecutiveErrors)
                        continue
                    }
                    consecutiveErrors = 0
                }

                if (totalLength > 0L && rangeMap.isComplete(totalLength)) {
                    maybeFinalizeIfComplete()
                    return
                }

                // Select next byte span according to priority schedule
                val next = pickNextRange()
                if (next == null) {
                    // Nothing eligible right now (e.g. mid-watch tee active and waiting for buffer headroom)
                    lock.withLock {
                        if (!closed.get() && !completed.get() && !workerPaused.get()) {
                            dataAvailable.await(400L, TimeUnit.MILLISECONDS)
                        }
                    }
                    continue
                }

                val fetchOutcome = fetchSpan(next)
                when (fetchOutcome) {
                    FetchOutcome.OK -> consecutiveErrors = 0
                    FetchOutcome.REPOSITIONED -> consecutiveErrors = 0
                    FetchOutcome.EXPIRED -> return
                    FetchOutcome.TRANSIENT_ERROR -> {
                        if (workerPaused.get() || closed.get()) return
                        if (++consecutiveErrors >= MAX_RETRIES) {
                            onFailed("Network error while downloading")
                            return
                        }
                        sleepInterruptible(1000L * consecutiveErrors)
                    }
                }
            }
        } finally {
            workerFetchPos.set(-1L)
            currentCall.set(null)
            workerRunning.set(false)
            saveRangesNow()
            lock.withLock { dataAvailable.signalAll() }
        }
    }

    private enum class ProbeResult { OK, EXPIRED, FAILED }
    private enum class FetchOutcome { OK, REPOSITIONED, EXPIRED, TRANSIENT_ERROR }

    private fun probeHead(): ProbeResult {
        return try {
            val reqBuilder = Request.Builder().url(url).head()
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            val call = http.newCall(reqBuilder.build())
            currentCall.set(call)
            call.execute().use { resp ->
                if (resp.code in EXPIRED_HTTP_CODES) {
                    onLinkExpired(resp.code)
                    return ProbeResult.EXPIRED
                }
                if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val ar = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                    if (len > 0L) {
                        totalLength = len
                        acceptRanges = ar
                        runCatching { raf.setLength(len) }
                        return ProbeResult.OK
                    }
                }
            }
            // Fallback: 1-byte Range GET to discover total size & range support
            val rangeReq = Request.Builder().url(url).get().header("Range", "bytes=0-0").apply {
                headers.forEach { (k, v) -> header(k, v) }
            }.build()
            val call2 = http.newCall(rangeReq)
            currentCall.set(call2)
            call2.execute().use { resp ->
                if (resp.code in EXPIRED_HTTP_CODES) {
                    onLinkExpired(resp.code)
                    return ProbeResult.EXPIRED
                }
                if (resp.code == 206) {
                    val total = parseTotalFromContentRange(resp.header("Content-Range"))
                    if (total > 0L) {
                        totalLength = total
                        acceptRanges = true
                        runCatching { raf.setLength(total) }
                        resp.body?.bytes()?.takeIf { it.isNotEmpty() }?.let { b ->
                            writeRangeInternal(0L, b, 0, b.size)
                        }
                        return ProbeResult.OK
                    }
                } else if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    acceptRanges = false
                    if (len > 0L) {
                        totalLength = len
                        runCatching { raf.setLength(len) }
                    }
                    return ProbeResult.OK
                }
            }
            ProbeResult.FAILED
        } catch (_: Throwable) {
            ProbeResult.FAILED
        } finally {
            currentCall.set(null)
        }
    }

    private fun pickNextRange(): ByteSpan? {
        val total = totalLength
        if (!acceptRanges) {
            // Non-range origin: if mid-watch playing, wait until playback pauses/stops so we don't double-stream
            if (midWatchTeeActive && isPlayingProvider()) return null
            if (total > 0L) return rangeMap.firstMissingRange(0L, total)
            return ByteSpan(0L, Long.MAX_VALUE)
        }
        if (total <= 0L) return null

        // Priority 1: Active watch-while-downloading cursor lookahead [cursor .. cursor + 24 MiB)
        val cursor = activeReadCursor.get()
        if (cursor in 0L until total) {
            val lookEnd = minOf(total, cursor + LOOKAHEAD_BYTES)
            rangeMap.firstMissingRange(cursor, lookEnd)?.let { return it }
        }

        // Priority 0: Head (1 MiB) + Tail (2 MiB) for MP4 moov / MKV Cues when not mid-watch teeing
        if (!midWatchTeeActive) {
            val headEnd = minOf(total, HEAD_PRIORITY_BYTES)
            rangeMap.firstMissingRange(0L, headEnd)?.let { return it }
            if (total > HEAD_PRIORITY_BYTES + TAIL_PRIORITY_BYTES) {
                val tailStart = (total - TAIL_PRIORITY_BYTES).coerceAtLeast(0L)
                rangeMap.firstMissingRange(tailStart, total)?.let { return it }
            }
        }

        // Priority 2: Mid-watch backfill OR remaining background fill
        if (midWatchTeeActive && isPlayingProvider()) {
            // Only backfill prefix behind the live tee when player has >= 25s buffered ahead
            if (bufferedAheadProvider() < MID_WATCH_BACKFILL_MIN_BUFFER_MS) return null
            val prefixLimit = midWatchTeeStartOffset.coerceIn(0L, total)
            val missingPrefix = rangeMap.firstMissingRange(0L, prefixLimit) ?: return null
            // Fetch in modest 2 MiB slices while playing so we can re-check buffer headroom frequently
            return ByteSpan(missingPrefix.start, minOf(missingPrefix.endExclusive, missingPrefix.start + BACKFILL_SLICE_BYTES))
        }

        // Full sequential fill of any remaining missing range
        return rangeMap.firstMissingRange(0L, total)
    }

    private fun fetchSpan(span: ByteSpan): FetchOutcome {
        val reqBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val isRanged = acceptRanges && span.endExclusive < Long.MAX_VALUE
        if (isRanged) {
            val endIncl = (span.endExclusive - 1L).coerceAtLeast(span.start)
            reqBuilder.header("Range", "bytes=${span.start}-$endIncl")
        }
        val call = http.newCall(reqBuilder.build())
        currentCall.set(call)
        workerFetchPos.set(span.start)

        return try {
            call.execute().use { resp ->
                if (resp.code in EXPIRED_HTTP_CODES) {
                    onLinkExpired(resp.code)
                    return FetchOutcome.EXPIRED
                }
                if (!resp.isSuccessful) {
                    return FetchOutcome.TRANSIENT_ERROR
                }
                var writePos = span.start
                if (isRanged && resp.code == 200) {
                    // Server ignored Range header and started from byte 0
                    acceptRanges = false
                    writePos = 0L
                    val cl = resp.header("Content-Length")?.toLongOrNull()
                    if (cl != null && cl > 0L) {
                        totalLength = cl
                        runCatching { raf.setLength(cl) }
                    }
                } else if (resp.code == 206) {
                    val total = parseTotalFromContentRange(resp.header("Content-Range"))
                    if (total > 0L && totalLength <= 0L) {
                        totalLength = total
                        runCatching { raf.setLength(total) }
                    }
                }
                val body = resp.body ?: return FetchOutcome.TRANSIENT_ERROR
                val buf = ByteArray(64 * 1024)
                val inp = body.byteStream()
                var sliceBytes = 0L
                var throttleWindowStart = System.currentTimeMillis()
                while (!closed.get() && !completed.get() && !workerPaused.get()) {
                    // Abort P2 backfill early if live playback buffer dips below 15s
                    if (midWatchTeeActive && isPlayingProvider() && bufferedAheadProvider() < MID_WATCH_BACKFILL_PAUSE_MS) {
                        call.cancel()
                        return FetchOutcome.REPOSITIONED
                    }
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        writeRangeInternal(writePos, buf, 0, n)
                        writePos += n
                        workerFetchPos.set(writePos)
                        sliceBytes += n

                        // Gentle pacing during mid-watch live playback or thermal throttling
                        val capBps = effectiveWorkerSpeedCapBps()
                        if (capBps > 0L) {
                            val expectedMs = (sliceBytes * 1000L) / capBps
                            val actualMs = System.currentTimeMillis() - throttleWindowStart
                            if (expectedMs > actualMs + 10L) {
                                sleepInterruptible(minOf(expectedMs - actualMs, 250L))
                            }
                            if (actualMs > 2000L) {
                                sliceBytes = 0L
                                throttleWindowStart = System.currentTimeMillis()
                            }
                        }
                    }
                }
                if (!acceptRanges && totalLength <= 0L && writePos > 0L && !workerPaused.get() && !closed.get()) {
                    totalLength = writePos
                }
                maybeFinalizeIfComplete()
                FetchOutcome.OK
            }
        } catch (_: IOException) {
            if (workerPaused.get() || closed.get()) return FetchOutcome.OK
            val cursor = activeReadCursor.get()
            if (cursor >= 0L && availableFrom(cursor) == 0L) FetchOutcome.REPOSITIONED
            else FetchOutcome.TRANSIENT_ERROR
        } finally {
            currentCall.set(null)
            workerFetchPos.set(-1L)
        }
    }

    private fun effectiveWorkerSpeedCapBps(): Long {
        val base = when {
            midWatchTeeActive && isPlayingProvider() -> MID_WATCH_BACKFILL_CAP_BPS
            thermalThrottleFactor < 0.99f -> (THERMAL_BASE_CAP_BPS * thermalThrottleFactor.coerceIn(0.25f, 1.0f)).toLong()
            else -> 0L
        }
        return base
    }

    private fun maybeFinalizeIfComplete() {
        val total = totalLength
        if (total <= 0L || !rangeMap.isComplete(total)) return
        // Always halt background HTTP fetches immediately once 100% of bytes are on disk
        workerPaused.set(true)
        currentCall.getAndSet(null)?.cancel()
        runCatching { channel.force(false) }
        onProgress(total, total, 0L)
        // Defer closing FileChannel & renaming media.part while a player reader is still open
        if (activeReaders.get() > 0) return
        if (!completed.compareAndSet(false, true)) return
        closeInternal(deletePartFiles = false)
        if (finalFile.exists()) finalFile.delete()
        val renamed = partFile.renameTo(finalFile)
        if (!renamed) {
            runCatching {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
        }
        runCatching { rangesFile.delete() }
        onCompleted(finalFile)
    }

    fun saveRangesNow() {
        if (completed.get()) return
        synchronized(persistLock) {
            runCatching {
                val json = rangeMap.toJson()
                val tmp = File(dir, "ranges.json.tmp")
                tmp.writeText(json)
                if (!tmp.renameTo(rangesFile)) {
                    rangesFile.writeText(json)
                    tmp.delete()
                }
            }
            bytesSincePersist.set(0L)
            lastPersistMs = System.currentTimeMillis()
        }
    }

    fun close(deletePartFiles: Boolean = false) {
        workerPaused.set(true)
        currentCall.getAndSet(null)?.cancel()
        if (!deletePartFiles && !completed.get()) {
            saveRangesNow()
        }
        closeInternal(deletePartFiles)
    }

    private fun closeInternal(deletePartFiles: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        lock.withLock { dataAvailable.signalAll() }
        val wt = workerThread
        if (wt != null && wt !== Thread.currentThread()) {
            runCatching { wt.join(1500L) }
        }
        runCatching { raf.close() }
        if (deletePartFiles) {
            runCatching { partFile.delete() }
            runCatching { rangesFile.delete() }
        }
    }

    private fun sleepInterruptible(ms: Long) {
        if (ms <= 0L) return
        lock.withLock {
            if (!closed.get() && !workerPaused.get()) {
                dataAvailable.await(ms, TimeUnit.MILLISECONDS)
            }
        }
    }

    companion object {
        private const val HEAD_PRIORITY_BYTES = 1024L * 1024L
        private const val TAIL_PRIORITY_BYTES = 2L * 1024L * 1024L
        private const val LOOKAHEAD_BYTES = 24L * 1024L * 1024L
        private const val REPOSITION_THRESHOLD_BYTES = 2L * 1024L * 1024L
        private const val BACKFILL_SLICE_BYTES = 2L * 1024L * 1024L
        private const val MID_WATCH_BACKFILL_MIN_BUFFER_MS = 25_000L
        private const val MID_WATCH_BACKFILL_PAUSE_MS = 15_000L
        private const val MID_WATCH_BACKFILL_CAP_BPS = 2L * 1024L * 1024L
        private const val THERMAL_BASE_CAP_BPS = 4L * 1024L * 1024L
        private const val PERSIST_BYTES_INTERVAL = 2L * 1024L * 1024L
        private const val PERSIST_TIME_MS = 4_000L
        private const val PROGRESS_EMIT_MS = 400L
        private const val MAX_RETRIES = 3
        private val EXPIRED_HTTP_CODES = setOf(401, 403, 410)

        fun parseTotalFromContentRange(header: String?): Long {
            if (header.isNullOrBlank()) return -1L
            val slash = header.lastIndexOf('/')
            if (slash < 0 || slash + 1 >= header.length) return -1L
            return header.substring(slash + 1).trim().toLongOrNull() ?: -1L
        }
    }
}
