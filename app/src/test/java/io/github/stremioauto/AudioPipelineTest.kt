package io.github.stremioauto

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import io.github.stremioauto.player.StereoDownmixAudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@OptIn(UnstableApi::class)
class AudioPipelineTest {

    @Test
    fun monoAndStereoPassThroughUnchanged() {
        val proc = StereoDownmixAudioProcessor()
        assertEquals(AudioFormat.NOT_SET, proc.configure(AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT)))
        assertFalse(proc.isActive)
        assertEquals(AudioFormat.NOT_SET, proc.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)))
        assertFalse(proc.isActive)
    }

    @Test
    fun downmixesFivePointOnePcm16PreservingCenterDialogueAndStereoSeparation() {
        val proc = StereoDownmixAudioProcessor()
        val outFmt = proc.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        assertEquals(2, outFmt.channelCount)
        assertEquals(48_000, outFmt.sampleRate)
        assertEquals(C.ENCODING_PCM_16BIT, outFmt.encoding)
        proc.flush()
        assertTrue(proc.isActive)

        // Frame 0: center-only dialogue (FL=0, FR=0, C=20000, LFE=0, SL=0, SR=0) -> equal L & R
        // Frame 1: left-only (FL=20000, rest=0) -> L > 0, R == 0
        // Frame 2: full-scale all channels (32767) -> clamped safely without overflow/wraparound
        val inBuf = ByteBuffer.allocateDirect(3 * 6 * 2).order(ByteOrder.nativeOrder())
        val frames = arrayOf(
            shortArrayOf(0, 0, 20000, 0, 0, 0),
            shortArrayOf(20000, 0, 0, 0, 0, 0),
            shortArrayOf(32767, 32767, 32767, 32767, 32767, 32767),
        )
        for (f in frames) for (s in f) inBuf.putShort(s)
        inBuf.flip()

        proc.queueInput(inBuf)
        val out = proc.output
        assertEquals(3 * 2 * 2, out.remaining())

        val l0 = out.short.toInt()
        val r0 = out.short.toInt()
        assertEquals("Center dialogue should split equally to L and R", l0, r0)
        assertTrue("Center dialogue should remain audible ($l0)", l0 > 5000)

        val l1 = out.short.toInt()
        val r1 = out.short.toInt()
        assertTrue("Left-only frame should have positive L ($l1)", l1 > 5000)
        assertEquals("Left-only frame should have 0 R", 0, r1)

        val l2 = out.short.toInt()
        val r2 = out.short.toInt()
        assertTrue("Full-scale frame must not wrap negative (L=$l2, R=$r2)", l2 > 20000 && r2 > 20000)
    }

    @Test
    fun downmixesFivePointOneFloatAndSevenPointOnePcm16Cleanly() {
        val procFloat = StereoDownmixAudioProcessor()
        val floatFmt = procFloat.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_FLOAT))
        assertEquals(2, floatFmt.channelCount)
        assertEquals(C.ENCODING_PCM_FLOAT, floatFmt.encoding)
        procFloat.flush()

        val fBuf = ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder())
        // FL=0, FR=0, C=1.0f, LFE=0, SL=0, SR=0
        for (v in floatArrayOf(0f, 0f, 1.0f, 0f, 0f, 0f)) fBuf.putFloat(v)
        fBuf.flip()
        procFloat.queueInput(fBuf)
        val fOut = procFloat.output
        val fl = fOut.float
        val fr = fOut.float
        assertTrue(abs(fl - fr) < 0.0001f)
        assertTrue("Float center should be audible and within [-1, 1]: $fl", fl in 0.2f..1.0f)

        val proc71 = StereoDownmixAudioProcessor()
        val fmt71 = proc71.configure(AudioFormat(48_000, 8, C.ENCODING_PCM_16BIT))
        assertEquals(2, fmt71.channelCount)
        proc71.flush()

        val buf71 = ByteBuffer.allocateDirect(8 * 2).order(ByteOrder.nativeOrder())
        // 7.1: FL=10000, FR=0, C=10000, LFE=0, BL=10000, BR=0, SL=10000, SR=0
        for (s in shortArrayOf(10000, 0, 10000, 0, 10000, 0, 10000, 0)) buf71.putShort(s)
        buf71.flip()
        proc71.queueInput(buf71)
        val out71 = proc71.output
        val l71 = out71.short.toInt()
        val r71 = out71.short.toInt()
        assertTrue("7.1 left-heavy mix should have L > R > 0 (L=$l71, R=$r71)", l71 > r71 && r71 > 1000)
    }
}
