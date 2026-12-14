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
import android.widget.HorizontalScrollView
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
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import io.github.stremioauto.AppGraph
import io.github.stremioauto.R
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
import io.github.stremioauto.data.SkipSegment
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.SubtitleEdge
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
import io.github.stremioauto.ui.loadPoster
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
    private val isCarPlayer: Boolean = true,
    private val onEnterPip: (() -> Unit)? = null,
    private val onToggleTouchLock: (() -> Unit)? = null,
) : CarPlayer.Listener {

    private enum class SleepMode(val label: String, val minutes: Int) {
        OFF("Sleep", 0),
        END_OF_EPISODE("Sleep: Ep end", -1),
        MIN_15("Sleep: 15m", 15),
        MIN_30("Sleep: 30m", 30),
        MIN_45("Sleep: 45m", 45),
        MIN_60("Sleep: 60m", 60),
    }

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val view: FrameLayout = LayoutInflater.from(ctx).inflate(R.layout.view_car_player, null) as FrameLayout
    val playerView: PlayerView = view.findViewById(R.id.player_view)

    private var currentRequest: PlayRequest? = null
    private var loadJob: Job? = null
    private var nextEpisodeJob: Job? = null
    private var statsJob: Job? = null
    private var skipIntroJob: Job? = null
    private var subDelayJob: Job? = null
    private var pendingNextRequest: PlayRequest? = null
    private var lastSavedAt = 0L
    private var lastStatsAt = 0L
    private var skipTotal = 0
    private var skipAt = 0L

    // Smart Skip Intro state
    private var skipSegments: List<SkipSegment> = emptyList()
    private var activeSkipSegment: SkipSegment? = null
    private var manualSkipDismissed = false
    private var skipIntroHiddenForPip = false
    private val autoSkippedSegmentKeys = HashSet<String>()

    // Sleep timer state
    private var sleepMode: SleepMode = SleepMode.OFF
    private var sleepEndAtMs: Long = 0L

    // Auto-failover backup stream state
    internal var stallFailoverMs: Long = DEFAULT_STALL_FAILOVER_MS
    private var failoverCount: Int = 0
    private var failoverVideoId: String? = null
    private var bufferingSinceUptimeMs: Long = 0L
    private var bufferingPosMs: Long = -1L

    private val hideOverlay = Runnable {
        if (!isTrackPickerVisible) {
            overlay.visibility = View.GONE
        }
    }
    private val hideSkip = Runnable { skipBubble.visibility = View.GONE }
    private val hideStatusToast = Runnable { statusToastTv.visibility = View.GONE }
    private val fireCountdown = Runnable { playPendingNextNow() }
    private val sleepTimerRunnable = Runnable { onSleepTimerExpired() }
    private val stallWatchdogRunnable = Runnable { checkStallFailover() }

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
    private val audioOnlyLabelTv = TextView(ctx)
    private val audioOnlyBtn = actionPill(R.drawable.ic_headphones, "Audio", "player:audio_only_btn", audioOnlyLabelTv) {
        toggleAudioOnlyMode()
    }
    private val sleepLabelTv = TextView(ctx)
    private val sleepBtn = actionPill(R.drawable.ic_timer, SleepMode.OFF.label, "player:sleep_btn", sleepLabelTv) {
        cycleSleepTimer()
        showOverlayTemporarily()
    }
    private val pipBtn: LinearLayout? = onEnterPip?.let { action ->
        actionPill(R.drawable.ic_pip, "PiP", "player:pip_btn") {
            action()
        }
    }
    private val lockBtn: LinearLayout? = onToggleTouchLock?.let { action ->
        actionPill(R.drawable.ic_lock, "Lock", "player:lock_btn") {
            overlay.visibility = View.GONE
            ui.removeCallbacks(hideOverlay)
            action()
        }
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
                    fun addPill(v: View) {
                        addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = ctx.dp(10)
                        })
                    }
                    addPill(tracksBtn)
                    addPill(speedBtn)
                    addPill(aspectBtn)
                    addPill(audioOnlyBtn)
                    addPill(sleepBtn)
                    pipBtn?.let { addPill(it) }
                    lockBtn?.let { addPill(it) }
                }
                val quickScroll = HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(quickRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                }
                addView(quickScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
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

    // Audio-Only Drive Mode screen (distraction-free car listening card with large ±15s controls)
    private val driveModePosterIv = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = roundedBg(UiColors.PLACEHOLDER, 12, ctx)
        clipToOutline = true
    }
    private val driveModeTitleTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 20f
        weight(700)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val driveModeSubTv = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 14f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, ctx.dp(4), 0, 0)
    }
    private val driveModeSleepBadgeTv = TextView(ctx).apply {
        setTextColor(UiColors.BADGE_AMBER_TEXT)
        textSize = 12f
        weight(700)
        background = roundedBg(UiColors.BADGE_AMBER_BG, 12, ctx, strokeColor = UiColors.BADGE_AMBER_TEXT, strokeDp = 1)
        setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
        visibility = View.GONE
    }
    private val driveModePlayPauseBtn = ImageButton(ctx).apply {
        tag = "player:drive_mode_playpause"
        contentDescription = "Play or pause"
        setImageResource(R.drawable.ic_pause)
        setColorFilter(Color.WHITE)
        background = playButtonBg(ctx, 36)
        minimumWidth = ctx.dp(72)
        minimumHeight = ctx.dp(72)
        setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
        setOnClickListener { player.toggle() }
    }
    private val driveModeRewindBtn = TextView(ctx).apply {
        tag = "player:drive_mode_rewind"
        text = "-15s"
        contentDescription = "Rewind 15 seconds"
        setTextColor(Color.WHITE)
        textSize = 15f
        weight(700)
        gravity = Gravity.CENTER
        background = pressableBg(
            roundedBg(0xCC1E1A36.toInt(), 28, ctx, strokeColor = 0x44FFFFFF, strokeDp = 1),
            28,
            ctx,
        )
        minimumWidth = ctx.dp(62)
        minimumHeight = ctx.dp(56)
        setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        setOnClickListener { seekAndShowSkip(-15) }
    }
    private val driveModeForwardBtn = TextView(ctx).apply {
        tag = "player:drive_mode_forward"
        text = "+15s"
        contentDescription = "Forward 15 seconds"
        setTextColor(Color.WHITE)
        textSize = 15f
        weight(700)
        gravity = Gravity.CENTER
        background = pressableBg(
            roundedBg(0xCC1E1A36.toInt(), 28, ctx, strokeColor = 0x44FFFFFF, strokeDp = 1),
            28,
            ctx,
        )
        minimumWidth = ctx.dp(62)
        minimumHeight = ctx.dp(56)
        setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        setOnClickListener { seekAndShowSkip(15) }
    }
    private val driveModeNextBtn = circleIconButton(R.drawable.ic_skip_next, "Next episode", "player:drive_mode_next") {
        playNextEpisodeNow()
    }.apply { visibility = View.GONE }
    private val driveModePosTv = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 13.5f
        weight(700)
        text = "0:00"
    }
    private val driveModeDurTv = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 13.5f
        text = "0:00"
    }
    private val driveModeSeekBar = SeekBar(ctx).apply {
        styleSeekBar(this)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) driveModePosTv.text = Gestures.clock(progress.toLong())
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                player.seekTo(sb.progress * 1000L)
            }
        })
    }
    private val driveModeSleepLabelTv = TextView(ctx)
    val driveModePanel: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:drive_mode_panel"
        orientation = LinearLayout.VERTICAL
        isClickable = true
        setBackgroundColor(0xFF0A0912.toInt())
        setPadding(ctx.dp(20), ctx.dp(16), ctx.dp(20), ctx.dp(16))
        visibility = View.GONE

        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageButton(ctx).apply {
                tag = "player:drive_mode_back"
                contentDescription = ctx.getString(R.string.back)
                setImageResource(R.drawable.ic_arrow_back)
                setColorFilter(Color.WHITE)
                background = pressableBg(roundedBg(0xCC1B1830.toInt(), 22, ctx, strokeColor = 0x38FFFFFF, strokeDp = 1), 22, ctx)
                minimumWidth = ctx.dp(44)
                minimumHeight = ctx.dp(44)
                setPadding(ctx.dp(10), ctx.dp(10), ctx.dp(10), ctx.dp(10))
                setOnClickListener { handleBack() }
            }, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)))

            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
                addView(TextView(ctx).apply {
                    text = "AUDIO-ONLY DRIVE MODE"
                    setTextColor(UiColors.BADGE_CYAN_TEXT)
                    textSize = 11.5f
                    weight(800)
                    background = roundedBg(UiColors.BADGE_CYAN_BG, 12, ctx, strokeColor = UiColors.BADGE_CYAN_TEXT, strokeDp = 1)
                    setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
                })
                addView(driveModeSleepBadgeTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(8)
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(TextView(ctx).apply {
                tag = "player:drive_mode_exit"
                text = "Switch to Video"
                contentDescription = "Switch to Video"
                setTextColor(Color.WHITE)
                textSize = 13.5f
                weight(700)
                background = accentButtonBg(ctx, 18)
                setPadding(ctx.dp(16), ctx.dp(9), ctx.dp(16), ctx.dp(9))
                setOnClickListener { toggleAudioOnlyMode(false) }
            })
        }
        addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val centerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(12), 0, ctx.dp(12))

            addView(driveModePosterIv, LinearLayout.LayoutParams(ctx.dp(92), ctx.dp(136)).apply {
                marginEnd = ctx.dp(20)
            })

            val rightCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                addView(driveModeTitleTv)
                addView(driveModeSubTv)

                val controls = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, ctx.dp(16), 0, 0)
                    addView(driveModeRewindBtn)
                    addView(driveModePlayPauseBtn, LinearLayout.LayoutParams(ctx.dp(72), ctx.dp(72)).apply {
                        marginStart = ctx.dp(16)
                        marginEnd = ctx.dp(16)
                    })
                    addView(driveModeForwardBtn)
                    addView(driveModeNextBtn, LinearLayout.LayoutParams(ctx.dp(54), ctx.dp(54)).apply {
                        marginStart = ctx.dp(14)
                    })
                }
                addView(controls)
            }
            addView(rightCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(centerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val bottomDock = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF141224.toInt(), 16, ctx, strokeColor = 0x26FFFFFF, strokeDp = 1)
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))

            val seekRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(driveModePosTv)
                addView(driveModeSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = ctx.dp(10)
                    marginEnd = ctx.dp(10)
                })
                addView(driveModeDurTv)
            }
            addView(seekRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            val quickActions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ctx.dp(8), 0, 0)
                addView(actionPill(R.drawable.ic_subtitles, "Audio Track", "player:drive_mode_tracks") {
                    showTrackPicker()
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(10)
                })
                addView(actionPill(R.drawable.ic_timer, SleepMode.OFF.label, "player:drive_mode_sleep", driveModeSleepLabelTv) {
                    cycleSleepTimer()
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(10)
                })
                addView(actionPill(R.drawable.ic_layers, ctx.getString(R.string.streams_label), "player:drive_mode_streams") {
                    stopAndSave()
                    (onChooseStreams ?: onExitToStreams)()
                })
            }
            addView(quickActions)
        }
        addView(bottomDock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    // Floating Smart Skip Intro / +85s button (tappable even when overlay is hidden)
    private val skipIntroLabelTv = TextView(ctx).apply {
        text = "+85s Skip Intro"
        setTextColor(Color.WHITE)
        textSize = 14f
        weight(700)
        includeFontPadding = false
        setSingleLine(true)
        setPadding(ctx.dp(6), 0, 0, 0)
    }
    val skipIntroBtn: LinearLayout = LinearLayout(ctx).apply {
        tag = "player:skip_intro"
        contentDescription = "Skip Intro"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = pressableBg(
            roundedBg(0xE618152C.toInt(), 20, ctx, strokeColor = UiColors.ACCENT_LIGHT, strokeDp = 1),
            20,
            ctx,
        )
        minimumHeight = ctx.dp(42)
        setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(16), ctx.dp(8))
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_fast_forward)
            setColorFilter(UiColors.ACCENT_LIGHT)
        }, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))
        addView(skipIntroLabelTv)
        visibility = View.GONE
        setOnClickListener { performSkipIntroClick() }
    }

    // Transient floating status pill (auto-failover, sleep timer, subtitle sync feedback)
    private val statusToastTv = TextView(ctx).apply {
        tag = "player:status_toast"
        isClickable = false
        isFocusable = false
        setTextColor(Color.WHITE)
        textSize = 13.5f
        weight(700)
        background = roundedBg(0xE81C1834.toInt(), 18, ctx, strokeColor = UiColors.ACCENT_LIGHT, strokeDp = 1)
        setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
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
    val isAudioOnlyDriveModeVisible: Boolean get() = driveModePanel.visibility == View.VISIBLE
    val hasNextEpisode: Boolean get() = currentRequest?.nextEpisode() != null
    internal val activeSleepModeLabel: String get() = sleepLabelTv.text.toString()

    internal val tapCatcher: View = View(ctx).apply {
        tag = "player:tap_catcher"
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        setOnClickListener { toggleOverlay() }
    }

    fun setSwitchTargetVisible(visible: Boolean) {
        switchTargetBtn?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun setPipMode(inPip: Boolean) {
        skipIntroHiddenForPip = inPip
        if (inPip) {
            ui.removeCallbacks(hideOverlay)
            overlay.visibility = View.GONE
            tracksPanel.visibility = View.GONE
            downloadMenuPanel.visibility = View.GONE
            skipIntroBtn.visibility = View.GONE
            statusToastTv.visibility = View.GONE
            dragPanel.visibility = View.GONE
            skipBubble.visibility = View.GONE
        } else {
            updateSkipIntroPill(player.positionMs)
        }
    }

    fun isSkipIntroHit(rootView: View, x: Float, y: Float): Boolean {
        if (skipIntroBtn.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        skipIntroBtn.getLocationOnScreen(loc)
        rootView.getLocationOnScreen(rootLoc)
        val l = (loc[0] - rootLoc[0]).toFloat()
        val t = (loc[1] - rootLoc[1]).toFloat()
        val r = l + skipIntroBtn.width
        val b = t + skipIntroBtn.height
        return r > l && b > t && x in l..r && y in t..b
    }

    fun performSkipIntroClick() {
        val seg = activeSkipSegment
        if (seg != null) {
            player.seekTo(seg.endMs)
            activeSkipSegment = null
            skipIntroBtn.visibility = View.GONE
            showSkipMessage("Skipped ${seg.label}")
        } else {
            manualSkipDismissed = true
            skipIntroBtn.visibility = View.GONE
            seekAndShowSkip(85)
        }
    }

    fun applySystemBarInsets(left: Int, top: Int, right: Int, bottom: Int) {
        overlayTopBar.setPadding(ctx.dp(18) + left, ctx.dp(14) + top, ctx.dp(18) + right, ctx.dp(20))
        overlayBottomBar.setPadding(ctx.dp(16) + left, ctx.dp(14), ctx.dp(16) + right, ctx.dp(12) + bottom)
        driveModePanel.setPadding(ctx.dp(20) + left, ctx.dp(16) + top, ctx.dp(20) + right, ctx.dp(16) + bottom)
    }

    init {
        view.tag = "page:player"
        playerView.player = player.exoPlayer
        view.addView(tapCatcher, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        view.addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        view.addView(driveModePanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        view.addView(
            skipIntroBtn,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = ctx.dp(20)
                bottomMargin = ctx.dp(116)
            },
        )
        view.addView(bufferingSpinner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(skipBubble, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(dragPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(
            statusToastTv,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = ctx.dp(20)
            },
        )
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
        playerView.subtitleView?.let { sv ->
            sv.setApplyEmbeddedStyles(false)
            val edgeType = when (app.settings.subtitleEdge) {
                SubtitleEdge.OUTLINE -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
                SubtitleEdge.SHADOW -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
                SubtitleEdge.NONE -> CaptionStyleCompat.EDGE_TYPE_NONE
            }
            sv.setStyle(
                CaptionStyleCompat(
                    app.settings.subtitleColor.argb,
                    app.settings.subtitleBgOpacity.argb,
                    Color.TRANSPARENT,
                    edgeType,
                    Color.BLACK,
                    null,
                ),
            )
            sv.setFractionalTextSize(app.settings.subtitleSize.fraction)
        }
        aspectLabelTv.text = app.settings.aspect.label
    }

    fun start(request: PlayRequest) {
        cancelCountdown()
        hideTrackPicker()
        loadJob?.cancel()
        statsJob?.cancel()
        skipIntroJob?.cancel()
        subDelayJob?.cancel()
        ui.removeCallbacks(stallWatchdogRunnable)
        bufferingSinceUptimeMs = 0L
        bufferingPosMs = -1L

        if (failoverVideoId != request.videoId) {
            failoverVideoId = request.videoId
            failoverCount = 0
        }

        currentRequest = request
        app.settings.lastPlayRequestJson = request.toJson()

        skipSegments = emptyList()
        activeSkipSegment = null
        manualSkipDismissed = false
        autoSkippedSegmentKeys.clear()
        skipIntroBtn.visibility = View.GONE

        titleTv.text = request.name
        subtitleTv.text = request.episodeLabel ?: request.addonName
        nextBtn.visibility = if (request.nextEpisode() != null) View.VISIBLE else View.GONE
        speedLabelTv.text = formatSpeedLabel(player.playbackSpeed)
        torrentStatsTv.visibility = View.GONE
        downloadMenuPanel.visibility = View.GONE
        errorPanel.visibility = View.GONE
        bufferingSpinner.visibility = View.VISIBLE

        if (isCarPlayer && app.settings.audioOnlyDriveModeInCar && !player.isAudioOnlyMode) {
            player.setAudioOnlyMode(true)
        }
        syncAudioOnlyUi()
        applyVisualSettings()
        onPlayStarted(request)
        onStateForTemplatesChanged()

        // Async zero-account Skip Intro lookup (never blocks playback)
        if (app.settings.skipIntroEnabled && isEpisodeRequest(request)) {
            skipIntroJob = scope.launch {
                val segs = try {
                    app.skipIntro.fetchSegments(request.metaId, request.videoId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
                if (currentRequest === request) {
                    skipSegments = segs
                    updateSkipIntroPill(player.positionMs)
                }
            }
        }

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
        if (errorPanel.visibility == View.VISIBLE || isCountdownVisible || isAudioOnlyDriveModeVisible) return
        syncSeekUi(player.positionMs, player.durationMs)
        updateSleepUi()
        overlay.visibility = View.VISIBLE
        refreshDownloadPill()
        ui.removeCallbacks(hideOverlay)
        if (!isTrackPickerVisible) {
            ui.postDelayed(hideOverlay, OVERLAY_TIMEOUT_MS)
        }
        maybeRefreshTorrentStats(force = true)
    }

    fun toggleAudioOnlyMode(explicit: Boolean? = null) {
        val target = explicit ?: !player.isAudioOnlyMode
        player.setAudioOnlyMode(target)
        syncAudioOnlyUi()
        if (!target) {
            // Re-bind TextureView surface after clearVideoSurface() so video frames render immediately
            playerView.player = null
            playerView.player = player.exoPlayer
            showOverlayTemporarily()
        }
    }

    private fun syncAudioOnlyUi() {
        val audioOnly = player.isAudioOnlyMode
        audioOnlyLabelTv.text = if (audioOnly) "Video" else "Audio"
        if (audioOnly) {
            ui.removeCallbacks(hideOverlay)
            overlay.visibility = View.GONE
            skipIntroBtn.visibility = View.GONE
            driveModePanel.visibility = View.VISIBLE
            val req = currentRequest
            driveModeTitleTv.text = req?.name.orEmpty()
            driveModeSubTv.text = req?.episodeLabel ?: req?.addonName.orEmpty()
            loadPoster(driveModePosterIv, req?.poster, app.imageLoader)
            driveModeNextBtn.visibility = if (req?.nextEpisode() != null) View.VISIBLE else View.GONE
            driveModePlayPauseBtn.setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow)
            syncSeekUi(player.positionMs, player.durationMs)
            updateSleepUi()
        } else {
            driveModePanel.visibility = View.GONE
        }
    }

    private fun cycleSleepTimer() {
        val modes = SleepMode.entries
        sleepMode = modes[(modes.indexOf(sleepMode) + 1) % modes.size]
        ui.removeCallbacks(sleepTimerRunnable)
        when {
            sleepMode.minutes > 0 -> {
                val delayMs = sleepMode.minutes * 60_000L
                sleepEndAtMs = SystemClock.uptimeMillis() + delayMs
                ui.postDelayed(sleepTimerRunnable, delayMs)
                showStatusToast("Sleep timer: ${sleepMode.minutes} min")
            }
            sleepMode == SleepMode.END_OF_EPISODE -> {
                sleepEndAtMs = 0L
                showStatusToast("Sleep timer: end of episode")
            }
            else -> {
                sleepEndAtMs = 0L
                showStatusToast("Sleep timer off")
            }
        }
        updateSleepUi()
    }

    private fun onSleepTimerExpired() {
        sleepMode = SleepMode.OFF
        sleepEndAtMs = 0L
        updateSleepUi()
        if (currentRequest != null) {
            player.pause()
            saveProgressNow()
            showStatusToast("Sleep timer paused playback")
        }
    }

    private fun cancelSleepTimer() {
        ui.removeCallbacks(sleepTimerRunnable)
        sleepMode = SleepMode.OFF
        sleepEndAtMs = 0L
        updateSleepUi()
    }

    private fun updateSleepUi() {
        val label = when {
            sleepEndAtMs > 0L -> {
                val remMs = (sleepEndAtMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                val remMin = ((remMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                "Sleep: ${remMin}m"
            }
            else -> sleepMode.label
        }
        sleepLabelTv.text = label
        driveModeSleepLabelTv.text = label
        if (sleepMode == SleepMode.OFF) {
            driveModeSleepBadgeTv.visibility = View.GONE
        } else {
            driveModeSleepBadgeTv.text = label
            driveModeSleepBadgeTv.visibility = View.VISIBLE
        }
    }

    private fun isEpisodeRequest(request: PlayRequest): Boolean =
        request.type.equals("series", ignoreCase = true) ||
            request.videoId.contains(':') ||
            !request.episodeLabel.isNullOrBlank()

    internal fun injectSkipSegmentsForTest(segments: List<SkipSegment>) {
        skipSegments = segments
        updateSkipIntroPill(player.positionMs)
    }

    private fun updateSkipIntroPill(positionMs: Long) {
        val req = currentRequest
        if (req == null ||
            !app.settings.skipIntroEnabled ||
            skipIntroHiddenForPip ||
            isAudioOnlyDriveModeVisible ||
            errorPanel.visibility == View.VISIBLE ||
            isCountdownVisible ||
            isTrackPickerVisible
        ) {
            skipIntroBtn.visibility = View.GONE
            return
        }
        val matched = skipSegments.firstOrNull { seg ->
            positionMs >= seg.startMs && positionMs < (seg.endMs - 1_500L)
        }
        if (matched != null) {
            val segKey = "${matched.type}:${matched.startMs}:${matched.endMs}"
            if (app.settings.autoSkipIntro && matched.isAutoSkippable && segKey !in autoSkippedSegmentKeys) {
                autoSkippedSegmentKeys.add(segKey)
                activeSkipSegment = null
                skipIntroBtn.visibility = View.GONE
                player.seekTo(matched.endMs)
                showStatusToast("Auto-skipped ${matched.label}")
                showSkipMessage("Auto-skipped ${matched.label}")
                return
            }
            activeSkipSegment = matched
            skipIntroLabelTv.text = "Skip ${matched.label}"
            skipIntroBtn.visibility = View.VISIBLE
            return
        }
        activeSkipSegment = null
        if (isEpisodeRequest(req) && !manualSkipDismissed && positionMs in 2_000L..300_000L) {
            skipIntroLabelTv.text = "+85s Skip Intro"
            skipIntroBtn.visibility = View.VISIBLE
        } else {
            skipIntroBtn.visibility = View.GONE
        }
    }

    private fun showSkipMessage(text: String) {
        skipBubble.text = text
        skipBubble.visibility = View.VISIBLE
        ui.removeCallbacks(hideSkip)
        ui.postDelayed(hideSkip, 1100L)
    }

    fun showStatusToast(message: String) {
        statusToastTv.text = message
        statusToastTv.visibility = View.VISIBLE
        ui.removeCallbacks(hideStatusToast)
        ui.postDelayed(hideStatusToast, 3200L)
    }

    private fun tryFailover(reason: String): Boolean {
        val req = currentRequest ?: return false
        if (!app.settings.autoFailoverEnabled || player.isPlayingOffline) return false
        if (failoverCount >= MAX_AUTO_FAILOVERS) return false
        if (req.fallbackStreams.isEmpty()) return false

        val nextFallback = req.fallbackStreams.first()
        val remaining = req.fallbackStreams.drop(1)
        val resumePos = player.positionMs.takeIf { it > 0L } ?: req.startPositionMs
        failoverCount++
        val nextReq = req.copy(
            streamJson = nextFallback.streamJson,
            addonName = nextFallback.addonName,
            addonId = nextFallback.addonId,
            startPositionMs = resumePos,
            fallbackStreams = remaining,
        )
        showStatusToast("Switched to backup stream (${nextFallback.addonName})")
        start(nextReq)
        return true
    }

    private fun checkStallFailover() {
        val req = currentRequest ?: return
        if (bufferingSinceUptimeMs <= 0L) return
        if (!app.settings.autoFailoverEnabled || player.isPlayingOffline || req.fallbackStreams.isEmpty()) return
        val stalledFor = SystemClock.uptimeMillis() - bufferingSinceUptimeMs
        if (player.playbackState == Player.STATE_BUFFERING &&
            player.exoPlayer.playWhenReady &&
            stalledFor >= stallFailoverMs &&
            player.positionMs <= bufferingPosMs + 500L
        ) {
            tryFailover("Stream stalled")
        }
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
        if (!player.isAudioOnlyMode) {
            attachPlayerView()
        }
        syncAudioOnlyUi()
        applyVisualSettings()
        syncSeekUi(player.positionMs, player.durationMs)
        refreshDownloadPill()
    }

    private fun syncSeekUi(positionMs: Long, durationMs: Long) {
        val durSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
        val posSec = (positionMs / 1000L).toInt().coerceAtLeast(0)
        val clampedPos = posSec.coerceAtMost(durSec)
        val posClock = Gestures.clock(posSec.toLong())
        val durClock = Gestures.clock(durSec.toLong())
        seekBar.max = durSec
        seekBar.progress = clampedPos
        posTv.text = posClock
        durTv.text = durClock
        driveModeSeekBar.max = durSec
        driveModeSeekBar.progress = clampedPos
        driveModePosTv.text = posClock
        driveModeDurTv.text = durClock
    }

    fun toggleOverlay() {
        if (isAudioOnlyDriveModeVisible) return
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
        skipIntroBtn.visibility = View.GONE
        renderTrackPickerRows()
        tracksPanel.visibility = View.VISIBLE
    }

    fun hideTrackPicker() {
        if (tracksPanel.visibility != View.VISIBLE) return
        tracksPanel.visibility = View.GONE
        updateSkipIntroPill(player.positionMs)
        if (overlay.visibility == View.VISIBLE && !isAudioOnlyDriveModeVisible) {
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
        tracksListContainer.addView(subtitleSyncRow())
        subTracks.forEach { choice ->
            tracksListContainer.addView(trackRowView("track:sub:${choice.id}", choice) {
                player.selectSubtitleTrack(choice)
                renderTrackPickerRows()
            })
        }
    }

    private fun subtitleSyncRow(): LinearLayout {
        val delayLabel = TextView(ctx).apply {
            tag = "track:sub_delay_label"
            text = "Sync: ${formatDelayLabel(player.subtitleDelayMs)}"
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 13.5f
            weight(700)
            gravity = Gravity.CENTER
        }
        fun adjustBy(deltaMs: Long, reset: Boolean = false) {
            val target = if (reset) 0L else (player.subtitleDelayMs + deltaMs).coerceIn(-10_000L, 10_000L)
            subDelayJob?.cancel()
            subDelayJob = scope.launch {
                val applied = player.applySubtitleDelay(target, app.http)
                if (!applied && !player.hasAdjustableSubtitles) {
                    showStatusToast("Subtitle sync works on external/offline subtitles")
                } else {
                    showStatusToast("Subtitle sync: ${formatDelayLabel(player.subtitleDelayMs)}")
                }
                if (isTrackPickerVisible) {
                    renderTrackPickerRows()
                }
            }
        }
        fun syncBtn(label: String, tagName: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
            tag = tagName
            text = label
            setTextColor(Color.WHITE)
            textSize = 12.5f
            weight(700)
            gravity = Gravity.CENTER
            background = pressableBg(roundedBg(0xFF282442.toInt(), 10, ctx, strokeColor = 0x33FFFFFF, strokeDp = 1), 10, ctx)
            setPadding(ctx.dp(10), ctx.dp(7), ctx.dp(10), ctx.dp(7))
            setOnClickListener { onClick() }
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(0xFF1A1730.toInt(), 12, ctx, strokeColor = 0x26FFFFFF, strokeDp = 1)
            setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(10), ctx.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(8) }

            addView(syncBtn("-250ms", "track:sub_delay_minus") { adjustBy(-250L) })
            addView(delayLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = ctx.dp(6)
                marginEnd = ctx.dp(6)
            })
            addView(syncBtn("+250ms", "track:sub_delay_plus") { adjustBy(250L) })
            addView(syncBtn("Reset", "track:sub_delay_reset") { adjustBy(0L, reset = true) }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = ctx.dp(6) })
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
        cancelSleepTimer()
        hideTrackPicker()
        loadJob?.cancel()
        statsJob?.cancel()
        skipIntroJob?.cancel()
        subDelayJob?.cancel()
        ui.removeCallbacks(stallWatchdogRunnable)
        ui.removeCallbacks(hideStatusToast)
        bufferingSinceUptimeMs = 0L
        bufferingPosMs = -1L
        skipIntroBtn.visibility = View.GONE
        statusToastTv.visibility = View.GONE
        saveProgressNow()
        if (player.isAudioOnlyMode) {
            player.setAudioOnlyMode(false)
            driveModePanel.visibility = View.GONE
        }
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
        val icon = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow
        playPauseBtn.setImageResource(icon)
        driveModePlayPauseBtn.setImageResource(icon)
        speedLabelTv.text = formatSpeedLabel(player.playbackSpeed)
        if (!isPlaying && playbackState == Player.STATE_READY) {
            saveProgressNow()
        }

        // Track continuous buffering stalls for automatic backup-stream failover
        if (playbackState == Player.STATE_BUFFERING &&
            player.exoPlayer.playWhenReady &&
            currentRequest?.fallbackStreams?.isNotEmpty() == true &&
            app.settings.autoFailoverEnabled &&
            !player.isPlayingOffline
        ) {
            if (bufferingSinceUptimeMs == 0L) {
                bufferingSinceUptimeMs = SystemClock.uptimeMillis()
                bufferingPosMs = player.positionMs
                ui.removeCallbacks(stallWatchdogRunnable)
                ui.postDelayed(stallWatchdogRunnable, stallFailoverMs)
            }
        } else {
            bufferingSinceUptimeMs = 0L
            ui.removeCallbacks(stallWatchdogRunnable)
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
        if (overlay.visibility == View.VISIBLE || isAudioOnlyDriveModeVisible) {
            syncSeekUi(positionMs, durationMs)
            updateSleepUi()
            if (overlay.visibility == View.VISIBLE) {
                maybeRefreshTorrentStats()
            }
        }
        updateSkipIntroPill(positionMs)

        if (bufferingSinceUptimeMs > 0L && positionMs > bufferingPosMs + 1_000L) {
            bufferingSinceUptimeMs = 0L
            ui.removeCallbacks(stallWatchdogRunnable)
        }

        val now = SystemClock.uptimeMillis()
        if (player.isPlaying && now - lastSavedAt >= PROGRESS_SAVE_INTERVAL_MS) {
            lastSavedAt = now
            saveProgressNow()
        }
    }

    override fun onError(message: String) {
        if (tryFailover(message)) return
        bufferingSinceUptimeMs = 0L
        ui.removeCallbacks(stallWatchdogRunnable)
        bufferingSpinner.visibility = View.GONE
        overlay.visibility = View.GONE
        driveModePanel.visibility = View.GONE
        skipIntroBtn.visibility = View.GONE
        tracksPanel.visibility = View.GONE
        errorMsgTv.text = message
        errorPanel.visibility = View.VISIBLE
        onStateForTemplatesChanged()
    }

    override fun onEnded() {
        val req = currentRequest ?: return
        app.progress.markWatched(req.videoId)
        app.downloads.onVideoMarkedWatched(req.videoId)
        if (sleepMode == SleepMode.END_OF_EPISODE) {
            cancelSleepTimer()
            stopAndSave()
            onExitToDetail()
            return
        }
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
            driveModePanel.visibility = View.GONE
            skipIntroBtn.visibility = View.GONE
            tracksPanel.visibility = View.GONE
            countdownPanel.visibility = View.VISIBLE
            ui.removeCallbacks(fireCountdown)
            ui.postDelayed(fireCountdown, 5000L)
        }
    }

    fun release() {
        cancelCountdown()
        cancelSleepTimer()
        loadJob?.cancel()
        statsJob?.cancel()
        skipIntroJob?.cancel()
        subDelayJob?.cancel()
        ui.removeCallbacks(hideOverlay)
        ui.removeCallbacks(hideSkip)
        ui.removeCallbacks(hideStatusToast)
        ui.removeCallbacks(stallWatchdogRunnable)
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
        private const val DEFAULT_STALL_FAILOVER_MS = 18_000L
        private const val MAX_AUTO_FAILOVERS = 3
        private val SPEED_STEPS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

        private fun formatSpeedLabel(speed: Float): String =
            if (speed == 1.0f) "1.0×" else if (speed == 2.0f) "2.0×" else "${speed}×"

        private fun formatDelayLabel(delayMs: Long): String {
            if (delayMs == 0L) return "0.00s"
            val sign = if (delayMs > 0L) "+" else "-"
            val absSec = kotlin.math.abs(delayMs) / 1000.0
            return String.format("%s%.2fs", sign, absSec)
        }

        private fun formatBitrate(bytesPerSec: Long): String {
            return when {
                bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
                bytesPerSec >= 1024 -> "${bytesPerSec / 1024} KB/s"
                else -> "$bytesPerSec B/s"
            }
        }
    }
}
