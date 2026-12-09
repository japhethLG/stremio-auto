package io.github.stremioauto

import android.content.Context
import android.media.AudioAttributes
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.stremioauto.car.CarSurfaceHost
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.server.BuiltInServerController

/**
 * Process-wide bridge connecting the phone UI, MediaBrowserService, and live CarSurfaceHost.
 */
object CarLink {
    const val ACTION_REWIND = "stremio_rewind_10"
    const val ACTION_FORWARD = "stremio_forward_10"

    @Volatile var host: CarSurfaceHost? = null
    @Volatile var pending: PlayRequest? = null
    @Volatile var reconnectRequest: PlayRequest? = null
    @Volatile var sharedSession: MediaSession? = null
    @Volatile var activeSessionCallback: MediaSession.Callback? = null
    @Volatile private var appContext: Context? = null

    val hasCarPlayer: Boolean get() = host?.inPlayer == true
    val hasCarHost: Boolean get() = host != null

    val idleCallback: MediaSession.Callback = object : MediaSession.Callback() {
        override fun onPlayFromMediaId(mediaId: String, extras: Bundle?) {
            val ctx = appContext ?: return
            val app = AppGraph.get(ctx)
            val entry = app.progress.get(mediaId) ?: return
            val raw = entry.streamJson ?: return
            val resumePos = app.progress.resumePositionMs(entry.videoId, raw)
            playInCar(
                ctx,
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
    }

    fun mediaSession(ctx: Context): MediaSession {
        appContext = ctx.applicationContext
        sharedSession?.let { return it }
        return synchronized(this) {
            sharedSession ?: MediaSession(ctx.applicationContext, "stremio-auto").also { session ->
                session.setPlaybackToLocal(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                session.setCallback(idleCallback, Handler(Looper.getMainLooper()))
                session.setPlaybackState(buildPlaybackState(false))
                session.isActive = true
                sharedSession = session
            }
        }
    }

    fun buildPlaybackState(
        playing: Boolean,
        positionMs: Long = PlaybackState.PLAYBACK_POSITION_UNKNOWN,
        rate: Float = 1f,
        buffering: Boolean = false,
    ): PlaybackState {
        val state = when {
            playing -> PlaybackState.STATE_PLAYING
            buffering -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PAUSED
        }
        return PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or
                    PlaybackState.ACTION_PLAY_FROM_SEARCH,
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(ACTION_REWIND, "Rewind 10 s", R.drawable.ic_replay_10).build(),
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(ACTION_FORWARD, "Forward 10 s", R.drawable.ic_forward_10).build(),
            )
            .setState(state, positionMs, rate)
            .build()
    }

    fun waitingForCarState(ctx: Context): PlaybackState =
        PlaybackState.Builder()
            .setState(PlaybackState.STATE_ERROR, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            .setErrorMessage(ctx.getString(R.string.open_car_to_play))
            .build()

    /**
     * Plays [request] immediately if the car surface host is alive; otherwise queues it as pending
     * and publishes a waiting message on the MediaSession for the phone RemoteBar.
     */
    fun playInCar(ctx: Context, request: PlayRequest): Boolean {
        val session = mediaSession(ctx)
        val liveHost = host
        if (liveHost != null && liveHost.isAttached) {
            pending = null
            liveHost.play(request)
            return true
        }
        pending = request
        session.setPlaybackState(waitingForCarState(ctx))
        return false
    }

    fun onForegroundServiceActive() {
        host?.player?.ensureAudioFocus()
    }

    fun consumePending(): PlayRequest? = synchronized(this) {
        val req = pending
        pending = null
        req
    }

    fun onCarDisconnected(ctx: Context) {
        val settings = AppGraph.get(ctx).settings
        val currentReq = host?.currentPlayRequest()
        if (settings.resumeOnReconnect && currentReq != null) {
            val savedPos = AppGraph.get(ctx).progress.get(currentReq.videoId)?.positionMs ?: 0L
            reconnectRequest = currentReq.copy(startPositionMs = savedPos)
            sharedSession?.setPlaybackState(buildPlaybackState(false, savedPos))
        } else {
            reconnectRequest = null
            if (pending == null) {
                sharedSession?.setMetadata(null)
                sharedSession?.setPlaybackState(buildPlaybackState(false))
            }
        }
        if (!settings.keepPlayingInBackground) {
            host?.player?.stop()
            MediaService.stopPlaybackForeground(ctx)
            BuiltInServerController.onCarDisconnected()
            if (pending == null) {
                sharedSession?.isActive = false
            }
        }
    }

    fun resetForTest() {
        host = null
        pending = null
        reconnectRequest = null
        activeSessionCallback = null
        sharedSession?.setCallback(idleCallback, Handler(Looper.getMainLooper()))
        sharedSession?.setMetadata(null)
        sharedSession?.setPlaybackState(buildPlaybackState(false))
    }
}
