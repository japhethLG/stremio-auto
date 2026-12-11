package io.github.stremioauto

import android.app.Activity
import android.content.Context
import android.media.AudioAttributes
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.Observer
import io.github.stremioauto.car.CarSurfaceHost
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.server.BuiltInServerController
import java.util.concurrent.CopyOnWriteArraySet

enum class PlaybackTarget { PHONE, CAR }

interface PhonePlaybackHandle {
    val isPlaying: Boolean
    val currentRequest: PlayRequest?
    val positionMs: Long
    fun pause()
    fun stopAndClose(clearSession: Boolean = true)
    fun ensureAudioFocus()
}

/**
 * Process-wide bridge connecting the phone UI, phone player, MediaBrowserService,
 * and live CarSurfaceHost.
 */
object CarLink {
    const val ACTION_REWIND = "stremio_rewind_10"
    const val ACTION_FORWARD = "stremio_forward_10"

    @Volatile var host: CarSurfaceHost? = null
    @Volatile var phonePlayer: PhonePlaybackHandle? = null
    @Volatile var pending: PlayRequest? = null
    @Volatile var reconnectRequest: PlayRequest? = null
    @Volatile var sharedSession: MediaSession? = null
    @Volatile var activeSessionCallback: MediaSession.Callback? = null
    @Volatile var pendingOpenDetail: PlayRequest? = null
    @Volatile var carConnectionOverrideForTest: Boolean? = null
    @Volatile var targetOverride: PlaybackTarget? = null
        private set

    @Volatile private var appContext: Context? = null
    @Volatile private var carConnectionProjected: Boolean = false
    @Volatile private var observingCarConnection: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    val hasCarPlayer: Boolean get() = host?.inPlayer == true
    val hasCarHost: Boolean get() = host != null
    val hasPhonePlayer: Boolean get() = phonePlayer != null
    val isCarConnected: Boolean get() = (carConnectionOverrideForTest ?: carConnectionProjected) || hasCarHost
    val effectiveTarget: PlaybackTarget get() = resolveTarget(isCarConnected, targetOverride)

