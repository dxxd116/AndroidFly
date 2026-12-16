package dev.androidfly.driver

import dev.androidfly.engine.Box
import dev.androidfly.engine.Direction
import kotlin.math.roundToInt

internal data class Swipe(val startX: Float, val startY: Float, val endX: Float, val endY: Float)

/** Find a swipe entirely inside the app and outside windows above it (including the IME). */
internal fun safeSwipe(area: Box, obstacles: List<Box>, direction: Direction, density: Float): Swipe? {
    if (obstacles.size > 32) return null
    var available = listOf(area).filter { it.right > it.left && it.bottom > it.top }
    for (obstacle in obstacles) {
        available = available.flatMap { rect ->
            val left = maxOf(rect.left, obstacle.left)
            val top = maxOf(rect.top, obstacle.top)
            val right = minOf(rect.right, obstacle.right)
            val bottom = minOf(rect.bottom, obstacle.bottom)
            if (left >= right || top >= bottom) {
                listOf(rect)
            } else {
                listOf(
                    Box(rect.left, rect.top, rect.right, top),
                    Box(rect.left, bottom, rect.right, rect.bottom),
                    Box(rect.left, top, left, bottom),
                    Box(right, top, rect.right, bottom),
                ).filter { it.right > it.left && it.bottom > it.top }
            }
        }.sortedByDescending { (it.right - it.left).toLong() * (it.bottom - it.top) }.take(32)
    }
    val margin = (16 * density).roundToInt().coerceAtLeast(1)
    val minCross = (48 * density).roundToInt()
    val minTravel = (96 * density).roundToInt()
    val vertical = direction == Direction.UP || direction == Direction.DOWN
    val rect = available.filter {
        val width = it.right - it.left - 2 * margin
        val height = it.bottom - it.top - 2 * margin
        if (vertical) width >= minCross && height >= minTravel else height >= minCross && width >= minTravel
    }.maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) } ?: return null

    val centerX = (rect.left + rect.right) / 2f
    val centerY = (rect.top + rect.bottom) / 2f
    val span = if (vertical) rect.bottom - rect.top - 2 * margin else rect.right - rect.left - 2 * margin
    val travel = minOf(span * 0.6f, 500 * density)
    val half = travel / 2
    return when (direction) {
        Direction.DOWN -> Swipe(centerX, centerY + half, centerX, centerY - half)
        Direction.UP -> Swipe(centerX, centerY - half, centerX, centerY + half)
        Direction.RIGHT -> Swipe(centerX + half, centerY, centerX - half, centerY)
        Direction.LEFT -> Swipe(centerX - half, centerY, centerX + half, centerY)
    }
}
