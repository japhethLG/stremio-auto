package io.github.stremioauto

import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResumeE2E {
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
    fun savesProgressShowsContinueWatchingAndResumesPlayback() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // Open movie and play Direct MP4 1080p
        // From the catalog row, not Continue Watching: an earlier test may have left progress behind
        h.clickTagIn("row:fake.addon.a:movie:top", "poster:${FakeStremio.MOVIE_ID}")
        h.scrollToTag("stream:0")
        h.clickTag("stream:0")
        E2E.waitUntil(timeoutMs = 20_000L, desc = "movie playing") {
            val p = h.host.player
            h.host.inPlayer && p != null && p.playbackState == Player.STATE_READY
        }

        // Seek to 5 s, wait until position >= 4.5 s, pause, go back and home
        E2E.runOnMain { h.host.player!!.seekTo(5_000L) }
        E2E.waitUntil(desc = "seeked to >= 4.5 s") {
            h.host.player!!.positionMs >= 4_500L
        }
        E2E.runOnMain {
            h.host.player!!.pause()
            h.host.back()
            h.host.home()
        }

        // A Continue Watching row heads Home and shows the movie
        E2E.waitUntil(desc = "movie poster in the Continue Watching row") {
            val row = E2E.findByTag(h.host.rootView, "row:continue")
            row != null && E2E.findByTag(row, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        h.shot("car-resume-cw")

        // Tap the movie in Continue Watching -> resumes at >= 4 s
        E2E.runOnMain {
            val row = E2E.findByTag(h.host.rootView, "row:continue")!!
            val (x, y) = E2E.centerOf(h.host.rootView!!, E2E.findByTag(row, "poster:${FakeStremio.MOVIE_ID}")!!)
            h.host.click(x, y)
        }
        E2E.waitUntil(timeoutMs = 20_000L, desc = "resumed playback at >= 4 s") {
            val p = h.host.player
            h.host.inPlayer && p != null && p.playbackState == Player.STATE_READY && p.positionMs >= 4_000L
        }
        val resumedPos = E2E.callOnMain { h.host.player!!.positionMs }
        assertTrue("Expected resumed position >= 4000ms, was $resumedPos", resumedPos >= 4_000L)
    }
}
