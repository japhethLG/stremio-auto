package io.github.stremioauto.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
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
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.Playable
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.SubtitleItem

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
    val exoPlayer: ExoPlayer = ExoPlayer.Builder(
        appContext,
        DefaultRenderersFactory(appContext)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON),
    )
        .setTrackSelector(trackSelector)
        .setLooper(Looper.getMainLooper())
        .build()

    var currentRequest: PlayRequest? = null
        private set
    var currentPlayable: Playable? = null
        private set
    var lastError: String? = null
        private set

    val isPlaying: Boolean get() = exoPlayer.isPlaying
    val playbackState: Int get() = exoPlayer.playbackState
    val positionMs: Long get() = exoPlayer.currentPosition.coerceAtLeast(0L)
    val durationMs: Long get() = exoPlayer.duration.let { if (it == C.TIME_UNSET || it < 0) 0L else it }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val pos = positionMs
            val dur = durationMs
            listeners.toList().forEach { it.onPositionTick(pos, dur) }
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) lastError = null
            listeners.toList().forEach { it.onStateChanged(playbackState, exoPlayer.isPlaying) }
            if (playbackState == Player.STATE_ENDED) {
                listeners.toList().forEach { it.onEnded() }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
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
        mainHandler.post(tickRunnable)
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
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        } catch (t: Throwable) {
            val msg = t.message ?: "Unable to open stream"
            lastError = msg
            listeners.toList().forEach { it.onError(msg) }
        }
    }

    fun play() {
        exoPlayer.play()
    }

    fun pause() {
        exoPlayer.pause()
    }

    fun toggle() {
        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
    }

    fun seekTo(ms: Long) {
        val dur = durationMs
        val clamped = if (dur > 0) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
        exoPlayer.seekTo(clamped)
    }

    fun seekBy(deltaSec: Int) {
        seekTo(positionMs + deltaSec * 1000L)
    }

    fun stop() {
        exoPlayer.stop()
        currentRequest = null
        currentPlayable = null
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
        mainHandler.removeCallbacks(tickRunnable)
        exoPlayer.removeListener(playerListener)
        exoPlayer.release()
        listeners.clear()
    }
}
