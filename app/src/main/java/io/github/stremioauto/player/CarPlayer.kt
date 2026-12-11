package io.github.stremioauto.player

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import io.github.stremioauto.MediaService
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.Playable
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.SubtitleItem
import io.github.stremioauto.server.BuiltInServerController

data class TrackChoice(
    val id: String,
    val label: String,
    val isSelected: Boolean,
    val isOff: Boolean = false,
    val groupIndex: Int = -1,
    val trackIndex: Int = -1,
)

@OptIn(UnstableApi::class)
class CarPlayer(
    context: Context,
    private val settings: Settings,
    private val isCarPlayback: Boolean = true,
) {
    interface Listener {
        fun onStateChanged(playbackState: Int, isPlaying: Boolean) {}
        fun onTracksChanged() {}
        fun onError(message: String) {}
        fun onEnded() {}
        fun onPositionTick(positionMs: Long, durationMs: Long) {}
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<Listener>()

    private val trackSelector = DefaultTrackSelector(appContext)
    private val renderersFactory = object : DefaultRenderersFactory(appContext) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink {
            // Use no-arg Builder so Media3 honors DEFAULT_AUDIO_CAPABILITIES (PCM-only, no passthrough/offload)
            // and downmix multichannel (5.1/7.1) to 2ch 16-bit stereo PCM for Android Auto's media sink.
            return DefaultAudioSink.Builder()
                .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                .setAudioProcessors(arrayOf(StereoDownmixAudioProcessor()))
                .setEnableFloatOutput(false)
                .setEnableAudioTrackPlaybackParams(false)
                .build()
        }
    }
        // Prefer low-power hardware MediaCodec for standard AAC/MP3/Opus while reserving
        // Jellyfin FFmpeg for codecs MediaCodec cannot decode (AC3/EAC3/DTS/TrueHD).
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        .setEnableDecoderFallback(true)

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    val exoPlayer: ExoPlayer = ExoPlayer.Builder(appContext, renderersFactory)
        .setTrackSelector(trackSelector)
        .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
        .setHandleAudioBecomingNoisy(true)
        .setLooper(Looper.getMainLooper())
        .build()
        .apply { volume = 1.0f }

    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private var resumeOnFocusGain = false
    @Volatile var hasAudioFocus: Boolean = false
        private set

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                exoPlayer.volume = 1.0f
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    exoPlayer.play()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                exoPlayer.volume = 0.2f
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnFocusGain = exoPlayer.isPlaying
                if (exoPlayer.isPlaying) exoPlayer.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                exoPlayer.pause()
            }
        }
    }

    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                .build(),
        )
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener(focusListener, mainHandler)
        .build()

    fun ensureAudioFocus() {
        val am = audioManager ?: return
        if (hasAudioFocus || currentRequest == null || !exoPlayer.playWhenReady || exoPlayer.playbackState == Player.STATE_IDLE) return
        val res = am.requestAudioFocus(focusRequest)
        if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            hasAudioFocus = true
            exoPlayer.volume = 1.0f
        } else if (res == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            Log.w(TAG, "Audio focus request returned FAILED (isForeground=${MediaService.isForeground})")
        }
    }

    private fun abandonAudioFocus() {
        resumeOnFocusGain = false
        hasAudioFocus = false
        runCatching { audioManager?.abandonAudioFocusRequest(focusRequest) }
    }

    var currentRequest: PlayRequest? = null
        private set
    var currentPlayable: Playable? = null
        private set
    var lastError: String? = null
        private set
    var playbackSpeed: Float = 1.0f
        private set

    val isPlaying: Boolean get() = exoPlayer.isPlaying
    val playbackState: Int get() = exoPlayer.playbackState
    val positionMs: Long get() = exoPlayer.currentPosition.coerceAtLeast(0L)
    val durationMs: Long get() = exoPlayer.duration.let { if (it == C.TIME_UNSET || it < 0) 0L else it }

    private var ticking = false
    private var carMaxWidth = 0
    private var carMaxHeight = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!ticking) return
            val pos = positionMs
            val dur = durationMs
            listeners.toList().forEach { it.onPositionTick(pos, dur) }
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val idlePauseRunnable = Runnable {
        if (!exoPlayer.isPlaying) {
            MediaService.stopPlaybackForeground(appContext)
            BuiltInServerController.onPlaybackPaused(currentTorrentInfo()?.first)
        }
    }

    private fun startTicking() {
        if (ticking) return
        ticking = true
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
    }

    private fun stopTicking() {
        ticking = false
        mainHandler.removeCallbacks(tickRunnable)
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                lastError = null
                if (exoPlayer.playWhenReady && !hasAudioFocus && (MediaService.isForeground || !isCarPlayback)) {
                    ensureAudioFocus()
                }
            }
            if (exoPlayer.isPlaying || (playbackState == Player.STATE_BUFFERING && exoPlayer.playWhenReady)) {
                startTicking()
            } else if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED || !exoPlayer.isPlaying) {
                stopTicking()
            }
            listeners.toList().forEach { it.onStateChanged(playbackState, exoPlayer.isPlaying) }
            if (playbackState == Player.STATE_ENDED) {
                listeners.toList().forEach { it.onEnded() }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                mainHandler.removeCallbacks(idlePauseRunnable)
                startTicking()
                if (!hasAudioFocus && (MediaService.isForeground || !isCarPlayback)) {
                    ensureAudioFocus()
                }
            } else if (exoPlayer.playbackState != Player.STATE_BUFFERING || !exoPlayer.playWhenReady) {
                stopTicking()
            }
            listeners.toList().forEach { it.onStateChanged(exoPlayer.playbackState, isPlaying) }
        }

        override fun onTracksChanged(tracks: Tracks) {
            listeners.toList().forEach { it.onTracksChanged() }
        }

        override fun onPlayerError(error: PlaybackException) {
            val detail = error.cause?.message?.takeIf { it.isNotBlank() } ?: error.message ?: "Playback error"
            val msg = if (currentPlayable?.needsServer == true) {
                "Streaming server error: $detail"
            } else {
                detail
            }
            lastError = msg
            listeners.toList().forEach { it.onError(msg) }
        }
    }

    init {
        exoPlayer.addListener(playerListener)
        applyLanguagePreferences()
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun applyLanguagePreferences() {
        val audio = settings.preferredAudioLang
        val sub = settings.preferredSubtitleLang
        val builder = trackSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (audio.isNotBlank()) {
            builder.setPreferredAudioLanguage(audio)
        }
        if (sub.isBlank() || sub.equals("off", ignoreCase = true)) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            builder.setPreferredTextLanguage(sub)
        }
        trackSelector.setParameters(builder)
    }

    fun setVideoDecodingEnabled(enabled: Boolean) {
        trackSelector.setParameters(
            trackSelector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled),
        )
        if (!enabled) {
            exoPlayer.clearVideoSurface()
        }
    }

    fun setCarDisplaySize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        carMaxWidth = width
        carMaxHeight = height
        applyVideoCap()
    }

    fun applyVideoCap() {
        val builder = trackSelector.buildUponParameters()
            .setExceedVideoConstraintsIfNecessary(true)
        if (!isCarPlayback) {
            builder.clearVideoSizeConstraints()
        } else if (settings.limitCarVideo720p) {
            val maxW = if (carMaxWidth > 0) minOf(carMaxWidth, 1280) else 1280
            val maxH = if (carMaxHeight > 0) minOf(carMaxHeight, 720) else 720
            builder.setMaxVideoSize(maxW, maxH)
        } else if (carMaxWidth > 0 && carMaxHeight > 0) {
            builder.setMaxVideoSize(maxOf(carMaxWidth, 1280), maxOf(carMaxHeight, 720))
        } else {
            builder.clearVideoSizeConstraints()
        }
        trackSelector.setParameters(builder)
    }

    fun play(
        request: PlayRequest,
        externalSubtitles: List<SubtitleItem> = emptyList(),
        serverUrl: String = settings.serverUrl,
    ) {
        currentRequest = request
        lastError = null
        val stream = StreamItem.fromRawJson(request.streamJson)
        if (stream == null) {
            val msg = "Invalid stream data"
            lastError = msg
            listeners.toList().forEach { it.onError(msg) }
            return
        }
        val playable = StreamResolver.resolve(stream, serverUrl)
        if (playable == null) {
            val msg = "Unsupported stream format"
            lastError = msg
            listeners.toList().forEach { it.onError(msg) }
            return
        }
        currentPlayable = playable
        applyLanguagePreferences()
        applyVideoCap()
        if (playable.needsServer && settings.useBuiltInServer) {
            stream.infoHash?.takeIf { it.isNotBlank() }?.let { BuiltInServerController.onPlaybackStarted(it) }
        }
        mainHandler.removeCallbacks(idlePauseRunnable)

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        if (playable.headers.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(playable.headers)
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(appContext)
            .setDataSourceFactory(httpFactory)

        val itemBuilder = MediaItem.Builder().setUri(Uri.parse(playable.url))
        if (!playable.mimeTypeHint.isNullOrBlank()) {
            itemBuilder.setMimeType(playable.mimeTypeHint)
        }
        if (externalSubtitles.isNotEmpty()) {
            val subConfigs = externalSubtitles.map { sub ->
                val lang = sub.lang.ifBlank { "und" }
                val label = if (sub.addonName.isNotBlank()) "$lang (${sub.addonName})" else lang
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                    .setMimeType(StreamResolver.subtitleMimeType(sub.url))
                    .setLanguage(lang)
                    .setLabel(label)
                    .build()
            }
            itemBuilder.setSubtitleConfigurations(subConfigs)
        }

        try {
            val mediaSource = mediaSourceFactory.createMediaSource(itemBuilder.build())
            exoPlayer.stop()
            exoPlayer.setMediaSource(mediaSource, request.startPositionMs.coerceAtLeast(0L))
            exoPlayer.setPlaybackSpeed(playbackSpeed)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            startTicking()
            MediaService.startPlaybackForeground(
                appContext,
                request.name,
                request.episodeLabel ?: request.addonName,
            )
            if (MediaService.isForeground || !isCarPlayback) {
                ensureAudioFocus()
            }
        } catch (t: Throwable) {
            val msg = t.message ?: "Unable to open stream"
            lastError = msg
            listeners.toList().forEach { it.onError(msg) }
        }
    }

    fun play() {
        mainHandler.removeCallbacks(idlePauseRunnable)
        currentTorrentInfo()?.first?.let { BuiltInServerController.onPlaybackStarted(it) }
        currentRequest?.let { req ->
            MediaService.startPlaybackForeground(
                appContext,
                req.name,
                req.episodeLabel ?: req.addonName,
            )
        }
        exoPlayer.play()
        startTicking()
        if (MediaService.isForeground || !isCarPlayback) {
            ensureAudioFocus()
        }
    }

    fun pause() {
        resumeOnFocusGain = false
        exoPlayer.pause()
        stopTicking()
        mainHandler.removeCallbacks(idlePauseRunnable)
        mainHandler.postDelayed(idlePauseRunnable, IDLE_PAUSE_STOP_FGS_MS)
    }

    fun toggle() {
        if (exoPlayer.isPlaying) pause() else play()
    }

    fun seekTo(ms: Long) {
        val dur = durationMs
        val clamped = if (dur > 0) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
        exoPlayer.seekTo(clamped)
    }

    fun seekBy(deltaSec: Int) {
        seekTo(positionMs + deltaSec * 1000L)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        playbackSpeed = clamped
        exoPlayer.setPlaybackSpeed(clamped)
        listeners.toList().forEach { it.onStateChanged(exoPlayer.playbackState, exoPlayer.isPlaying) }
    }

    fun currentTorrentInfo(): Pair<String, Int>? {
        if (currentPlayable?.needsServer != true) return null
        val stream = currentRequest?.streamJson?.let { StreamItem.fromRawJson(it) } ?: return null
        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return null
        return hash to (stream.fileIdx ?: 0)
    }

    fun stop() {
        mainHandler.removeCallbacks(idlePauseRunnable)
        stopTicking()
        val prevHash = currentTorrentInfo()?.first
        exoPlayer.playWhenReady = false
        exoPlayer.stop()
        abandonAudioFocus()
        MediaService.stopPlaybackForeground(appContext)
        currentRequest = null
        currentPlayable = null
        if (prevHash != null && settings.useBuiltInServer) {
            BuiltInServerController.onPlaybackStopped(prevHash)
        }
    }

    fun audioTracks(): List<TrackChoice> {
        val result = mutableListOf<TrackChoice>()
        val groups = exoPlayer.currentTracks.groups
        for (gi in groups.indices) {
            val g = groups[gi]
            if (g.type != C.TRACK_TYPE_AUDIO) continue
            for (ti in 0 until g.length) {
                val fmt = g.getTrackFormat(ti)
                val lang = fmt.language?.takeIf { it.isNotBlank() && it != "und" }
                val label = buildList {
                    fmt.label?.takeIf { it.isNotBlank() }?.let { add(it) }
                    lang?.let { if (none { s -> s.equals(it, ignoreCase = true) }) add(it.uppercase()) }
                    fmt.codecs?.takeIf { it.isNotBlank() }?.let { add(it) }
                    if (fmt.channelCount > 0) add("${fmt.channelCount}ch")
                }.joinToString(" · ").ifBlank { "Audio ${result.size + 1}" }
                result.add(
                    TrackChoice(
                        id = "audio:$gi:$ti",
                        label = label,
                        isSelected = g.isTrackSelected(ti),
                        groupIndex = gi,
                        trackIndex = ti,
                    ),
                )
            }
        }
        return result
    }

    fun subtitleTracks(): List<TrackChoice> {
        val result = mutableListOf<TrackChoice>()
        val groups = exoPlayer.currentTracks.groups
        var anySelected = false
        val items = mutableListOf<TrackChoice>()
        for (gi in groups.indices) {
            val g = groups[gi]
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (ti in 0 until g.length) {
                val fmt = g.getTrackFormat(ti)
                val selected = g.isTrackSelected(ti)
                if (selected) anySelected = true
                val label = buildList {
                    fmt.label?.takeIf { it.isNotBlank() }?.let { add(it) }
                    fmt.language?.takeIf { it.isNotBlank() && it != "und" }?.let { l ->
                        if (none { it.contains(l, ignoreCase = true) }) add(l.uppercase())
                    }
                }.joinToString(" · ").ifBlank { "Subtitle ${items.size + 1}" }
                items.add(
                    TrackChoice(
                        id = "text:$gi:$ti",
                        label = label,
                        isSelected = selected,
                        groupIndex = gi,
                        trackIndex = ti,
                    ),
                )
            }
        }
        result.add(TrackChoice(id = "text:off", label = "Off", isSelected = !anySelected, isOff = true))
        result.addAll(items)
        return result
    }

    fun selectAudioTrack(choice: TrackChoice) {
        val groups = exoPlayer.currentTracks.groups
        if (choice.groupIndex !in groups.indices) return
        val g = groups[choice.groupIndex]
        if (g.type != C.TRACK_TYPE_AUDIO || choice.trackIndex !in 0 until g.length) return
        val override = TrackSelectionOverride(g.mediaTrackGroup, listOf(choice.trackIndex))
        trackSelector.setParameters(
            trackSelector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .addOverride(override),
        )
    }

    fun selectSubtitleTrack(choice: TrackChoice) {
        val builder = trackSelector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (choice.isOff) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            val groups = exoPlayer.currentTracks.groups
            if (choice.groupIndex !in groups.indices) return
            val g = groups[choice.groupIndex]
            if (g.type != C.TRACK_TYPE_TEXT || choice.trackIndex !in 0 until g.length) return
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            builder.addOverride(TrackSelectionOverride(g.mediaTrackGroup, listOf(choice.trackIndex)))
        }
        trackSelector.setParameters(builder)
    }

    fun hasSelectedAudioTrack(): Boolean = audioTracks().any { it.isSelected }
    fun hasSelectedTextTrack(): Boolean = subtitleTracks().any { !it.isOff && it.isSelected }

    fun release() {
        mainHandler.removeCallbacks(idlePauseRunnable)
        stopTicking()
        val prevHash = currentTorrentInfo()?.first
        exoPlayer.removeListener(playerListener)
        abandonAudioFocus()
        MediaService.stopPlaybackForeground(appContext)
        exoPlayer.release()
        listeners.clear()
        if (prevHash != null && settings.useBuiltInServer) {
            BuiltInServerController.onPlaybackStopped(prevHash)
        }
    }

    companion object {
        private const val TAG = "CarPlayer"
        private const val IDLE_PAUSE_STOP_FGS_MS = 30_000L
    }
}
