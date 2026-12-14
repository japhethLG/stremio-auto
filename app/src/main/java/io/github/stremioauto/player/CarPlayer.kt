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
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import io.github.stremioauto.MediaService
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.Playable
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.SubtitleItem
import io.github.stremioauto.offline.DownloadSourceKind
import io.github.stremioauto.offline.DownloadStartResult
import io.github.stremioauto.offline.DownloadStatus
import io.github.stremioauto.offline.HttpProgressiveDataSource
import io.github.stremioauto.offline.OfflineDownloadManager
import io.github.stremioauto.offline.OfflineSubtitle
import io.github.stremioauto.offline.PromotableHttpDataSource
import io.github.stremioauto.offline.PromotableHttpSession
import io.github.stremioauto.server.BuiltInServerController
import io.github.stremioauto.server.SubtitlesConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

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
    private val downloads: OfflineDownloadManager? = null,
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
    @Volatile var isPlayingOffline: Boolean = false
        private set
    @Volatile var activeDownloadId: String? = null
        private set
    @Volatile var isAudioOnlyMode: Boolean = false
        private set
    @Volatile var subtitleDelayMs: Long = 0L
        private set
    @Volatile private var lastKnownBufferedAheadMs: Long = 0L
    @Volatile private var lastKnownPlaying: Boolean = false
    private var promotableHttpSession: PromotableHttpSession? = null
    private var lastExternalSubtitles: List<SubtitleItem> = emptyList()
    private var lastOfflineSubtitles: List<OfflineSubtitle> = emptyList()
    private var lastDataSourceFactory: DataSource.Factory? = null
    private var lastMediaUri: Uri? = null
    private var lastMimeTypeHint: String? = null

    val hasAdjustableSubtitles: Boolean
        get() = lastExternalSubtitles.isNotEmpty() || lastOfflineSubtitles.isNotEmpty()

    val isPlaying: Boolean get() = exoPlayer.isPlaying
    val playbackState: Int get() = exoPlayer.playbackState
    val positionMs: Long get() = exoPlayer.currentPosition.coerceAtLeast(0L)
    val durationMs: Long get() = exoPlayer.duration.let { if (it == C.TIME_UNSET || it < 0) 0L else it }
    fun bufferedAheadMs(): Long = (exoPlayer.bufferedPosition - exoPlayer.currentPosition).coerceAtLeast(0L)

    private var ticking = false
    private var carMaxWidth = 0
    private var carMaxHeight = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!ticking) return
            val pos = positionMs
            val dur = durationMs
            lastKnownBufferedAheadMs = (exoPlayer.bufferedPosition - pos).coerceAtLeast(0L)
            lastKnownPlaying = exoPlayer.isPlaying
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
            lastKnownPlaying = exoPlayer.isPlaying
            lastKnownBufferedAheadMs = (exoPlayer.bufferedPosition - exoPlayer.currentPosition).coerceAtLeast(0L)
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
            lastKnownPlaying = isPlaying
            lastKnownBufferedAheadMs = (exoPlayer.bufferedPosition - exoPlayer.currentPosition).coerceAtLeast(0L)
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

    /** Toggles Audio-Only Drive Mode (disables video decoding cleanly to save heat & distraction). */
    fun setAudioOnlyMode(enabled: Boolean) {
        if (isAudioOnlyMode == enabled) return
        isAudioOnlyMode = enabled
        setVideoDecodingEnabled(!enabled)
        listeners.toList().forEach { it.onStateChanged(exoPlayer.playbackState, exoPlayer.isPlaying) }
    }

    /**
     * Shifts external/offline subtitle cues by [offsetMs] (clamped to ±10s) using [SubtitlesConverter],
     * writing shifted `.vtt` files locally and seamlessly reloading the active media source at the
     * exact current playback position.
     */
    suspend fun applySubtitleDelay(offsetMs: Long, http: OkHttpClient): Boolean {
        val clamped = offsetMs.coerceIn(-10_000L, 10_000L)
        val req = currentRequest ?: return false
        val dsFactory = lastDataSourceFactory ?: return false
        val mediaUri = lastMediaUri ?: return false
        if (!hasAdjustableSubtitles) {
            subtitleDelayMs = clamped
            return false
        }
        val shiftedConfigs = withContext(Dispatchers.IO) {
            val outDir = File(appContext.cacheDir, "shifted_subs").apply { mkdirs() }
            outDir.listFiles()?.forEach { runCatching { it.delete() } }
            val result = mutableListOf<MediaItem.SubtitleConfiguration>()
            var idx = 0
            if (lastOfflineSubtitles.isNotEmpty()) {
                for (sub in lastOfflineSubtitles) {
                    val f = File(sub.localPath)
                    if (!f.isFile) continue
                    val raw = runCatching { f.readText() }.getOrNull() ?: continue
                    val vtt = SubtitlesConverter.convert(raw, toVtt = true, offsetMs = clamped) ?: continue
                    val dest = File(outDir, "sub_${idx++}.vtt")
                    dest.writeText(vtt)
                    result.add(
                        MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(dest))
                            .setMimeType(MimeTypes.TEXT_VTT)
                            .setLanguage(sub.lang.ifBlank { "und" })
                            .setLabel(sub.label)
                            .build(),
                    )
                }
            } else {
                for (sub in lastExternalSubtitles.take(5)) {
                    val raw = runCatching {
                        http.newCall(Request.Builder().url(sub.url).get().build()).execute().use { resp ->
                            if (!resp.isSuccessful) null else resp.body?.string()
                        }
                    }.getOrNull() ?: continue
                    val vtt = SubtitlesConverter.convert(raw, toVtt = true, offsetMs = clamped) ?: continue
                    val dest = File(outDir, "sub_${idx++}.vtt")
                    dest.writeText(vtt)
                    val lang = sub.lang.ifBlank { "und" }
                    val label = if (sub.addonName.isNotBlank()) "$lang (${sub.addonName})" else lang
                    result.add(
                        MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(dest))
                            .setMimeType(MimeTypes.TEXT_VTT)
                            .setLanguage(lang)
                            .setLabel(label)
                            .build(),
                    )
                }
            }
            result
        }
        if (shiftedConfigs.isEmpty()) return false
        return withContext(Dispatchers.Main) {
            if (currentRequest?.videoId != req.videoId) return@withContext false
            subtitleDelayMs = clamped
            val resumePos = positionMs
            val wasPlaying = exoPlayer.playWhenReady
            val itemBuilder = MediaItem.Builder().setUri(mediaUri).setSubtitleConfigurations(shiftedConfigs)
            if (!lastMimeTypeHint.isNullOrBlank()) itemBuilder.setMimeType(lastMimeTypeHint)
            val mediaSourceFactory = DefaultMediaSourceFactory(appContext).setDataSourceFactory(dsFactory)
            val mediaSource = mediaSourceFactory.createMediaSource(itemBuilder.build())
            exoPlayer.setMediaSource(mediaSource, resumePos)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = wasPlaying
            true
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
        serverUrl: String = settings.testServerUrlOverride.orEmpty(),
    ) {
        detachPromotableSession()
        val prevVideoId = currentRequest?.videoId
        currentRequest = request
        lastError = null
        isPlayingOffline = false
        activeDownloadId = null
        if (prevVideoId != request.videoId) {
            subtitleDelayMs = 0L
        }
        lastExternalSubtitles = externalSubtitles
        lastOfflineSubtitles = emptyList()
        lastDataSourceFactory = null
        lastMediaUri = null
        lastMimeTypeHint = null
        lastKnownBufferedAheadMs = 0L
        lastKnownPlaying = false

        val offlineRecord = downloads?.findPlayable(request.videoId, request.streamJson)
        val completedFile = offlineRecord?.takeIf { it.status == DownloadStatus.COMPLETED }
            ?.mediaPath?.let { File(it) }?.takeIf { it.isFile }

        if (completedFile != null) {
            isPlayingOffline = true
            activeDownloadId = offlineRecord.id
            val fileUri = Uri.fromFile(completedFile)
            currentPlayable = Playable(url = fileUri.toString(), headers = emptyMap(), mimeTypeHint = null, needsServer = false)
            applyLanguagePreferences()
            applyVideoCap()
            setVideoDecodingEnabled(!isAudioOnlyMode)
            mainHandler.removeCallbacks(idlePauseRunnable)

            val localDsFactory = DefaultDataSource.Factory(appContext)
            val isLocalHls = completedFile.extension.equals("m3u8", ignoreCase = true)
            lastDataSourceFactory = localDsFactory
            lastMediaUri = fileUri
            lastMimeTypeHint = if (isLocalHls) MimeTypes.APPLICATION_M3U8 else null
            lastOfflineSubtitles = offlineRecord.subtitles
            val mediaSourceFactory = DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(localDsFactory)
            val itemBuilder = MediaItem.Builder().setUri(fileUri)
            if (isLocalHls) {
                itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            }
            val localSubs = offlineRecord.subtitles.mapNotNull { sub ->
                val f = File(sub.localPath)
                if (!f.isFile) return@mapNotNull null
                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f))
                    .setMimeType(sub.mimeType)
                    .setLanguage(sub.lang.ifBlank { "und" })
                    .setLabel(sub.label)
                    .build()
            }
            if (localSubs.isNotEmpty()) {
                itemBuilder.setSubtitleConfigurations(localSubs)
            }
            prepareAndStartExo(mediaSourceFactory, itemBuilder.build(), request)
            return
        }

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
        setVideoDecodingEnabled(!isAudioOnlyMode)
        if (playable.needsServer && settings.testServerUrlOverride == null) {
            stream.infoHash?.takeIf { it.isNotBlank() }?.let { BuiltInServerController.onPlaybackStarted(it) }
        }
        mainHandler.removeCallbacks(idlePauseRunnable)

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(if (playable.needsServer) 45_000 else 20_000)
        if (playable.headers.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(playable.headers)
        }

        val isHls = playable.mimeTypeHint == MimeTypes.APPLICATION_M3U8 ||
            playable.url.contains(".m3u8", ignoreCase = true)

        val progressiveHttpStore = if (
            !playable.needsServer &&
            !isHls &&
            offlineRecord != null &&
            offlineRecord.sourceKind == DownloadSourceKind.HTTP &&
            offlineRecord.isPlayablePartial
        ) {
            downloads.ensureHttpStoreForWatch(offlineRecord.id)
        } else {
            null
        }

        val dataSourceFactory = when {
            progressiveHttpStore != null && offlineRecord != null -> {
                activeDownloadId = offlineRecord.id
                HttpProgressiveDataSource.Factory(
                    store = progressiveHttpStore,
                    fallbackFactory = httpFactory,
                    mediaUri = Uri.parse(playable.url),
                )
            }
            !playable.needsServer && !isHls && playable.url.startsWith("http", ignoreCase = true) -> {
                val session = PromotableHttpSession(playable.url, playable.headers)
                promotableHttpSession = session
                downloads?.onOnlinePlaybackStarted(request.videoId)
                PromotableHttpDataSource.Factory(httpFactory, session)
            }
            else -> {
                if (playable.needsServer && offlineRecord != null && offlineRecord.sourceKind == DownloadSourceKind.TORRENT) {
                    activeDownloadId = offlineRecord.id
                } else {
                    downloads?.onOnlinePlaybackStarted(request.videoId)
                }
                httpFactory
            }
        }

        val mediaUri = Uri.parse(playable.url)
        lastDataSourceFactory = dataSourceFactory
        lastMediaUri = mediaUri
        lastMimeTypeHint = playable.mimeTypeHint
        if (externalSubtitles.isEmpty() && offlineRecord != null && offlineRecord.subtitles.isNotEmpty()) {
            lastOfflineSubtitles = offlineRecord.subtitles
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(appContext)
            .setDataSourceFactory(dataSourceFactory)

        val itemBuilder = MediaItem.Builder().setUri(mediaUri)
        if (!playable.mimeTypeHint.isNullOrBlank()) {
            itemBuilder.setMimeType(playable.mimeTypeHint)
        }
        val subConfigs = buildList {
            if (externalSubtitles.isNotEmpty()) {
                for (sub in externalSubtitles) {
                    val lang = sub.lang.ifBlank { "und" }
                    val label = if (sub.addonName.isNotBlank()) "$lang (${sub.addonName})" else lang
                    add(
                        MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                            .setMimeType(StreamResolver.subtitleMimeType(sub.url))
                            .setLanguage(lang)
                            .setLabel(label)
                            .build(),
                    )
                }
            } else if (offlineRecord != null && offlineRecord.subtitles.isNotEmpty()) {
                for (sub in offlineRecord.subtitles) {
                    val f = File(sub.localPath)
                    if (!f.isFile) continue
                    add(
                        MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f))
                            .setMimeType(sub.mimeType)
                            .setLanguage(sub.lang.ifBlank { "und" })
                            .setLabel(sub.label)
                            .build(),
                    )
                }
            }
        }
        if (subConfigs.isNotEmpty()) {
            itemBuilder.setSubtitleConfigurations(subConfigs)
        }
        prepareAndStartExo(mediaSourceFactory, itemBuilder.build(), request)
    }

    private fun prepareAndStartExo(
        mediaSourceFactory: DefaultMediaSourceFactory,
        mediaItem: MediaItem,
        request: PlayRequest,
    ) {
        try {
            val mediaSource = mediaSourceFactory.createMediaSource(mediaItem)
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

    fun canPromoteCurrentPlayback(): Boolean {
        if (isPlayingOffline || currentRequest == null || currentPlayable == null || downloads == null) return false
        if (activeDownloadId != null) return false
        val playable = currentPlayable ?: return false
        if (playable.needsServer) {
            return settings.testServerUrlOverride == null && currentTorrentInfo() != null
        }
        val isHls = playable.mimeTypeHint == MimeTypes.APPLICATION_M3U8 ||
            playable.url.contains(".m3u8", ignoreCase = true) ||
            playable.url.contains("/hls/", ignoreCase = true)
        if (isHls && playable.url.startsWith("http", ignoreCase = true)) {
            return true
        }
        return promotableHttpSession != null
    }

    fun promoteCurrentPlayback(
        meta: MetaDetail?,
        allowCellular: Boolean = false,
        queueForWifiIfMetered: Boolean = false,
    ): DownloadStartResult {
        val req = currentRequest ?: return DownloadStartResult.Unsupported("Nothing playing")
        val dl = downloads ?: return DownloadStartResult.Unsupported("Downloads unavailable")
        val activeSub = selectedExternalSubtitle()
        val torrent = currentTorrentInfo()
        val playable = currentPlayable
        val isHls = playable != null &&
            !playable.needsServer &&
            (playable.mimeTypeHint == MimeTypes.APPLICATION_M3U8 ||
                playable.url.contains(".m3u8", ignoreCase = true) ||
                playable.url.contains("/hls/", ignoreCase = true))
        val result = if (torrent != null && settings.testServerUrlOverride == null) {
            dl.promoteTorrentMidWatch(
                request = req,
                meta = meta,
                activeSubtitle = activeSub,
                infoHash = torrent.first,
                fileIdx = torrent.second,
                allowCellular = allowCellular,
                queueForWifiIfMetered = queueForWifiIfMetered,
            )
        } else if (isHls) {
            dl.enqueue(
                request = req,
                meta = meta,
                allowCellular = allowCellular,
                replaceExisting = false,
                queueForWifiIfMetered = queueForWifiIfMetered,
            )
        } else {
            val session = promotableHttpSession
                ?: return DownloadStartResult.Unsupported("This stream cannot be promoted offline")
            dl.promoteHttpMidWatch(
                request = req,
                meta = meta,
                activeSubtitle = activeSub,
                session = session,
                bufferedAheadProvider = { lastKnownBufferedAheadMs },
                isPlayingProvider = { lastKnownPlaying },
                allowCellular = allowCellular,
                queueForWifiIfMetered = queueForWifiIfMetered,
            )
        }
        if (result is DownloadStartResult.Started) {
            activeDownloadId = result.record.id
        } else if (result is DownloadStartResult.AlreadyExists) {
            activeDownloadId = result.record.id
        }
        return result
    }

    fun cancelActiveDownloadKeepWatching() {
        val id = activeDownloadId ?: return
        downloads?.cancelMidWatchKeepPlaying(id, promotableHttpSession)
        activeDownloadId = null
    }

    private fun selectedExternalSubtitle(): SubtitleItem? {
        if (lastExternalSubtitles.isEmpty()) return null
        val selectedLabel = subtitleTracks().firstOrNull { !it.isOff && it.isSelected }?.label ?: return null
        return lastExternalSubtitles.firstOrNull { sub ->
            val lang = sub.lang.ifBlank { "und" }
            selectedLabel.contains(lang, ignoreCase = true)
        }
    }

    private fun detachPromotableSession() {
        val prevId = activeDownloadId
        val prevSession = promotableHttpSession
        promotableHttpSession = null
        if (prevSession != null) {
            prevSession.detach()
            if (prevId != null) {
                downloads?.onMidWatchHttpDetached(prevId)
            }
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
        detachPromotableSession()
        exoPlayer.playWhenReady = false
        exoPlayer.stop()
        abandonAudioFocus()
        MediaService.stopPlaybackForeground(appContext)
        currentRequest = null
        currentPlayable = null
        isPlayingOffline = false
        activeDownloadId = null
        lastKnownPlaying = false
        if (prevHash != null && settings.testServerUrlOverride == null) {
            BuiltInServerController.onPlaybackStopped(prevHash)
        }
        downloads?.onPlaybackStopped()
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
        detachPromotableSession()
        exoPlayer.removeListener(playerListener)
        abandonAudioFocus()
        MediaService.stopPlaybackForeground(appContext)
        exoPlayer.release()
        listeners.clear()
        isPlayingOffline = false
        activeDownloadId = null
        lastKnownPlaying = false
        if (prevHash != null && settings.testServerUrlOverride == null) {
            BuiltInServerController.onPlaybackStopped(prevHash)
        }
        downloads?.onPlaybackStopped()
    }

    companion object {
        private const val TAG = "CarPlayer"
        private const val IDLE_PAUSE_STOP_FGS_MS = 30_000L
    }
}