    fun resolveTarget(isCarConnected: Boolean, override: PlaybackTarget?): PlaybackTarget =
        override ?: if (isCarConnected) PlaybackTarget.CAR else PlaybackTarget.PHONE

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyStateChanged() {
        val dispatch = Runnable {
            for (listener in listeners) {
                runCatching { listener() }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch.run()
        } else {
            mainHandler.post(dispatch)
        }
    }

    fun ensureCarConnectionObserver(ctx: Context) {
        val appCtx = ctx.applicationContext
        appContext = appCtx
        if (observingCarConnection) return
        synchronized(this) {
            if (observingCarConnection) return
            observingCarConnection = true
        }
        val start = Runnable {
            runCatching {
                val live = CarConnection(appCtx).type
                val obs = Observer<Int> { type ->
                    val projected = type == CarConnection.CONNECTION_TYPE_PROJECTION ||
                        type == CarConnection.CONNECTION_TYPE_NATIVE
                    val prevProjected = carConnectionProjected
                    val wasConnected = isCarConnected
                    carConnectionProjected = projected
                    if ((prevProjected || hasCarHost) && !projected && type == CarConnection.CONNECTION_TYPE_NOT_CONNECTED) {
                        onCarDisconnected(appCtx)
                    } else if (!wasConnected && isCarConnected) {
                        if (phonePlayer == null && targetOverride == PlaybackTarget.PHONE) {
                            targetOverride = null
                        }
                        notifyStateChanged()
                    } else {
                        notifyStateChanged()
                    }
                }
                live.observeForever(obs)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            start.run()
        } else {
            mainHandler.post(start)
        }
    }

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

    fun onCarHostAttached(h: CarSurfaceHost) {
        val wasConnected = isCarConnected
        host = h
        if (!wasConnected && phonePlayer == null && targetOverride == PlaybackTarget.PHONE) {
            targetOverride = null
        }
        notifyStateChanged()
    }

    fun onCarHostReleased(h: CarSurfaceHost, savedPos: Long) {
        if (host === h) {
            host = null
            if (!isCarConnected) {
                targetOverride = null
            }
            if (pending == null && phonePlayer == null) {
                sharedSession?.setPlaybackState(buildPlaybackState(false, savedPos))
            }
            notifyStateChanged()
        }
    }

    fun registerPhonePlayer(handle: PhonePlaybackHandle) {
        phonePlayer = handle
        notifyStateChanged()
    }

    fun unregisterPhonePlayer(handle: PhonePlaybackHandle) {
        if (phonePlayer === handle) {
            phonePlayer = null
            notifyStateChanged()
        }
    }

    fun stopPhonePlayback(clearSession: Boolean = false) {
        phonePlayer?.stopAndClose(clearSession)
    }

    fun setTargetOverride(target: PlaybackTarget?) {
        targetOverride = target
        notifyStateChanged()
    }

    fun clearPending(ctx: Context) {
        if (pending != null) {
            pending = null
            if (!hasCarPlayer && phonePlayer == null) {
                mediaSession(ctx).setPlaybackState(buildPlaybackState(false))
            }
            notifyStateChanged()
        }
    }

    /**
     * Plays [request] immediately if the car surface host is alive; otherwise queues it as pending
     * and publishes a waiting message on the MediaSession for the phone RemoteBar.
     */
    fun playInCar(ctx: Context, request: PlayRequest): Boolean {
        stopPhonePlayback(clearSession = false)
        val session = mediaSession(ctx)
        val liveHost = host
        if (liveHost != null && liveHost.isAttached) {
            pending = null
            liveHost.play(request)
            notifyStateChanged()
            return true
        }
        pending = request
        session.setPlaybackState(waitingForCarState(ctx))
        notifyStateChanged()
        return false
    }

    /**
     * Plays [request] from the phone UI, routing to either the phone video player or Android Auto
     * based on [effectiveTarget].
     */
    fun playFromPhone(activity: Activity, request: PlayRequest) {
        if (effectiveTarget == PlaybackTarget.CAR) {
            playInCar(activity, request)
        } else {
            clearPending(activity)
            if (hasCarPlayer) {
                host?.handoffToPhone()
            }
            PhonePlayerActivity.start(activity, request)
        }
    }

    /**
     * Switches playback output target and hands off any active playback (or queued car playback)
     * at its current timestamp.
     */
    fun switchTarget(activity: Activity, target: PlaybackTarget) {
        targetOverride = target
        if (target == PlaybackTarget.PHONE) {
            val carHandoff = host?.handoffToPhone()
            val pendingReq = if (carHandoff == null) consumePending() else null
            if (pendingReq != null) {
                mediaSession(activity).setPlaybackState(buildPlaybackState(false))
            }
            notifyStateChanged()
            if (carHandoff != null) {
                PhonePlayerActivity.start(activity, carHandoff.first.copy(startPositionMs = carHandoff.second))
            } else if (pendingReq != null) {
                PhonePlayerActivity.start(activity, pendingReq)
            }
        } else {
            val phone = phonePlayer
            val activeReq = phone?.currentRequest
            val pos = phone?.positionMs ?: 0L
            if (phone != null && activeReq != null) {
                phone.stopAndClose(clearSession = false)
                playInCar(activity, activeReq.copy(startPositionMs = pos))
            }
            notifyStateChanged()
        }
    }

    fun onForegroundServiceActive() {
        val phone = phonePlayer
        if (phone != null) {
            phone.ensureAudioFocus()
        } else if (hasCarPlayer) {
            host?.player?.ensureAudioFocus()
        }
    }

    fun consumePending(): PlayRequest? = synchronized(this) {
        val req = pending
        pending = null
        req
    }

    fun onCarDisconnected(ctx: Context) {
        val settings = AppGraph.get(ctx).settings
        val currentReq = host?.currentPlayRequest()
        if (!isCarConnected) {
            targetOverride = null
        }
        if (settings.resumeOnReconnect && currentReq != null) {
            val savedPos = AppGraph.get(ctx).progress.get(currentReq.videoId)?.positionMs ?: 0L
            reconnectRequest = currentReq.copy(startPositionMs = savedPos)
            if (phonePlayer == null) {
                sharedSession?.setPlaybackState(buildPlaybackState(false, savedPos))
            }
        } else {
            reconnectRequest = null
            if (pending == null && phonePlayer == null) {
                sharedSession?.setMetadata(null)
                sharedSession?.setPlaybackState(buildPlaybackState(false))
            }
        }
        if (!settings.keepPlayingInBackground) {
            host?.player?.stop()
            if (phonePlayer == null) {
                MediaService.stopPlaybackForeground(ctx)
                BuiltInServerController.onCarDisconnected()
                if (pending == null) {
                    sharedSession?.isActive = false
                }
            }
        }
        notifyStateChanged()
    }

    fun resetForTest() {
        host = null
        phonePlayer = null
        pending = null
        reconnectRequest = null
        activeSessionCallback = null
        pendingOpenDetail = null
        carConnectionProjected = false
        carConnectionOverrideForTest = null
        targetOverride = null
        listeners.clear()
        sharedSession?.setCallback(idleCallback, Handler(Looper.getMainLooper()))
        sharedSession?.setMetadata(null)
        sharedSession?.setPlaybackState(buildPlaybackState(false))
    }
}
