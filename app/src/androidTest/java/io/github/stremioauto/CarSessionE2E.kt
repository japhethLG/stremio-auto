package io.github.stremioauto

import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.car.app.AppManager
import androidx.car.app.HandshakeInfo
import androidx.car.app.ScreenManager
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.SearchTemplate
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.testing.ScreenController
import androidx.car.app.testing.TestAppManager
import androidx.car.app.testing.TestCarContext
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.car.CarScreen
import io.github.stremioauto.car.CarSearchScreen
import io.github.stremioauto.data.PlayRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarSessionE2E {
    private lateinit var fake: FakeStremio

    @Before
    fun setUp() {
        fake = FakeStremio()
        E2E.configureFake(fake)
    }

    @After
    fun tearDown() {
        CarLink.resetForTest()
        fake.close()
    }

    @Test
    fun carScreenNavigationTemplateSurfaceCallbackSearchAndPendingPlay() {
        val readerThread = HandlerThread("session-frame-reader").apply { start() }
        val readerHandler = Handler(readerThread.looper)
        val reader = ImageReader.newInstance(800, 480, PixelFormat.RGBA_8888, 5)
        var latestFrame: android.graphics.Bitmap? = null
        val frameLock = Any()
        var readerClosed = false
        reader.setOnImageAvailableListener({ r ->
            synchronized(frameLock) {
                if (readerClosed) return@setOnImageAvailableListener
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val bmp = E2E.imageToBitmap(img)
                    latestFrame?.recycle()
                    latestFrame = bmp
                } catch (_: IllegalStateException) {
                } finally {
                    runCatching { img.close() }
                }
            }
        }, readerHandler)

        val testCarContext = E2E.callOnMain {
            TestCarContext.createCarContext(E2E.targetCtx).apply {
                updateHandshakeInfo(HandshakeInfo("com.google.android.projection.gearhead", 5))
            }
        }
        val screen = E2E.callOnMain { CarScreen(testCarContext) }
        val controller = E2E.callOnMain { ScreenController(screen).apply { moveToState(androidx.lifecycle.Lifecycle.State.RESUMED) } }

        try {
            // 1. Verify NavigationTemplate with Back, Home, Search actions
            val tpl = E2E.callOnMain { screen.onGetTemplate() }
            assertTrue("Expected NavigationTemplate, got ${tpl.javaClass.simpleName}", tpl is NavigationTemplate)
            val nav = tpl as NavigationTemplate
            val actions = nav.actionStrip?.actions.orEmpty()
            assertEquals("Expected Back, Home, Search in idle ActionStrip", 3, actions.size)

            // 2. Verify SurfaceCallback registered via AppManager
            val testAppManager = E2E.callOnMain { testCarContext.getCarService(AppManager::class.java) as TestAppManager }
            val callback = E2E.callOnMain { testAppManager.surfaceCallback }
            assertNotNull("SurfaceCallback must be registered", callback)

            // Queue a pending PlayRequest BEFORE surface attaches -> should be consumed & played on attach
            val pendingReq = PlayRequest(
                metaId = FakeStremio.MOVIE_ID,
                type = "movie",
                videoId = FakeStremio.MOVIE_ID,
                name = "Fake Movie 1",
                poster = fake.url("/img/1.png"),
                streamJson = """{"url":"${fake.url("/media/sample.mp4")}","name":"Sample MP4"}""",
                addonName = "Addon A",
                addonId = "fake.addon.a",
            )
            CarLink.pending = pendingReq

            // 3. Feed SurfaceContainer from ImageReader -> renders and consumes pending request
            E2E.runOnMain {
                callback!!.onSurfaceAvailable(SurfaceContainer(reader.surface, 800, 480, 160))
            }

            E2E.waitUntil(timeoutMs = 20_000L, desc = "pending request consumed and playing") {
                val p = screen.host.player
                CarLink.pending == null &&
                    screen.host.inPlayer &&
                    p != null &&
                    (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED)
            }
            E2E.runOnMain { screen.host.playerPage?.showOverlayTemporarily() }

            E2E.waitUntil(timeoutMs = 8_000L, desc = "non-blank frame rendered via CarScreen SurfaceCallback", onMain = false) {
                E2E.runOnMain { screen.host.rootView?.invalidate() }
                synchronized(frameLock) {
                    val bmp = latestFrame ?: return@synchronized false
                    !bmp.isRecycled && runCatching { E2E.assertNotBlank(bmp, "car-session-player") }.isSuccess
                }
            }
            val shotBmp = synchronized(frameLock) { latestFrame!!.copy(android.graphics.Bitmap.Config.ARGB_8888, false) }
            E2E.assertNotBlank(shotBmp, "car-session-player")
            E2E.shot("car-session-player", shotBmp)
            shotBmp.recycle()

            // 4. Push SearchScreen and submit "fake" -> shows search results
            val searchScreen = E2E.callOnMain {
                val s = CarSearchScreen(testCarContext) { q -> screen.host.showSearch(q) }
                ScreenController(s).moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                s
            }
            val searchTpl = E2E.callOnMain { searchScreen.onGetTemplate() as SearchTemplate }
            E2E.runOnMain {
                searchTpl.searchCallbackDelegate.sendSearchSubmitted("fake", object : androidx.car.app.OnDoneCallback {})
            }

            E2E.waitUntil(desc = "search results page shown with Fake Movie 1") {
                !screen.host.inPlayer &&
                    E2E.findByTag(screen.host.rootView, "page:search") != null &&
                    E2E.findByTag(screen.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
            }
        } finally {
            E2E.runOnMain {
                controller.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED)
                screen.host.release()
            }
            synchronized(frameLock) {
                readerClosed = true
                reader.setOnImageAvailableListener(null, null)
                runCatching { reader.close() }
                latestFrame?.recycle()
                latestFrame = null
            }
            readerThread.quitSafely()
            runCatching { readerThread.join(1000) }
        }
    }
}
