package io.github.stremioauto.server

import android.content.Context
import io.github.stremioauto.AppGraph
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

data class TorrentLiveStats(
    val peers: Int,
    val downloadSpeedBytesPerSec: Long,
    val progressPct: Int,
)

/**
 * Process-wide lifecycle controller for the built-in pure-Kotlin Stremio streaming server.
 * Lazily boots [StremioServer] on 127.0.0.1:11470..11474 (falling back to an ephemeral port)
 * under the app's cache directory.
 */
object BuiltInServerController {
    @Volatile private var server: StremioServer? = null

    fun ensureStarted(context: Context): String {
        val current = server
        if (current != null && current.isRunning) return current.baseUrl
        val appCtx = context.applicationContext
        // Obtain OkHttpClient outside synchronized(this) to prevent AB-BA lock inversion with AppGraph
        val http = AppGraph.get(appCtx).http
        return synchronized(this) {
            val existing = server
            if (existing != null && existing.isRunning) return@synchronized existing.baseUrl
            val cacheDir = File(appCtx.cacheDir, "stremio-server")
            val srv = StremioServer(
                cacheRoot = cacheDir,
                http = http,
            )
            srv.start()
            server = srv
            srv.baseUrl
        }
    }

    fun activeServer(): StremioServer? = server?.takeIf { it.isRunning }

    fun activeBaseUrl(): String? = activeServer()?.baseUrl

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
        synchronized(this) {
            runCatching { server?.close() }
            server = null
        }
    }
}
