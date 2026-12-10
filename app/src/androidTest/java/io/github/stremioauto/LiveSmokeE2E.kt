package io.github.stremioauto

import android.content.Context
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.data.Settings
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveSmokeE2E {
    private var harness: CarHarness? = null

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @Test
    fun realStremioApiAndCinemetaBoardAndDetailLoad() {
        assumeTrue("Skipped unless -e live 1 is passed", E2E.isLiveEnabled())

        val ctx = E2E.targetCtx
        ctx.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        AppGraph.resetForTest()
        CarLink.resetForTest()

        val h = CarHarness(800, 480, 160).also { harness = it }

        try {
            E2E.waitUntil(timeoutMs = 25_000L, desc = "real Cinemeta Home rows loaded with posters") {
                val strip = E2E.findAllByTagPrefix(h.host.rootView, "row_strip:").firstOrNull() as? RecyclerView
                (strip?.adapter?.itemCount ?: 0) >= 5 &&
                    E2E.findAllByTagPrefix(h.host.rootView, "poster:").isNotEmpty()
            }
        } catch (t: Throwable) {
            val texts = E2E.callOnMain {
                val out = mutableListOf<String>()
                fun walk(v: android.view.View?) {
                    if (v == null || v.visibility != android.view.View.VISIBLE) return
                    if (v is android.widget.TextView && !v.text.isNullOrBlank()) out.add(v.text.toString())
                    if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
                walk(h.host.rootView)
                out.joinToString(" | ")
            }
            throw AssertionError("${t.message} — visible screen text: [$texts]", t)
        }
        h.shot("live-cinemeta-board")

        // Tap the first visible poster -> opens real MetaDetail
        val firstPosterTag = E2E.callOnMain {
            E2E.findAllByTagPrefix(h.host.rootView, "poster:").first().tag as String
        }
        h.clickTag(firstPosterTag)
        E2E.waitUntil(timeoutMs = 20_000L, desc = "real Cinemeta detail loaded") {
            E2E.findByTag(h.host.rootView, "page:detail") != null &&
                (E2E.findByTag(h.host.rootView, "streams:addon_filters") != null ||
                    E2E.findByTag(h.host.rootView, "detail:seasons") != null)
        }
        h.shot("live-cinemeta-detail")
        assertTrue(true)
    }
}
