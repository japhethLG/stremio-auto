package io.github.stremioauto

import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarBoardE2E {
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
    fun boardRendersScrollsPagesAndAdaptsToWidescreen() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // Wait for fake catalog chips and posters
        E2E.waitUntil(desc = "catalog chips and posters") {
            E2E.findByTag(h.host.rootView, "chip:fake.addon.a:movie:top") != null &&
                E2E.findByTag(h.host.rootView, "chip:fake.addon.a:series:top") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }

        h.shot("car-board-800x480")

        // Vertical scroll moves the grid
        val grid = E2E.callOnMain { E2E.findByTag(h.host.rootView, "board:grid") as RecyclerView }
        val gm = grid.layoutManager as GridLayoutManager
        val firstBefore = E2E.callOnMain { gm.findFirstVisibleItemPosition() }
        E2E.runOnMain { h.host.scroll(0f, 500f) }
        E2E.waitUntil(desc = "grid scrolled down") {
            gm.findFirstVisibleItemPosition() > firstBefore
        }

        // Scroll further to trigger paging beyond 20 items
        repeat(8) {
            E2E.runOnMain { h.host.scroll(0f, 600f) }
            Thread.sleep(150)
        }
        E2E.waitUntil(desc = "paged beyond 20 items") {
            (grid.adapter?.itemCount ?: 0) > 20
        }

        // Horizontal scroll moves the chips strip
        val chips = E2E.callOnMain { E2E.findByTag(h.host.rootView, "board:chips") as RecyclerView }
        E2E.runOnMain { h.host.scroll(180f, 0f) }
        // Confirm chips RecyclerView is still intact & visible
        assertNotNull(chips.adapter)
        assertTrue((chips.adapter?.itemCount ?: 0) >= 2)

        h.close()
        harness = null

        // Verify widescreen 1920x720 dpi 240 layout
        val wide = CarHarness(1920, 720, 240).also { harness = it }
        E2E.waitUntil(desc = "widescreen board posters") {
            E2E.findByTag(wide.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        val wideGrid = E2E.callOnMain { E2E.findByTag(wide.host.rootView, "board:grid") as RecyclerView }
        val wideCols = E2E.callOnMain { (wideGrid.layoutManager as GridLayoutManager).spanCount }
        assertTrue("Expected >= 5 columns on 1920x720, got $wideCols", wideCols >= 5)
        wide.shot("car-board-1920x720")
    }
}
