package io.github.stremioauto.server

import android.content.Context
import io.github.stremioauto.AppGraph
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class TorrentLiveStats(
    val peers: Int,
    val downloadSpeedBytesPerSec: Long,
    val progressPct: Int,
)

/**
 * Process-wide lifecycle controller for the built-in pure-Kotlin Stremio streaming server.
 * Lazily boots [StremioServer] on 127.0.0.1:11470..11474 (falling back to an ephemeral port)
 * under the app's cache directory with mobile-tuned thermal/battery limits and automatic
 * engine pause/teardown when playback stops or Android Auto disconnects.
 */
object BuiltInServerController {
    private const val MOBILE_MAX_CONNECTIONS = 35
    private const val MOBILE_SOFT_SPEED_LIMIT_BPS = 8L * 1024L * 1024L // ~64 Mbps once buffered ahead
    private const val PAUSE_GRACE_SEC = 10L
    private const val STOP_REMOVE_GRACE_SEC = 15L

    @Volatile private var server: StremioServer? = null

    private val lifecycleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "stremio-srv-lc").apply { isDaemon = true }
    }
    private val pendingTasks = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val pinnedEngines = ConcurrentHashMap<String, Int>() // infoHashLower -> fileIdx

    @Volatile var onOtherPlaybackStarted: ((playingInfoHash: String?) -> Unit)? = null
    @Volatile var onPlaybackIdle: (() -> Unit)? = null

    fun ensureStarted(context: Context): String {
        val current = server
        if (current != null && current.isRunning) return current.baseUrl
        val appCtx = context.applicationContext
        // Obtain AppGraph outside synchronized(this) to prevent AB-BA lock inversion with AppGraph
        val app = AppGraph.get(appCtx)
        val http = app.http
        val settings = app.settings
        return synchronized(this) {
            val existing = server
            if (existing != null && existing.isRunning) return@synchronized existing.baseUrl
            val cacheDir = File(appCtx.cacheDir, "stremio-server")
            val srv = StremioServer(
                cacheRoot = cacheDir,
                http = http,
                defaultMaxConnections = MOBILE_MAX_CONNECTIONS,
                allowSeeding = false,
                windowedStreamingProvider = { settings.torrentWindowedStreaming },
                softSpeedLimitBytesPerSec = MOBILE_SOFT_SPEED_LIMIT_BPS,
            )
            srv.start()
            server = srv
            srv.baseUrl
        }
    }

    fun activeServer(): StremioServer? = server?.takeIf { it.isRunning }

    fun activeBaseUrl(): String? = activeServer()?.baseUrl

    fun isPinned(infoHash: String): Boolean = pinnedEngines.containsKey(infoHash.lowercase())

    fun pinnedInfoHashes(): Set<String> = pinnedEngines.keys.toSet()

    /**
     * Pins an existing streaming engine in place (for mid-watch promotion) or starts a file-scoped
     * engine inside [storageDir] (for direct/resumed offline downloads).
     */
    fun pinEngine(
        context: Context,
        infoHash: String,
        fileIdx: Int,
        sources: List<String> = emptyList(),
        storageDir: File? = null,
    ): TorrentEngine {
        ensureStarted(context)
        val srv = activeServer() ?: throw IllegalStateException("Built-in server failed to start")
        val key = infoHash.lowercase()
        cancelTask(key)
        pinnedEngines[key] = fileIdx
        val existing = srv.getEngine(key)
        if (existing != null) {
            existing.pinnedForDownload = true
            val resolved = existing.resolveFileIndex(fileIdx)
            if (resolved != null) existing.pinnedFileIndex = resolved
            if (sources.isNotEmpty()) existing.addSources(sources)
            existing.setPaused(false)
            return existing
        }
        val dir = storageDir ?: File(context.applicationContext.filesDir, "offline/$key")
        return srv.getOrCreatePinnedEngine(key, fileIdx, sources, dir).also {
            it.setPaused(false)
        }
    }

    /**
     * Releases a download pin. When [destroyIfNoCursors] is true and no player is streaming this
     * torrent, the engine is immediately shut down to save battery and heat.
     */
    fun unpinEngine(
        infoHash: String,
        destroyIfNoCursors: Boolean = true,
        deleteCache: Boolean = true,
    ) {
        val key = infoHash.lowercase()
        pinnedEngines.remove(key)
        val srv = activeServer() ?: return
        val eng = srv.getEngine(key) ?: return
        eng.pinnedForDownload = false
        eng.pinnedFileIndex = null
        if (destroyIfNoCursors && !eng.hasActiveCursors()) {
            cancelTask(key)
            srv.removeEngine(key, deleteCache = deleteCache)
        }
    }

    fun applyThermalThrottle(factor: Float) {
        val srv = activeServer() ?: return
        for (ih in srv.activeInfoHashes()) {
            srv.getEngine(ih)?.thermalThrottleFactor = factor
        }
    }

    /** Exposed for unit tests to inject a pre-started [StremioServer]. */
    internal fun attachServerForTest(testServer: StremioServer?) {
        cancelAllTasks()
        pinnedEngines.clear()
        synchronized(this) {
            server = testServer
        }
    }

    /** Exposed for JVM unit tests to pin an already-running engine without Android Context. */
    internal fun pinExistingEngineForTest(infoHash: String, fileIdx: Int): TorrentEngine? {
        val srv = activeServer() ?: return null
        val key = infoHash.lowercase()
        cancelTask(key)
        pinnedEngines[key] = fileIdx
        val eng = srv.getEngine(key) ?: return null
        eng.pinnedForDownload = true
        eng.resolveFileIndex(fileIdx)?.let { eng.pinnedFileIndex = it }
        eng.setPaused(false)
        return eng
    }

    fun onPlaybackStarted(infoHash: String) {
        val key = infoHash.lowercase()
        cancelTask(key)
        val srv = activeServer() ?: return
        // Tear down unpinned stale torrent engines, while keeping pinned offline downloads intact
        for (other in srv.activeInfoHashes()) {
            if (other != key && !pinnedEngines.containsKey(other)) {
                cancelTask(other)
                srv.removeEngine(other, deleteCache = true)
            }
        }
        srv.resumeEngine(key)
        onOtherPlaybackStarted?.invoke(key)
    }

    fun onPlaybackPaused(infoHash: String?) {
        val key = infoHash?.lowercase()?.takeIf { it.isNotBlank() } ?: return
        if (pinnedEngines.containsKey(key)) return
        cancelTask(key)
        val future = lifecycleScheduler.schedule({
            pendingTasks.remove(key)
            if (!pinnedEngines.containsKey(key)) {
                activeServer()?.pauseEngine(key)
            }
        }, PAUSE_GRACE_SEC, TimeUnit.SECONDS)
        pendingTasks[key] = future
    }

    fun onPlaybackStopped(infoHash: String?) {
        val srv = activeServer() ?: return
        val key = infoHash?.lowercase()?.takeIf { it.isNotBlank() }
        if (key == null) {
            cancelAllTasks()
            for (ih in srv.activeInfoHashes()) {
                if (!pinnedEngines.containsKey(ih)) srv.pauseEngine(ih)
            }
            onPlaybackIdle?.invoke()
            return
        }
        if (pinnedEngines.containsKey(key)) {
            onPlaybackIdle?.invoke()
            return
        }
        // Immediately pause network/CPU work while keeping cache briefly for fast file switches
        srv.pauseEngine(key)
        cancelTask(key)
        val future = lifecycleScheduler.schedule({
            pendingTasks.remove(key)
            if (!pinnedEngines.containsKey(key)) {
                activeServer()?.removeEngine(key, deleteCache = true)
            }
        }, STOP_REMOVE_GRACE_SEC, TimeUnit.SECONDS)
        pendingTasks[key] = future
        onPlaybackIdle?.invoke()
    }

    fun onCarDisconnected() {
        val srv = activeServer()
        if (srv != null && pinnedEngines.isNotEmpty()) {
            for (ih in srv.activeInfoHashes()) {
                if (!pinnedEngines.containsKey(ih)) {
                    cancelTask(ih)
                    srv.removeEngine(ih, deleteCache = true)
                }
            }
            return
        }
        cancelAllTasks()
        stop()
    }

    fun liveStats(infoHash: String, fileIdx: Int): TorrentLiveStats? {
        val engine = activeServer()?.getEngine(infoHash) ?: return null
        val json = runCatching { engine.statsJson(fileIdx) }.getOrNull() ?: return null
        val peers = json["peers"]?.jsonPrimitive?.intOrNull ?: 0
        val speed = json["downloadSpeed"]?.jsonPrimitive?.doubleOrNull?.toLong()
            ?: json["downloadSpeed"]?.jsonPrimitive?.longOrNull
            ?: 0L
        val rawProg = json["streamProgress"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val pct = if (rawProg <= 1.0) (rawProg * 100.0).toInt() else rawProg.toInt()
        return TorrentLiveStats(
            peers = peers.coerceAtLeast(0),
            downloadSpeedBytesPerSec = speed.coerceAtLeast(0L),
            progressPct = pct.coerceIn(0, 100),
        )
    }

    fun stop() {
        cancelAllTasks()
        pinnedEngines.clear()
        synchronized(this) {
            runCatching { server?.close() }
            server = null
        }
    }

    private fun cancelTask(key: String) {
        pendingTasks.remove(key)?.cancel(false)
    }

    private fun cancelAllTasks() {
        for (k in pendingTasks.keys.toList()) {
            pendingTasks.remove(k)?.cancel(false)
        }
    }
}
