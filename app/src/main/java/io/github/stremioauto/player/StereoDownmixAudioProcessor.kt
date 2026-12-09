package io.github.stremioauto.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Downmixes multichannel (3..8+ channel) PCM audio to 2-channel Stereo PCM using ITU-R BS.775
 * coefficients so Android Auto's strictly stereo PCM projection audio sink plays 5.1/7.1 movies
 * cleanly without dropping dialogue or going silent.
 *
 * Mono and stereo inputs pass straight through untouched (`AudioFormat.NOT_SET`).
 */
@OptIn(UnstableApi::class)
class StereoDownmixAudioProcessor : BaseAudioProcessor() {

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.channelCount <= 2) {
            return AudioFormat.NOT_SET
        }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioFormat.NOT_SET
        }
        return AudioFormat(inputAudioFormat.sampleRate, 2, inputAudioFormat.encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val inCh = inputAudioFormat.channelCount
        if (inCh <= 2) return
        val encoding = inputAudioFormat.encoding
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val frameBytes = inCh * bytesPerSample
        val remaining = inputBuffer.remaining()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * 2 * bytesPerSample)
        val pos = inputBuffer.position()
        val samples = FloatArray(inCh)

        if (encoding == C.ENCODING_PCM_16BIT) {
            for (f in 0 until frames) {
                val base = pos + f * frameBytes
                for (c in 0 until inCh) {
                    samples[c] = inputBuffer.getShort(base + c * 2).toFloat()
                }
                val (l, r) = downmix(samples, inCh)
                out.putShort(l.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                out.putShort(r.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        } else {
            for (f in 0 until frames) {
                val base = pos + f * frameBytes
                for (c in 0 until inCh) {
                    samples[c] = inputBuffer.getFloat(base + c * 4)
                }
                val (l, r) = downmix(samples, inCh)
                out.putFloat(l.coerceIn(-1f, 1f))
                out.putFloat(r.coerceIn(-1f, 1f))
            }
        }

        inputBuffer.position(pos + frames * frameBytes)
        out.flip()
    }

    private fun downmix(s: FloatArray, ch: Int): Pair<Float, Float> = when (ch) {
        // 3.0: FL, FR, C
        3 -> {
            val l = (s[0] + SQRT_HALF * s[2]) * 0.5858f
            val r = (s[1] + SQRT_HALF * s[2]) * 0.5858f
            l to r
        }
        // 4.0: FL, FR, RL, RR
        4 -> {
            val l = (s[0] + SQRT_HALF * s[2]) * 0.5858f
            val r = (s[1] + SQRT_HALF * s[3]) * 0.5858f
            l to r
        }
        // 5.0: FL, FR, C, RL, RR
        5 -> {
            val l = (s[0] + SQRT_HALF * s[2] + SQRT_HALF * s[3]) * 0.4142f
            val r = (s[1] + SQRT_HALF * s[2] + SQRT_HALF * s[4]) * 0.4142f
            l to r
        }
        // 5.1: FL, FR, C, LFE, SL, SR (standard ITU-R BS.775)
        6 -> {
            val l = (s[0] + SQRT_HALF * s[2] + SQRT_HALF * s[4]) * 0.4142f
            val r = (s[1] + SQRT_HALF * s[2] + SQRT_HALF * s[5]) * 0.4142f
            l to r
        }
        // 6.1: FL, FR, C, LFE, BC, SL, SR
        7 -> {
            val l = (s[0] + SQRT_HALF * s[2] + SQRT_HALF * s[5] + 0.5f * s[4]) * 0.343f
            val r = (s[1] + SQRT_HALF * s[2] + SQRT_HALF * s[6] + 0.5f * s[4]) * 0.343f
            l to r
        }
        // 7.1: FL, FR, C, LFE, BL, BR, SL, SR
        8 -> {
            val l = (s[0] + SQRT_HALF * s[2] + SQRT_HALF * s[4] + SQRT_HALF * s[6]) * 0.32f
            val r = (s[1] + SQRT_HALF * s[2] + SQRT_HALF * s[5] + SQRT_HALF * s[7]) * 0.32f
            l to r
        }
        else -> {
            var lSum = 0f
            var rSum = 0f
            var lCnt = 0
            var rCnt = 0
            for (c in 0 until ch) {
                if (c % 2 == 0) {
                    lSum += s[c]
                    lCnt++
                } else {
                    rSum += s[c]
                    rCnt++
                }
            }
            (if (lCnt > 0) lSum / lCnt else 0f) to (if (rCnt > 0) rSum / rCnt else 0f)
        }
    }

    companion object {
        private const val SQRT_HALF = 0.70710677f
    }
}
