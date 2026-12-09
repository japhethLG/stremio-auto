package io.github.stremioauto.player

import kotlin.math.abs

/**
 * Car video gesture math adapted from yt-auto (MIT, Evandro Begati).
 */
object Gestures {
    fun clock(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return if (s >= 3600) {
            "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        } else {
            "%d:%02d".format(s / 60, s % 60)
        }
    }

    /**
     * Android Auto translates a double-tap on a navigation surface into onScale(factor = 2f).
     * Returns -10 on the left half, +10 on the right half, or 0 if ignored.
     */
    fun doubleTapSkip(inPlayer: Boolean, scale: Float, x: Float, y: Float, playerRect: List<Float>?): Int {
        if (!inPlayer || scale != 2f || playerRect == null || playerRect.size < 4) return 0
        val (l, t, r, b) = playerRect
        if (x !in l..r || y !in t..b) return 0
        return if (x < (l + r) / 2f) -10 else 10
    }

    /** Accumulate double-taps on the same side within 1 second. */
    fun addSkip(total: Int, atMs: Long, skip: Int, nowMs: Long): Int =
        if (total != 0 && (total > 0) == (skip > 0) && nowMs - atMs <= 1000L) total + skip else skip

    /** Tap inside seek bar bounds -> target ms, or null if outside. */
    fun barTapMs(x: Float, y: Float, barRect: List<Float>?, durationMs: Long): Long? {
        if (barRect == null || barRect.size < 4 || durationMs <= 0L) return null
        val (l, t, r, b) = barRect
        if (r <= l || x !in l..r || y !in t..b) return null
        return ((x - l) / (r - l) * durationMs).toLong().coerceIn(0L, durationMs)
    }

    fun dragSeeks(inPlayer: Boolean, durationMs: Long, dx: Float, dy: Float): Boolean =
        inPlayer && durationMs > 0L && abs(dx) > abs(dy)

    /** Full width = full video duration. [fingerDx] > 0 drags right (forward). */
    fun dragTargetMs(startMs: Long, fingerDx: Float, width: Float, durationMs: Long): Long {
        if (width <= 0f || durationMs <= 0L) return startMs.coerceAtLeast(0L)
        return (startMs + (fingerDx / width) * durationMs).toLong().coerceIn(0L, durationMs)
    }

    fun dragLabel(targetMs: Long, durationMs: Long, startMs: Long): Pair<String, String> {
        val diff = targetMs / 1000L - startMs / 1000L
        val sign = if (diff < 0) "-" else "+"
        return "${clock(targetMs / 1000L)} / ${clock(durationMs / 1000L)}" to "$sign${clock(abs(diff))}"
    }
}
