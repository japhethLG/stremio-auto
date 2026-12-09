package io.github.stremioauto

import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UiFeaturesE2E {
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
    fun carGenreFilterLibraryWatchedAndStreamsAddonFilter() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // 1. Genre filter on Popular Movies: Sci-Fi filters out odd-numbered movie tt1000001
        E2E.waitUntil(desc = "genre filter chips visible on board") {
            E2E.findByTag(h.host.rootView, "genre:Sci-Fi") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        h.clickTag("genre:Sci-Fi")
        E2E.waitUntil(desc = "Sci-Fi filtered catalog shows Fake Movie 2 and hides Fake Movie 1") {
            E2E.findByTag(h.host.rootView, "poster:tt1000002") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") == null
        }
        h.clickTag("genre:All")
        E2E.waitUntil(desc = "All genre restores Fake Movie 1") {
            E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }

        // 1b. Year filter + Year+Genre filter on Popular Movies
        E2E.waitUntil(desc = "year filter chips visible on board") {
            E2E.findByTag(h.host.rootView, "year:2025") != null
        }
        h.clickTag("year:2025")
        E2E.waitUntil(desc = "2025 year filter shows 2025 Movie 1") {
            E2E.findByTag(h.host.rootView, "poster:tt5202501") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") == null
        }
        h.clickTag("genre:Sci-Fi")
        E2E.waitUntil(desc = "2025 + Sci-Fi filter shows even 2025 movie and hides odd") {
            E2E.findByTag(h.host.rootView, "poster:tt5202502") != null &&
                E2E.findByTag(h.host.rootView, "poster:tt5202501") == null
        }

        // 1c. Per-year New catalog ("New by Year · Movie"): defaults to newest year (2026) with no All years
        h.clickTag("chip:fake.addon.a:movie:year")
        E2E.waitUntil(desc = "New by Year catalog loads 2026 movies without All years chip") {
            E2E.findByTag(h.host.rootView, "year:All") == null &&
                E2E.findByTag(h.host.rootView, "poster:tt5202601") != null
        }
        h.clickTag("year:2024")
        h.clickTag("genre:Sci-Fi")
        E2E.waitUntil(desc = "New by Year 2024 + Sci-Fi shows 2024 Sci-Fi movie") {
            E2E.findByTag(h.host.rootView, "poster:tt5202402") != null &&
                E2E.findByTag(h.host.rootView, "poster:tt5202401") == null
        }
        h.shot("car-year-catalog")

        // Return to Popular Movies for Detail/Streams/Library flow
        h.clickTag("chip:fake.addon.a:movie:top")
        E2E.waitUntil(desc = "back on Popular Movies") {
            E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }

        // 2. DetailPage: toggle Library & Mark Watched
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "detail library and watched buttons ready") {
            E2E.findByTag(h.host.rootView, "detail:library") != null &&
                E2E.findByTag(h.host.rootView, "detail:watched") != null
        }
        h.clickTag("detail:library")
        E2E.waitUntil(desc = "movie added to local library") {
            AppGraph.get(E2E.targetCtx).repository.isInLibrary(FakeStremio.MOVIE_ID)
        }
        h.clickTag("detail:watched")
        E2E.waitUntil(desc = "movie marked watched") {
            AppGraph.get(E2E.targetCtx).progress.isVideoWatched(FakeStremio.MOVIE_ID)
        }

        // 3. StreamsPage: filter by Addon B pill, then restore All
        h.clickTag("detail:watch")
        E2E.waitUntil(desc = "streams addon filter pills visible") {
            val pillB = E2E.findByTag(h.host.rootView, "streams_filter:fake.addon.b")
            pillB != null && pillB.width > 0 &&
                E2E.findByTag(h.host.rootView, "addon_header:fake.addon.a") != null
        }
        h.clickTag("streams_filter:fake.addon.b")
        E2E.waitUntil(desc = "filtered to Addon B only") {
            E2E.findByTag(h.host.rootView, "addon_header:fake.addon.b") != null &&
                E2E.findByTag(h.host.rootView, "addon_header:fake.addon.a") == null
        }
        h.clickTag("streams_filter:all")
        E2E.waitUntil(desc = "All filter restores Addon A") {
            E2E.findByTag(h.host.rootView, "addon_header:fake.addon.a") != null
        }

        // 4. Return Home -> Library chip appears with Fake Movie 1
        E2E.runOnMain { h.host.home() }
        E2E.waitUntil(desc = "Library chip visible on car board") {
            E2E.findByTag(h.host.rootView, "chip:library") != null
        }
        h.clickTag("chip:library")
        E2E.waitUntil(desc = "Saved Fake Movie 1 appears in Library") {
            E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        assertTrue(AppGraph.get(E2E.targetCtx).repository.isInLibrary(FakeStremio.MOVIE_ID))
    }

    @Test
    fun phoneBottomNavigationDiscoverLibraryAndAddonsManager() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // 1. Bottom navigation visible -> switch to Discover tab
            E2E.waitUntil(desc = "phone bottom nav ready", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "nav:discover") != null &&
                        E2E.findByTag(act.window.decorView, "nav:addons") != null &&
                        E2E.findByTag(act.window.decorView, "poster:${FakeStremio.MOVIE_ID}") != null
                }
                ok
            }
            E2E.phoneShot("phone-board")

            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "nav:discover")!!.performClick()
            }
            E2E.waitUntil(desc = "Discover tab shows genre and year filter chips", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "genre:Action") != null &&
                        E2E.findByTag(act.window.decorView, "year:2025") != null &&
                        E2E.findByTag(act.window.decorView, "poster:${FakeStremio.MOVIE_ID}") != null
                }
                ok
            }
            E2E.phoneShot("phone-discover")

            // 1b. Combine Year + Genre on Phone Discover
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "year:2025")!!.performClick()
                E2E.findByTag(act.window.decorView, "genre:Sci-Fi")!!.performClick()
            }
            E2E.waitUntil(desc = "Phone Discover shows 2025 Sci-Fi movies", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "poster:tt5202502") != null &&
                        E2E.findByTag(act.window.decorView, "poster:tt5202501") == null
                }
                ok
            }
            E2E.phoneShot("phone-discover-year-genre")

            // 2. Switch to Library tab
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "nav:library")!!.performClick()
            }
            E2E.waitUntil(desc = "Library tab shows library type filters", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "libfilter:movie") != null
                }
                ok
            }

            // 3. Switch to Addons tab and install Addon D directly from AddonsPage
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "nav:addons")!!.performClick()
            }
            E2E.waitUntil(desc = "Addons page loaded with Addon A card", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "page:addons") != null &&
                        E2E.findByTag(act.window.decorView, "addons:card:fake.addon.a") != null
                }
                ok
            }
            scenario.onActivity { act ->
                val root = act.window.decorView
                (E2E.findByTag(root, "addons:url_input") as EditText).setText(fake.addonDUrl)
                (E2E.findByTag(root, "addons:add_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "Addon D installed and visible on Addons page", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "addons:card:fake.addon.d") != null
                }
                ok
            }
            E2E.phoneShot("phone-addons-page")
        }
    }
}
