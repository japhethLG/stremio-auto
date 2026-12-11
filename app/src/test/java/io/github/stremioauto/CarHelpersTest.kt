package io.github.stremioauto

import android.view.KeyEvent
import io.github.stremioauto.car.SurfaceRules
import io.github.stremioauto.player.Gestures
import io.github.stremioauto.player.Wheel
import io.github.stremioauto.player.WheelKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarHelpersTest {
    @Test
    fun gesturesMathMatchesCarRules() {
        val rect = listOf(0f, 0f, 800f, 480f)
        assertEquals(-10, Gestures.doubleTapSkip(true, 2f, 200f, 240f, rect))
        assertEquals(10, Gestures.doubleTapSkip(true, 2f, 600f, 240f, rect))
        assertEquals(0, Gestures.doubleTapSkip(false, 2f, 600f, 240f, rect))
        assertEquals(0, Gestures.doubleTapSkip(true, 1.5f, 600f, 240f, rect))

        assertEquals(20, Gestures.addSkip(10, 1000L, 10, 1500L))
        assertEquals(-10, Gestures.addSkip(10, 1000L, -10, 1500L))
        assertEquals(10, Gestures.addSkip(10, 1000L, 10, 2500L))

        assertEquals(30_000L, Gestures.dragTargetMs(10_000L, 200f, 800f, 80_000L))
        assertEquals(0L, Gestures.dragTargetMs(10_000L, -500f, 800f, 80_000L))
        assertEquals(80_000L, Gestures.dragTargetMs(70_000L, 500f, 800f, 80_000L))

        val bar = listOf(100f, 400f, 700f, 460f)
        assertEquals(50_000L, Gestures.barTapMs(400f, 430f, bar, 100_000L))
        assertNull(Gestures.barTapMs(400f, 200f, bar, 100_000L))

        assertEquals("1:05", Gestures.clock(65))
        assertEquals("1:02:03", Gestures.clock(3723))
        assertEquals("0:30 / 1:00" to "+0:20", Gestures.dragLabel(30_000L, 60_000L, 10_000L))
    }

    @Test
    fun surfaceBoundsIgnoresActionStripsAndRespectsMediaCardSplit() {
        // Action strips inset < 1/3 -> full surface
        assertEquals(listOf(0, 0, 800, 480), SurfaceRules.contentBounds(800, 480, listOf(12, 88, 712, 480)))
        // Media card on right taking 336px (> 800/3) -> shrink right bound
        assertEquals(listOf(0, 0, 464, 480), SurfaceRules.contentBounds(800, 480, listOf(0, 0, 464, 480)))
        assertTrue(SurfaceRules.stripsShown(800, 480, listOf(12, 88, 712, 480), listOf(12, 88, 712, 480)))
        assertFalse(SurfaceRules.stripsShown(800, 480, listOf(0, 0, 464, 480), listOf(12, 88, 712, 480)))
        assertTrue(SurfaceRules.stripsPinned(inPlayer = true, playing = false, carApi = 5))
        assertFalse(SurfaceRules.stripsPinned(inPlayer = true, playing = true, carApi = 5))
        assertEquals(512 to 288, SurfaceRules.artSize(1920, 1080))
    }

    @Test
    fun installCheckRules() {
        assertFalse(InstallCheck.installWarning("com.android.vending", 100L, 0L))
        assertTrue(InstallCheck.installWarning("com.google.android.packageinstaller", 100L, 0L))
        assertFalse(InstallCheck.installWarning("com.google.android.packageinstaller", 100L, 100L))
        assertEquals(InstallCheck.KingAction.OPEN, InstallCheck.kingAction(true))
        assertEquals(InstallCheck.KingAction.DOWNLOAD, InstallCheck.kingAction(false))
        assertTrue(InstallCheck.notifyInstall("com.google.android.projection.gearhead", true))
        assertFalse(InstallCheck.notifyInstall("com.other.app", true))
        assertFalse(InstallCheck.notifyDue(100_000L, 50_000L))
        assertTrue(InstallCheck.notifyDue(700_000L, 50_000L))
    }

    @Test
    fun wheelKeysTapAndHold() {
        val events = mutableListOf<Wheel>()
        var scheduled = false
        val wk = WheelKeys(
            schedule = { scheduled = true },
            cancel = { scheduled = false },
            act = { events.add(it) },
        )
        // Quick tap NEXT
        assertTrue(wk.key(true, KeyEvent.KEYCODE_MEDIA_NEXT, 0, false))
        assertTrue(scheduled)
        assertTrue(wk.key(false, KeyEvent.KEYCODE_MEDIA_NEXT, 0, false))
        assertEquals(listOf(Wheel.NEXT), events)

        // Hold PREVIOUS
        events.clear()
        wk.key(true, KeyEvent.KEYCODE_MEDIA_PREVIOUS, 0, false)
        wk.tick()
        wk.tick()
        wk.key(false, KeyEvent.KEYCODE_MEDIA_PREVIOUS, 0, false)
        assertEquals(listOf(Wheel.BACK, Wheel.BACK), events)
    }

    @Test
    fun playbackTargetResolutionRules() {
        assertEquals(PlaybackTarget.PHONE, CarLink.resolveTarget(isCarConnected = false, override = null))
        assertEquals(PlaybackTarget.PHONE, CarLink.resolveTarget(isCarConnected = false, override = PlaybackTarget.PHONE))
        assertEquals(PlaybackTarget.CAR, CarLink.resolveTarget(isCarConnected = false, override = PlaybackTarget.CAR))
        assertEquals(PlaybackTarget.CAR, CarLink.resolveTarget(isCarConnected = true, override = null))
        assertEquals(PlaybackTarget.CAR, CarLink.resolveTarget(isCarConnected = true, override = PlaybackTarget.CAR))
        assertEquals(PlaybackTarget.PHONE, CarLink.resolveTarget(isCarConnected = true, override = PlaybackTarget.PHONE))
    }
}
