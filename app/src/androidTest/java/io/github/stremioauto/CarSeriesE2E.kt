package io.github.stremioauto

import android.view.View
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarSeriesE2E {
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
    fun seriesSeasonPillsAutoplayNextAndAutoplayOff() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // The series sits in Home's "Popular Series" row
        h.clickTag("poster:${FakeStremio.SERIES_ID}")

        // Verify Season chips (Season 1, Season 2, Specials) and S1 episodes
        E2E.waitUntil(desc = "series seasons and episodes visible") {
            E2E.findByTag(h.host.rootView, "season:1") != null &&
                E2E.findByTag(h.host.rootView, "season:2") != null &&
                E2E.findByTag(h.host.rootView, "season:0") != null &&
                E2E.findByTag(h.host.rootView, "episode:${FakeStremio.SERIES_ID}:1:1") != null
        }
        h.shot("car-series-detail")

        // Scroll down to S1E3 and tap it
        h.scrollToTag("episode:${FakeStremio.SERIES_ID}:1:3")
        h.clickTag("episode:${FakeStremio.SERIES_ID}:1:3")

        // Pick Addon A S1E3 1080p (bingeGroup = fake-1080)
        h.clickTag("stream:0")

        // sample.mp4 is ~1s long, so it finishes and shows countdown for S2E1
        E2E.waitUntil(timeoutMs = 15_000L, desc = "next episode countdown visible") {
            h.host.playerPage?.countdownPanel?.visibility == View.VISIBLE &&
                E2E.findTextContains(h.host.rootView, "S2E1") != null
        }
        h.shot("car-series-countdown")

        // Wait for 5s countdown to auto-advance to S2E1 using the same bingeGroup addon (Addon A)
        E2E.waitUntil(timeoutMs = 12_000L, desc = "autoplayed S2E1 from Addon A") {
            val req = h.host.currentPlayRequest()
            req != null && req.videoId == "${FakeStremio.SERIES_ID}:2:1" && req.addonId == "fake.addon.a"
        }

        // Now turn autoplay OFF, exit back to Detail, play S1E1 to end -> returns to Detail
        E2E.runOnMain {
            AppGraph.get(E2E.targetCtx).settings.autoplayNext = false
            h.host.back() // exits player -> Streams
            h.host.back() // exits Streams -> Detail
        }
        E2E.waitUntil(desc = "back on series detail") {
            E2E.findByTag(h.host.rootView, "page:detail") != null
        }
        h.scrollToTag("episode:${FakeStremio.SERIES_ID}:1:1", stepPx = -120f)
        h.clickTag("episode:${FakeStremio.SERIES_ID}:1:1")
        h.clickTag("stream:0")

        // Wait for S1E1 to start and finish -> since autoplayNext=false, returns directly to Detail
        E2E.waitUntil(timeoutMs = 15_000L, desc = "returned to Detail after episode ended with autoplay off") {
            !h.host.inPlayer && h.host.navigator?.current?.pageId == "detail"
        }
        assertEquals("detail", E2E.callOnMain { h.host.navigator?.current?.pageId })
        assertTrue(E2E.callOnMain { !h.host.inPlayer })
    }
}
