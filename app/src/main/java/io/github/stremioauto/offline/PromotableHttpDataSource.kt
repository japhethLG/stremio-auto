package io.github.stremioauto.offline

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared state across all [PromotableHttpDataSource] instances created for one playback session
 * (so seeks or re-opens keep the promoted [HttpProgressiveStore] attached seamlessly).
 */
class PromotableHttpSession(
    val mediaUrl: String,
    val requestHeaders: Map<String, String>,
) {
    @Volatile var store: HttpProgressiveStore? = null
        private set
    @Volatile var totalLength: Long = C.LENGTH_UNSET.toLong()
    @Volatile var acceptRanges: Boolean = false
    @Volatile var resolvedUrl: String = mediaUrl
    val currentOffset = AtomicLong(0L)
    @Volatile var onTeeDiskError: ((IOException) -> Unit)? = null

    fun attach(
        progressiveStore: HttpProgressiveStore,
        onDiskError: (IOException) -> Unit = {},
    ) {
        progressiveStore.retainReader()
        val prev = store
        onTeeDiskError = onDiskError
        store = progressiveStore
        if (prev != null && prev !== progressiveStore) {
            prev.releaseReader()
        }
    }

    fun detach() {
        val prev = store
        store = null
        onTeeDiskError = null
        prev?.releaseReader()
    }

    /**
     * Tees live bytes `[writePos .. writePos + length)` into the attached [HttpProgressiveStore]
     * if promoted, swallowing disk [IOException]s cleanly so live playback never crashes.
     */
    fun teeBytes(writePos: Long, buffer: ByteArray, offset: Int, length: Int) {
        val liveStore = store
        if (liveStore != null && !liveStore.isClosed()) {
            try {
                liveStore.writeRangeFromTee(writePos, buffer, offset, length)
            } catch (e: IOException) {
                val errCb = onTeeDiskError
                detach()
                errCb?.invoke(e)
            }
        }
    }
}

/**
 * Zero-overhead Media3 [DataSource] wrapper around an [HttpDataSource] for Option A mid-watch
 * download promotion:
 * - While [PromotableHttpSession.store] is `null`, every `open()`/`read()` delegates straight to
 *   [upstream] with zero disk writes.
 * - The instant [PromotableHttpSession.attach] is called mid-watch, the very next `read()` begins
 *   tee-writing live bytes `[currentOffset..]` into the [HttpProgressiveStore] with zero playback
 *   interruption or restart.
 * - On subsequent seeks or re-opens while promoted, already-downloaded spans are served directly
 *   from disk and uncached gaps transparently resume from [upstream] (while tee-ing to disk).
 */
@OptIn(UnstableApi::class)
class PromotableHttpDataSource(
    private val upstream: HttpDataSource,
    private val session: PromotableHttpSession,
) : DataSource {

    private var isVideoRequest = false
    private var openSpec: DataSpec? = null
    private var position = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()
    private var upstreamOpen = false
    private var currentUri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        openSpec = dataSpec
        currentUri = dataSpec.uri
        position = dataSpec.position
        isVideoRequest = isTargetVideoUri(dataSpec.uri)

        if (!isVideoRequest) {
            upstreamOpen = true
            return upstream.open(dataSpec)
        }

        val attached = session.store
        if (attached != null && !attached.isClosed() && attached.availableFrom(position) > 0L) {
            // Serve locally from disk without opening an upstream socket until we hit a gap
            upstreamOpen = false
            val total = attached.totalLength.takeIf { it > 0L } ?: session.totalLength
            bytesRemaining = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                total > 0L -> (total - position).coerceAtLeast(0L)
                else -> C.LENGTH_UNSET.toLong()
            }
            session.currentOffset.set(position)
            return bytesRemaining
        }

        val len = openUpstreamAt(dataSpec)
        bytesRemaining = len
        return len
    }

    private fun openUpstreamAt(spec: DataSpec): Long {
        val len = upstream.open(spec)
        upstreamOpen = true
        currentUri = upstream.uri ?: spec.uri
        val hdrs = upstream.responseHeaders
        val contentRange = hdrs.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }?.value?.firstOrNull()
        val contentLength = hdrs.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }?.value?.firstOrNull()?.toLongOrNull()
        val acceptRangesHdr = hdrs.entries.firstOrNull { it.key.equals("Accept-Ranges", ignoreCase = true) }?.value?.firstOrNull()

        val parsedTotal = HttpProgressiveStore.parseTotalFromContentRange(contentRange)
        if (parsedTotal > 0L) {
            session.totalLength = parsedTotal
            session.acceptRanges = true
        } else if (contentLength != null && contentLength > 0L && spec.position == 0L && spec.length == C.LENGTH_UNSET.toLong()) {
            session.totalLength = contentLength
        }
        if (acceptRangesHdr?.contains("bytes", ignoreCase = true) == true) {
            session.acceptRanges = true
        }
        upstream.uri?.toString()?.takeIf { it.startsWith("http") }?.let {
            session.resolvedUrl = it
        }
        session.currentOffset.set(spec.position)
        return len
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!isVideoRequest) {
            return upstream.read(buffer, offset, length)
        }
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val maxToRead = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), bytesRemaining).toInt()
        } else {
            length
        }

        val attached = session.store
        if (!upstreamOpen) {
            // Serving locally from promoted store
            if (attached != null && !attached.isClosed()) {
                val local = attached.readLocalAvailable(position, buffer, offset, maxToRead)
                if (local > 0) {
                    position += local
                    if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= local
                    session.currentOffset.set(position)
                    return local
                }
            }
            // Hit a gap (or store detached): seamlessly open upstream at current position!
            val baseSpec = openSpec ?: return C.RESULT_END_OF_INPUT
            val gapSpec = baseSpec.buildUpon()
                .setPosition(position)
                .setLength(bytesRemaining)
                .build()
            openUpstreamAt(gapSpec)
        }

        val n = upstream.read(buffer, offset, maxToRead)
        if (n == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
        if (n > 0) {
            val writePos = position
            position += n
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= n
            session.currentOffset.set(position)

            // Re-read volatile store reference so mid-watch attach() takes effect on this exact read()!
            session.teeBytes(writePos, buffer, offset, n)
        }
        return n
    }

    override fun getUri(): Uri? = if (upstreamOpen) upstream.uri ?: currentUri else currentUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (upstreamOpen) upstream.responseHeaders else emptyMap()

    override fun close() {
        openSpec = null
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }

    private fun isTargetVideoUri(uri: Uri): Boolean {
        val u = uri.toString()
        return u == session.mediaUrl || u == session.resolvedUrl
    }

    class Factory(
        private val upstreamFactory: HttpDataSource.Factory,
        val session: PromotableHttpSession,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            PromotableHttpDataSource(upstreamFactory.createDataSource(), session)
    }
}
