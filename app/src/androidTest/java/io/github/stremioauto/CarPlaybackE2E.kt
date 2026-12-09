package io.github.stremioauto

import android.graphics.Rect
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.view.View
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.data.VideoAspect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarPlaybackE2E {
    private lateinit var fake: FakeStremio
    private var harness: CarHarness? = null

    @Before
    fun setUp() {
        fake = FakeStremio()
        E2E.configureFake(fake)
    }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
        fake.close()
    }

    @Test
    fun browseAndPlayMovieWithOverlayDoubleTapPauseAndBack() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // Board -> Detail
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "detail watch button") {
            E2E.findByTag(h.host.rootView, "detail:watch") != null
        }
        h.shot("car-detail-800x480")

        // Detail -> Streams
        h.clickTag("detail:watch")
        E2E.waitUntil(desc = "streams loaded") {
            E2E.findByTag(h.host.rootView, "stream:0") != null
        }
        h.shot("car-streams-800x480")

        // Streams -> Player (Direct MP4 1080p, 362s)
        h.clickTag("stream:0")
        E2E.waitUntil(timeoutMs = 20_000L, desc = "player READY and advancing") {
            val p = h.host.player
            h.host.inPlayer && p != null && p.playbackState == Player.STATE_READY && p.positionMs > 300L
        }

        // Verify MediaSession metadata, PLAYING state, mediaPlayback foreground service, and Android 15 audio focus
        val controller = E2E.callOnMain { MediaController(E2E.targetCtx, CarLink.mediaSession(E2E.targetCtx).sessionToken) }
        E2E.waitUntil(desc = "MediaSession STATE_PLAYING with movie title and audio focus granted") {
            controller.playbackState?.state == PlaybackState.STATE_PLAYING &&
                controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == "Fake Movie 1" &&
                MediaService.isForeground &&
                h.host.player?.hasAudioFocus == true
        }

        // Verify tap at center shows player:overlay and frame is non-blank
        E2E.runOnMain { h.host.click(400f, 240f) }
        E2E.waitUntil(desc = "player overlay visible after center tap") {
            h.host.playerPage?.overlay?.visibility == View.VISIBLE
        }
        h.shot("car-player-overlay-800x480")

        // Tap empty overlay area -> hides overlay; then test split-screen corner tap & jitter-scroll tap
        E2E.runOnMain { h.host.click(120f, 240f) }
        E2E.waitUntil(desc = "player overlay hidden after blank-area tap") {
            h.host.playerPage?.overlay?.visibility == View.GONE
        }

        // Apply non-zero visibleArea inset and tap top-left margin -> deterministic reveal still shows overlay!
        E2E.runOnMain {
            h.host.setVisibleArea(Rect(40, 20, 760, 460))
            h.host.click(12f, 10f)
        }
        E2E.waitUntil(desc = "player overlay revealed on inset margin tap") {
            h.host.playerPage?.overlay?.visibility == View.VISIBLE
        }
        // Reset visible area and hide overlay to verify capacitive jitter-scroll tap
        E2E.runOnMain {
            h.host.setVisibleArea(Rect(0, 0, 800, 480))
            h.host.playerPage?.toggleOverlay()
        }
        E2E.waitUntil(desc = "overlay hidden before jitter test") {
            h.host.playerPage?.overlay?.visibility == View.GONE
        }
        E2E.runOnMain { h.host.scroll(3f, 2f) }
        E2E.waitUntil(desc = "player overlay revealed after tiny capacitive jitter scroll") {
            h.host.playerPage?.overlay?.visibility == View.VISIBLE
        }

        // Verify speed cycle button (1.0x -> 1.25x)
        h.clickTag("player:speed_btn")
        E2E.waitUntil(desc = "playback speed updated to 1.25x") {
            val spd = h.host.player?.exoPlayer?.playbackParameters?.speed ?: 1f
            kotlin.math.abs(spd - 1.25f) < 0.05f
        }
        // Reset speed back to 1.0x via player
        E2E.runOnMain { h.host.player?.setPlaybackSpeed(1.0f) }

        // Verify aspect cycle button (FIT -> ZOOM)
        h.clickTag("player:aspect_btn")
        E2E.waitUntil(desc = "aspect cycled to Fill (Crop)") {
            AppGraph.get(E2E.targetCtx).settings.aspect == VideoAspect.ZOOM
        }
        E2E.runOnMain { AppGraph.get(E2E.targetCtx).settings.aspect = VideoAspect.FIT }

        // Verify in-overlay Audio & Subtitles track picker opens and closes cleanly
        h.clickTag("player:tracks_btn")
        E2E.waitUntil(desc = "in-overlay track picker visible") {
            h.host.playerPage?.isTrackPickerVisible == true
        }
        h.shot("car-player-tracks-800x480")
        h.clickTag("player:tracks_close")
        E2E.waitUntil(desc = "in-overlay track picker closed") {
            h.host.playerPage?.isTrackPickerVisible == false
        }

        // Double-tap right half -> +10s seek
        val posBefore = E2E.callOnMain { h.host.player!!.positionMs }
        E2E.runOnMain { h.host.scale(600f, 240f, 2f) }
        E2E.waitUntil(desc = "position jumped forward ~10s") {
            h.host.player!!.positionMs >= posBefore + 7_000L
        }

        // Toggle pauses
        E2E.runOnMain { h.host.togglePlayPause() }
        E2E.waitUntil(desc = "player paused") { !h.host.isPlaying }
        assertFalse(E2E.callOnMain { h.host.isPlaying })

        // Back returns to Streams
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(desc = "returned to streams page") {
            !h.host.inPlayer && E2E.findByTag(h.host.rootView, "page:streams") != null
        }
        assertEquals("streams", E2E.callOnMain { h.host.navigator?.current?.pageId })
        assertTrue(E2E.callOnMain { !h.host.inPlayer })

        // Also play Addon B Mirror (sample.mp4, real bright video frames) to verify non-blank video frame without overlay
        E2E.runOnMain { h.host.scroll(0f, 600f) }
        h.clickTag("stream:6")
        E2E.waitUntil(timeoutMs = 15_000L, desc = "Addon B sample.mp4 ready") {
            val p = h.host.player
            h.host.inPlayer && p != null && (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED)
        }
        h.shot("car-player-800x480")
    }
}
