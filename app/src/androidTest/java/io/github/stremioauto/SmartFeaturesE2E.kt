package io.github.stremioauto

import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Switch
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.data.DiagnosticsExporter
import io.github.stremioauto.data.FallbackStreamRef
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SkipSegment
import io.github.stremioauto.offline.DownloadSourceKind
import io.github.stremioauto.offline.DownloadStartResult
import io.github.stremioauto.offline.DownloadStatus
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
class SmartFeaturesE2E {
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
        AppGraph.get(E2E.targetCtx).downloads.clearAll()
        CarLink.resetForTest()
        fake.close()
    }

    @Test
    fun carAudioOnlyDriveModeSettingPlayBestAndVideoToggle() {
        val app = AppGraph.get(E2E.targetCtx)
        app.settings.audioOnlyDriveModeInCar = true

        val h = CarHarness(800, 480, 160).also { harness = it }

        // Open movie detail and tap one-tap "Play Best" CTA
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "detail:play_best button visible on car detail") {
            E2E.findByTag(h.host.rootView, "detail:play_best") != null
        }
        h.clickTag("detail:play_best")

        // Audio-Only Drive Mode automatically activates in car and plays audio smoothly
        E2E.waitUntil(timeoutMs = 20_000L, desc = "car player playing in audio-only drive mode") {
            val p = h.host.player ?: return@waitUntil false
            h.host.inPlayer &&
                p.playbackState == Player.STATE_READY &&
                p.isPlaying &&
                p.isAudioOnlyMode &&
                E2E.findByTag(h.host.rootView, "player:drive_mode_panel") != null &&
                E2E.findByTag(h.host.rootView, "player:drive_mode_exit") != null
        }
        Thread.sleep(400)
        h.shot("car-audio-drive-mode")

        // Tap "Switch to Video" inside Drive Mode -> exits audio-only mode and restores video
        h.clickTag("player:drive_mode_exit")
        E2E.waitUntil(desc = "switched back to video playback") {
            val p = h.host.player ?: return@waitUntil false
            val pp = h.host.playerPage ?: return@waitUntil false
            !p.isAudioOnlyMode && !pp.isAudioOnlyDriveModeVisible && p.isPlaying
        }
    }

    @Test
    fun autoFailoverRecoversFromDeadPrimaryStream() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        val deadPrimaryReq = PlayRequest(
            metaId = FakeStremio.MOVIE_ID,
            type = "movie",
            videoId = FakeStremio.MOVIE_ID,
            name = "Fake Movie 1",
            streamJson = """{"url":"http://127.0.0.1:1/dead-primary.mp4","name":"Broken Stream"}""",
            addonName = "Broken Addon",
            fallbackStreams = listOf(
                FallbackStreamRef(
                    streamJson = """{"url":"${fake.baseUrl}/media/long_1080p_lowbitrate.mp4","name":"Backup Direct"}""",
                    addonName = "Backup Addon",
                    addonId = "fake.addon.b",
                ),
            ),
        )
        E2E.runOnMain { h.host.play(deadPrimaryReq) }

        E2E.waitUntil(timeoutMs = 20_000L, desc = "auto-failover switched to backup stream and started playing") {
            val p = h.host.player ?: return@waitUntil false
            p.playbackState == Player.STATE_READY &&
                p.isPlaying &&
                p.lastError == null &&
                p.currentRequest?.addonName == "Backup Addon"
        }
        assertTrue(
            "Error panel must remain hidden after successful failover",
            E2E.callOnMain { h.host.playerPage?.errorPanel?.visibility != View.VISIBLE },
        )
    }

    @Test
    fun phonePlayerSkipIntroSleepTimerSubSyncAndTouchLock() {
        val epReq = PlayRequest(
            metaId = FakeStremio.SERIES_ID,
            type = "series",
            videoId = "${FakeStremio.SERIES_ID}:1:1",
            name = "Fake Series",
            episodeLabel = "S1E1 · Pilot",
            streamJson = """{"url":"${fake.baseUrl}/media/long_1080p_lowbitrate.mp4","name":"Direct 1080p"}""",
            addonName = "Addon A",
        )
        PhonePlayerActivity.start(E2E.targetCtx, epReq)

        E2E.waitUntil(timeoutMs = 20_000L, desc = "PhonePlayerActivity playing episode") {
            val pa = PhonePlayerActivity.activeInstance
            pa != null && !pa.isFinishing && pa.player.playbackState == Player.STATE_READY && pa.player.isPlaying
        }

        // 1. Seek to 5s -> "+85s Skip Intro" pill appears on episode playback
        E2E.runOnMain { PhonePlayerActivity.activeInstance!!.player.seekTo(5_000L) }
        E2E.waitUntil(desc = "Skip Intro floating pill visible on episode") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            E2E.findByTag(pa.playerPage.view, "player:skip_intro") != null
        }

        // 2. Sleep timer cycling in bottom dock
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            pa.playerPage.showOverlayTemporarily()
        }
        E2E.waitUntil(desc = "sleep button visible in overlay") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            E2E.findByTag(pa.playerPage.view, "player:sleep_btn") != null
        }
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "player:sleep_btn")!!.performClick()
        }
        assertEquals("Sleep: Ep end", E2E.callOnMain { PhonePlayerActivity.activeInstance!!.playerPage.activeSleepModeLabel })
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "player:sleep_btn")!!.performClick()
        }
        assertEquals("Sleep: 15m", E2E.callOnMain { PhonePlayerActivity.activeInstance!!.playerPage.activeSleepModeLabel })

        // 3. Subtitle sync ±250ms controls in track picker (shifts real FakeStremio subs_en.srt)
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "player:tracks_btn")!!.performClick()
        }
        E2E.waitUntil(desc = "subtitle sync controls visible in tracks panel") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            E2E.findByTag(pa.playerPage.view, "track:sub_delay_plus") != null &&
                E2E.findByTag(pa.playerPage.view, "track:sub_delay_minus") != null &&
                E2E.findByTag(pa.playerPage.view, "track:sub_delay_label") != null
        }
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "track:sub_delay_plus")!!.performClick()
        }
        E2E.waitUntil(desc = "subtitle delay shifted to +250ms") {
            PhonePlayerActivity.activeInstance?.player?.subtitleDelayMs == 250L
        }
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "track:sub_delay_reset")!!.performClick()
        }
        E2E.waitUntil(desc = "subtitle delay reset to 0ms") {
            PhonePlayerActivity.activeInstance?.player?.subtitleDelayMs == 0L
        }
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "player:tracks_close")!!.performClick()
        }

        // 4. Touch Lock locks overlay and reveals floating Unlock button
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            pa.playerPage.showOverlayTemporarily()
            E2E.findByTag(pa.playerPage.view, "player:lock_btn")!!.performClick()
        }
        E2E.waitUntil(desc = "touch lock active with floating unlock pill") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            pa.touchLocked &&
                pa.playerPage.overlay.visibility != View.VISIBLE &&
                E2E.findByTag(pa.playerPage.view, "player:unlock_btn") != null
        }
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "player:unlock_btn")!!.performClick()
        }
        E2E.waitUntil(desc = "touch lock unlocked and overlay restored") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            !pa.touchLocked && pa.playerPage.overlay.visibility == View.VISIBLE
        }

        // 5. Tap "+85s Skip Intro" floating pill -> jumps forward +85s and hides the pill
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            pa.player.seekTo(5_000L)
            pa.playerPage.overlay.visibility = View.GONE
        }
        E2E.waitUntil(desc = "Skip Intro pill visible before tap") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            E2E.findByTag(pa.playerPage.view, "player:skip_intro") != null
        }
        Thread.sleep(200)
        E2E.phoneShot("phone-player-skip-intro")
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            E2E.findByTag(pa.playerPage.view, "player:skip_intro")!!.performClick()
        }
        E2E.waitUntil(desc = "Skip Intro jumped +85s and hid pill") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            pa.player.positionMs >= 80_000L && E2E.findByTag(pa.playerPage.view, "player:skip_intro") == null
        }
    }

    @Test
    fun settingsSmartControlsAndDiagnosticsReport() {
        val app = AppGraph.get(E2E.targetCtx)
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { act ->
                val root = act.window.decorView
                assertNotNull(E2E.findByTag(root, "settings:sub_color"))
                assertNotNull(E2E.findByTag(root, "settings:sub_bg"))
                assertNotNull(E2E.findByTag(root, "settings:sub_edge"))
                assertNotNull(E2E.findByTag(root, "settings:auto_pick_enabled"))
                assertNotNull(E2E.findByTag(root, "settings:auto_pick_res"))
                assertNotNull(E2E.findByTag(root, "settings:auto_failover"))
                assertNotNull(E2E.findByTag(root, "settings:skip_intro"))
                assertNotNull(E2E.findByTag(root, "settings:auto_skip_intro"))
                assertNotNull(E2E.findByTag(root, "settings:customize_home"))
                assertNotNull(E2E.findByTag(root, "settings:export_diag"))

                val driveSwitch = E2E.findByTag(root, "settings:audio_only_drive_mode") as Switch
                assertFalse(app.settings.audioOnlyDriveModeInCar)
                driveSwitch.performClick()
                assertTrue(app.settings.audioOnlyDriveModeInCar)
            }
        }
        val reportFile = DiagnosticsExporter.writeReportFile(E2E.targetCtx, app)
        assertTrue("Diagnostics file should exist", reportFile.isFile)
        val text = reportFile.readText()
        assertTrue(text.contains("Stremio Auto Diagnostics"))
        assertTrue(text.contains("audioOnlyCar=true"))
        assertFalse("Diagnostics report must not leak authKey", text.contains("authKey"))
    }

    @Test
    fun roadTripBatchDownloadAndCustomHomeRows() {
        val app = AppGraph.get(E2E.targetCtx)
        // Allow batch download without cellular prompt on emulator and hide the movies catalog row
        app.settings.downloadWifiOnly = false
        app.settings.hiddenHomeRows = setOf("fake.addon.a:movie:top")

        val h = CarHarness(800, 480, 160).also { harness = it }

        // 1. Custom Home rows: hidden "Popular Movies" row does not appear, while "Popular Series" does
        E2E.waitUntil(desc = "series catalog row loaded while hidden movie row absent") {
            E2E.findByTag(h.host.rootView, "row:fake.addon.a:series:top") != null &&
                E2E.findByTag(h.host.rootView, "poster:${FakeStremio.SERIES_ID}") != null
        }
        assertNull(
            "Hidden catalog row should not be rendered on Home",
            E2E.callOnMain { E2E.findByTag(h.host.rootView, "row:fake.addon.a:movie:top") },
        )

        // 2. Open Fake Series -> tap Road Trip Pack ("Next 3") -> queues 3 episodes
        h.clickTag("poster:${FakeStremio.SERIES_ID}")
        E2E.waitUntil(desc = "series detail with batch_download pill visible") {
            E2E.findByTag(h.host.rootView, "detail:batch_download") != null
        }
        h.clickTag("detail:batch_download")

        E2E.waitUntil(timeoutMs = 15_000L, desc = "Road Trip Pack queued 3 episodes", onMain = false) {
            val recs = app.downloads.findByMetaId(FakeStremio.SERIES_ID)
            recs.size == 3 && recs.all { it.status != DownloadStatus.FAILED }
        }
        val queuedIds = app.downloads.findByMetaId(FakeStremio.SERIES_ID).map { it.videoId }.toSet()
        assertTrue(queuedIds.contains("${FakeStremio.SERIES_ID}:1:1"))
        assertTrue(queuedIds.contains("${FakeStremio.SERIES_ID}:1:2"))
        assertTrue(queuedIds.contains("${FakeStremio.SERIES_ID}:1:3"))
        assertNotNull(E2E.callOnMain { E2E.findByTag(h.host.rootView, "detail:batch_download") })
        assertFalse(app.downloads.all().isEmpty())
    }

    @Test
    fun hlsOfflineDownloadAndZeroNetworkPlayback() {
        val app = AppGraph.get(E2E.targetCtx)
        app.settings.downloadWifiOnly = false

        val hlsReq = PlayRequest(
            metaId = FakeStremio.MOVIE_ID,
            type = "movie",
            videoId = FakeStremio.MOVIE_ID,
            name = "Fake HLS Movie",
            streamJson = """{"url":"${fake.baseUrl}/hls/master.m3u8","name":"HLS 1080p"}""",
            addonName = "Addon A",
        )
        val res = app.downloads.enqueue(hlsReq, meta = null, allowCellular = true)
        assertTrue("Expected Started, got $res", res is DownloadStartResult.Started)
        val dlId = (res as DownloadStartResult.Started).record.id

        // Wait for HLS master + 3 AAC segments to complete offline
        E2E.waitUntil(timeoutMs = 20_000L, desc = "HLS offline download completed", onMain = false) {
            val rec = app.downloads.get(dlId)
            rec?.status == DownloadStatus.COMPLETED
        }
        val completed = app.downloads.get(dlId)!!
        assertEquals(DownloadSourceKind.HLS, completed.sourceKind)
        assertTrue("Expected usedSpaceBytes > 5000, got ${app.downloads.usedSpaceBytes()}", app.downloads.usedSpaceBytes() > 5_000L)

        // Shut down FakeStremio completely -> verify zero-network offline HLS playback in CarPlayer
        fake.close()
        val h = CarHarness(800, 480, 160).also { harness = it }
        E2E.runOnMain { h.host.play(completed.toPlayRequest()) }
        E2E.waitUntil(timeoutMs = 20_000L, desc = "offline HLS playing with zero network") {
            val p = h.host.player ?: return@waitUntil false
            p.playbackState == Player.STATE_READY &&
                p.isPlaying &&
                p.isPlayingOffline &&
                p.lastError == null
        }
    }

    @Test
    fun searchHistoryPhoneDropdownAndCarChips() {
        val app = AppGraph.get(E2E.targetCtx)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            E2E.waitUntil(desc = "phone board loaded", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "phone:search_input") != null
                }
                ok
            }

            // Submit two searches: "Movie 1" then "Series"
            scenario.onActivity { act ->
                val input = E2E.findByTag(act.window.decorView, "phone:search_input") as EditText
                input.setText("Movie 1")
                input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            E2E.waitUntil(desc = "search results for Movie 1", onMain = false) {
                app.settings.searchHistory().firstOrNull() == "Movie 1"
            }

            scenario.onActivity { act ->
                val input = E2E.findByTag(act.window.decorView, "phone:search_input") as EditText
                input.setText("Series")
                input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            E2E.waitUntil(desc = "search results for Series with history chip bar", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = app.settings.searchHistory() == listOf("Series", "Movie 1") &&
                        E2E.findByTag(act.window.decorView, "search_history:chip:0") != null
                }
                ok
            }

            // Clear search text and focus search_input -> Phone search history dropdown appears
            scenario.onActivity { act ->
                val input = E2E.findByTag(act.window.decorView, "phone:search_input") as EditText
                input.setText("")
                input.requestFocus()
                input.performClick()
            }
            E2E.waitUntil(desc = "phone search history dropdown visible", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    val root = act.window.decorView
                    ok = E2E.findByTag(root, "phone:search_history") != null &&
                        E2E.findByTag(root, "search_history:item:0") != null &&
                        E2E.findByTag(root, "search_history:item:1") != null
                }
                ok
            }
            Thread.sleep(200)
            E2E.phoneShot("phone-search-history")

            // Tap second item ("Movie 1") -> re-runs search and promotes "Movie 1" to top
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "search_history:item:1")!!.performClick()
            }
            E2E.waitUntil(desc = "Movie 1 promoted to top of search history", onMain = false) {
                app.settings.searchHistory() == listOf("Movie 1", "Series")
            }

            // Remove item & clear history
            scenario.onActivity { act ->
                val input = E2E.findByTag(act.window.decorView, "phone:search_input") as EditText
                input.setText("")
                input.requestFocus()
                input.performClick()
            }
            E2E.waitUntil(desc = "dropdown re-opened", onMain = false) {
                var ok = false
                scenario.onActivity { act ->
                    ok = E2E.findByTag(act.window.decorView, "search_history:remove:0") != null
                }
                ok
            }
            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "search_history:remove:0")!!.performClick()
            }
            assertEquals(listOf("Series"), app.settings.searchHistory())

            scenario.onActivity { act ->
                E2E.findByTag(act.window.decorView, "search_history:clear")!!.performClick()
            }
            assertTrue(app.settings.searchHistory().isEmpty())
        }

        // Verify Car SearchResultsPage also displays recent-search chips
        val h = CarHarness(800, 480, 160).also { harness = it }
        E2E.runOnMain { h.host.showSearch("Movie 1") }
        E2E.runOnMain { h.host.showSearch("Series") }
        E2E.waitUntil(desc = "car search results history chip bar visible") {
            E2E.findByTag(h.host.rootView, "search:history_bar") != null &&
                E2E.findByTag(h.host.rootView, "search_history:chip:0") != null
        }
    }

    @Test
    fun handsFreeAutoSkipIntroSkipsOnceAndAllowsRewind() {
        val app = AppGraph.get(E2E.targetCtx)
        app.settings.autoSkipIntro = true

        val epReq = PlayRequest(
            metaId = FakeStremio.SERIES_ID,
            type = "series",
            videoId = "${FakeStremio.SERIES_ID}:1:2",
            name = "Fake Series",
            episodeLabel = "S1E2 · The Second Chapter",
            streamJson = """{"url":"${fake.baseUrl}/media/long_1080p_lowbitrate.mp4","name":"Direct 1080p"}""",
            addonName = "Addon A",
        )
        PhonePlayerActivity.start(E2E.targetCtx, epReq)

        E2E.waitUntil(timeoutMs = 20_000L, desc = "PhonePlayerActivity playing for auto-skip test") {
            val pa = PhonePlayerActivity.activeInstance
            pa != null && !pa.isFinishing && pa.player.playbackState == Player.STATE_READY && pa.player.isPlaying
        }

        // Inject verified intro segment [10s..45s] and seek into it at 12s -> auto-skips to >= 44s!
        E2E.runOnMain {
            val pa = PhonePlayerActivity.activeInstance!!
            pa.player.seekTo(12_000L)
            pa.playerPage.injectSkipSegmentsForTest(
                listOf(SkipSegment(type = "intro", label = "Intro", startMs = 10_000L, endMs = 45_000L)),
            )
        }
        E2E.waitUntil(desc = "hands-free auto-skip jumped past intro end (45s)") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            pa.player.positionMs >= 44_000L
        }

        // Rewind deliberately back into the already-skipped intro (15s) -> must NOT loop-skip; shows manual pill instead!
        E2E.runOnMain {
            PhonePlayerActivity.activeInstance!!.player.seekTo(15_000L)
        }
        E2E.waitUntil(desc = "manual Skip Intro pill shown after rewinding into already-skipped intro") {
            val pa = PhonePlayerActivity.activeInstance ?: return@waitUntil false
            val pos = pa.player.positionMs
            pos in 14_000L..25_000L && E2E.findByTag(pa.playerPage.view, "player:skip_intro") != null
        }
    }
}
