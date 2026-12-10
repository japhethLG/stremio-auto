package io.github.stremioauto

import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The car's browse UI, laid out like Stremio's landscape app: the left rail, Home's catalog rows
 * (vertical scroll moves the list, horizontal scroll the row nearest the middle), SEE ALL into
 * Discover's grid (which pages), and the full-width detail page with the rail hidden.
 */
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

    /** Call inside waitUntil (already on the main thread) or wrap in callOnMain. */
    private fun visible(h: CarHarness, tag: String): Boolean =
        E2E.findByTag(h.host.rootView, tag)?.isShown == true

    @Test
    fun homeRowsRailDiscoverAndDetailOnBothScreens() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        E2E.waitUntil(desc = "home rows with posters") {
            E2E.findByTag(h.host.rootView, "row:fake.addon.a:movie:top") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        assertTrue("rail shown on Home", E2E.callOnMain { visible(h, "car:rail") })
        h.shot("car-home-800x480")

        // Vertical scroll moves the list of rows.
        val rows = E2E.callOnMain { E2E.findByTag(h.host.rootView, "home:rows") as RecyclerView }
        E2E.runOnMain { h.host.scroll(0f, 260f) }
        E2E.waitUntil(desc = "rows scrolled down") { rows.computeVerticalScrollOffset() > 0 }
        E2E.runOnMain { rows.scrollToPosition(0) }
        Thread.sleep(300)

        // Horizontal scroll moves the posters of the row nearest the middle.
        repeat(3) { E2E.runOnMain { h.host.scroll(200f, 0f) } }
        E2E.waitUntil(desc = "a poster row scrolled sideways") {
            E2E.findAllByTagPrefix(h.host.rootView, "row_strip:")
                .any { (it as RecyclerView).computeHorizontalScrollOffset() > 0 }
        }

        // SEE ALL opens Discover on that catalog; its grid pages as it scrolls.
        h.clickTag("see_all:fake.addon.a:movie:top")
        E2E.waitUntil(desc = "discover grid") {
            visible(h, "page:discover") && E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        assertTrue("rail shown on Discover", E2E.callOnMain { visible(h, "car:rail") })
        h.shot("car-discover-800x480")
        val grid = E2E.callOnMain { E2E.findByTag(h.host.rootView, "discover:grid") as RecyclerView }
        repeat(8) {
            E2E.runOnMain { h.host.scroll(0f, 600f) }
            Thread.sleep(150)
        }
        E2E.waitUntil(desc = "paged beyond 20 items") { (grid.adapter?.itemCount ?: 0) > 20 }

        // The rail switches sections.
        h.clickTag("rail:library")
        E2E.waitUntil(desc = "library page") { visible(h, "page:library") }
        h.clickTag("rail:home")
        E2E.waitUntil(desc = "home page again") {
            visible(h, "page:home") && E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}")?.isShown == true
        }

        // Detail takes the full width: the rail hides, and comes back on Back.
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "detail page") { visible(h, "page:detail") && E2E.findByTag(h.host.rootView, "stream:0") != null }
        assertTrue("rail hidden on detail", E2E.callOnMain { !visible(h, "car:rail") })
        h.shot("car-detail-800x480")
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(desc = "rail back on Home") { visible(h, "page:home") && visible(h, "car:rail") }

        h.close()
        harness = null

        // Widescreen 1920x720 @ 240dpi: more Discover columns, and the same split detail.
        val wide = CarHarness(1920, 720, 240).also { harness = it }
        E2E.waitUntil(desc = "widescreen home posters") {
            E2E.findByTag(wide.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        wide.shot("car-home-1920x720")
        wide.clickTag("rail:discover")
        E2E.waitUntil(desc = "widescreen discover grid") {
            visible(wide, "page:discover") && E2E.findByTag(wide.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        val wideGrid = E2E.callOnMain { E2E.findByTag(wide.host.rootView, "discover:grid") as RecyclerView }
        val wideCols = E2E.callOnMain { (wideGrid.layoutManager as GridLayoutManager).spanCount }
        assertTrue("Expected >= 5 columns on 1920x720, got $wideCols", wideCols >= 5)
        wide.shot("car-discover-1920x720")
        wide.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "widescreen detail") { visible(wide, "page:detail") && E2E.findByTag(wide.host.rootView, "stream:0") != null }
        wide.shot("car-detail-1920x720")
    }
}
