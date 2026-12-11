package io.github.stremioauto

import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.recyclerview.widget.RecyclerView
import android.widget.EditText
import android.widget.TextView
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneBrowseRemoteE2E {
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
    fun phoneSearchQueuesPendingThenCarAutoPlaysAndRemoteBarControlsIt() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // 1. Switch output to Car (Queue) before car connects, then search "fake" on phone
            E2E.waitUntil(desc = "phone search input and target button ready", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val root = act.window.decorView
                    ok = E2E.findByTag(root, "phone:search_input") != null &&
                        E2E.findByTag(root, "phone:target_btn") != null
                }
                ok
            }
            scenario.onActivity { act ->
                val root = act.window.decorView
                E2E.findByTag(root, "phone:target_btn")!!.performClick()
            }
            E2E.waitUntil(desc = "Car (Queue) target bar visible", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val bar = E2E.findByTag(act.window.decorView, "phone:target_bar")
                    ok = bar?.visibility == View.VISIBLE && CarLink.effectiveTarget == PlaybackTarget.CAR
                }
                ok
            }
            scenario.onActivity { act ->
                val root = act.window.decorView
                val input = E2E.findByTag(root, "phone:search_input") as EditText
                input.setText("fake")
                // Typing swaps the search icon for a clear button, as in Stremio: submit from the keyboard.
                input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }

            // 2. Results -> click Fake Movie 1 -> Detail, which lists its streams -> tap Direct MP4
            E2E.waitUntil(desc = "search result Fake Movie 1", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "poster:${FakeStremio.MOVIE_ID}") != null
                }
                ok
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "poster:${FakeStremio.MOVIE_ID}")!!.performClick()
            }

            E2E.waitUntil(desc = "detail page with its meta", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "detail:library") != null
                }
                ok
            }
            Thread.sleep(400)
            E2E.phoneShot("phone-detail")

            // The streams follow the description; scroll the page down to them.
            E2E.waitUntil(desc = "stream:0 on the phone detail page", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val list = E2E.findByTag(act.window.decorView, "detail:scroll") as? RecyclerView
                    val count = list?.adapter?.itemCount ?: 0
                    // Rows: header, addon tabs, "ADDON A", stream:0, ...
                    if (count > 0) list?.scrollToPosition(minOf(4, count - 1))
                    ok = list?.visibility == View.VISIBLE && E2E.findByTag(act.window.decorView, "stream:0") != null
                }
                ok
            }
            scenario.onActivity { act ->
                val list = E2E.findByTag(act.window.decorView, "detail:scroll") as RecyclerView
                list.scrollToPosition(2)
            }
            Thread.sleep(400)
            E2E.phoneShot("phone-streams")
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "stream:0")!!.performClick()
            }

            // 3. No car host -> pending set & RemoteBar shows waiting message
            assertNotNull("Expected pending PlayRequest", CarLink.pending)
            E2E.waitUntil(desc = "RemoteBar shows waiting for car message", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val title = E2E.findByTag(act.window.decorView, "remote:title") as? TextView
                    ok = title?.text?.toString()?.contains("Open Stremio Auto in the car", ignoreCase = true) == true
                }
                ok
            }

            // 4. Create CarHarness -> auto-plays pending request
            val h = CarHarness(800, 480, 160).also { harness = it }
            E2E.waitUntil(timeoutMs = 20_000L, desc = "car auto-played pending request") {
                h.host.inPlayer && h.host.player?.playbackState == Player.STATE_READY && h.host.isPlaying
            }

            // 5. RemoteBar shows controls & controls car player (play/pause and +10)
            E2E.waitUntil(desc = "RemoteBar play/pause and forward visible and enabled", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val root = act.window.decorView
                    val pp = E2E.findByTag(root, "remote:playpause")
                    val fwd = E2E.findByTag(root, "remote:forward")
                    ok = pp != null && pp.isEnabled && fwd != null && fwd.isEnabled
                }
                ok
            }
            E2E.phoneShot("phone-remote-bar")
            E2E.runOnMain { h.host.playerPage?.showOverlayTemporarily() }
            h.shot("car-from-phone")

            // Tap +10 on phone RemoteBar
            val posBefore = E2E.callOnMain { h.host.player!!.positionMs }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "remote:forward")!!.performClick()
            }
            E2E.waitUntil(desc = "car player jumped forward ~10s from phone RemoteBar") {
                h.host.player!!.positionMs >= posBefore + 7_000L
            }

            // Tap play/pause on phone RemoteBar -> pauses car player
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "remote:playpause")!!.performClick()
            }
            E2E.waitUntil(desc = "car player paused from phone RemoteBar") {
                !h.host.isPlaying
            }
            assertTrue(E2E.callOnMain { !h.host.isPlaying })
        }
    }
}
