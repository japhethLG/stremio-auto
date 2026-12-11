package io.github.stremioauto.offline

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException

/**
 * Media3 [DataSource] reading directly from an active [HttpProgressiveStore] for watch-while-downloading.
 * Seeking updates the store's active playback cursor so Priority 1 immediately fetches `[seekPos..seekPos+24MiB)`.
 */
@OptIn(UnstableApi::class)
class HttpProgressiveDataSource(
    private val store: HttpProgressiveStore,
    private val fallbackFactory: DataSource.Factory,
    private val mediaUri: Uri,
) : BaseDataSource(/* isNetwork = */ true) {

    private var delegate: DataSource? = null
    private var position = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri != mediaUri) {
            val d = fallbackFactory.createDataSource()
            delegate = d
            return d.open(dataSpec)
        }
        transferInitializing(dataSpec)
        position = dataSpec.position
        store.retainReader()
        store.setActiveReadCursor(position)

        // Wait briefly if totalLength hasn't been probed yet
        val deadline = System.currentTimeMillis() + 15_000L
        while (store.totalLength <= 0L && !store.isClosed() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L)
        }
        val total = store.totalLength
        bytesRemaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            total > 0L -> (total - position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        delegate?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val maxToRead = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            minOf(length.toLong(), bytesRemaining).toInt()
        } else {
            length
        }
        val n = store.readBlocking(position, buffer, offset, maxToRead, timeoutMs = 30_000L)
        if (n < 0) {
            val total = store.totalLength
            if (total > 0L && position >= total) return C.RESULT_END_OF_INPUT
            if (store.isCompleted()) return C.RESULT_END_OF_INPUT
            throw IOException("Timed out waiting for progressive download at offset $position")
        }
        position += n
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = delegate?.uri ?: mediaUri

    override fun close() {
        val d = delegate
        if (d != null) {
            delegate = null
            d.close()
            return
        }
        if (opened) {
            opened = false
            store.setActiveReadCursor(-1L)
            store.releaseReader()
            transferEnded()
        }
    }

    class Factory(
        private val store: HttpProgressiveStore,
        private val fallbackFactory: DataSource.Factory,
        private val mediaUri: Uri,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            HttpProgressiveDataSource(store, fallbackFactory, mediaUri)
    }
}
