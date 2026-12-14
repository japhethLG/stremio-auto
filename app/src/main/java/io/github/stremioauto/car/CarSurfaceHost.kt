package io.github.stremioauto.car

import android.app.Presentation
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.github.stremioauto.AppGraph
import io.github.stremioauto.CarLink
import io.github.stremioauto.MediaService
import io.github.stremioauto.R
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.Settings
import io.github.stremioauto.player.CarPlayer
import io.github.stremioauto.player.Gestures
import io.github.stremioauto.player.SessionBridge
import io.github.stremioauto.server.BuiltInServerController
import io.github.stremioauto.ui.BrowseTab
import io.github.stremioauto.ui.Navigator
import io.github.stremioauto.ui.UiConfig
import io.github.stremioauto.ui.UiModeKind
import io.github.stremioauto.ui.dp
import kotlin.math.hypot

/**
 * Owns the Android Auto VirtualDisplay + Presentation + View hierarchy + CarPlayer.
 * Accepts a plain Context (no CarContext required) so instrumented E2E tests can attach
 * an ImageReader surface directly to verify rendering, touch input, and ExoPlayer playback.
 */
class CarSurfaceHost(
    context: Context,
    private val onInvalidateTemplate: () -> Unit = {},
    private val onRequestSearch: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val app = AppGraph.get(appContext)
    private val ui = Handler(Looper.getMainLooper())

    private var display: VirtualDisplay? = null
    private var displaySize: List<Int>? = null
    private var presentation: Presentation? = null

    var rootView: FrameLayout? = null
        private set
    private var browseContainer: FrameLayout? = null
    private var browseShell: View? = null
    private var rail: CarRail? = null
    var navigator: Navigator? = null
        private set
    var player: CarPlayer? = null
        private set
    var playerPage: PlayerPage? = null
        private set
    private var sessionBridge: SessionBridge? = null

    private var visibleArea: List<Int>? = null
    private var stableArea: List<Int>? = null
    private var released = false
    private var detachedRequest: PlayRequest? = null
    private var backgroundAudioOnly = false

    private val releaseDetachedDisplay = Runnable {
        if (released || display?.surface != null) return@Runnable
        if (backgroundAudioOnly && player?.isPlaying == true) {
            // Keep audio playing without holding a 60Hz FLAG_NEVER_BLANK VirtualDisplay + Presentation
            teardownPresentationOnly()
        } else {
            val activeReq = currentPlayRequest()
            if (activeReq != null) {
                val pos = player?.positionMs ?: activeReq.startPositionMs
                detachedRequest = activeReq.copy(startPositionMs = pos)
            }
            val torrentHash = player?.currentTorrentInfo()?.first
            MediaService.stopPlaybackForeground(appContext)
            if (torrentHash != null && app.settings.testServerUrlOverride == null) {
                BuiltInServerController.onPlaybackStopped(torrentHash)
            }
            teardownPresentationOnly()
        }
    }

    // Drag-to-seek state in player (adapted from yt-auto)
    private var dragSeeking = false
    private var dragStartMs = 0L
    private var dragFingerX = 0f
    private var dragTargetMs = 0L
    private val endDrag = Runnable {
        if (dragSeeking) {
            dragSeeking = false
            player?.seekTo(dragTargetMs)
            playerPage?.hideDragPreview()
        }
    }

    // Capacitive touchscreen jitter-tap detector: tiny scroll bursts (< 28px) that don't
    // trigger drag-seek are treated as a tap so the player overlay reliably appears.
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private var scrollGestureActive = false
    private val endScrollGesture = Runnable {
        val wasActive = scrollGestureActive
        val totalDist = hypot(scrollAccumX.toDouble(), scrollAccumY.toDouble())
        scrollGestureActive = false
        scrollAccumX = 0f
        scrollAccumY = 0f
        if (wasActive && inPlayer && !dragSeeking && totalDist < JITTER_TAP_MAX_PX) {
            val pp = playerPage ?: return@Runnable
            if (pp.errorPanel.visibility != View.VISIBLE &&
                !pp.isCountdownVisible &&
                !pp.isTrackPickerVisible &&
                !pp.isAudioOnlyDriveModeVisible
            ) {
                if (pp.overlay.visibility != View.VISIBLE) {
                    pp.showOverlayTemporarily()
                } else {
                    pp.toggleOverlay()
                }
            }
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            Settings.KEY_ASPECT,
            Settings.KEY_SUBTITLE_SIZE,
            Settings.KEY_SUBTITLE_COLOR,
            Settings.KEY_SUBTITLE_BG,
            Settings.KEY_SUBTITLE_EDGE,
            -> ui.post { playerPage?.applyVisualSettings() }
            Settings.KEY_AUDIO_LANG, Settings.KEY_SUBTITLE_LANG -> ui.post { player?.applyLanguagePreferences() }
            Settings.KEY_LIMIT_CAR_720P -> ui.post { player?.applyVideoCap() }
        }
    }

    val isAttached: Boolean get() = display != null && presentation != null
    val inPlayer: Boolean get() = playerPage?.view?.visibility == View.VISIBLE
    val isPlaying: Boolean get() = inPlayer && (player?.isPlaying == true)
    val hasNextEpisode: Boolean get() = inPlayer && (playerPage?.hasNextEpisode == true)

    fun currentPlayRequest(): PlayRequest? = if (inPlayer) player?.currentRequest else null

    fun attach(surface: Surface, width: Int, height: Int, dpi: Int) {
        if (released || width <= 0 || height <= 0 || dpi <= 0) return
        ui.removeCallbacks(releaseDetachedDisplay)
        CarLink.onCarHostAttached(this)
        val wasBgAudio = backgroundAudioOnly
        backgroundAudioOnly = false

        val size = listOf(width, height, dpi)
        if (display != null && size == displaySize && presentation != null) {
            display?.surface = surface
            player?.setCarDisplaySize(width, height)
            player?.setVideoDecodingEnabled(player?.isAudioOnlyMode != true)
            if (player?.isAudioOnlyMode != true) {
                playerPage?.attachPlayerView()
            }
            if (wasBgAudio && player?.isPlaying == true) {
                player?.currentRequest?.let { playerPage?.reattachActivePlayback(it) }
            }
            consumeQueuedPlayback()
            return
        }

        val liveBgRequest = if (player?.isPlaying == true) player?.currentRequest else null
        val activeRequest = if (liveBgRequest == null) {
            currentPlayRequest()?.let { req ->
                val pos = player?.positionMs ?: req.startPositionMs
                req.copy(startPositionMs = pos)
            }
        } else {
            null
        }
        val restoredDetached = detachedRequest
        detachedRequest = null
        teardownPresentationOnly()

        val dm = appContext.getSystemService(DisplayManager::class.java)
        val vd = dm.createVirtualDisplay("stremio-auto", width, height, dpi, surface, 0) ?: return
        display = vd
        displaySize = size

        if (player == null) {
            val p = CarPlayer(appContext, app.settings, downloads = app.downloads)
            player = p
            sessionBridge = SessionBridge(
                context = appContext,
                player = p,
                onNextEpisode = { playerPage?.playNextEpisodeNow() },
                onPreviousAction = { p.seekTo(0L) },
                onSearchQuery = { q -> showSearch(q) },
                onPlayRequest = { req -> play(req) },
            )
            app.settings.registerListener(prefListener)
        }
        player?.setCarDisplaySize(width, height)
        player?.setVideoDecodingEnabled(player?.isAudioOnlyMode != true)

        val pres = Presentation(appContext, vd.display, R.style.Theme_StremioAuto_Car)
        val pCtx = pres.context
        val root = FrameLayout(pCtx).apply { tag = "car:root" }
        val browse = FrameLayout(pCtx).apply { tag = "car:browse" }
        val carRail = CarRail(pCtx, onSearch = { onRequestSearch() }, onTab = { tab -> navigator?.openTab(tab) })
        val shell = LinearLayout(pCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(carRail.view, LinearLayout.LayoutParams(pCtx.dp(84), LinearLayout.LayoutParams.MATCH_PARENT))
            addView(browse, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }

        val uiConfig = UiConfig(
            kind = UiModeKind.CAR,
            onStream = { req -> play(req) },
            onStackChanged = {
                updateRail()
                onInvalidateTemplate()
            },
        )
        rail = carRail
        val nav = Navigator(pCtx, browse, uiConfig, app)
        navigator = nav
        nav.openTab(BrowseTab.HOME)

        val pp = PlayerPage(
            ctx = pCtx,
            app = app,
            player = player!!,
            onPlayStarted = { req -> sessionBridge?.publishRequest(req) },
            onExitToStreams = { exitPlayer(popToDetail = false) },
            onExitToDetail = { exitPlayer(popToDetail = true) },
            onStateForTemplatesChanged = { onInvalidateTemplate() },
        )
        pp.view.visibility = View.GONE
        pp.overlay.setOnClickListener { pp.toggleOverlay() }

        root.addView(shell, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(pp.view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        rootView = root
        browseContainer = browse
        browseShell = shell
        updateRail()
        playerPage = pp
        presentation = pres

        fitToArea()
        pres.setContentView(root)
        pres.show()

        if (liveBgRequest != null) {
            browseShell?.visibility = View.GONE
            pp.view.visibility = View.VISIBLE
            pp.reattachActivePlayback(liveBgRequest)
        } else if (activeRequest != null) {
            play(activeRequest)
        } else if (restoredDetached != null) {
            play(restoredDetached)
        } else {
            consumeQueuedPlayback()
        }
        onInvalidateTemplate()
    }

    private fun consumeQueuedPlayback() {
        val queued = CarLink.consumePending()
        if (queued != null) {
            play(queued)
            return
        }
        val recon = CarLink.reconnectRequest
        if (recon != null && app.settings.resumeOnReconnect) {
            CarLink.reconnectRequest = null
            play(recon)
        }
    }

    fun detachSurface() {
        display?.surface = null
        playerPage?.saveProgressNow()
        ui.removeCallbacks(releaseDetachedDisplay)
        if (app.settings.keepPlayingInBackground && isPlaying) {
            backgroundAudioOnly = true
            playerPage?.detachPlayerView()
            player?.setVideoDecodingEnabled(false)
            ui.postDelayed(releaseDetachedDisplay, DETACH_GRACE_MS)
        } else {
            backgroundAudioOnly = false
            player?.pause()
            if (app.settings.testServerUrlOverride == null) {
                player?.currentTorrentInfo()?.first?.let { BuiltInServerController.onPlaybackPaused(it) }
            }
            ui.postDelayed(releaseDetachedDisplay, DETACH_GRACE_MS)
        }
    }

    fun play(request: PlayRequest) {
        val pp = playerPage ?: return
        CarLink.stopPhonePlayback(clearSession = false)
        browseShell?.visibility = View.GONE
        pp.view.visibility = View.VISIBLE
        pp.start(request)
        onInvalidateTemplate()
    }

    fun handoffToPhone(): Pair<PlayRequest, Long>? {
        val req = currentPlayRequest() ?: return null
        val pos = player?.positionMs ?: req.startPositionMs
        playerPage?.stopAndSave()
        exitPlayer(popToDetail = false, clearSession = false)
        return req to pos
    }

    fun reattachSessionCallback() {
        sessionBridge?.activate()
    }

    private fun exitPlayer(popToDetail: Boolean, clearSession: Boolean = true) {
        val pp = playerPage ?: return
        pp.view.visibility = View.GONE
        browseShell?.visibility = View.VISIBLE
        if (clearSession) {
            sessionBridge?.clearPlayback()
        }
        if (popToDetail && navigator?.current?.pageId == "streams") {
            navigator?.pop()
        } else {
            navigator?.current?.onShown()
        }
        onInvalidateTemplate()
    }

    fun back() {
        if (inPlayer) {
            playerPage?.handleBack()
            return
        }
        navigator?.pop()
    }

    fun home() {
        if (inPlayer) {
            playerPage?.stopAndSave()
            exitPlayer(popToDetail = false)
        }
        navigator?.openTab(BrowseTab.HOME)
    }

    /** The rail shows on section roots (Home, Discover, Library, search) and hides on detail pages. */
    private fun updateRail() {
        val r = rail ?: return
        val nav = navigator ?: return
        val cur = nav.current
        val show = nav.depth <= 1 || cur?.pageId == "search"
        r.view.visibility = if (show) View.VISIBLE else View.GONE
        r.select(nav.currentTab)
    }

    fun showSearch(query: String) {
        if (inPlayer) {
            playerPage?.stopAndSave()
            exitPlayer(popToDetail = false)
        }
        navigator?.openSearch(query)
    }

    fun togglePlayPause() {
        if (inPlayer) player?.toggle()
    }

    fun nextEpisode() {
        if (inPlayer) playerPage?.playNextEpisodeNow()
    }

    fun setVisibleArea(rect: Rect) {
        visibleArea = listOf(rect.left, rect.top, rect.right, rect.bottom)
        fitToArea()
    }

    fun setStableArea(rect: Rect) {
        stableArea = listOf(rect.left, rect.top, rect.right, rect.bottom)
        fitToArea()
    }

    private fun fitToArea() {
        val root = rootView ?: return
        val size = displaySize ?: return
        val (l, t, r, b) = SurfaceRules.contentBounds(size[0], size[1], visibleArea)
        for (i in 0 until root.childCount) {
            root.getChildAt(i).layoutParams = FrameLayout.LayoutParams(r - l, b - t).apply {
                leftMargin = l
                topMargin = t
            }
        }
    }

    private fun resetScrollJitter() {
        ui.removeCallbacks(endScrollGesture)
        scrollGestureActive = false
        scrollAccumX = 0f
        scrollAccumY = 0f
    }

    fun click(x: Float, y: Float) {
        resetScrollJitter()
        val root = rootView ?: return
        if (inPlayer) {
            val pp = playerPage ?: return
            if (pp.isCountdownVisible) {
                pp.playPendingNextNow()
                return
            }
            if (pp.errorPanel.visibility != View.VISIBLE &&
                !pp.isTrackPickerVisible &&
                !pp.isAudioOnlyDriveModeVisible
            ) {
                if (pp.isSkipIntroHit(root, x, y)) {
                    pp.performSkipIntroClick()
                    return
                }
                // Deterministic reveal: whenever the overlay is hidden, ANY tap on the player
                // screen immediately reveals it without relying on synthetic view hit-testing.
                if (pp.overlay.visibility != View.VISIBLE) {
                    pp.showOverlayTemporarily()
                    return
                }
                val barRect = pp.seekBarBoundsInRoot(root)
                val seekMs = Gestures.barTapMs(x, y, barRect, player?.durationMs ?: 0L)
                if (seekMs != null) {
                    player?.seekTo(seekMs)
                    pp.showOverlayTemporarily()
                    return
                }
            }
        }
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val up = MotionEvent.obtain(now, now + 15L, MotionEvent.ACTION_UP, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        root.dispatchTouchEvent(down)
        root.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    fun scroll(distanceX: Float, distanceY: Float) {
        if (inPlayer) {
            val p = player ?: return
            val pp = playerPage ?: return
            if (pp.errorPanel.visibility == View.VISIBLE || pp.isCountdownVisible || pp.isAudioOnlyDriveModeVisible) return
            if (pp.isTrackPickerVisible) {
                resetScrollJitter()
                pp.scrollTrackPicker(distanceY.toInt())
                return
            }
            ui.removeCallbacks(endDrag)
            if (!dragSeeking) {
                scrollAccumX += distanceX
                scrollAccumY += distanceY
                scrollGestureActive = true
                if (kotlin.math.abs(scrollAccumX) >= DRAG_SEEK_START_PX &&
                    Gestures.dragSeeks(true, p.durationMs, -scrollAccumX, scrollAccumY)
                ) {
                    val initialDx = -scrollAccumX
                    resetScrollJitter()
                    dragSeeking = true
                    dragStartMs = p.positionMs
                    dragFingerX = initialDx + distanceX
                } else {
                    ui.removeCallbacks(endScrollGesture)
                    ui.postDelayed(endScrollGesture, JITTER_TAP_SETTLE_MS)
                    return
                }
            }
            if (dragSeeking) {
                val size = displaySize ?: return
                val (l, _, r) = SurfaceRules.contentBounds(size[0], size[1], visibleArea)
                val width = (r - l).toFloat().coerceAtLeast(1f)
                dragFingerX -= distanceX
                dragTargetMs = Gestures.dragTargetMs(dragStartMs, dragFingerX, width, p.durationMs)
                pp.showDragPreview(dragTargetMs, p.durationMs, dragStartMs)
                ui.postDelayed(endDrag, 300L)
            }
            return
        }
        navigator?.current?.scrollBy(distanceX.toInt(), distanceY.toInt())
    }

    fun scale(focusX: Float, focusY: Float, scaleFactor: Float) {
        resetScrollJitter()
        if (!inPlayer) return
        val size = displaySize ?: return
        val (l, t, r, b) = SurfaceRules.contentBounds(size[0], size[1], visibleArea)
        val rect = listOf(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat())
        val skip = Gestures.doubleTapSkip(true, scaleFactor, focusX, focusY, rect)
        if (skip != 0) {
            playerPage?.seekAndShowSkip(skip)
        }
    }

    private fun teardownPresentationOnly() {
        ui.removeCallbacks(endDrag)
        resetScrollJitter()
        dragSeeking = false
        playerPage?.release()
        playerPage = null
        navigator?.releaseAll()
        navigator = null
        presentation?.dismiss()
        presentation = null
        display?.release()
        display = null
        displaySize = null
        rootView = null
        browseContainer = null
        browseShell = null
        rail = null
    }

    fun release() {
        if (released) return
        released = true
        val savedPos = player?.positionMs ?: 0L
        playerPage?.saveProgressNow()
        teardownPresentationOnly()
        ui.removeCallbacksAndMessages(null)
        app.settings.unregisterListener(prefListener)
        sessionBridge?.release()
        sessionBridge = null
        player?.release()
        player = null
        CarLink.onCarHostReleased(this, savedPos)
    }

    companion object {
        private const val DRAG_SEEK_START_PX = 24f
        private const val JITTER_TAP_MAX_PX = 28.0
        private const val JITTER_TAP_SETTLE_MS = 160L
        private const val DETACH_GRACE_MS = 10_000L
    }
}
