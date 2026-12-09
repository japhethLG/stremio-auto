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
    private const val MOBILE_MAX_CONNECTIONS = 20
    private const val MOBILE_SOFT_SPEED_LIMIT_BPS = 4L * 1024L * 1024L // ~32 Mbps once buffered ahead
    private const val PAUSE_GRACE_SEC = 10L
    private const val STOP_REMOVE_GRACE_SEC = 15L

    @Volatile private var server: StremioServer? = null

    private val lifecycleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "stremio-srv-lc").apply { isDaemon = true }
    }
    private val pendingTasks = ConcurrentHashMap<String, ScheduledFuture<*>>()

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

    fun onPlaybackStarted(infoHash: String) {
        val key = infoHash.lowercase()
        cancelTask(key)
        val srv = activeServer() ?: return
        // Tear down any other stale torrent engines so only the actively played swarm runs
        for (other in srv.activeInfoHashes()) {
            if (other != key) {
                cancelTask(other)
                srv.removeEngine(other)
            }
        }
        srv.resumeEngine(key)
    }

    fun onPlaybackPaused(infoHash: String?) {
        val key = infoHash?.lowercase()?.takeIf { it.isNotBlank() } ?: return
        cancelTask(key)
        val future = lifecycleScheduler.schedule({
            pendingTasks.remove(key)
            activeServer()?.pauseEngine(key)
        }, PAUSE_GRACE_SEC, TimeUnit.SECONDS)
        pendingTasks[key] = future
    }

    fun onPlaybackStopped(infoHash: String?) {
        val srv = activeServer() ?: return
        val key = infoHash?.lowercase()?.takeIf { it.isNotBlank() }
        if (key == null) {
            cancelAllTasks()
            srv.pauseAllEngines()
            return
        }
        // Immediately pause network/CPU work while keeping cache briefly for fast file switches
        srv.pauseEngine(key)
        cancelTask(key)
        val future = lifecycleScheduler.schedule({
            pendingTasks.remove(key)
            activeServer()?.removeEngine(key)
        }, STOP_REMOVE_GRACE_SEC, TimeUnit.SECONDS)
        pendingTasks[key] = future
    }

    fun onCarDisconnected() {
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
