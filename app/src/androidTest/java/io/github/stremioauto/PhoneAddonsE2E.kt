package io.github.stremioauto

import android.content.Intent
import android.net.Uri
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.ui.AddonsPage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class PhoneAddonsE2E {
    private lateinit var fake: FakeStremio

    @Before
    fun setUp() {
        fake = FakeStremio()
        E2E.configureFake(fake)
        AddonsPage.configureUrlHandler = null
    }

    @After
    fun tearDown() {
        AddonsPage.configureUrlHandler = null
        fake.close()
    }

    @Test
    fun addonsRemovedFromSettingsAndAddonsPageSupportsInstallConfigureDeepLinkAndRemove() {
        // 1. Settings no longer duplicates the Addons section
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { act ->
                val root = act.window.decorView
                assertNull("Addons list should not appear in Settings", E2E.findByTag(root, "settings:addons_list"))
                assertNull("Addon URL input should not appear in Settings", E2E.findByTag(root, "settings:addon_url"))
            }
        }

        // 2. MainActivity -> Addons tab: install Addon D, verify Configure button & Home catalog row, uninstall, and test invalid URL
        val capturedConfigureUrl = AtomicReference<String?>(null)
        AddonsPage.configureUrlHandler = { url -> capturedConfigureUrl.set(url) }

        ActivityScenario.launch(MainActivity::class.java).use { mainScenario ->
            mainScenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "nav:addons")!!.performClick()
            }
            E2E.waitUntil(desc = "Addons page loaded with Addon A", onMain = false) {
                var ready = false
                mainScenario.onActivity { act ->
                    ready = E2E.findByTag(act.window.decorView, "addons:card:fake.addon.a") != null
                }
                ready
            }

            mainScenario.onActivity { act ->
                val root = act.window.decorView
                (E2E.findByTag(root, "addons:url_input") as EditText).setText(fake.addonDUrl)
                (E2E.findByTag(root, "addons:add_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "Addon D card and Configure button visible", onMain = false) {
                var ok = false
                mainScenario.onActivity { act ->
                    val root = act.window.decorView
                    ok = E2E.findByTag(root, "addons:card:fake.addon.d") != null &&
                        E2E.findByTag(root, "addons:configure:fake.addon.d") != null &&
                        E2E.findByTag(root, "addons:configure:fake.addon.b") == null
                }
                ok
            }

            // Scroll Addon D into view and capture screenshot showing Configure + Uninstall buttons
            mainScenario.onActivity { act ->
                val card = E2E.findByTag(act.window.decorView, "addons:card:fake.addon.d")!!
                card.parent?.requestChildRectangleOnScreen(card, android.graphics.Rect(0, 0, card.width, card.height), true)
            }
            E2E.phoneShot("phone-addons-configurable")

            // Tap Configure on Addon D -> opens /d/configure
            mainScenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "addons:configure:fake.addon.d")!!.performClick()
            }
            assertEquals("http://127.0.0.1:${fake.port}/d/configure", capturedConfigureUrl.get())

            // Switch to Home -> Addon D catalog row appears
            mainScenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "nav:board")!!.performClick()
            }
            E2E.waitUntil(desc = "Addon D catalog row on Home", onMain = false) {
                var ok = false
                mainScenario.onActivity { act ->
                    val rows = E2E.findByTag(act.window.decorView, "home:rows") as? RecyclerView
                    val count = rows?.adapter?.itemCount ?: 0
                    if (count > 0) rows?.scrollToPosition(count - 1)
                    ok = E2E.findByTag(act.window.decorView, "row:fake.addon.d:movie:custom") != null
                }
                ok
            }
            E2E.phoneShot("phone-board-custom-addon")

            // Back to Addons -> Uninstall Addon D and check invalid URL error
            mainScenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "nav:addons")!!.performClick()
            }
            E2E.waitUntil(desc = "Addon D Uninstall button ready", onMain = false) {
                var ok = false
                mainScenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "addons:remove:fake.addon.d") != null
                }
                ok
            }
            mainScenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "addons:remove:fake.addon.d")!!.performClick()
            }
            E2E.waitUntil(desc = "Addon D uninstalled from Addons page", onMain = false) {
                var gone = false
                mainScenario.onActivity { act ->
                    gone = E2E.findByTag(act.window.decorView, "addons:card:fake.addon.d") == null &&
                        E2E.findByTag(act.window.decorView, "addons:card:fake.addon.a") != null
                }
                gone
            }

            mainScenario.onActivity { act ->
                val root = act.window.decorView
                (E2E.findByTag(root, "addons:url_input") as EditText).setText(fake.url("/nonexistent/manifest.json"))
                (E2E.findByTag(root, "addons:add_btn") as Button).performClick()
            }
            E2E.waitUntil(desc = "error shown for invalid addon URL", onMain = false) {
                var errShown = false
                mainScenario.onActivity { act ->
                    val tv = E2E.findByTag(act.window.decorView, "addons:status") as? TextView
                    errShown = tv != null && tv.text.toString().contains("404")
                }
                errShown
            }
        }

        // 3. stremio:// deep-link capture -> Install confirmation dialog -> Reconfigure update via onNewIntent
        val deepLinkIntent = Intent(Intent.ACTION_VIEW, Uri.parse("stremio://127.0.0.1:${fake.port}/d/manifest.json"))
            .setClass(E2E.targetCtx, MainActivity::class.java)
        ActivityScenario.launch<MainActivity>(deepLinkIntent).use { scenario ->
            E2E.waitUntil(desc = "deep-link install dialog shown with Addon D preview", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val root = act.window.decorView
                    val nameTv = E2E.findByTag(root, "addons:dialog_name") as? TextView
                    val installBtn = E2E.findByTag(root, "addons:dialog_install") as? TextView
                    ok = nameTv?.text?.toString() == "Addon D" && installBtn?.text?.toString() == "Install"
                }
                ok
            }
            E2E.phoneShot("phone-addon-install-dialog")

            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "addons:dialog_install")!!.performClick()
            }
            E2E.waitUntil(desc = "Addon D v1.2.3 installed via deep link", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val verTv = E2E.findByTag(act.window.decorView, "addons:version:fake.addon.d") as? TextView
                    ok = verTv?.text?.toString() == "v1.2.3"
                }
                ok
            }

            // Deliver reconfigured stremio:// link -> dialog offers "Update" and replaces v1.2.3 with v1.2.4
            val reconfigIntent = Intent(Intent.ACTION_VIEW, Uri.parse("stremio://127.0.0.1:${fake.port}/d-reconfigured/manifest.json"))
            scenario.onActivity { act ->
                act.handleIncomingIntent(reconfigIntent)
            }
            E2E.waitUntil(desc = "reconfigure deep link shows Update dialog", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val installBtn = E2E.findByTag(act.window.decorView, "addons:dialog_install") as? TextView
                    ok = installBtn?.text?.toString() == "Update"
                }
                ok
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "addons:dialog_install")!!.performClick()
            }
            E2E.waitUntil(desc = "Addon D updated to v1.2.4 cleanly", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val verTv = E2E.findByTag(act.window.decorView, "addons:version:fake.addon.d") as? TextView
                    ok = verTv?.text?.toString() == "v1.2.4"
                }
                ok
            }
        }
    }
}
