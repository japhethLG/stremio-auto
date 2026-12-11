package io.github.stremioauto

import android.view.View
import androidx.media3.common.Player
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhonePlaybackE2E {
    private lateinit var fake: FakeStremio
    private var harness: CarHarness? = null

    @Before
    fun setUp() {
        fake = FakeStremio()
        E2E.configureFake(fake)
    }

    @After
    fun tearDown() {
        E2E.runOnMain { PhonePlayerActivity.activeInstance?.finish() }
        harness?.close()
        harness = null
        CarLink.resetForTest()
        fake.close()
    }

    private fun dismissImmersiveHintIfShown() {
        val device = UiDevice.getInstance(E2E.inst)
        val okBtn = device.findObject(By.text("Got it"))
        if (okBtn != null) {
            okBtn.click()
            Thread.sleep(400)
        }
    }

    @Test
    fun phoneStandalonePlaybackAndLiveCarSwitch() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // 1. Not connected to Android Auto -> default target is PHONE, target bar is hidden
            E2E.waitUntil(desc = "phone board ready in standalone phone mode", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val root = act.window.decorView
                    ok = E2E.findByTag(root, "poster:${FakeStremio.MOVIE_ID}") != null &&
                        E2E.findByTag(root, "phone:target_bar") == null &&
                        CarLink.effectiveTarget == PlaybackTarget.PHONE
                }
                ok
            }

            // Open Fake Movie 1 -> scroll to stream:0 -> tap stream:0
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "poster:${FakeStremio.MOVIE_ID}")!!.performClick()
            }
            E2E.waitUntil(desc = "stream:0 visible on phone detail page", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val list = E2E.findByTag(act.window.decorView, "detail:scroll") as? RecyclerView
                    val count = list?.adapter?.itemCount ?: 0
                    if (count > 0) list?.scrollToPosition(minOf(4, count - 1))
                    ok = E2E.findByTag(act.window.decorView, "stream:0") != null
                }
                ok
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "stream:0")!!.performClick()
            }

            // 2. PhonePlayerActivity launches directly (not queued as CarLink.pending) and plays video
            E2E.waitUntil(timeoutMs = 20_000L, desc = "PhonePlayerActivity playing standalone") {
                val pa = PhonePlayerActivity.activeInstance
                pa != null &&
                    !pa.isFinishing &&
                    pa.player.playbackState == Player.STATE_READY &&
                    pa.player.isPlaying
            }
            assertNull("Standalone phone playback should not queue CarLink.pending", CarLink.pending)
            val switchBtnStandalone = E2E.callOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                E2E.findByTag(pa.playerPage.view, "player:switch_target")
            }
            assertNull("Auto switch pill should be hidden when not connected", switchBtnStandalone)
            Thread.sleep(500)
            dismissImmersiveHintIfShown()
            E2E.phoneShot("phone-player")

            // Toggle overlay via tap_catcher -> verify overlay visible, take shot, open & close tracks picker
            E2E.runOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                pa.playerPage.tapCatcher.performClick()
            }
            E2E.waitUntil(desc = "phone player overlay visible") {
                PhonePlayerActivity.activeInstance?.playerPage?.overlay?.visibility == View.VISIBLE
            }
            Thread.sleep(300)
            E2E.phoneShot("phone-player-overlay")

            E2E.runOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                E2E.findByTag(pa.playerPage.view, "player:tracks_btn")!!.performClick()
            }
            E2E.waitUntil(desc = "phone player tracks panel open") {
                PhonePlayerActivity.activeInstance?.playerPage?.tracksPanel?.visibility == View.VISIBLE
            }
            E2E.runOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                E2E.findByTag(pa.playerPage.view, "player:tracks_close")!!.performClick()
            }
            E2E.waitUntil(desc = "phone player tracks panel closed") {
                PhonePlayerActivity.activeInstance?.playerPage?.tracksPanel?.visibility != View.VISIBLE
            }

            // Seek to 4 s and press back -> returns cleanly to MainActivity and saves progress
            E2E.runOnMain { PhonePlayerActivity.activeInstance!!.player.seekTo(4_000L) }
            E2E.waitUntil(desc = "phone player seeked >= 3.5s") {
                (PhonePlayerActivity.activeInstance?.player?.positionMs ?: 0L) >= 3_500L
            }
            E2E.runOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                pa.playerPage.showOverlayTemporarily()
                E2E.findByTag(pa.playerPage.view, "player:back")!!.performClick()
            }
            E2E.waitUntil(desc = "PhonePlayerActivity closed after back") {
                PhonePlayerActivity.activeInstance == null && !CarLink.hasPhonePlayer
            }
            val savedProgress = AppGraph.get(E2E.targetCtx).progress.get(FakeStremio.MOVIE_ID)?.positionMs ?: 0L
            assertTrue("Expected saved progress >= 3000ms, got $savedProgress", savedProgress >= 3_000L)

            // 3. Connect Android Auto (CarHarness) -> target bar appears with Android Auto selected by default
            val h = CarHarness(800, 480, 160).also { harness = it }
            E2E.waitUntil(desc = "target bar visible with Android Auto selected", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val bar = E2E.findByTag(act.window.decorView, "phone:target_bar")
                    ok = bar?.visibility == View.VISIBLE && CarLink.effectiveTarget == PlaybackTarget.CAR
                }
                ok
            }
            E2E.phoneShot("phone-target-bar-car")

            // Tap stream:0 while connected to AA -> plays on Car screen, NOT PhonePlayerActivity
            E2E.waitUntil(desc = "stream:0 ready on phone detail", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val list = E2E.findByTag(act.window.decorView, "detail:scroll") as? RecyclerView
                    val count = list?.adapter?.itemCount ?: 0
                    if (count > 0) list?.scrollToPosition(minOf(6, count - 1))
                    ok = E2E.findByTag(act.window.decorView, "stream:0") != null
                }
                ok
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "stream:0")!!.performClick()
            }
            E2E.waitUntil(timeoutMs = 20_000L, desc = "Car player playing stream selected on phone") {
                h.host.inPlayer && h.host.player?.playbackState == Player.STATE_READY && h.host.isPlaying
            }
            assertNull("PhonePlayerActivity should not open when target is CAR", PhonePlayerActivity.activeInstance)

            // Seek car to 5 s -> tap target:phone -> LIVE HAND-OFF Car -> Phone at >= 3.5s
            E2E.runOnMain { h.host.player!!.seekTo(5_000L) }
            E2E.waitUntil(desc = "car player seeked >= 4.5s") {
                (h.host.player?.positionMs ?: 0L) >= 4_500L
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "target:phone")!!.performClick()
            }
            E2E.waitUntil(timeoutMs = 20_000L, desc = "live hand-off Car -> Phone playing") {
                val pa = PhonePlayerActivity.activeInstance
                !h.host.inPlayer &&
                    pa != null &&
                    !pa.isFinishing &&
                    pa.player.playbackState == Player.STATE_READY &&
                    pa.player.isPlaying &&
                    pa.player.positionMs >= 3_500L
            }
            val switchBtnVisConnected = E2E.callOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                pa.playerPage.showOverlayTemporarily()
                E2E.findByTag(pa.playerPage.view, "player:switch_target")?.visibility
            }
            assertEquals("Auto switch pill should be visible when connected to AA", View.VISIBLE, switchBtnVisConnected)
            dismissImmersiveHintIfShown()
            Thread.sleep(300)
            E2E.phoneShot("phone-player-with-car-switch")

            // 4. Tap Auto switch pill inside PhonePlayerActivity -> LIVE HAND-OFF Phone -> Car
            E2E.runOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                E2E.findByTag(pa.playerPage.view, "player:switch_target")!!.performClick()
            }
            E2E.waitUntil(timeoutMs = 20_000L, desc = "live hand-off Phone -> Car playing") {
                PhonePlayerActivity.activeInstance == null &&
                    !CarLink.hasPhonePlayer &&
                    h.host.inPlayer &&
                    h.host.player?.playbackState == Player.STATE_READY &&
                    h.host.isPlaying
            }

            // 5. While still connected to AA, switch to Phone via RemoteBar's switch button -> hands off to Phone
            E2E.waitUntil(desc = "RemoteBar switch_phone button visible", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val btn = E2E.findByTag(act.window.decorView, "remote:switch_phone")
                    ok = btn != null && btn.visibility == View.VISIBLE
                }
                ok
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "remote:switch_phone")!!.performClick()
            }
            E2E.waitUntil(timeoutMs = 20_000L, desc = "handed off from RemoteBar to Phone") {
                val pa = PhonePlayerActivity.activeInstance
                !h.host.inPlayer && pa != null && pa.player.playbackState == Player.STATE_READY
            }
            // Close PhonePlayerActivity, keep PHONE override active while connected, tap stream:0 -> opens Phone (car stays idle)
            E2E.runOnMain {
                val pa = PhonePlayerActivity.activeInstance!!
                pa.playerPage.showOverlayTemporarily()
                E2E.findByTag(pa.playerPage.view, "player:back")!!.performClick()
            }
            E2E.waitUntil(desc = "PhonePlayerActivity closed while connected to AA") {
                PhonePlayerActivity.activeInstance == null
            }
            assertEquals(PlaybackTarget.PHONE, CarLink.effectiveTarget)
            E2E.waitUntil(desc = "stream:0 ready after returning to phone detail", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val list = E2E.findByTag(act.window.decorView, "detail:scroll") as? RecyclerView
                    val count = list?.adapter?.itemCount ?: 0
                    if (count > 0) list?.scrollToPosition(minOf(6, count - 1))
                    ok = E2E.findByTag(act.window.decorView, "stream:0") != null
                }
                ok
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "stream:0")!!.performClick()
            }
            E2E.waitUntil(timeoutMs = 20_000L, desc = "new stream plays on Phone while connected with PHONE override") {
                val pa = PhonePlayerActivity.activeInstance
                !h.host.inPlayer && pa != null && pa.player.playbackState == Player.STATE_READY
            }
            assertNotNull(PhonePlayerActivity.activeInstance)
            assertFalse("Car should remain idle when user chose Phone", E2E.callOnMain { h.host.inPlayer })

            // Close player & disconnect Car -> target bar hides and target stays PHONE
            E2E.runOnMain { PhonePlayerActivity.activeInstance?.finish() }
            E2E.waitUntil(desc = "PhonePlayerActivity finished") {
                PhonePlayerActivity.activeInstance == null
            }
            h.close()
            harness = null
            E2E.waitUntil(desc = "after car disconnect target bar hides and effectiveTarget is PHONE", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = !CarLink.isCarConnected &&
                        CarLink.effectiveTarget == PlaybackTarget.PHONE &&
                        E2E.findByTag(act.window.decorView, "phone:target_bar") == null
                }
                ok
            }
        }
    }
}
