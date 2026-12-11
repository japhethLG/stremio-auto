package io.github.stremioauto

import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneLoginE2E {
    private lateinit var fake: FakeStremio

    @Before
    fun setUp() {
        fake = FakeStremio()
        E2E.configureFake(fake)
    }

    @After
    fun tearDown() {
        fake.close()
    }

    @Test
    fun loginErrorSuccessAccountAddonLibraryChipAndLogout() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            // 1. Wrong password shows "Wrong password"
            scenario.onActivity { act ->
                val root = act.window.decorView
                (E2E.findByTag(root, "settings:email") as EditText).setText(FakeStremio.TEST_EMAIL)
                (E2E.findByTag(root, "settings:password") as EditText).setText("badpass")
                (E2E.findByTag(root, "settings:login_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "Wrong password error displayed", onMain = false) {
                var matched = false
                scenario.onActivity { act ->
                    val err = E2E.findByTag(act.window.decorView, "settings:login_error") as? TextView
                    matched = err?.text?.toString()?.contains("Wrong password") == true
                }
                matched
            }

            // 2. Correct credentials -> "Signed in as test@example.com"
            scenario.onActivity { act ->
                val root = act.window.decorView
                (E2E.findByTag(root, "settings:password") as EditText).setText(FakeStremio.TEST_PASSWORD)
                (E2E.findByTag(root, "settings:login_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "Signed in as test@example.com", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val root = act.window.decorView
                    val signedTv = E2E.findByTag(root, "settings:signed_in_text") as? TextView
                    ok = signedTv?.text?.toString()?.contains("Signed in as ${FakeStremio.TEST_EMAIL}") == true
                }
                ok
            }
            E2E.phoneShot("phone-settings-signed-in")
        }

        // 3. Launch MainActivity -> synced library item in Library tab AND synced Addon C in Addons tab
        ActivityScenario.launch(MainActivity::class.java).use { mainScenario ->
            mainScenario.onActivity { act -> E2E.findByTag(act.window.decorView, "nav:library")!!.performClick() }
            E2E.waitUntil(desc = "synced library item in the Library tab", onMain = false) {
                var hasLib = false
                mainScenario.onActivity { act ->
                    val grid = E2E.findByTag(act.window.decorView, "library:grid")
                    hasLib = grid != null && E2E.findByTag(grid, "poster:${FakeStremio.SERIES_ID}") != null
                }
                hasLib
            }
            mainScenario.onActivity { act -> E2E.findByTag(act.window.decorView, "nav:addons")!!.performClick() }
            E2E.waitUntil(desc = "synced account Addon C visible in Addons tab", onMain = false) {
                var hasAddonC = false
                mainScenario.onActivity { act ->
                    hasAddonC = E2E.findByTag(act.window.decorView, "addons:card:fake.addon.c") != null
                }
                hasAddonC
            }
            assertTrue(AppGraph.get(E2E.targetCtx).account.isSignedIn)
        }

        // 4. Logout in SettingsActivity -> returns to login form and clears account
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { act ->
                (E2E.findByTag(act.window.decorView, "settings:logout_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "signed out and login button visible", onMain = false) {
                var loggedOut = false
                scenario.onActivity { act ->
                    loggedOut = E2E.findByTag(act.window.decorView, "settings:login_btn") != null &&
                        !AppGraph.get(E2E.targetCtx).account.isSignedIn
                }
                loggedOut
            }
            assertFalse(AppGraph.get(E2E.targetCtx).account.isSignedIn)
        }
    }
}
