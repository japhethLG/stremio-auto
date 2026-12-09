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
 * Uses zero per-frame heap allocations (inline primitive Float math) to avoid GC pressure at 48 kHz.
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

        if (encoding == C.ENCODING_PCM_16BIT) {
            for (f in 0 until frames) {
                val base = pos + f * frameBytes
                val l: Float
                val r: Float
                when (inCh) {
                    3 -> {
                        val fl = inputBuffer.getShort(base).toFloat()
                        val fr = inputBuffer.getShort(base + 2).toFloat()
                        val fc = inputBuffer.getShort(base + 4).toFloat()
                        l = (fl + SQRT_HALF * fc) * 0.5858f
                        r = (fr + SQRT_HALF * fc) * 0.5858f
                    }
                    4 -> {
                        val fl = inputBuffer.getShort(base).toFloat()
                        val fr = inputBuffer.getShort(base + 2).toFloat()
                        val rl = inputBuffer.getShort(base + 4).toFloat()
                        val rr = inputBuffer.getShort(base + 6).toFloat()
                        l = (fl + SQRT_HALF * rl) * 0.5858f
                        r = (fr + SQRT_HALF * rr) * 0.5858f
                    }
                    5 -> {
                        val fl = inputBuffer.getShort(base).toFloat()
                        val fr = inputBuffer.getShort(base + 2).toFloat()
                        val fc = inputBuffer.getShort(base + 4).toFloat()
                        val rl = inputBuffer.getShort(base + 6).toFloat()
                        val rr = inputBuffer.getShort(base + 8).toFloat()
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * rl) * 0.4142f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * rr) * 0.4142f
                    }
                    6 -> {
                        val fl = inputBuffer.getShort(base).toFloat()
                        val fr = inputBuffer.getShort(base + 2).toFloat()
                        val fc = inputBuffer.getShort(base + 4).toFloat()
                        val sl = inputBuffer.getShort(base + 8).toFloat()
                        val sr = inputBuffer.getShort(base + 10).toFloat()
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * sl) * 0.4142f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * sr) * 0.4142f
                    }
                    7 -> {
                        val fl = inputBuffer.getShort(base).toFloat()
                        val fr = inputBuffer.getShort(base + 2).toFloat()
                        val fc = inputBuffer.getShort(base + 4).toFloat()
                        val bc = inputBuffer.getShort(base + 8).toFloat()
                        val sl = inputBuffer.getShort(base + 10).toFloat()
                        val sr = inputBuffer.getShort(base + 12).toFloat()
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * sl + 0.5f * bc) * 0.343f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * sr + 0.5f * bc) * 0.343f
                    }
                    8 -> {
                        val fl = inputBuffer.getShort(base).toFloat()
                        val fr = inputBuffer.getShort(base + 2).toFloat()
                        val fc = inputBuffer.getShort(base + 4).toFloat()
                        val bl = inputBuffer.getShort(base + 8).toFloat()
                        val br = inputBuffer.getShort(base + 10).toFloat()
                        val sl = inputBuffer.getShort(base + 12).toFloat()
                        val sr = inputBuffer.getShort(base + 14).toFloat()
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * bl + SQRT_HALF * sl) * 0.32f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * br + SQRT_HALF * sr) * 0.32f
                    }
                    else -> {
                        var lSum = 0f
                        var rSum = 0f
                        var lCnt = 0
                        var rCnt = 0
                        for (c in 0 until inCh) {
                            val v = inputBuffer.getShort(base + c * 2).toFloat()
                            if (c % 2 == 0) { lSum += v; lCnt++ } else { rSum += v; rCnt++ }
                        }
                        l = if (lCnt > 0) lSum / lCnt else 0f
                        r = if (rCnt > 0) rSum / rCnt else 0f
                    }
                }
                out.putShort(l.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                out.putShort(r.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        } else {
            for (f in 0 until frames) {
                val base = pos + f * frameBytes
                val l: Float
                val r: Float
                when (inCh) {
                    3 -> {
                        val fl = inputBuffer.getFloat(base)
                        val fr = inputBuffer.getFloat(base + 4)
                        val fc = inputBuffer.getFloat(base + 8)
                        l = (fl + SQRT_HALF * fc) * 0.5858f
                        r = (fr + SQRT_HALF * fc) * 0.5858f
                    }
                    4 -> {
                        val fl = inputBuffer.getFloat(base)
                        val fr = inputBuffer.getFloat(base + 4)
                        val rl = inputBuffer.getFloat(base + 8)
                        val rr = inputBuffer.getFloat(base + 12)
                        l = (fl + SQRT_HALF * rl) * 0.5858f
                        r = (fr + SQRT_HALF * rr) * 0.5858f
                    }
                    5 -> {
                        val fl = inputBuffer.getFloat(base)
                        val fr = inputBuffer.getFloat(base + 4)
                        val fc = inputBuffer.getFloat(base + 8)
                        val rl = inputBuffer.getFloat(base + 12)
                        val rr = inputBuffer.getFloat(base + 16)
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * rl) * 0.4142f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * rr) * 0.4142f
                    }
                    6 -> {
                        val fl = inputBuffer.getFloat(base)
                        val fr = inputBuffer.getFloat(base + 4)
                        val fc = inputBuffer.getFloat(base + 8)
                        val sl = inputBuffer.getFloat(base + 16)
                        val sr = inputBuffer.getFloat(base + 20)
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * sl) * 0.4142f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * sr) * 0.4142f
                    }
                    7 -> {
                        val fl = inputBuffer.getFloat(base)
                        val fr = inputBuffer.getFloat(base + 4)
                        val fc = inputBuffer.getFloat(base + 8)
                        val bc = inputBuffer.getFloat(base + 16)
                        val sl = inputBuffer.getFloat(base + 20)
                        val sr = inputBuffer.getFloat(base + 24)
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * sl + 0.5f * bc) * 0.343f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * sr + 0.5f * bc) * 0.343f
                    }
                    8 -> {
                        val fl = inputBuffer.getFloat(base)
                        val fr = inputBuffer.getFloat(base + 4)
                        val fc = inputBuffer.getFloat(base + 8)
                        val bl = inputBuffer.getFloat(base + 16)
                        val br = inputBuffer.getFloat(base + 20)
                        val sl = inputBuffer.getFloat(base + 24)
                        val sr = inputBuffer.getFloat(base + 28)
                        l = (fl + SQRT_HALF * fc + SQRT_HALF * bl + SQRT_HALF * sl) * 0.32f
                        r = (fr + SQRT_HALF * fc + SQRT_HALF * br + SQRT_HALF * sr) * 0.32f
                    }
                    else -> {
                        var lSum = 0f
                        var rSum = 0f
                        var lCnt = 0
                        var rCnt = 0
                        for (c in 0 until inCh) {
                            val v = inputBuffer.getFloat(base + c * 4)
                            if (c % 2 == 0) { lSum += v; lCnt++ } else { rSum += v; rCnt++ }
                        }
                        l = if (lCnt > 0) lSum / lCnt else 0f
                        r = if (rCnt > 0) rSum / rCnt else 0f
                    }
                }
                out.putFloat(l.coerceIn(-1f, 1f))
                out.putFloat(r.coerceIn(-1f, 1f))
            }
        }

        inputBuffer.position(pos + frames * frameBytes)
        out.flip()
    }

    companion object {
        private const val SQRT_HALF = 0.70710677f
    }
}
