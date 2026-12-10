package io.github.stremioauto

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.stremioauto.player.CarPlayer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class CarFormatsE2E {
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
    fun mkvEmbeddedSrtExternalSrtAndFfmpegAc3DtsDecodeCleanly() {
        val h = CarHarness(800, 480, 160).also { harness = it }

        // Verify Android Auto audio pipeline configuration: USAGE_MEDIA + MOVIE + full volume + active MediaSession
        E2E.runOnMain {
            val exo = h.host.player!!.exoPlayer
            assertEquals(C.USAGE_MEDIA, exo.audioAttributes.usage)
            assertEquals(C.AUDIO_CONTENT_TYPE_MOVIE, exo.audioAttributes.contentType)
            assertEquals(1.0f, exo.volume, 0.001f)
            assertTrue("Shared MediaSession should be active", CarLink.mediaSession(E2E.targetCtx).isActive)
        }

        // Open the movie: its streams are listed on the detail page
        h.clickTag("poster:${FakeStremio.MOVIE_ID}")
        E2E.waitUntil(desc = "streams list loaded") {
            E2E.findByTag(h.host.rootView, "stream:3") != null
        }

        // 1. MKV with embedded SRT + external SRT from Addon B
        h.clickTag("stream:1")
        E2E.waitUntil(timeoutMs = 15_000L, desc = "MKV with SRT ready with subtitle tracks") {
            val p = h.host.player ?: return@waitUntil false
            val st = p.playbackState
            (st == Player.STATE_READY || st == Player.STATE_ENDED) &&
                p.subtitleTracks().count { !it.isOff } >= 2
        }
        val subs = E2E.callOnMain { h.host.player!!.subtitleTracks() }
        assertTrue("Expected external Addon B subtitle track in $subs", subs.any { it.label.contains("Addon B", ignoreCase = true) })

        // Select the first non-Off text track and verify selection
        val firstSub = subs.first { !it.isOff }
        E2E.runOnMain { h.host.player!!.selectSubtitleTrack(firstSub) }
        E2E.waitUntil(desc = "text track selected") {
            h.host.player!!.hasSelectedTextTrack()
        }
        assertNull(E2E.callOnMain { h.host.player!!.lastError })
        h.shot("car-formats-srt")

        // Back to Streams
        E2E.runOnMain { h.host.back() }
        E2E.waitUntil(desc = "back to streams") { !h.host.inPlayer }

        // 2. AC3 audio MP4 (proves Jellyfin FFmpeg fallback)
        assertAudioFormatPlaysCleanly(h, streamTag = "stream:2", label = "AC3")

        // 3. DTS audio MKV (proves Jellyfin FFmpeg fallback)
        assertAudioFormatPlaysCleanly(h, streamTag = "stream:3", label = "DTS")
    }

    private fun assertAudioFormatPlaysCleanly(h: CarHarness, streamTag: String, label: String) {
        val readyWithAudio = AtomicBoolean(false)
        val listener = object : CarPlayer.Listener {
            override fun onStateChanged(playbackState: Int, isPlaying: Boolean) {
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    if (h.host.player?.hasSelectedAudioTrack() == true) readyWithAudio.set(true)
                }
            }
            override fun onTracksChanged() {
                if (h.host.player?.hasSelectedAudioTrack() == true) readyWithAudio.set(true)
            }
        }
        E2E.runOnMain { h.host.player!!.addListener(listener) }
        try {
            h.scrollToTag(streamTag)
            h.clickTag(streamTag)
            E2E.waitUntil(timeoutMs = 15_000L, desc = "$label reached READY with selected audio track") {
                val p = h.host.player ?: return@waitUntil false
                assertNull("$label playback error: ${p.lastError}", p.lastError)
                val st = p.playbackState
                (st == Player.STATE_READY || st == Player.STATE_ENDED) && (readyWithAudio.get() || p.hasSelectedAudioTrack())
            }
            assertNull(E2E.callOnMain { h.host.player!!.lastError })
            val sessionId = E2E.callOnMain { h.host.player!!.exoPlayer.audioSessionId }
            assertNotEquals("$label should have a valid audioSessionId", C.AUDIO_SESSION_ID_UNSET, sessionId)
        } finally {
            E2E.runOnMain {
                h.host.player?.removeListener(listener)
                h.host.back()
            }
            E2E.waitUntil(desc = "back to streams after $label") { !h.host.inPlayer }
        }
    }
}
