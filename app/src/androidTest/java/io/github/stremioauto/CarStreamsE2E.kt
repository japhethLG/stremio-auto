package io.github.stremioauto

import android.view.View
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarStreamsE2E {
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
    fun addonGroupingProxyHeadersTorrentAndDeadServerError() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // A movie's streams sit on its detail page, as in Stremio.
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "grouped addon A and B headers") {
            E2E.findByTag(h.host.rootView, "addon_header:fake.addon.a") != null &&
                E2E.findByTag(h.host.rootView, "stream:1") != null
        }

        // Scroll down to verify Addon B header is present in the list
        E2E.runOnMain { h.host.scroll(0f, 600f) }
        E2E.waitUntil(desc = "Addon B header visible") {
            E2E.findByTag(h.host.rootView, "addon_header:fake.addon.b") != null
        }
        // Scroll back to find Proxy Header Stream (stream:4)
        E2E.runOnMain { h.host.scroll(0f, -2000f) }
        h.scrollToTag("stream:4")

        // 1. Proxy Header Stream (requires X-Test: 1)
        fake.clearRequests()
        h.clickTag("stream:4")
        E2E.waitUntil(timeoutMs = 15_000L, desc = "proxy header stream plays") {
            val p = h.host.player ?: return@waitUntil false
            (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) && p.lastError == null
        }
        val proxyReq = fake.requests.firstOrNull { it.path.startsWith("/media/proxy/sample.mp4") }
        assertNotNull("Expected request to /media/proxy/sample.mp4", proxyReq)
        assertTrue("Expected header X-Test: 1, got ${proxyReq!!.headers}", proxyReq.headers["X-Test"] == "1")
        assertNull(E2E.callOnMain { h.host.player!!.lastError })

        // Back to Streams
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(desc = "back to streams") { !h.host.inPlayer }

        // 2. Torrent stream -> hits /server/<hash>/0 and plays
        h.scrollToTag("stream:5")
        h.shot("car-streams-torrent")
        fake.clearRequests()
        h.clickTag("stream:5")
        E2E.waitUntil(timeoutMs = 15_000L, desc = "torrent stream plays via streaming server") {
            val p = h.host.player ?: return@waitUntil false
            (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) && p.lastError == null
        }
        assertTrue(
            "Expected request to /server/${FakeStremio.TORRENT_HASH}/0",
            fake.requests.any { it.path.startsWith("/server/${FakeStremio.TORRENT_HASH}/0") },
        )

        // 3. Dead streaming server -> greyed-out tag + error panel with "Choose another stream"
        E2E.runOnMain {
            h.host.back() // player -> detail
            h.host.back() // detail -> home
            AppGraph.get(E2E.targetCtx).settings.testServerUrlOverride = "http://127.0.0.1:1"
        }
        E2E.waitUntil(desc = "back on home") { E2E.findByTag(h.host.rootView, "page:home")?.isShown == true }
        // Not the Continue Watching copy (that resumes playback): the catalog row's poster opens the detail page.
        h.clickTagIn("row:fake.addon.a:movie:top", "poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "streams reloaded") { E2E.findByTag(h.host.rootView, "stream:0") != null }
        h.scrollToTag("stream:5")
        E2E.waitUntil(desc = "greyed torrent row visible") {
            val row = E2E.findByTag(h.host.rootView, "stream:5")
            val badge = E2E.findByTag(h.host.rootView, "torrent_badge:5")
            row != null && badge != null && row.alpha < 0.8f
        }
        h.clickTag("stream:5")
        E2E.waitUntil(timeoutMs = 15_000L, desc = "error panel visible on dead streaming server") {
            h.host.playerPage?.errorPanel?.visibility == View.VISIBLE &&
                E2E.findByTag(h.host.rootView, "player:choose_stream") != null
        }
        h.shot("car-streams-error")

        // Tap "Choose another stream" -> returns to the detail page's stream list
        h.clickTag("player:choose_stream")
        E2E.waitUntil(desc = "returned to streams from error panel") {
            !h.host.inPlayer && E2E.findByTag(h.host.rootView, "page:detail")?.isShown == true
        }
    }
}
