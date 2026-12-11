package io.github.stremioauto.player

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.media3.common.Player
import io.github.stremioauto.AppGraph
import io.github.stremioauto.CarLink
import io.github.stremioauto.car.SurfaceRules
import io.github.stremioauto.data.PlayRequest
import okhttp3.Request
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Mirrors CarPlayer state and metadata into the process-wide framework MediaSession
 * and forwards MediaSession/steering-wheel controls back to the car host.
 * Adapted from yt-auto (MIT, Evandro Begati).
 */
class SessionBridge(
    private val context: Context,
    private val player: CarPlayer,
    private val onNextEpisode: () -> Unit,
    private val onPreviousAction: () -> Unit,
    private val onSearchQuery: (String) -> Unit,
    private val onPlayRequest: (PlayRequest) -> Unit,
) : CarPlayer.Listener {
    private val ui = Handler(Looper.getMainLooper())
    private val session: MediaSession = CarLink.mediaSession(context)
    private var released = false
    private var lastPublishedAt = 0L
    private var lastPublishedPos = 0L
    private var lastPlaying = false
    private var metaKey = ""
    private var currentMeta: MediaMetadata? = null
    private var currentDuration = 0L

    private val wheelTick = Runnable { wheel.tick() }
    private val wheel: WheelKeys = WheelKeys(
        schedule = { ui.postDelayed(wheelTick, it) },
        cancel = { ui.removeCallbacks(wheelTick) },
        act = { action ->
            when (action) {
                Wheel.NEXT -> onNextEpisode()
                Wheel.PREVIOUS -> onPreviousAction()
                Wheel.FORWARD -> player.seekBy(10)
                Wheel.BACK -> player.seekBy(-10)
            }
        },
    )

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            @Suppress("DEPRECATION")
            val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                ?: return super.onMediaButtonEvent(mediaButtonIntent)
            val down = event.action == KeyEvent.ACTION_DOWN
            val longPress = (event.flags and KeyEvent.FLAG_LONG_PRESS) != 0
            return wheel.key(down, event.keyCode, event.repeatCount, longPress) ||
                super.onMediaButtonEvent(mediaButtonIntent)
        }

        override fun onPlay() = player.play()
        override fun onPause() = player.pause()
        override fun onSkipToNext() = onNextEpisode()
        override fun onSkipToPrevious() = onPreviousAction()
        override fun onSeekTo(pos: Long) = player.seekTo(pos)
        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                CarLink.ACTION_REWIND -> player.seekBy(-10)
                CarLink.ACTION_FORWARD -> player.seekBy(10)
            }
        }

        override fun onPlayFromMediaId(mediaId: String, extras: Bundle?) {
            val app = AppGraph.get(context)
            val dl = app.downloads.findCompleted(mediaId)
            if (dl != null) {
                val resumePos = app.progress.resumePositionMs(dl.videoId, dl.streamJson)
                onPlayRequest(dl.toPlayRequest(startPositionMs = resumePos))
                return
            }
            val entry = app.progress.get(mediaId) ?: return
            val raw = entry.streamJson ?: return
            val resumePos = app.progress.resumePositionMs(entry.videoId, raw)
            onPlayRequest(
                PlayRequest(
                    metaId = entry.metaId,
                    type = entry.type,
                    videoId = entry.videoId,
                    name = entry.name,
                    poster = entry.poster,
                    episodeLabel = entry.episodeLabel,
                    streamJson = raw,
                    addonName = entry.addonName ?: "Saved stream",
                    startPositionMs = resumePos,
                ),
            )
        }

        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            val q = query?.trim().orEmpty()
            if (q.isEmpty()) player.play() else onSearchQuery(q)
        }
    }

    init {
        activate()
        player.addListener(this)
    }

    fun activate() {
        if (released) return
        CarLink.activeSessionCallback = callback
        session.setCallback(callback, ui)
    }

    fun publishRequest(request: PlayRequest) {
        activate()
        if (!session.isActive) session.isActive = true
        val title = request.name
        val artist = request.episodeLabel?.takeIf { it.isNotBlank() } ?: request.addonName
        val art = request.poster.orEmpty()
        val key = "$title|$artist|$art"
        if (key == metaKey) return
        metaKey = key
        currentDuration = 0L

        fun applyMeta(bmp: Bitmap?) {
            if (released || metaKey != key) return
            val builder = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            if (bmp != null) builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
            if (currentDuration > 0) builder.putLong(MediaMetadata.METADATA_KEY_DURATION, currentDuration)
            currentMeta = builder.build()
            session.setMetadata(currentMeta)
        }

        applyMeta(null)
        if (art.startsWith("http://") || art.startsWith("https://")) {
            val http = AppGraph.get(context).http
            thread(name = "stremio-art") {
                val bmp = runCatching {
                    http.newCall(Request.Builder().url(art).get().build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val bytes = resp.body?.bytes() ?: return@use null
                        val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                        val (w, h) = SurfaceRules.artSize(full.width, full.height)
                        if (w != full.width || h != full.height) Bitmap.createScaledBitmap(full, w, h, true) else full
                    }
                }.getOrNull()
                ui.post { applyMeta(bmp) }
            }
        }
    }

    fun clearPlayback() {
        metaKey = ""
        currentMeta = null
        currentDuration = 0L
        session.setMetadata(null)
        session.setPlaybackState(CarLink.buildPlaybackState(false))
    }

    override fun onStateChanged(playbackState: Int, isPlaying: Boolean) {
        if (released) return
        val buffering = !isPlaying && playbackState == Player.STATE_BUFFERING && player.exoPlayer.playWhenReady
        if (!session.isActive && (isPlaying || buffering)) session.isActive = true
        lastPlaying = isPlaying
        lastPublishedPos = player.positionMs
        lastPublishedAt = SystemClock.elapsedRealtime()
        session.setPlaybackState(CarLink.buildPlaybackState(isPlaying, lastPublishedPos, 1f, buffering = buffering))
    }

    override fun onPositionTick(positionMs: Long, durationMs: Long) {
        if (released || player.currentRequest == null) return
        val now = SystemClock.elapsedRealtime()
        val expected = lastPublishedPos + if (lastPlaying) (now - lastPublishedAt) else 0L
        if (abs(positionMs - expected) > 1500L || lastPlaying != player.isPlaying) {
            lastPlaying = player.isPlaying
            lastPublishedPos = positionMs
            lastPublishedAt = now
            session.setPlaybackState(CarLink.buildPlaybackState(lastPlaying, positionMs, 1f))
        }
        if (durationMs > 0 && durationMs != currentDuration) {
            currentDuration = durationMs
            currentMeta?.let { m ->
                currentMeta = MediaMetadata.Builder(m)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                    .build()
                session.setMetadata(currentMeta)
            }
        }
    }

    fun release() {
        released = true
        ui.removeCallbacksAndMessages(null)
        player.removeListener(this)
        if (CarLink.activeSessionCallback === callback) {
            CarLink.activeSessionCallback = null
            val liveHost = CarLink.host
            if (liveHost != null && liveHost.isAttached) {
                liveHost.reattachSessionCallback()
            } else {
                session.setCallback(CarLink.idleCallback, ui)
            }
        }
    }
}
