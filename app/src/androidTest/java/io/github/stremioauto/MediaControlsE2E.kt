package io.github.stremioauto

import android.media.session.MediaController
import android.media.session.PlaybackState
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaControlsE2E {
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
    fun mediaControllerControlsPlayPauseRewindForwardAndSkipToNext() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // Play long video as S1E1 of Fake Series so we have both long duration for ±10s AND a next episode (S1E2)
        val req = PlayRequest(
            metaId = FakeStremio.SERIES_ID,
            type = "series",
            videoId = "${FakeStremio.SERIES_ID}:1:1",
            name = "Fake Series",
            poster = fake.url("/img/200.png"),
            episodeLabel = "S1E1 · Pilot",
            streamJson = """{"url":"${fake.url("/media/long_1080p_lowbitrate.mp4")}","name":"Direct 1080p","behaviorHints":{"bingeGroup":"fake-1080"}}""",
            addonName = "Addon A",
            addonId = "fake.addon.a",
            seriesVideos = listOf(
                SeriesVideoRef("${FakeStremio.SERIES_ID}:1:1", "S1E1 · Pilot"),
                SeriesVideoRef("${FakeStremio.SERIES_ID}:1:2", "S1E2 · The Second Chapter"),
            ),
        )
        E2E.runOnMain { h.host.play(req) }

        val controller = E2E.callOnMain { MediaController(E2E.targetCtx, CarLink.mediaSession(E2E.targetCtx).sessionToken) }
        E2E.waitUntil(timeoutMs = 20_000L, desc = "STATE_PLAYING on MediaController") {
            h.host.player?.playbackState == Player.STATE_READY &&
                controller.playbackState?.state == PlaybackState.STATE_PLAYING
        }

        // 1. Pause via MediaController
        E2E.runOnMain { controller.transportControls.pause() }
        E2E.waitUntil(desc = "STATE_PAUSED") {
            !h.host.isPlaying && controller.playbackState?.state == PlaybackState.STATE_PAUSED
        }

        // 2. Play via MediaController
        E2E.runOnMain { controller.transportControls.play() }
        E2E.waitUntil(desc = "resumed STATE_PLAYING") {
            h.host.isPlaying && controller.playbackState?.state == PlaybackState.STATE_PLAYING
        }

        // 3. Custom +10s forward
        val posBefore = E2E.callOnMain { h.host.player!!.positionMs }
        E2E.runOnMain { controller.transportControls.sendCustomAction(CarLink.ACTION_FORWARD, null) }
        E2E.waitUntil(desc = "jumped forward ~10s") {
            h.host.player!!.positionMs >= posBefore + 7_000L
        }

        // 4. Custom -10s rewind
        val posAfterFwd = E2E.callOnMain { h.host.player!!.positionMs }
        E2E.runOnMain { controller.transportControls.sendCustomAction(CarLink.ACTION_REWIND, null) }
        E2E.waitUntil(desc = "jumped back ~10s") {
            h.host.player!!.positionMs <= posAfterFwd - 5_000L
        }

        E2E.runOnMain { h.host.playerPage?.showOverlayTemporarily() }
        h.shot("car-media-controls")

        // 5. skipToNext -> advances to S1E2
        E2E.runOnMain { controller.transportControls.skipToNext() }
        E2E.waitUntil(timeoutMs = 15_000L, desc = "skipped to S1E2") {
            h.host.currentPlayRequest()?.videoId == "${FakeStremio.SERIES_ID}:1:2"
        }
        assertEquals("${FakeStremio.SERIES_ID}:1:2", E2E.callOnMain { h.host.currentPlayRequest()?.videoId })
        assertTrue(E2E.callOnMain { h.host.inPlayer })
    }
}
