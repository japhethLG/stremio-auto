package io.github.stremioauto.car

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.stremioauto.AppGraph
import io.github.stremioauto.R
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.VideoAspect
import io.github.stremioauto.player.CarPlayer
import io.github.stremioauto.player.Gestures
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.roundedBg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Car-only native ExoPlayer view with TextureView rendering, custom tap overlay,
 * skip/drag indicators, buffering spinner, error panel, and autoplay next-episode countdown.
 */
@OptIn(UnstableApi::class)
class PlayerPage(
    private val ctx: Context,
    private val app: AppGraph.Container,
    private val player: CarPlayer,
    private val onPlayStarted: (PlayRequest) -> Unit,
    private val onExitToStreams: () -> Unit,
    private val onExitToDetail: () -> Unit,
    private val onStateForTemplatesChanged: () -> Unit,
) : CarPlayer.Listener {

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val view: FrameLayout = LayoutInflater.from(ctx).inflate(R.layout.view_car_player, null) as FrameLayout
    val playerView: PlayerView = view.findViewById(R.id.player_view)

    private var currentRequest: PlayRequest? = null
    private var loadJob: Job? = null
    private var nextEpisodeJob: Job? = null
    private var pendingNextRequest: PlayRequest? = null
    private var lastSavedAt = 0L
    private var skipTotal = 0
    private var skipAt = 0L

    private val hideOverlay = Runnable { overlay.visibility = View.GONE }
    private val hideSkip = Runnable { skipBubble.visibility = View.GONE }
    private val fireCountdown = Runnable { playPendingNextNow() }

    private val titleTv = TextView(ctx).apply {
        tag = "player:title"
        setTextColor(Color.WHITE)
        textSize = 20f
        setTypeface(null, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val subtitleTv = TextView(ctx).apply {
        tag = "player:subtitle"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 15f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val playPauseBtn = iconButton(R.drawable.ic_pause, "Play or pause", "player:playpause") {
        player.toggle()
        showOverlayTemporarily()
    }
    private val rewindBtn = iconButton(R.drawable.ic_replay_10, "Rewind 10 seconds", "player:rewind") {
        seekAndShowSkip(-10)
    }
    private val forwardBtn = iconButton(R.drawable.ic_forward_10, "Forward 10 seconds", "player:forward") {
        seekAndShowSkip(10)
    }
    private val nextBtn = iconButton(R.drawable.ic_skip_next, "Next episode", "player:next") {
        playNextEpisodeNow()
    }.apply { visibility = View.GONE }

    private val posTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 14f
        text = "0:00"
    }
    private val durTv = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 14f
        text = "0:00"
    }
    val seekBar: SeekBar = SeekBar(ctx).apply {
        tag = "player:seek"
        contentDescription = "Seek bar"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) posTv.text = Gestures.clock(progress.toLong())
            }
            override fun onStartTrackingTouch(sb: SeekBar) {
                ui.removeCallbacks(hideOverlay)
            }
            override fun onStopTrackingTouch(sb: SeekBar) {
                player.seekTo(sb.progress * 1000L)
                showOverlayTemporarily()
            }
        })
    }

    val overlay: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:overlay"
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0x99000000.toInt())
        setPadding(ctx.dp(24), ctx.dp(16), ctx.dp(24), ctx.dp(16))
        visibility = View.GONE

        addView(titleTv)
        addView(subtitleTv)
        addView(View(ctx), LinearLayout.LayoutParams(1, 0, 1f))

        val controlsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(rewindBtn)
            addView(playPauseBtn, LinearLayout.LayoutParams(ctx.dp(64), ctx.dp(64)).apply {
                marginStart = ctx.dp(16)
                marginEnd = ctx.dp(16)
            })
            addView(forwardBtn)
            addView(nextBtn, LinearLayout.LayoutParams(ctx.dp(56), ctx.dp(56)).apply {
                marginStart = ctx.dp(16)
            })
        }
        addView(controlsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(View(ctx), LinearLayout.LayoutParams(1, 0, 1f))

        val seekRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(posTv)
            addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = ctx.dp(10)
                marginEnd = ctx.dp(10)
            })
            addView(durTv)
        }
        addView(seekRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private val bufferingSpinner = ProgressBar(ctx).apply {
        tag = "player:buffering"
        visibility = View.GONE
    }

    private val skipBubble = TextView(ctx).apply {
        tag = "player:skip_bubble"
        setTextColor(Color.WHITE)
        textSize = 22f
        setTypeface(null, Typeface.BOLD)
        background = roundedBg(0xCC1B1928.toInt(), 24, ctx)
        setPadding(ctx.dp(20), ctx.dp(10), ctx.dp(20), ctx.dp(10))
        visibility = View.GONE
    }

    private val dragTimeTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 22f
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
    }
    private val dragDeltaTv = TextView(ctx).apply {
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 16f
        gravity = Gravity.CENTER
    }
    private val dragPanel = LinearLayout(ctx).apply {
        tag = "player:drag_panel"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = roundedBg(0xDD1B1928.toInt(), 16, ctx)
        setPadding(ctx.dp(24), ctx.dp(14), ctx.dp(24), ctx.dp(14))
        visibility = View.GONE
        addView(dragTimeTv)
        addView(dragDeltaTv)
    }

    private val countdownTitleTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 20f
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
    }
    private val countdownSubTv = TextView(ctx).apply {
        text = "Tap to play now"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(0, ctx.dp(6), 0, 0)
    }
    val countdownPanel: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:countdown"
        contentDescription = "Next episode countdown"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = roundedBg(0xEE1B1928.toInt(), 16, ctx, strokeColor = UiColors.ACCENT, strokeDp = 2)
        setPadding(ctx.dp(28), ctx.dp(20), ctx.dp(28), ctx.dp(20))
        visibility = View.GONE
        addView(countdownTitleTv)
        addView(countdownSubTv)
        setOnClickListener { playPendingNextNow() }
    }

    private val errorMsgTv = TextView(ctx).apply {
        tag = "player:error_msg"
        setTextColor(Color.WHITE)
        textSize = 17f
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, ctx.dp(16))
    }
    private val chooseStreamBtn = Button(ctx).apply {
        text = "Choose another stream"
        tag = "player:choose_stream"
        contentDescription = "Choose another stream"
        setTextColor(Color.WHITE)
        textSize = 16f
        setTypeface(null, Typeface.BOLD)
        background = roundedBg(UiColors.ACCENT, 8, ctx)
        minimumHeight = ctx.dp(56)
        setPadding(ctx.dp(24), ctx.dp(12), ctx.dp(24), ctx.dp(12))
        setOnClickListener {
            stopAndSave()
            onExitToStreams()
        }
    }
    val errorPanel: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:error"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(0xEE0F0E17.toInt())
        setPadding(ctx.dp(32), ctx.dp(24), ctx.dp(32), ctx.dp(24))
        visibility = View.GONE
        addView(errorMsgTv)
        addView(chooseStreamBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    val isCountdownVisible: Boolean get() = countdownPanel.visibility == View.VISIBLE
    val hasNextEpisode: Boolean get() = currentRequest?.nextEpisode() != null

    private val tapCatcher: View = View(ctx).apply {
        tag = "player:tap_catcher"
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        setOnClickListener { toggleOverlay() }
    }

    init {
        view.tag = "page:player"
        playerView.player = player.exoPlayer
        view.addView(tapCatcher, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        view.addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        view.addView(bufferingSpinner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(skipBubble, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(dragPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(countdownPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(errorPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        applyVisualSettings()
        player.addListener(this)
    }

    fun applyVisualSettings() {
        playerView.resizeMode = when (app.settings.aspect) {
            VideoAspect.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoAspect.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoAspect.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        playerView.subtitleView?.setFractionalTextSize(app.settings.subtitleSize.fraction)
    }

    fun start(request: PlayRequest) {
        cancelCountdown()
        loadJob?.cancel()
        currentRequest = request
        app.settings.lastPlayRequestJson = request.toJson()

        titleTv.text = request.name
        subtitleTv.text = request.episodeLabel ?: request.addonName
        nextBtn.visibility = if (request.nextEpisode() != null) View.VISIBLE else View.GONE
        errorPanel.visibility = View.GONE
        bufferingSpinner.visibility = View.VISIBLE
        applyVisualSettings()
        onPlayStarted(request)
        onStateForTemplatesChanged()

        loadJob = scope.launch {
            val subs = try {
                app.repository.subtitles(request.type, request.videoId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            val parsedStream = io.github.stremioauto.data.StreamItem.fromRawJson(request.streamJson)
            val needsServer = parsedStream != null &&
                parsedStream.url.isNullOrBlank() &&
                !parsedStream.infoHash.isNullOrBlank()
            val resolvedServerUrl = if (needsServer) {
                try {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        app.settings.effectiveServerUrl(app.context)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    app.settings.serverUrl
                }
            } else {
                app.settings.serverUrl
            }
            ensureActive()
            if (currentRequest === request) {
                player.play(request, subs, resolvedServerUrl)
            }
        }
    }

    fun showOverlayTemporarily() {
        if (errorPanel.visibility == View.VISIBLE || isCountdownVisible) return
        overlay.visibility = View.VISIBLE
        ui.removeCallbacks(hideOverlay)
        ui.postDelayed(hideOverlay, 4000L)
    }

    fun toggleOverlay() {
        if (overlay.visibility == View.VISIBLE) {
            ui.removeCallbacks(hideOverlay)
            overlay.visibility = View.GONE
        } else {
            showOverlayTemporarily()
        }
    }

    fun seekBarBoundsInRoot(): List<Float>? {
        if (overlay.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        seekBar.getLocationOnScreen(loc)
        view.getLocationOnScreen(rootLoc)
        val l = (loc[0] - rootLoc[0]).toFloat()
        val t = (loc[1] - rootLoc[1]).toFloat()
        val r = l + seekBar.width
        val b = t + seekBar.height
        return if (r > l && b > t) listOf(l, t, r, b) else null
    }

    fun seekAndShowSkip(deltaSec: Int) {
        player.seekBy(deltaSec)
        val now = SystemClock.uptimeMillis()
        skipTotal = Gestures.addSkip(skipTotal, skipAt, deltaSec, now)
        skipAt = now
        val sign = if (skipTotal > 0) "+" else ""
        skipBubble.text = "${sign}${skipTotal}s"
        skipBubble.visibility = View.VISIBLE
        ui.removeCallbacks(hideSkip)
        ui.postDelayed(hideSkip, 900L)
    }

    fun showDragPreview(targetMs: Long, durationMs: Long, startMs: Long) {
        val (timeText, deltaText) = Gestures.dragLabel(targetMs, durationMs, startMs)
        dragTimeTv.text = timeText
        dragDeltaTv.text = deltaText
        dragPanel.visibility = View.VISIBLE
    }

    fun hideDragPreview() {
        dragPanel.visibility = View.GONE
    }

    fun saveProgressNow() {
        val req = currentRequest ?: return
        val pos = player.positionMs
        val dur = player.durationMs
        if (pos > 0L || dur > 0L) {
            app.progress.record(req, pos, dur)
            app.settings.lastPlayRequestJson = req.copy(startPositionMs = pos).toJson()
        }
    }

    fun stopAndSave() {
        cancelCountdown()
        loadJob?.cancel()
        saveProgressNow()
        player.stop()
        currentRequest = null
    }

    fun handleBack(): Boolean {
        if (isCountdownVisible) {
            cancelCountdown()
            stopAndSave()
            onExitToDetail()
            return true
        }
        stopAndSave()
        onExitToStreams()
        return true
    }

    fun playPendingNextNow() {
        val next = pendingNextRequest ?: return
        cancelCountdown()
        start(next)
    }

    fun playNextEpisodeNow() {
        val req = currentRequest ?: return
        val nextEp = req.nextEpisode() ?: return
        cancelCountdown()
        bufferingSpinner.visibility = View.VISIBLE
        nextEpisodeJob = scope.launch {
            val nextReq = resolveNextEpisodeRequest(req, nextEp)
            if (nextReq != null) {
                start(nextReq)
            } else {
                bufferingSpinner.visibility = View.GONE
                onExitToDetail()
            }
        }
    }

    private fun cancelCountdown() {
        nextEpisodeJob?.cancel()
        ui.removeCallbacks(fireCountdown)
        pendingNextRequest = null
        countdownPanel.visibility = View.GONE
    }

    private suspend fun resolveNextEpisodeRequest(current: PlayRequest, nextEp: SeriesVideoRef): PlayRequest? {
        val groups = try {
            app.repository.streams(current.type, nextEp.videoId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        val currentBinge = StreamItem.fromRawJson(current.streamJson)?.behaviorHints?.bingeGroup
        val picked = StreamResolver.pickNextStream(groups, currentBinge, current.addonId) ?: return null
        val (addonGroup, stream) = picked
        return PlayRequest(
            metaId = current.metaId,
            type = current.type,
            videoId = nextEp.videoId,
            name = current.name,
            poster = current.poster,
            episodeLabel = nextEp.episodeLabel,
            streamJson = stream.rawJsonString(),
            addonName = addonGroup.addon.manifest.name,
            addonId = addonGroup.addon.manifest.id,
            startPositionMs = 0L,
            seriesVideos = current.seriesVideos,
        )
    }

    override fun onStateChanged(playbackState: Int, isPlaying: Boolean) {
        bufferingSpinner.visibility = if (playbackState == Player.STATE_BUFFERING && errorPanel.visibility != View.VISIBLE) {
            View.VISIBLE
        } else {
            View.GONE
        }
        playPauseBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        if (!isPlaying && playbackState == Player.STATE_READY) {
            saveProgressNow()
        }
        onStateForTemplatesChanged()
    }

    override fun onPositionTick(positionMs: Long, durationMs: Long) {
        if (currentRequest == null) return
        val durSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
        val posSec = (positionMs / 1000L).toInt().coerceAtLeast(0)
        seekBar.max = durSec
        seekBar.progress = posSec.coerceAtMost(durSec)
        posTv.text = Gestures.clock(posSec.toLong())
        durTv.text = Gestures.clock(durSec.toLong())

        val now = SystemClock.uptimeMillis()
        if (player.isPlaying && now - lastSavedAt >= 5000L) {
            lastSavedAt = now
            saveProgressNow()
        }
    }

    override fun onError(message: String) {
        bufferingSpinner.visibility = View.GONE
        overlay.visibility = View.GONE
        errorMsgTv.text = message
        errorPanel.visibility = View.VISIBLE
        onStateForTemplatesChanged()
    }

    override fun onEnded() {
        val req = currentRequest ?: return
        app.progress.markWatched(req.videoId)
        val nextEp = req.nextEpisode()
        if (!app.settings.autoplayNext || nextEp == null) {
            stopAndSave()
            onExitToDetail()
            return
        }
        nextEpisodeJob?.cancel()
        nextEpisodeJob = scope.launch {
            val nextReq = resolveNextEpisodeRequest(req, nextEp)
            if (nextReq == null) {
                stopAndSave()
                onExitToDetail()
                return@launch
            }
            pendingNextRequest = nextReq
            countdownTitleTv.text = "Next: ${nextEp.episodeLabel}"
            overlay.visibility = View.GONE
            countdownPanel.visibility = View.VISIBLE
            ui.removeCallbacks(fireCountdown)
            ui.postDelayed(fireCountdown, 5000L)
        }
    }

    fun release() {
        cancelCountdown()
        loadJob?.cancel()
        ui.removeCallbacks(hideOverlay)
        ui.removeCallbacks(hideSkip)
        player.removeListener(this)
        playerView.player = null
        scope.cancel()
    }

    private fun iconButton(iconRes: Int, desc: String, tagName: String, onClick: () -> Unit): ImageButton =
        ImageButton(ctx).apply {
            setImageResource(iconRes)
            contentDescription = desc
            tag = tagName
            setColorFilter(Color.WHITE)
            background = roundedBg(0xAA262338.toInt(), 28, ctx)
            minimumWidth = ctx.dp(56)
            minimumHeight = ctx.dp(56)
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
            setOnClickListener { onClick() }
        }
}
