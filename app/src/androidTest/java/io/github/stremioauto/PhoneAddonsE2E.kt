package io.github.stremioauto

import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneAddonsE2E {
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
    fun addCustomAddonShowsCatalogRemoveRemovesItAndInvalidUrlErrors() {
        // 1. Add Addon D by URL
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            E2E.waitUntil(desc = "initial addons loaded", onMain = false) {
                var ready = false
                scenario.onActivity { act ->
                    ready = E2E.findByTag(act.window.decorView, "addon_row:fake.addon.a") != null
                }
                ready
            }

            scenario.onActivity { act ->
                val root = act.window.decorView
                (E2E.findByTag(root, "settings:addon_url") as EditText).setText(fake.addonDUrl)
                (E2E.findByTag(root, "settings:addon_add_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "Addon D added to list", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "addon_row:fake.addon.d") != null
                }
                ok
            }
        }

        // 2. MainActivity board shows Addon D's catalog chip (scroll horizontal chips to reveal)
        ActivityScenario.launch(MainActivity::class.java).use { mainScenario ->
            E2E.waitUntil(desc = "Addon D catalog chip visible on board", onMain = false) {
                var ok = false
                mainScenario.onActivity { act ->
                    val chips = E2E.findByTag(act.window.decorView, "board:chips") as? RecyclerView
                    val count = chips?.adapter?.itemCount ?: 0
                    if (count > 0) chips?.scrollToPosition(count - 1)
                    ok = E2E.findByTag(act.window.decorView, "chip:fake.addon.d:movie:custom") != null
                }
                ok
            }
            E2E.phoneShot("phone-board-custom-addon")
        }

        // 3. Remove Addon D and verify invalid URL shows an error
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            E2E.waitUntil(desc = "Addon D remove button ready", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "addon_remove:fake.addon.d") != null
                }
                ok
            }
            scenario.onActivity { act ->
                (E2E.findByTag(act.window.decorView, "addon_remove:fake.addon.d") as Button).performClick()
            }
            E2E.waitUntil(desc = "Addon D removed from list", onMain = false) {
                var gone = false
                scenario.onActivity { act ->
                    gone = E2E.findByTag(act.window.decorView, "addon_row:fake.addon.d") == null &&
                        E2E.findByTag(act.window.decorView, "addon_row:fake.addon.a") != null
                }
                gone
            }

            // Invalid addon URL shows error
            scenario.onActivity { act ->
                val root = act.window.decorView
                (E2E.findByTag(root, "settings:addon_url") as EditText).setText(fake.url("/nonexistent/manifest.json"))
                (E2E.findByTag(root, "settings:addon_add_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "error shown for invalid addon URL", onMain = false) {
                var errShown = false
                scenario.onActivity { act ->
                    val tv = E2E.findByTag(act.window.decorView, "settings:addon_error") as? TextView
                    errShown = tv != null && tv.text.toString().contains("404")
                }
                errShown
            }
        }
    }
}
