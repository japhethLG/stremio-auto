package io.github.stremioauto.car

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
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
import io.github.stremioauto.offline.DownloadRecord
import io.github.stremioauto.offline.DownloadStartResult
import io.github.stremioauto.offline.DownloadStatus
import io.github.stremioauto.offline.formatBytesShort
import io.github.stremioauto.player.CarPlayer
import io.github.stremioauto.player.Gestures
import io.github.stremioauto.player.TrackChoice
import io.github.stremioauto.server.BuiltInServerController
import io.github.stremioauto.ui.weight
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.accentButtonBg
import io.github.stremioauto.ui.cardBg
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.gradientBg
import io.github.stremioauto.ui.playButtonBg
import io.github.stremioauto.ui.pressableBg
import io.github.stremioauto.ui.roundedBg
import io.github.stremioauto.ui.styleSeekBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Car-only native ExoPlayer view with TextureView rendering, cinema gradient overlay,
 * in-overlay audio/subtitle track picker, speed/aspect controls, live P2P swarm HUD,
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
    private val onChooseStreams: (() -> Unit)? = null,
    private val onSwitchTarget: (() -> Unit)? = null,
    private val switchTargetIconRes: Int = R.drawable.ic_directions_car,
    private val switchTargetLabel: String = "Auto",
) : CarPlayer.Listener {

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val view: FrameLayout = LayoutInflater.from(ctx).inflate(R.layout.view_car_player, null) as FrameLayout
    val playerView: PlayerView = view.findViewById(R.id.player_view)

    private var currentRequest: PlayRequest? = null
    private var loadJob: Job? = null
    private var nextEpisodeJob: Job? = null
    private var statsJob: Job? = null
    private var pendingNextRequest: PlayRequest? = null
    private var lastSavedAt = 0L
    private var lastStatsAt = 0L
    private var skipTotal = 0
    private var skipAt = 0L

    private val hideOverlay = Runnable {
        if (!isTrackPickerVisible) {
            overlay.visibility = View.GONE
        }
    }
    private val hideSkip = Runnable { skipBubble.visibility = View.GONE }
    private val fireCountdown = Runnable { playPendingNextNow() }

    private val titleTv = TextView(ctx).apply {
        tag = "player:title"
        setTextColor(Color.WHITE)
        textSize = 18f
        weight(700)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val subtitleTv = TextView(ctx).apply {
        tag = "player:subtitle"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 13.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val torrentStatsTv = TextView(ctx).apply {
        tag = "player:torrent_stats"
        setTextColor(UiColors.BADGE_CYAN_TEXT)
        textSize = 12f
        weight(700)
        includeFontPadding = false
        background = roundedBg(0xCC102F3B.toInt(), 14, ctx, strokeColor = UiColors.BADGE_CYAN_TEXT, strokeDp = 1)
        setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5))
        visibility = View.GONE
    }

    private val backBtn = ImageButton(ctx).apply {
        tag = "player:back"
        contentDescription = ctx.getString(R.string.back)
        setImageResource(R.drawable.ic_arrow_back)
        setColorFilter(Color.WHITE)
        background = pressableBg(
            roundedBg(0xCC121022.toInt(), 22, ctx, strokeColor = 0x38FFFFFF, strokeDp = 1),
            22,
            ctx,
        )
        minimumWidth = ctx.dp(44)
        minimumHeight = ctx.dp(44)
        setPadding(ctx.dp(10), ctx.dp(10), ctx.dp(10), ctx.dp(10))
        setOnClickListener { handleBack() }
    }

    private val switchTargetBtn: LinearLayout? = onSwitchTarget?.let { action ->
        actionPill(switchTargetIconRes, switchTargetLabel, "player:switch_target") {
            action()
        }.apply { visibility = View.GONE }
    }

    private val downloadIconIv = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_download)
        setColorFilter(UiColors.ACCENT_LIGHT)
    }
    private val downloadLabelTv = TextView(ctx).apply {
        text = "Download"
        setTextColor(Color.WHITE)
        textSize = 13f
        weight(700)
        includeFontPadding = false
        setSingleLine(true)
        setPadding(ctx.dp(6), 0, 0, 0)
    }
    private val downloadBtn: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:download_btn"
        contentDescription = "Download offline"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = pressableBg(
            roundedBg(0xB31D1A33.toInt(), 16, ctx, strokeColor = 0x33FFFFFF, strokeDp = 1),
            16,
            ctx,
        )
        minimumHeight = ctx.dp(36)
        setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(14), ctx.dp(6))
        addView(downloadIconIv, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))
        addView(downloadLabelTv)
        visibility = View.GONE
        setOnClickListener { onDownloadPillClicked() }
    }
    private val downloadMenuPanel: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:download_menu"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundedBg(0xEE141126.toInt(), 14, ctx, strokeColor = 0x44FFFFFF, strokeDp = 1)
        setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
        visibility = View.GONE
    }
    private val downloadsListener: () -> Unit = {
        refreshDownloadPill()
    }

    private val streamsBtn = actionPill(R.drawable.ic_layers, ctx.getString(R.string.streams_label), "player:streams_btn") {
        stopAndSave()
        (onChooseStreams ?: onExitToStreams)()
    }

    private val playPauseBtn = ImageButton(ctx).apply {
        setImageResource(R.drawable.ic_pause)
        contentDescription = "Play or pause"
        tag = "player:playpause"
        setColorFilter(Color.WHITE)
        background = playButtonBg(ctx, 34)
        minimumWidth = ctx.dp(68)
        minimumHeight = ctx.dp(68)
        setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
        setOnClickListener {
            player.toggle()
            showOverlayTemporarily()
        }
    }
    private val rewindBtn = circleIconButton(R.drawable.ic_replay_10, "Rewind 10 seconds", "player:rewind") {
        seekAndShowSkip(-10)
        showOverlayTemporarily()
    }
    private val forwardBtn = circleIconButton(R.drawable.ic_forward_10, "Forward 10 seconds", "player:forward") {
        seekAndShowSkip(10)
        showOverlayTemporarily()
    }
    private val nextBtn = circleIconButton(R.drawable.ic_skip_next, "Next episode", "player:next") {
        playNextEpisodeNow()
    }.apply { visibility = View.GONE }

    private val posTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 13.5f
        weight(700)
        text = "0:00"
    }
    private val durTv = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 13.5f
        text = "0:00"
    }
    val seekBar: SeekBar = SeekBar(ctx).apply {
        tag = "player:seek"
        contentDescription = "Seek bar"
        styleSeekBar(this)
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

    private val tracksBtn = actionPill(R.drawable.ic_subtitles, "Audio & Subs", "player:tracks_btn") {
        showTrackPicker()
    }
    private val speedLabelTv = TextView(ctx)
    private val speedBtn = actionPill(R.drawable.ic_speed, formatSpeedLabel(player.playbackSpeed), "player:speed_btn", speedLabelTv) {
        val idx = SPEED_STEPS.indexOfFirst { kotlin.math.abs(it - player.playbackSpeed) < 0.05f }
        val next = SPEED_STEPS[(idx + 1) % SPEED_STEPS.size]
        player.setPlaybackSpeed(next)
        speedLabelTv.text = formatSpeedLabel(next)
        showOverlayTemporarily()
    }
    private val aspectLabelTv = TextView(ctx)
    private val aspectBtn = actionPill(R.drawable.ic_aspect_ratio, app.settings.aspect.label, "player:aspect_btn", aspectLabelTv) {
        val entries = VideoAspect.entries
        val next = entries[(entries.indexOf(app.settings.aspect) + 1) % entries.size]
        app.settings.aspect = next
        applyVisualSettings()
        showOverlayTemporarily()
    }

    private lateinit var overlayTopBar: LinearLayout
    private lateinit var overlayBottomBar: LinearLayout

    val overlay: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:overlay"
        orientation = LinearLayout.VERTICAL
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        visibility = View.GONE

        // Top cinema gradient scrim bar
        overlayTopBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = gradientBg(
                colors = intArrayOf(0xE806050B.toInt(), 0x8806050B.toInt(), 0x0006050B),
                orientation = GradientDrawable.Orientation.TOP_BOTTOM,
            )
            setPadding(ctx.dp(18), ctx.dp(14), ctx.dp(18), ctx.dp(20))
            addView(backBtn, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)))
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
                addView(titleTv)
                addView(subtitleTv)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(torrentStatsTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(8)
            })
            addView(downloadBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(8)
            })
            switchTargetBtn?.let { btn ->
                addView(btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(8)
                })
            }
            addView(streamsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        addView(overlayTopBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(downloadMenuPanel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.END
            marginEnd = ctx.dp(18)
            topMargin = ctx.dp(4)
        })

        // Transparent middle spacer with centered circular glassmorphic transport buttons
        val middleSpacer = FrameLayout(ctx).apply {
            val controlsRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(rewindBtn, LinearLayout.LayoutParams(ctx.dp(54), ctx.dp(54)))
                addView(playPauseBtn, LinearLayout.LayoutParams(ctx.dp(68), ctx.dp(68)).apply {
                    marginStart = ctx.dp(20)
                    marginEnd = ctx.dp(20)
                })
                addView(forwardBtn, LinearLayout.LayoutParams(ctx.dp(54), ctx.dp(54)))
                addView(nextBtn, LinearLayout.LayoutParams(ctx.dp(54), ctx.dp(54)).apply {
                    marginStart = ctx.dp(16)
                })
            }
            addView(
                controlsRow,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }
        addView(middleSpacer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom floating glass control dock over cinema scrim
        overlayBottomBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientBg(
                colors = intArrayOf(0x0006050B, 0x8806050B.toInt(), 0xD906050B.toInt()),
                orientation = GradientDrawable.Orientation.TOP_BOTTOM,
            )
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(12))

            val glassDock = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(0xD9121022.toInt(), 18, ctx, strokeColor = 0x26FFFFFF, strokeDp = 1)
                setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10))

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

                val quickRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, ctx.dp(8), 0, 0)
                    addView(tracksBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = ctx.dp(10)
                    })
                    addView(speedBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = ctx.dp(10)
                    })
                    addView(aspectBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
                addView(quickRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            addView(glassDock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        addView(overlayBottomBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    // In-overlay Audio & Subtitle Track Picker Panel
    private val tracksListContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(8))
    }
    private val tracksScrollView = ScrollView(ctx).apply {
        tag = "player:tracks_scroll"
        addView(tracksListContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
    private val tracksCloseBtn = ImageButton(ctx).apply {
        tag = "player:tracks_close"
        contentDescription = "Close tracks"
        setImageResource(R.drawable.ic_close)
        setColorFilter(Color.WHITE)
        background = roundedBg(UiColors.SURFACE_ALT, 20, ctx)
        minimumWidth = ctx.dp(40)
        minimumHeight = ctx.dp(40)
        setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
        setOnClickListener { hideTrackPicker() }
    }
    val tracksPanel: FrameLayout = FrameLayout(ctx).apply {
        tag = "player:tracks_panel"
        setBackgroundColor(0x9906050B.toInt())
        isClickable = true
        visibility = View.GONE
        setOnClickListener { hideTrackPicker() }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = roundedBg(0xF5110F22.toInt(), 20, ctx, strokeColor = 0x33FFFFFF, strokeDp = 1)
            setPadding(ctx.dp(20), ctx.dp(16), ctx.dp(20), ctx.dp(16))

            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, ctx.dp(10))
                addView(TextView(ctx).apply {
                    text = "Audio & Subtitles"
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 17f
                    weight(700)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(tracksCloseBtn, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
            }
            addView(header)
            addView(tracksScrollView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val dm = ctx.resources.displayMetrics
        val cardW = minOf(ctx.dp(460), (dm.widthPixels - ctx.dp(32)).coerceAtLeast(ctx.dp(280)))
        val cardH = minOf(ctx.dp(340), (dm.heightPixels - ctx.dp(40)).coerceAtLeast(ctx.dp(220)))
        val cardLp = FrameLayout.LayoutParams(cardW, cardH, Gravity.CENTER).apply {
            setMargins(ctx.dp(24), ctx.dp(20), ctx.dp(24), ctx.dp(20))
        }
        addView(card, cardLp)
    }

    private val bufferingSpinner = ProgressBar(ctx).apply {
        tag = "player:buffering"
        isClickable = false
        isFocusable = false
        visibility = View.GONE
    }

    private val skipBubble = TextView(ctx).apply {
        tag = "player:skip_bubble"
        isClickable = false
        isFocusable = false
        setTextColor(Color.WHITE)
        textSize = 22f
        weight(700)
        background = roundedBg(0xDD1E1B33.toInt(), 24, ctx, strokeColor = UiColors.BORDER_ACCENT, strokeDp = 1)
        setPadding(ctx.dp(20), ctx.dp(10), ctx.dp(20), ctx.dp(10))
        visibility = View.GONE
    }

    private val dragTimeTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 22f
        weight(700)
        gravity = Gravity.CENTER
    }
    private val dragDeltaTv = TextView(ctx).apply {
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 16f
        gravity = Gravity.CENTER
    }
    private val dragPanel = LinearLayout(ctx).apply {
        tag = "player:drag_panel"
        isClickable = false
        isFocusable = false
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = roundedBg(0xE81E1B33.toInt(), 16, ctx, strokeColor = UiColors.BORDER_ACCENT, strokeDp = 1)
        setPadding(ctx.dp(24), ctx.dp(14), ctx.dp(24), ctx.dp(14))
        visibility = View.GONE
        addView(dragTimeTv)
        addView(dragDeltaTv)
    }

    private val countdownTitleTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 20f
        weight(700)
        gravity = Gravity.CENTER
    }
    private val countdownSubTv = TextView(ctx).apply {
        text = "Tap to play now"
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(0, ctx.dp(6), 0, 0)
    }
    val countdownPanel: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:countdown"
        contentDescription = "Next episode countdown"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = roundedBg(0xF0121022.toInt(), 18, ctx, strokeColor = UiColors.BORDER_ACCENT, strokeDp = 1)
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
        weight(700)
        isAllCaps = false
        background = accentButtonBg(ctx, 10)
        minimumHeight = ctx.dp(56)
        setPadding(ctx.dp(24), ctx.dp(12), ctx.dp(24), ctx.dp(12))
        setOnClickListener {
            stopAndSave()
            (onChooseStreams ?: onExitToStreams)()
        }
    }
    val errorPanel: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:error"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(0xF20B0A12.toInt())
        setPadding(ctx.dp(32), ctx.dp(24), ctx.dp(32), ctx.dp(24))
        visibility = View.GONE
        addView(errorMsgTv)
        addView(chooseStreamBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    val isCountdownVisible: Boolean get() = countdownPanel.visibility == View.VISIBLE
    val isTrackPickerVisible: Boolean get() = tracksPanel.visibility == View.VISIBLE
    val hasNextEpisode: Boolean get() = currentRequest?.nextEpisode() != null

    internal val tapCatcher: View = View(ctx).apply {
        tag = "player:tap_catcher"
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        setOnClickListener { toggleOverlay() }
    }

    fun setSwitchTargetVisible(visible: Boolean) {
        switchTargetBtn?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun applySystemBarInsets(left: Int, top: Int, right: Int, bottom: Int) {
        overlayTopBar.setPadding(ctx.dp(18) + left, ctx.dp(14) + top, ctx.dp(18) + right, ctx.dp(20))
        overlayBottomBar.setPadding(ctx.dp(16) + left, ctx.dp(14), ctx.dp(16) + right, ctx.dp(12) + bottom)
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
        view.addView(tracksPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        view.addView(errorPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        applyVisualSettings()
        player.addListener(this)
        app.downloads.addListener(downloadsListener)
    }

    fun applyVisualSettings() {
        playerView.resizeMode = when (app.settings.aspect) {
            VideoAspect.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoAspect.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoAspect.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        playerView.subtitleView?.setFractionalTextSize(app.settings.subtitleSize.fraction)
        aspectLabelTv.text = app.settings.aspect.label
    }

    fun start(request: PlayRequest) {
        cancelCountdown()
        hideTrackPicker()
        loadJob?.cancel()
        statsJob?.cancel()
        currentRequest = request
        app.settings.lastPlayRequestJson = request.toJson()

        titleTv.text = request.name
        subtitleTv.text = request.episodeLabel ?: request.addonName
        nextBtn.visibility = if (request.nextEpisode() != null) View.VISIBLE else View.GONE
        speedLabelTv.text = formatSpeedLabel(player.playbackSpeed)
        torrentStatsTv.visibility = View.GONE
        downloadMenuPanel.visibility = View.GONE
        errorPanel.visibility = View.GONE
        bufferingSpinner.visibility = View.VISIBLE
        applyVisualSettings()
        onPlayStarted(request)
        onStateForTemplatesChanged()

        // Fast zero-network path when this video is already completed offline
        if (app.downloads.findCompleted(request.videoId) != null) {
            player.play(request, emptyList(), "")
            refreshDownloadPill()
            return
        }

        loadJob = scope.launch {
            val subs = try {
                app.repository.subtitles(request.type, request.videoId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            val parsedStream = StreamItem.fromRawJson(request.streamJson)
            val needsServer = parsedStream != null &&
                parsedStream.url.isNullOrBlank() &&
                !parsedStream.infoHash.isNullOrBlank()
            val resolvedServerUrl = if (needsServer) {
                try {
                    withContext(Dispatchers.IO) {
                        app.settings.effectiveServerUrl(app.context)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    app.settings.testServerUrlOverride.orEmpty()
                }
            } else {
                app.settings.testServerUrlOverride.orEmpty()
            }
            ensureActive()
            if (currentRequest === request) {
                player.play(request, subs, resolvedServerUrl)
                refreshDownloadPill()
            }
        }
    }

    private fun refreshDownloadPill() {
        val req = currentRequest
        if (req == null) {
            downloadBtn.visibility = View.GONE
            downloadMenuPanel.visibility = View.GONE
            return
        }
        val activeId = player.activeDownloadId
        val rec: DownloadRecord? = activeId?.let { app.downloads.get(it) }
            ?: app.downloads.findPlayable(req.videoId, req.streamJson)

        when {
            player.isPlayingOffline || rec?.status == DownloadStatus.COMPLETED -> {
                downloadBtn.visibility = View.VISIBLE
                downloadIconIv.setImageResource(R.drawable.ic_download_done)
                downloadIconIv.setColorFilter(UiColors.BADGE_GREEN_TEXT)
                downloadLabelTv.text = "Offline"
                downloadBtn.contentDescription = "Playing offline"
                downloadMenuPanel.visibility = View.GONE
            }
            rec != null && rec.status != DownloadStatus.FAILED -> {
                downloadBtn.visibility = View.VISIBLE
                downloadIconIv.setImageResource(R.drawable.ic_download)
                downloadIconIv.setColorFilter(UiColors.BADGE_CYAN_TEXT)
                downloadLabelTv.text = when (rec.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.PREPARING -> "${rec.progressPercent}%"
                    DownloadStatus.QUEUED -> "Queued"
                    DownloadStatus.WAITING_FOR_WIFI -> "Wi-Fi"
                    DownloadStatus.PAUSED -> "Paused ${rec.progressPercent}%"
                    DownloadStatus.STALLED -> "Stalled"
                    DownloadStatus.LINK_EXPIRED -> "Expired"
                    DownloadStatus.COMPLETED, DownloadStatus.FAILED -> "${rec.progressPercent}%"
                }
                downloadBtn.contentDescription = "Download status ${downloadLabelTv.text}"
            }
            player.canPromoteCurrentPlayback() -> {
                downloadBtn.visibility = View.VISIBLE
                downloadIconIv.setImageResource(R.drawable.ic_download)
                downloadIconIv.setColorFilter(UiColors.ACCENT_LIGHT)
                downloadLabelTv.text = "Download"
                downloadBtn.contentDescription = "Download offline"
            }
            else -> {
                downloadBtn.visibility = View.GONE
                downloadMenuPanel.visibility = View.GONE
            }
        }
    }

    private fun onDownloadPillClicked() {
        val req = currentRequest ?: return
        ui.removeCallbacks(hideOverlay)
        val activeId = player.activeDownloadId
        val rec = activeId?.let { app.downloads.get(it) } ?: app.downloads.findPlayable(req.videoId, req.streamJson)
        if (player.isPlayingOffline || rec?.status == DownloadStatus.COMPLETED) {
            showDownloadMenuMessage("Saved offline (${formatBytesShort(rec?.totalBytes ?: 0L)})")
            return
        }
        if (rec != null && rec.status != DownloadStatus.FAILED) {
            showActiveDownloadActions(rec)
            return
        }
        triggerMidWatchPromotion(allowCellular = false, queueForWifi = false)
    }

    private fun triggerMidWatchPromotion(allowCellular: Boolean, queueForWifi: Boolean) {
        downloadMenuPanel.visibility = View.GONE
        val res = player.promoteCurrentPlayback(
            meta = null,
            allowCellular = allowCellular,
            queueForWifiIfMetered = queueForWifi,
        )
        when (res) {
            is DownloadStartResult.Started, is DownloadStartResult.AlreadyExists -> {
                refreshDownloadPill()
                showOverlayTemporarily()
            }
            is DownloadStartResult.NeedsCellularConfirm -> {
                val sizeHint = if (res.estimatedBytes > 0L) " (${formatBytesShort(res.estimatedBytes)})" else ""
                showDownloadMenuButtons(
                    message = "On mobile data$sizeHint",
                    actions = listOf(
                        "Queue Wi-Fi" to { triggerMidWatchPromotion(allowCellular = false, queueForWifi = true) },
                        "Download now" to { triggerMidWatchPromotion(allowCellular = true, queueForWifi = false) },
                    ),
                )
            }
            is DownloadStartResult.InsufficientSpace -> {
                showDownloadMenuMessage(
                    "Need ${formatBytesShort(res.neededBytes)}, only ${formatBytesShort(res.availableBytes)} free",
                )
            }
            is DownloadStartResult.Unsupported -> {
                showDownloadMenuMessage(res.reason)
            }
            is DownloadStartResult.NeedsReplaceConfirm -> {
                refreshDownloadPill()
            }
        }
    }

    private fun showActiveDownloadActions(rec: DownloadRecord) {
        val pauseOrResume = if (rec.status == DownloadStatus.PAUSED || rec.status == DownloadStatus.WAITING_FOR_WIFI || rec.status == DownloadStatus.STALLED) {
            "Resume" to {
                app.downloads.resume(rec.id, allowCellular = true)
                downloadMenuPanel.visibility = View.GONE
                refreshDownloadPill()
                showOverlayTemporarily()
            }
        } else {
            "Pause" to {
                app.downloads.pause(rec.id)
                downloadMenuPanel.visibility = View.GONE
                refreshDownloadPill()
                showOverlayTemporarily()
            }
        }
        val cancelKeep = "Cancel (keep watching)" to {
            if (player.activeDownloadId == rec.id) {
                player.cancelActiveDownloadKeepWatching()
            } else {
                app.downloads.delete(rec.id)
            }
            downloadMenuPanel.visibility = View.GONE
            refreshDownloadPill()
            showOverlayTemporarily()
        }
        showDownloadMenuButtons(
            message = "Downloading ${rec.progressPercent}%",
            actions = listOf(pauseOrResume, cancelKeep),
        )
    }

    private fun showDownloadMenuMessage(message: String) {
        showDownloadMenuButtons(message, emptyList())
    }

    private fun showDownloadMenuButtons(message: String, actions: List<Pair<String, () -> Unit>>) {
        downloadMenuPanel.removeAllViews()
        downloadMenuPanel.addView(TextView(ctx).apply {
            text = message
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 13f
            weight(600)
            setPadding(0, 0, ctx.dp(10), 0)
        })
        for ((label, onClick) in actions) {
            downloadMenuPanel.addView(TextView(ctx).apply {
                tag = "player:dl_action:${label.lowercase().replace(" ", "_")}"
                text = label
                setTextColor(Color.WHITE)
                textSize = 12.5f
                weight(700)
                background = pressableBg(roundedBg(0xFF2D2552.toInt(), 10, ctx), 10, ctx)
                setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(8)
            })
        }
        downloadMenuPanel.addView(TextView(ctx).apply {
            text = "✕"
            setTextColor(UiColors.TEXT_MUTED)
            textSize = 13f
            setPadding(ctx.dp(6), ctx.dp(4), ctx.dp(4), ctx.dp(4))
            setOnClickListener {
                downloadMenuPanel.visibility = View.GONE
                showOverlayTemporarily()
            }
        })
        downloadMenuPanel.visibility = View.VISIBLE
        ui.removeCallbacks(hideOverlay)
    }

    fun showOverlayTemporarily() {
        if (errorPanel.visibility == View.VISIBLE || isCountdownVisible) return
        syncSeekUi(player.positionMs, player.durationMs)
        overlay.visibility = View.VISIBLE
        refreshDownloadPill()
        ui.removeCallbacks(hideOverlay)
        if (!isTrackPickerVisible) {
            ui.postDelayed(hideOverlay, OVERLAY_TIMEOUT_MS)
        }
        maybeRefreshTorrentStats(force = true)
    }

    fun attachPlayerView() {
        if (playerView.player !== player.exoPlayer) {
            playerView.player = player.exoPlayer
        }
    }

    fun detachPlayerView() {
        playerView.player = null
    }

    fun reattachActivePlayback(request: PlayRequest) {
        currentRequest = request
        titleTv.text = request.name
        subtitleTv.text = request.episodeLabel ?: request.addonName
        nextBtn.visibility = if (request.nextEpisode() != null) View.VISIBLE else View.GONE
        speedLabelTv.text = formatSpeedLabel(player.playbackSpeed)
        errorPanel.visibility = View.GONE
        bufferingSpinner.visibility = if (player.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
        playPauseBtn.setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        attachPlayerView()
        applyVisualSettings()
        syncSeekUi(player.positionMs, player.durationMs)
        refreshDownloadPill()
    }

    private fun syncSeekUi(positionMs: Long, durationMs: Long) {
        val durSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
        val posSec = (positionMs / 1000L).toInt().coerceAtLeast(0)
        seekBar.max = durSec
        seekBar.progress = posSec.coerceAtMost(durSec)
        posTv.text = Gestures.clock(posSec.toLong())
        durTv.text = Gestures.clock(durSec.toLong())
    }

    fun toggleOverlay() {
        if (isTrackPickerVisible) {
            hideTrackPicker()
            return
        }
        if (overlay.visibility == View.VISIBLE) {
            ui.removeCallbacks(hideOverlay)
            overlay.visibility = View.GONE
        } else {
            showOverlayTemporarily()
        }
    }

    fun showTrackPicker() {
        if (errorPanel.visibility == View.VISIBLE || isCountdownVisible) return
        ui.removeCallbacks(hideOverlay)
        renderTrackPickerRows()
        tracksPanel.visibility = View.VISIBLE
    }

    fun hideTrackPicker() {
        if (tracksPanel.visibility != View.VISIBLE) return
        tracksPanel.visibility = View.GONE
        if (overlay.visibility == View.VISIBLE) {
            showOverlayTemporarily()
        }
    }

    fun scrollTrackPicker(dy: Int) {
        tracksScrollView.scrollBy(0, dy)
    }

    private fun renderTrackPickerRows() {
        tracksListContainer.removeAllViews()

        val audioTracks = player.audioTracks()
        tracksListContainer.addView(trackSectionHeader("Audio Tracks"))
        if (audioTracks.isEmpty()) {
            tracksListContainer.addView(trackEmptyLabel("No audio tracks detected"))
        } else {
            audioTracks.forEach { choice ->
                tracksListContainer.addView(trackRowView("track:audio:${choice.id}", choice) {
                    player.selectAudioTrack(choice)
                    renderTrackPickerRows()
                })
            }
        }

        val subTracks = player.subtitleTracks()
        tracksListContainer.addView(trackSectionHeader("Subtitles"))
        subTracks.forEach { choice ->
            tracksListContainer.addView(trackRowView("track:sub:${choice.id}", choice) {
                player.selectSubtitleTrack(choice)
                renderTrackPickerRows()
            })
        }
    }

    private fun trackSectionHeader(label: String): TextView = TextView(ctx).apply {
        text = label
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 13f
        weight(700)
        setPadding(ctx.dp(4), ctx.dp(10), ctx.dp(4), ctx.dp(6))
    }

    private fun trackEmptyLabel(label: String): TextView = TextView(ctx).apply {
        text = label
        setTextColor(UiColors.TEXT_MUTED)
        textSize = 13f
        setPadding(ctx.dp(8), ctx.dp(6), ctx.dp(8), ctx.dp(6))
    }

    private fun trackRowView(tagName: String, choice: TrackChoice, onSelect: () -> Unit): LinearLayout =
        LinearLayout(ctx).apply {
            tag = tagName
            contentDescription = choice.label
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(ctx, radiusDp = 10, selected = choice.isSelected)
            minimumHeight = ctx.dp(44)
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(6) }

            addView(TextView(ctx).apply {
                text = choice.label
                setTextColor(if (choice.isSelected) Color.WHITE else UiColors.TEXT_SECONDARY)
                textSize = 14f
                weight(if (choice.isSelected) 700 else 500)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            if (choice.isSelected) {
                addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_circle)
                    setColorFilter(UiColors.ACCENT_LIGHT)
                }, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)).apply {
                    marginStart = ctx.dp(8)
                })
            }
            setOnClickListener { onSelect() }
        }

    fun seekBarBoundsInRoot(rootView: View? = null): List<Float>? {
        if (overlay.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        seekBar.getLocationOnScreen(loc)
        (rootView ?: view).getLocationOnScreen(rootLoc)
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
        hideTrackPicker()
        loadJob?.cancel()
        statsJob?.cancel()
        saveProgressNow()
        player.stop()
        currentRequest = null
    }

    fun handleBack(): Boolean {
        if (isTrackPickerVisible) {
            hideTrackPicker()
            return true
        }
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
        // Offline-first next-episode auto-play (works with zero network on flights / dead zones)
        val offlineNext = app.downloads.findCompleted(nextEp.videoId)
        if (offlineNext != null) {
            return offlineNext.toPlayRequest(startPositionMs = 0L).copy(
                episodeLabel = nextEp.episodeLabel,
                seriesVideos = current.seriesVideos,
            )
        }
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

    private fun maybeRefreshTorrentStats(force: Boolean = false) {
        if (overlay.visibility != View.VISIBLE) return
        val info = player.currentTorrentInfo()
        if (info == null) {
            torrentStatsTv.visibility = View.GONE
            return
        }
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastStatsAt < 1500L) return
        lastStatsAt = now
        val (hash, idx) = info
        statsJob?.cancel()
        statsJob = scope.launch {
            val stats = withContext(Dispatchers.IO) {
                BuiltInServerController.liveStats(hash, idx)
            }
            if (stats != null && currentRequest != null) {
                torrentStatsTv.text = "P2P · ${stats.peers} peers · ${formatBitrate(stats.downloadSpeedBytesPerSec)} · ${stats.progressPct}%"
                torrentStatsTv.visibility = View.VISIBLE
            } else {
                torrentStatsTv.visibility = View.GONE
            }
        }
    }

    override fun onStateChanged(playbackState: Int, isPlaying: Boolean) {
        bufferingSpinner.visibility = if (playbackState == Player.STATE_BUFFERING && errorPanel.visibility != View.VISIBLE) {
            View.VISIBLE
        } else {
            View.GONE
        }
        playPauseBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        speedLabelTv.text = formatSpeedLabel(player.playbackSpeed)
        if (!isPlaying && playbackState == Player.STATE_READY) {
            saveProgressNow()
        }
        onStateForTemplatesChanged()
    }

    override fun onTracksChanged() {
        if (isTrackPickerVisible) {
            renderTrackPickerRows()
        }
    }

    override fun onPositionTick(positionMs: Long, durationMs: Long) {
        if (currentRequest == null) return
        if (overlay.visibility == View.VISIBLE) {
            syncSeekUi(positionMs, durationMs)
            maybeRefreshTorrentStats()
        }

        val now = SystemClock.uptimeMillis()
        if (player.isPlaying && now - lastSavedAt >= PROGRESS_SAVE_INTERVAL_MS) {
            lastSavedAt = now
            saveProgressNow()
        }
    }

    override fun onError(message: String) {
        bufferingSpinner.visibility = View.GONE
        overlay.visibility = View.GONE
        tracksPanel.visibility = View.GONE
        errorMsgTv.text = message
        errorPanel.visibility = View.VISIBLE
        onStateForTemplatesChanged()
    }

    override fun onEnded() {
        val req = currentRequest ?: return
        app.progress.markWatched(req.videoId)
        app.downloads.onVideoMarkedWatched(req.videoId)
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
            tracksPanel.visibility = View.GONE
            countdownPanel.visibility = View.VISIBLE
            ui.removeCallbacks(fireCountdown)
            ui.postDelayed(fireCountdown, 5000L)
        }
    }

    fun release() {
        cancelCountdown()
        loadJob?.cancel()
        statsJob?.cancel()
        ui.removeCallbacks(hideOverlay)
        ui.removeCallbacks(hideSkip)
        player.removeListener(this)
        app.downloads.removeListener(downloadsListener)
        playerView.player = null
        scope.cancel()
    }

    private fun circleIconButton(iconRes: Int, desc: String, tagName: String, onClick: () -> Unit): ImageButton =
        ImageButton(ctx).apply {
            setImageResource(iconRes)
            contentDescription = desc
            tag = tagName
            setColorFilter(Color.WHITE)
            background = pressableBg(
                roundedBg(0xCC121022.toInt(), 28, ctx, strokeColor = 0x38FFFFFF, strokeDp = 1),
                28,
                ctx,
            )
            minimumWidth = ctx.dp(54)
            minimumHeight = ctx.dp(54)
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
            setOnClickListener { onClick() }
        }

    private fun actionPill(
        iconRes: Int,
        label: String,
        tagName: String,
        labelView: TextView = TextView(ctx),
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(ctx).apply {
        tag = tagName
        contentDescription = label
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = pressableBg(
            roundedBg(0xB31D1A33.toInt(), 16, ctx, strokeColor = 0x33FFFFFF, strokeDp = 1),
            16,
            ctx,
        )
        minimumHeight = ctx.dp(36)
        setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(14), ctx.dp(6))
        addView(ImageView(ctx).apply {
            setImageResource(iconRes)
            setColorFilter(UiColors.ACCENT_LIGHT)
        }, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))
        labelView.apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13f
            weight(700)
            includeFontPadding = false
            setSingleLine(true)
            setPadding(ctx.dp(6), 0, 0, 0)
        }
        addView(labelView)
        setOnClickListener { onClick() }
    }

    companion object {
        private const val OVERLAY_TIMEOUT_MS = 5500L
        private const val PROGRESS_SAVE_INTERVAL_MS = 15_000L
        private val SPEED_STEPS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

        private fun formatSpeedLabel(speed: Float): String =
            if (speed == 1.0f) "1.0×" else if (speed == 2.0f) "2.0×" else "${speed}×"

        private fun formatBitrate(bytesPerSec: Long): String {
            return when {
                bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
                bytesPerSec >= 1024 -> "${bytesPerSec / 1024} KB/s"
                else -> "$bytesPerSec B/s"
            }
        }
    }
}
