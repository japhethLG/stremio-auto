package io.github.stremioauto.car

/**
 * Surface inset and strip rules adapted from yt-auto (MIT, Evandro Begati).
 */
object SurfaceRules {
    /**
     * Content bounds (left, top, right, bottom) on a [w] x [h] surface, from the host's visible area.
     * A side inset by <= 1/3 of the surface (auto-hiding action strips / margins) is covered so the
     * strips float over content; a deeper inset is a split-screen media card, so content stops at it.
     */
    fun contentBounds(w: Int, h: Int, area: List<Int>?): List<Int> {
        val full = listOf(0, 0, w, h)
        val (l, t, r, b) = area ?: return full
        val bounds = listOf(
            if (l > w / 3) l.coerceAtMost(w) else 0,
            if (t > h / 3) t.coerceAtMost(h) else 0,
            if (w - r > w / 3) r.coerceAtLeast(0) else w,
            if (h - b > h / 3) b.coerceAtLeast(0) else h,
        )
        return if (bounds[0] < bounds[2] && bounds[1] < bounds[3]) bounds else full
    }

    fun stripsShown(w: Int, h: Int, area: List<Int>?, stable: List<Int>?): Boolean {
        if (area == null || stable == null || contentBounds(w, h, area) != listOf(0, 0, w, h)) return false
        val (l, t, r, b) = area
        val (sl, st, sr, sb) = stable
        return l >= sl && t >= st && r <= sr && b <= sb
    }

    /** Keep action strips pinned while video is paused (requires Car API >= 4). */
    fun stripsPinned(inPlayer: Boolean, playing: Boolean, carApi: Int): Boolean =
        inPlayer && !playing && carApi >= 4

    /** Cap artwork dimensions so MediaMetadata crosses Binder comfortably (< 1 MB). */
    fun artSize(w: Int, h: Int, maxEdge: Int = 512): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return maxEdge to maxEdge
        val largest = maxOf(w, h)
        if (largest <= maxEdge) return w to h
        val scale = maxEdge.toFloat() / largest.toFloat()
        return (w * scale).toInt().coerceAtLeast(1) to (h * scale).toInt().coerceAtLeast(1)
    }
}
