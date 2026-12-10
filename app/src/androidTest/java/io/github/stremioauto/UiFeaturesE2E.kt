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

    /** Opens Discover dropdown [key] and picks the option tagged [option]. */
    private fun pick(h: CarHarness, key: String, option: String) {
        h.clickTag("dropdown:$key")
        h.clickTag(option)
        E2E.waitUntil(desc = "dropdown $key closed") { E2E.findByTag(h.host.rootView, "dropdown_panel:$key") == null }
    }

    @Test
    fun carDiscoverFiltersLibraryWatchedAndStreamsAddonFilter() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // 1. Discover opens on Popular Movies; the genre dropdown's Sci-Fi drops odd-numbered tt1000001
        h.clickTag("rail:discover")
        E2E.waitUntil(desc = "Discover grid with Fake Movie 1") {
            E2E.findByTag(h.host.rootView, "page:discover")?.isShown == true &&
                E2E.findByTag(h.host.rootView, "dropdown:genre") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        h.clickTag("dropdown:genre")
        E2E.waitUntil(desc = "genre options listed") { E2E.findByTag(h.host.rootView, "genre:Sci-Fi") != null }
        h.shot("car-discover-genre-dropdown")
        h.clickTag("genre:Sci-Fi")
        E2E.waitUntil(desc = "Sci-Fi filtered catalog shows Fake Movie 2 and hides Fake Movie 1") {
            E2E.findByTag(h.host.rootView, "poster:tt1000002") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") == null
        }
        pick(h, "genre", "genre:All")
        E2E.waitUntil(desc = "All genres restores Fake Movie 1") {
            E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }

        // 1b. Year, then year + genre, on Popular Movies
        pick(h, "year", "year:2025")
        E2E.waitUntil(desc = "2025 year filter shows 2025 Movie 1") {
            E2E.findByTag(h.host.rootView, "poster:tt5202501") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") == null
        }
        pick(h, "genre", "genre:Sci-Fi")
        E2E.waitUntil(desc = "2025 + Sci-Fi filter shows even 2025 movie and hides odd") {
            E2E.findByTag(h.host.rootView, "poster:tt5202502") != null &&
                E2E.findByTag(h.host.rootView, "poster:tt5202501") == null
        }

        // 1c. Per-year catalog ("New by Year - Movie"): defaults to the newest year (2026), no All years
        pick(h, "catalog", "catalog:fake.addon.a:movie:year")
        E2E.waitUntil(desc = "New by Year catalog loads 2026 movies") {
            E2E.findByTag(h.host.rootView, "poster:tt5202601") != null
        }
        h.clickTag("dropdown:year")
        E2E.waitUntil(desc = "year options without All years") {
            E2E.findByTag(h.host.rootView, "year:2024") != null && E2E.findByTag(h.host.rootView, "year:All") == null
        }
        h.clickTag("year:2024")
        pick(h, "genre", "genre:Sci-Fi")
        E2E.waitUntil(desc = "New by Year 2024 + Sci-Fi shows 2024 Sci-Fi movie") {
            E2E.findByTag(h.host.rootView, "poster:tt5202402") != null &&
                E2E.findByTag(h.host.rootView, "poster:tt5202401") == null
        }
        h.shot("car-year-catalog")

        // Back to Popular Movies (filters reset) for the Detail / Library flow
        pick(h, "catalog", "catalog:fake.addon.a:movie:top")
        E2E.waitUntil(desc = "back on Popular Movies") {
            E2E.findByTag(h.host.rootView, "poster:${FakeStremio.MOVIE_ID}") != null
        }

        // 2. Detail: toggle Library and Watched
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

        // 3. The detail page's streams: filter by the Addon B tab, then back to All
        E2E.waitUntil(desc = "streams addon tabs visible") {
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

        // 4. Library (rail) lists the saved movie
        E2E.runOnMain { h.host.back() }
        h.clickTag("rail:library")
        E2E.waitUntil(desc = "Saved Fake Movie 1 appears in Library") {
            val grid = E2E.findByTag(h.host.rootView, "library:grid")
            grid != null && E2E.findByTag(grid, "poster:${FakeStremio.MOVIE_ID}") != null
        }
        h.shot("car-library")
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
            E2E.waitUntil(desc = "Discover tab shows its type / catalog / genre dropdowns", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "dropdown:type") != null &&
                        E2E.findByTag(act.window.decorView, "dropdown:genre") != null &&
                        E2E.findByTag(act.window.decorView, "poster:${FakeStremio.MOVIE_ID}") != null
                }
                ok
            }
            E2E.phoneShot("phone-discover")

            // 1b. Combine Year + Genre on Phone Discover via the dropdowns
            fun phonePick(key: String, option: String) {
                scenario.onActivity { act -> E2E.findByTag(act.window.decorView, "dropdown:$key")!!.performClick() }
                E2E.waitUntil(desc = "option $option listed", onMain = false) {
                    var ok = false
                    scenario.onActivity { act -> ok = E2E.findByTag(act.window.decorView, option) != null }
                    ok
                }
                scenario.onActivity { act -> E2E.findByTag(act.window.decorView, option)!!.performClick() }
            }
            phonePick("year", "year:2025")
            phonePick("genre", "genre:Sci-Fi")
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
            E2E.waitUntil(desc = "Library tab shows its type and sort dropdowns", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "dropdown:libtype") != null &&
                        E2E.findByTag(act.window.decorView, "dropdown:libsort") != null
                }
                ok
            }
            phonePick("libtype", "libfilter:movie")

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
