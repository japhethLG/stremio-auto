package io.github.stremioauto

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.WindowManager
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

    private val carStateListener: () -> Unit = {
        if (!tornDown && ::playerPage.isInitialized) {
            playerPage.setSwitchTargetVisible(CarLink.isCarConnected)
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            Settings.KEY_ASPECT, Settings.KEY_SUBTITLE_SIZE -> ui.post {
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
            onStateForTemplatesChanged = { updateKeepScreenOn() },
            onChooseStreams = {
                CarLink.pendingOpenDetail = player.currentRequest ?: initialRequest
                finishCleanly()
            },
            onSwitchTarget = { handoffToCar() },
            switchTargetIconRes = R.drawable.ic_directions_car,
            switchTargetLabel = getString(R.string.switch_to_auto),
        )
        playerPage.overlay.setOnClickListener { playerPage.toggleOverlay() }
        playerPage.setSwitchTargetVisible(CarLink.isCarConnected)

        ViewCompat.setOnApplyWindowInsetsListener(playerPage.view) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            playerPage.applySystemBarInsets(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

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
        playerPage.tapCatcher.setOnTouchListener { _, ev ->
            gestureDetector.onTouchEvent(ev)
            true
        }

        setContentView(playerPage.view)
        ViewCompat.requestApplyInsets(playerPage.view)

        activeInstance = this
        CarLink.registerPhonePlayer(phoneHandle)
        CarLink.addListener(carStateListener)
        app.settings.registerListener(prefListener)

        playerPage.start(initialRequest)
        updateKeepScreenOn()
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

    override fun onStop() {
        if (!tornDown && !isChangingConfigurations && ::playerPage.isInitialized) {
            playerPage.saveProgressNow()
            if (player.isPlaying) {
                player.pause()
                showOverlayOnResume = true
            }
        }
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!tornDown && ::playerPage.isInitialized) {
            playerPage.handleBack()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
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
