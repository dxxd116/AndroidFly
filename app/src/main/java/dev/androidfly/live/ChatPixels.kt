package dev.androidfly.live

import dev.androidfly.engine.Box
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Locate the editor to redact its contents before sharing a window image. Only the
 * lower part of the app window immediately above [contentBottom] is inspected.
 * The input pixels are an unscaled, row-major ARGB window image.
 */
internal fun chatPixels(pixels: IntArray, bounds: Box, contentBottom: Int): Box? {
    val widthLong = bounds.right.toLong() - bounds.left
    val heightLong = bounds.bottom.toLong() - bounds.top
    if (widthLong !in 100..Int.MAX_VALUE.toLong() || heightLong !in 100..Int.MAX_VALUE.toLong() ||
        widthLong * heightLong != pixels.size.toLong() || contentBottom <= bounds.top || contentBottom > bounds.bottom
    ) return null
    val width = widthLong.toInt()
    val height = heightLong.toInt()
    val bottom = contentBottom - bounds.top
    val top = max(0, bottom - max(1, height * 11 / 100))
    val rows = bottom - top
    if (rows < width * 7 / 100) return null

    val flags = BooleanArray(width * rows)
    val edgeSamples = IntArray(6)
    val background = IntArray(rows)
    val edgeXs = intArrayOf(width / 100, width * 2 / 100, width * 3 / 100,
        width * 97 / 100, width * 98 / 100, width * 99 / 100)
    for (y in 0 until rows) {
        val source = (top + y) * width
        for (i in edgeXs.indices) edgeSamples[i] = luminance(pixels[source + edgeXs[i]])
        edgeSamples.sort()
        val bg = (edgeSamples[2] + edgeSamples[3]) / 2
        background[y] = bg
        val out = y * width
        for (x in 0 until width) {
            val color = pixels[source + x]
            val red = color ushr 16 and 255
            val greenChannel = color ushr 8 and 255
            val blue = color and 255
            val brightness = (77 * red + 150 * greenChannel + 29 * blue) shr 8
            flags[out + x] = brightness >= bg + 4 &&
                max(red, max(greenChannel, blue)) - min(red, min(greenChannel, blue)) <= 20
        }
    }

    val fields = findRegions(flags, width, rows, width * 40 / 100, width * 82 / 100,
        width * 35 / 1000, width * 10 / 100, width * 12 / 1000, minRowFill = 45)
        .filter { box ->
            val h = box.bottom - box.top
            val gap = rows - box.bottom
            box.left in width * 5 / 100..width * 23 / 100 &&
                box.right in width * 58 / 100..width * 90 / 100 &&
                h in width * 7 / 100..width * 24 / 100 &&
                gap in max(1, width * 3 / 1000)..width * 6 / 100 &&
                box.samples * 100 >= h * 65 &&
                rounded(flags, width, box) &&
                density(flags, width, box) >= 70 &&
                sameToolbar(pixels, width, top, rows, background, box)
        }
    val field = fields.singleOrNull() ?: return null
    val padding = max(1, width / 300)
    return Box(
        max(bounds.left, bounds.left + field.left - padding),
        max(bounds.top, bounds.top + top + field.top - padding),
        min(bounds.right, bounds.left + field.right + padding),
        min(contentBottom, bounds.top + top + field.bottom + padding),
    )
}

private fun luminance(color: Int): Int =
    (77 * (color ushr 16 and 255) + 150 * (color ushr 8 and 255) + 29 * (color and 255)) shr 8

private data class Region(
    var left: Int, var right: Int, val top: Int, var bottom: Int, var samples: Int,
    val referenceLeft: Int, val referenceRight: Int,
    val leftSamples: MutableList<Int>, val rightSamples: MutableList<Int>,
)

/**
 * Join long horizontal runs across nearby rows. Small holes allow text to be
 * present inside the field without assuming its wording or exact position.
 */
private fun findRegions(
    flags: BooleanArray, width: Int, rows: Int, minWidth: Int, maxWidth: Int,
    maxHole: Int, edgeTolerance: Int, maxRowGap: Int, minRowFill: Int,
): List<Region> {
    val regions = mutableListOf<Region>()
    for (y in 0 until rows) {
        var start = -1
        var last = -1
        var filled = 0
        fun finish() {
            if (start < 0) return
            val right = last + 1
            val span = right - start
            if (span in minWidth..maxWidth && filled * 100 >= span * minRowFill) {
                val match = regions.lastOrNull { region ->
                    region.bottom <= y && y - region.bottom <= maxRowGap &&
                        abs(start - region.referenceLeft) <= edgeTolerance &&
                        abs(right - region.referenceRight) <= edgeTolerance
                }
                if (match == null) regions += Region(start, right, y, y + 1, 1, start, right,
                    mutableListOf(start), mutableListOf(right))
                else {
                    match.bottom = y + 1
                    match.samples++
                    match.leftSamples += start
                    match.rightSamples += right
                }
            }
            start = -1
            last = -1
            filled = 0
        }
        for (x in 0 until width) {
            if (flags[y * width + x]) {
                if (start < 0) start = x
                last = x
                filled++
            } else if (start >= 0 && x - last > maxHole) {
                finish()
            }
        }
        finish()
    }
    for (region in regions) {
        // A nearby light icon can touch the field's detected run on some rows.
        // Typical interior edges are more stable than the widest such run.
        val left = region.leftSamples.sorted()
        val right = region.rightSamples.sorted()
        region.left = left[left.size * 60 / 100]
        region.right = right[right.size * 40 / 100]
    }
    return regions
}

private fun rounded(flags: BooleanArray, width: Int, box: Region): Boolean {
    // The long midlines establish the outer bounds. The four corner pixels must
    // remain toolbar-colored, which rejects a flat rectangular panel.
    fun isFill(x: Int, y: Int) = flags[y * width + x]
    return !isFill(box.left, box.top) && !isFill(box.right - 1, box.top) &&
        !isFill(box.left, box.bottom - 1) && !isFill(box.right - 1, box.bottom - 1)
}

private fun density(flags: BooleanArray, width: Int, box: Region): Int {
    val xStep = max(1, (box.right - box.left) / 40)
    val yStep = max(1, (box.bottom - box.top) / 18)
    var hits = 0
    var count = 0
    for (y in box.top until box.bottom step yStep) {
        for (x in box.left until box.right step xStep) {
            count++
            if (flags[y * width + x]) hits++
        }
    }
    return hits * 100 / count
}

private fun sameToolbar(
    pixels: IntArray, width: Int, top: Int, rows: Int, background: IntArray, box: Region,
): Boolean {
    val below = (box.bottom + rows - 1) / 2
    if (below < box.bottom || abs(background[below] - background[(box.top + box.bottom) / 2]) > 8) return false
    val expected = background[below]
    var matches = 0
    for (part in 1..5) {
        val x = box.left + (box.right - box.left) * part / 6
        if (abs(luminance(pixels[(top + below) * width + x]) - expected) <= 7) matches++
    }
    return matches >= 4
}
