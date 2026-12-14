package io.github.stremioauto

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.Player
import io.github.stremioauto.car.PlayerPage
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.Settings
import io.github.stremioauto.player.CarPlayer
import io.github.stremioauto.player.SessionBridge
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.pressableBg
import io.github.stremioauto.ui.roundedBg
import io.github.stremioauto.ui.weight
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full-screen landscape phone video player reusing CarPlayer, SessionBridge, and PlayerPage,
 * with tap/double-tap gestures and live hand-off to Android Auto when connected.
 */
class PhonePlayerActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var app: AppGraph.Container
    private lateinit var initialRequest: PlayRequest
    private lateinit var sessionBridge: SessionBridge

    internal lateinit var player: CarPlayer
    internal lateinit var playerPage: PlayerPage

    private var tornDown = false
    private var showOverlayOnResume = false
    private var pipReceiverRegistered = false

    internal var touchLocked = false
        private set
    private lateinit var unlockBtn: LinearLayout
    private lateinit var gestureHudTv: TextView
    private val hideUnlockBtn = Runnable {
        if (::unlockBtn.isInitialized) unlockBtn.visibility = View.GONE
    }
    private val hideGestureHud = Runnable {
        if (::gestureHudTv.isInitialized) gestureHudTv.visibility = View.GONE
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PIP_TOGGLE && !tornDown && ::player.isInitialized) {
                player.toggle()
                updatePipParams()
            }
        }
    }

    private enum class SwipeGestureMode { NONE, BRIGHTNESS, VOLUME }

    private val carStateListener: () -> Unit = {
        if (!tornDown && ::playerPage.isInitialized) {
            playerPage.setSwitchTargetVisible(CarLink.isCarConnected)
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            Settings.KEY_ASPECT,
            Settings.KEY_SUBTITLE_SIZE,
            Settings.KEY_SUBTITLE_COLOR,
            Settings.KEY_SUBTITLE_BG,
            Settings.KEY_SUBTITLE_EDGE,
            -> ui.post {
                if (!tornDown && ::playerPage.isInitialized) playerPage.applyVisualSettings()
            }
            Settings.KEY_AUDIO_LANG, Settings.KEY_SUBTITLE_LANG -> ui.post {
                if (!tornDown && ::player.isInitialized) player.applyLanguagePreferences()
            }
        }
    }

    private val phoneHandle = object : PhonePlaybackHandle {
        override val isPlaying: Boolean
            get() = !tornDown && ::player.isInitialized && player.isPlaying

        override val currentRequest: PlayRequest?
            get() = if (!tornDown && ::player.isInitialized) player.currentRequest else null

        override val positionMs: Long
            get() = if (!tornDown && ::player.isInitialized) player.positionMs else 0L

        override fun pause() {
            runOnUiThread {
                if (!tornDown && ::player.isInitialized) player.pause()
            }
        }

        override fun stopAndClose(clearSession: Boolean) {
            runOnUiThread {
                teardownPlayback(clearSession = clearSession)
                if (!isFinishing && !isDestroyed) finish()
            }
        }

        override fun ensureAudioFocus() {
            runOnUiThread {
                if (!tornDown && ::player.isInitialized) player.ensureAudioFocus()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val req = PlayRequest.fromJson(intent.getStringExtra(EXTRA_PLAY_REQUEST))
        if (req == null) {
            finish()
            return
        }
        initialRequest = req
        app = AppGraph.get(this)
        volumeControlStream = AudioManager.STREAM_MUSIC
        CarLink.ensureCarConnectionObserver(this)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        applyImmersiveBars()

        if (CarLink.hasCarPlayer) {
            CarLink.host?.handoffToPhone()
        }

        player = CarPlayer(this, app.settings, isCarPlayback = false, downloads = app.downloads)
        sessionBridge = SessionBridge(
            context = this,
            player = player,
            onNextEpisode = { if (!tornDown) playerPage.playNextEpisodeNow() },
            onPreviousAction = { if (!tornDown) player.seekTo(0L) },
            onSearchQuery = {},
            onPlayRequest = { nextReq -> if (!tornDown) playerPage.start(nextReq) },
        )

        playerPage = PlayerPage(
            ctx = this,
            app = app,
            player = player,
            onPlayStarted = { started -> sessionBridge.publishRequest(started) },
            onExitToStreams = { finishCleanly() },
            onExitToDetail = { finishCleanly() },
            onStateForTemplatesChanged = {
                updateKeepScreenOn()
                updatePipParams()
            },
            onChooseStreams = {
                CarLink.pendingOpenDetail = player.currentRequest ?: initialRequest
                finishCleanly()
            },
            onSwitchTarget = { handoffToCar() },
            switchTargetIconRes = R.drawable.ic_directions_car,
            switchTargetLabel = getString(R.string.switch_to_auto),
            isCarPlayer = false,
            onEnterPip = { enterPipNow() },
            onToggleTouchLock = { setTouchLocked(true) },
        )
        playerPage.overlay.setOnClickListener { playerPage.toggleOverlay() }
        playerPage.setSwitchTargetVisible(CarLink.isCarConnected)

        // Touch-lock floating unlock pill + brightness/volume gesture HUD
        unlockBtn = LinearLayout(this).apply {
            tag = "player:unlock_btn"
            contentDescription = "Unlock screen"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pressableBg(
                roundedBg(0xE81C1834.toInt(), 22, this@PhonePlayerActivity, strokeColor = UiColors.ACCENT_LIGHT, strokeDp = 1),
                22,
                this@PhonePlayerActivity,
            )
            setPadding(dp(16), dp(10), dp(18), dp(10))
            addView(ImageView(this@PhonePlayerActivity).apply {
                setImageResource(R.drawable.ic_lock_open)
                setColorFilter(UiColors.ACCENT_LIGHT)
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(TextView(this@PhonePlayerActivity).apply {
                text = "Unlock"
                setTextColor(Color.WHITE)
                textSize = 14f
                weight(700)
                setPadding(dp(8), 0, 0, 0)
            })
            visibility = View.GONE
            setOnClickListener { setTouchLocked(false) }
        }
        gestureHudTv = TextView(this).apply {
            tag = "player:gesture_hud"
            isClickable = false
            isFocusable = false
            setTextColor(Color.WHITE)
            textSize = 17f
            weight(700)
            background = roundedBg(0xE6141126.toInt(), 20, this@PhonePlayerActivity, strokeColor = UiColors.ACCENT_LIGHT, strokeDp = 1)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            visibility = View.GONE
        }
        playerPage.view.addView(
            gestureHudTv,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        playerPage.view.addView(
            unlockBtn,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(28)
            },
        )

        ViewCompat.setOnApplyWindowInsetsListener(playerPage.view) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            playerPage.applySystemBarInsets(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val audioMgr = getSystemService(AudioManager::class.java)
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var downX = 0f
        var downY = 0f
        var swipeMode = SwipeGestureMode.NONE
        var startBrightness = 0.5f
        var startVolFrac = 0.5f

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    playerPage.toggleOverlay()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val w = playerPage.tapCatcher.width
                    if (w > 0) {
                        val delta = if (e.x < w / 2f) -10 else 10
                        playerPage.seekAndShowSkip(delta)
                    }
                    return true
                }
            },
        )
        playerPage.tapCatcher.setOnTouchListener { view, ev ->
            if (touchLocked) {
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    showUnlockTemporarily()
                }
                return@setOnTouchListener true
            }
            if (isInPictureInPictureMode || playerPage.isAudioOnlyDriveModeVisible) {
                return@setOnTouchListener true
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    swipeMode = SwipeGestureMode.NONE
                    gestureDetector.onTouchEvent(ev)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (swipeMode == SwipeGestureMode.NONE &&
                        view.width > 0 &&
                        abs(dy) > touchSlop &&
                        abs(dy) > abs(dx) * 1.3f
                    ) {
                        swipeMode = if (downX < view.width / 2f) {
                            startBrightness = currentScreenBrightness()
                            SwipeGestureMode.BRIGHTNESS
                        } else {
                            val maxV = audioMgr?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                            val curV = audioMgr?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: (maxV / 2)
                            startVolFrac = curV.toFloat() / maxV.toFloat()
                            SwipeGestureMode.VOLUME
                        }
                    }
                    when (swipeMode) {
                        SwipeGestureMode.BRIGHTNESS -> {
                            val span = (view.height * 0.65f).coerceAtLeast(120f)
                            val next = (startBrightness + (downY - ev.y) / span).coerceIn(0.05f, 1.0f)
                            window.attributes = window.attributes.apply { screenBrightness = next }
                            showGestureHud("Brightness ${(next * 100f).roundToInt()}%")
                        }
                        SwipeGestureMode.VOLUME -> {
                            val span = (view.height * 0.65f).coerceAtLeast(120f)
                            val nextFrac = (startVolFrac + (downY - ev.y) / span).coerceIn(0f, 1f)
                            if (audioMgr != null) {
                                val maxV = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                val target = (nextFrac * maxV).roundToInt().coerceIn(0, maxV)
                                audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                            }
                            showGestureHud("Volume ${(nextFrac * 100f).roundToInt()}%")
                        }
                        SwipeGestureMode.NONE -> {
                            gestureDetector.onTouchEvent(ev)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (swipeMode != SwipeGestureMode.NONE) {
                        swipeMode = SwipeGestureMode.NONE
                        ui.removeCallbacks(hideGestureHud)
                        ui.postDelayed(hideGestureHud, 800L)
                    } else {
                        gestureDetector.onTouchEvent(ev)
                    }
                }
                else -> gestureDetector.onTouchEvent(ev)
            }
            true
        }

        ContextCompat.registerReceiver(
            this,
            pipReceiver,
            IntentFilter(ACTION_PIP_TOGGLE),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        pipReceiverRegistered = true

        setContentView(playerPage.view)
        ViewCompat.requestApplyInsets(playerPage.view)

        activeInstance = this
        CarLink.registerPhonePlayer(phoneHandle)
        CarLink.addListener(carStateListener)
        app.settings.registerListener(prefListener)

        playerPage.start(initialRequest)
        updateKeepScreenOn()
        updatePipParams()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val req = PlayRequest.fromJson(intent.getStringExtra(EXTRA_PLAY_REQUEST)) ?: return
        initialRequest = req
        if (!tornDown && ::playerPage.isInitialized) {
            playerPage.start(req)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveBars()
        if (!tornDown && ::playerPage.isInitialized) {
            playerPage.setSwitchTargetVisible(CarLink.isCarConnected)
            if (showOverlayOnResume) {
                showOverlayOnResume = false
                playerPage.showOverlayTemporarily()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveBars()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            !tornDown &&
            !touchLocked &&
            !isInPictureInPictureMode &&
            ::player.isInitialized &&
            player.isPlaying
        ) {
            enterPipNow()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (tornDown || !::playerPage.isInitialized) return
        playerPage.setPipMode(isInPictureInPictureMode)
        if (isInPictureInPictureMode) {
            ui.removeCallbacks(hideUnlockBtn)
            ui.removeCallbacks(hideGestureHud)
            if (::unlockBtn.isInitialized) unlockBtn.visibility = View.GONE
            if (::gestureHudTv.isInitialized) gestureHudTv.visibility = View.GONE
        } else {
            applyImmersiveBars()
        }
    }

    override fun onStop() {
        if (!tornDown && !isChangingConfigurations && ::playerPage.isInitialized) {
            playerPage.saveProgressNow()
            if (!isInPictureInPictureMode && player.isPlaying) {
                player.pause()
                showOverlayOnResume = true
            }
        }
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (touchLocked) {
            showUnlockTemporarily()
            return
        }
        if (!tornDown && ::playerPage.isInitialized) {
            playerPage.handleBack()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun setTouchLocked(locked: Boolean) {
        touchLocked = locked
        if (locked) {
            if (::playerPage.isInitialized) {
                playerPage.overlay.visibility = View.GONE
                playerPage.showStatusToast("Screen locked · tap to unlock")
            }
            showUnlockTemporarily()
        } else {
            ui.removeCallbacks(hideUnlockBtn)
            if (::unlockBtn.isInitialized) unlockBtn.visibility = View.GONE
            if (::playerPage.isInitialized) playerPage.showOverlayTemporarily()
        }
        updatePipParams()
    }

    private fun showUnlockTemporarily() {
        if (!::unlockBtn.isInitialized) return
        unlockBtn.visibility = View.VISIBLE
        ui.removeCallbacks(hideUnlockBtn)
        ui.postDelayed(hideUnlockBtn, 3200L)
    }

    private fun showGestureHud(text: String) {
        if (!::gestureHudTv.isInitialized) return
        gestureHudTv.text = text
        gestureHudTv.visibility = View.VISIBLE
        ui.removeCallbacks(hideGestureHud)
        ui.postDelayed(hideGestureHud, 1200L)
    }

    private fun currentScreenBrightness(): Float {
        val attr = window.attributes.screenBrightness
        if (attr in 0f..1f) return attr
        val sys = runCatching {
            AndroidSettings.System.getInt(contentResolver, AndroidSettings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        return (sys / 255f).coerceIn(0.05f, 1.0f)
    }

    private fun supportsPip(): Boolean =
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun buildPipParams(): PictureInPictureParams {
        val playing = ::player.isInitialized && player.isPlaying
        val icon = Icon.createWithResource(this, if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        val label = if (playing) "Pause" else "Play"
        val intent = Intent(ACTION_PIP_TOGGLE).setPackage(packageName)
        val pi = PendingIntent.getBroadcast(
            this,
            101,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val action = RemoteAction(icon, label, label, pi)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(listOf(action))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(playing && !touchLocked)
        }
        return builder.build()
    }

    private fun updatePipParams() {
        if (tornDown || !supportsPip()) return
        runCatching { setPictureInPictureParams(buildPipParams()) }
    }

    private fun enterPipNow() {
        if (tornDown || isInPictureInPictureMode) return
        if (!supportsPip()) {
            if (::playerPage.isInitialized) {
                playerPage.showStatusToast("Picture-in-Picture unavailable on this device")
            }
            return
        }
        if (::playerPage.isInitialized) {
            playerPage.setPipMode(true)
        }
        runCatching { enterPictureInPictureMode(buildPipParams()) }
    }

    private fun applyImmersiveBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun updateKeepScreenOn() {
        if (tornDown || !::player.isInitialized) return
        val keepOn = player.isPlaying || (player.playbackState == Player.STATE_BUFFERING && player.exoPlayer.playWhenReady)
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun handoffToCar() {
        if (tornDown) return
        val req = player.currentRequest ?: initialRequest
        val pos = player.positionMs
        playerPage.saveProgressNow()
        CarLink.setTargetOverride(PlaybackTarget.CAR)
        teardownPlayback(clearSession = false)
        CarLink.playInCar(this, req.copy(startPositionMs = pos))
        finish()
    }

    private fun finishCleanly() {
        teardownPlayback(clearSession = true)
        finish()
    }

    private fun teardownPlayback(clearSession: Boolean) {
        if (tornDown) return
        tornDown = true
        ui.removeCallbacksAndMessages(null)
        if (pipReceiverRegistered) {
            pipReceiverRegistered = false
            runCatching { unregisterReceiver(pipReceiver) }
        }
        CarLink.removeListener(carStateListener)
        CarLink.unregisterPhonePlayer(phoneHandle)
        if (::app.isInitialized) {
            app.settings.unregisterListener(prefListener)
        }
        if (::playerPage.isInitialized) {
            playerPage.stopAndSave()
            playerPage.release()
        }
        if (::sessionBridge.isInitialized) {
            if (clearSession) sessionBridge.clearPlayback()
            sessionBridge.release()
        }
        if (::player.isInitialized) {
            player.release()
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        teardownPlayback(clearSession = true)
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PLAY_REQUEST = "play_request_json"
        private const val ACTION_PIP_TOGGLE = "io.github.stremioauto.PIP_TOGGLE_PLAY"

        @Volatile
        internal var activeInstance: PhonePlayerActivity? = null

        fun start(context: Context, request: PlayRequest) {
            val intent = Intent(context, PhonePlayerActivity::class.java)
                .putExtra(EXTRA_PLAY_REQUEST, request.toJson())
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
