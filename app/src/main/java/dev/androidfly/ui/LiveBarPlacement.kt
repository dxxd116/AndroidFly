package dev.androidfly.ui

import dev.androidfly.engine.Box

/** Keep the measured bar on screen and, when possible, clear of the target. */
internal fun liveBarTop(preferred: Box, topLimit: Int, bottomLimit: Int, gap: Int, target: Box?): Int {
    val height = (preferred.bottom.toLong() - preferred.top).coerceAtLeast(0)
    val minTop = topLimit.toLong()
    val maxTop = (bottomLimit.toLong() - height).coerceAtLeast(minTop)
    val top = preferred.top.toLong().coerceIn(minTop, maxTop)
    if (height == 0L || preferred.left >= preferred.right || target == null ||
        target.left >= target.right || target.top >= target.bottom ||
        preferred.right <= target.left || target.right <= preferred.left
    ) return top.toInt()

    // Prefer the requested clearance. If that cannot fit, leave one pixel when
    // possible, then allow touching edges before giving up on clearing the target.
    for (clearance in intArrayOf(gap.coerceAtLeast(0), 1, 0).distinct()) {
        val above = minOf(top, target.top.toLong() - height - clearance).takeIf { it >= minTop }
        val below = maxOf(top, target.bottom.toLong() + clearance).takeIf { it <= maxTop }
        if (above != null && below != null) {
            return (if (top - above <= below - top) above else below).toInt()
        }
        if (above != null) return above.toInt()
        if (below != null) return below.toInt()
    }
    return top.toInt()
}
