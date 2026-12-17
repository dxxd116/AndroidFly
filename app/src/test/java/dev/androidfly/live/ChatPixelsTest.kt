package dev.androidfly.live

import dev.androidfly.engine.Box
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class ChatPixelsTest {
    private val width = 400
    private val height = 900
    private val bounds = Box(20, 40, 420, 940)
    private val light = 0xfff7f7f7.toInt()
    private val white = 0xffffffff.toInt()
    private val black = 0xff111111.toInt()

    private fun rect(pixels: IntArray, box: Box, color: Int) {
        for (y in box.top until box.bottom) for (x in box.left until box.right) pixels[y * width + x] = color
    }

    private fun rounded(pixels: IntArray, box: Box, radius: Int, color: Int) {
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            val dx = when {
                x < box.left + radius -> box.left + radius - x
                x >= box.right - radius -> x - (box.right - radius - 1)
                else -> 0
            }
            val dy = when {
                y < box.top + radius -> box.top + radius - y
                y >= box.bottom - radius -> y - (box.bottom - radius - 1)
                else -> 0
            }
            if (dx * dx + dy * dy <= radius * radius) pixels[y * width + x] = color
        }
    }

    private data class Scene(val pixels: IntArray, val field: Box, val bottom: Int)

    private fun scene(
        bottom: Int = 830, fieldRight: Int = 280, fieldHeight: Int = 40,
        toolbar: Int = light, editor: Int = white, text: Boolean = true,
    ): Scene {
        val pixels = IntArray(width * height) { white }
        rect(pixels, Box(0, bottom - 110, width, bottom), toolbar)
        val field = Box(44, bottom - 12 - fieldHeight, fieldRight, bottom - 12)
        rounded(pixels, field, 7, editor)
        if (text) {
            for (x in (field.left + 14)..(field.right - 25) step 17) {
                rect(pixels, Box(x, field.top + 13, x + 9, field.top + 23), black)
            }
        }
        return Scene(pixels, field, bottom)
    }

    private fun absolute(box: Box) = Box(bounds.left + box.left, bounds.top + box.top,
        bounds.left + box.right, bounds.top + box.bottom)

    private fun assertNear(expected: Box, actual: Box?) {
        assertNotNull(actual)
        val a = actual!!
        assertTrue("left expected=${expected.left} actual=${a.left}", abs(expected.left - a.left) <= 2)
        assertTrue("top expected=${expected.top} actual=${a.top}", abs(expected.top - a.top) <= 2)
        assertTrue("right expected=${expected.right} actual=${a.right}", abs(expected.right - a.right) <= 2)
        assertTrue("bottom expected=${expected.bottom} actual=${a.bottom}", abs(expected.bottom - a.bottom) <= 2)
    }

    @Test fun masksTheEditorWhenItIsEmptyOrContainsText() {
        for (text in listOf(false, true)) {
            val s = scene(text = text)
            val mask = chatPixels(s.pixels, bounds, bounds.top + s.bottom)
            assertNear(absolute(s.field), mask)
            assertTrue(mask!!.left <= absolute(s.field).left)
            assertTrue(mask.top <= absolute(s.field).top)
            assertTrue(mask.right >= absolute(s.field).right)
            assertTrue(mask.bottom >= absolute(s.field).bottom)
            // The first and last synthetic characters lie inside the returned mask.
            if (text) {
                assertTrue(mask.left <= bounds.left + s.field.left + 14)
                assertTrue(mask.right >= bounds.left + s.field.right - 25)
                assertTrue(mask.top <= bounds.top + s.field.top + 13)
                assertTrue(mask.bottom >= bounds.top + s.field.top + 23)
            }
        }
    }

    @Test fun masksDarkAndMultilineEditors() {
        val dark = scene(toolbar = 0xff1d1d1d.toInt(), editor = 0xff303236.toInt())
        assertNear(absolute(dark.field), chatPixels(dark.pixels, bounds, bounds.top + dark.bottom))
        val multiline = scene(fieldHeight = 76)
        assertNear(absolute(multiline.field), chatPixels(multiline.pixels, bounds, bounds.top + multiline.bottom))
    }

    @Test fun keyboardBoundaryLimitsTheImageRegion() {
        val s = scene(bottom = 560, fieldRight = 242, toolbar = 0xffeff1f2.toInt(),
            editor = 0xfffdfdfe.toInt())
        rect(s.pixels, Box(0, s.bottom, width, height), 0xffdce0e5.toInt())
        rect(s.pixels, Box(180, 700, 395, 800), 0xff2387bb.toInt())
        assertNear(absolute(s.field), chatPixels(s.pixels, bounds, bounds.top + s.bottom))
    }

    @Test fun distinguishesSubtleContrastInBothThemes() {
        val lightSubtle = scene(toolbar = 0xfffbfbfb.toInt(), editor = white)
        assertNear(absolute(lightSubtle.field), chatPixels(lightSubtle.pixels, bounds, bounds.top + lightSubtle.bottom))
        val darkSubtle = scene(toolbar = 0xff101010.toInt(), editor = 0xff151515.toInt())
        assertNear(absolute(darkSubtle.field), chatPixels(darkSubtle.pixels, bounds, bounds.top + darkSubtle.bottom))
        val indistinguishable = scene(toolbar = white, editor = white)
        assertNull(chatPixels(indistinguishable.pixels, bounds, bounds.top + indistinguishable.bottom))
    }

    @Test fun nearbyLightIconsDoNotExtendTheMask() {
        val s = scene(toolbar = 0xff1d1d1d.toInt(), editor = 0xff303236.toInt())
        rounded(s.pixels, Box(284, s.field.top + 10, 303, s.field.bottom - 10), 3, 0xffdddddd.toInt())
        assertNear(absolute(s.field), chatPixels(s.pixels, bounds, bounds.top + s.bottom))
    }

    @Test fun handlesReasonableGeometricAndColorVariation() {
        val random = kotlin.random.Random(313)
        repeat(48) { index ->
            val pixels = IntArray(width * height) { white }
            val dark = index % 2 == 0
            val bg = if (dark) random.nextInt(15, 38) else random.nextInt(235, 250)
            val fg = if (dark) minOf(90, bg + random.nextInt(10, 35)) else 255
            fun gray(value: Int) = 0xff000000.toInt() or (value shl 16) or (value shl 8) or value
            val bottom = 830
            rect(pixels, Box(0, bottom - 110, width, bottom), gray(bg))
            val gap = random.nextInt(8, 18)
            val h = random.nextInt(34, 47)
            val field = Box(random.nextInt(37, 55), bottom - gap - h, random.nextInt(242, 280), bottom - gap)
            rounded(pixels, field, random.nextInt(4, 9), gray(fg))
            for (x in (field.left + 12)..(field.right - 24) step 18) {
                rect(pixels, Box(x, field.top + 11, x + 8, field.top + 21), if (dark) white else black)
            }
            assertNear(absolute(field), chatPixels(pixels, bounds, bounds.top + bottom))
        }
    }

    @Test fun findsTheEditorAtXiaomiScaleAboveEitherSystemBoundary() {
        val phoneWidth = 1079
        val phoneHeight = 2399
        val window = Box(0, 0, phoneWidth, phoneHeight)
        fun paint(pixels: IntArray, box: Box, radius: Int, color: Int) {
            for (y in box.top until box.bottom) for (x in box.left until box.right) {
                val dx = when {
                    x < box.left + radius -> box.left + radius - x
                    x >= box.right - radius -> x - (box.right - radius - 1)
                    else -> 0
                }
                val dy = when {
                    y < box.top + radius -> box.top + radius - y
                    y >= box.bottom - radius -> y - (box.bottom - radius - 1)
                    else -> 0
                }
                if (dx * dx + dy * dy <= radius * radius) pixels[y * phoneWidth + x] = color
            }
        }
        for (bottom in listOf(2276, 1511)) {
            val pixels = IntArray(phoneWidth * phoneHeight) { white }
            for (y in bottom - 250 until bottom) {
                java.util.Arrays.fill(pixels, y * phoneWidth, (y + 1) * phoneWidth, light)
            }
            val field = Box(121, bottom - 120, 650, bottom - 20)
            paint(pixels, field, 16, white)
            for (x in 150..570 step 50) paint(pixels, Box(x, field.top + 35, x + 26, field.top + 58), 0, black)
            val mask = chatPixels(pixels, window, bottom)!!
            assertEquals(Box(field.left - 3, field.top - 3, field.right + 3, field.bottom + 3), mask)
        }
    }

    @Test fun returnsNullWhenThereIsNoUnambiguousEditor() {
        val allWhite = IntArray(width * height) { white }
        assertNull(chatPixels(allWhite, bounds, bounds.top + 830))

        val flat = IntArray(width * height) { white }
        rect(flat, Box(0, 720, width, 830), light)
        rect(flat, Box(44, 778, 280, 818), white)
        assertNull(chatPixels(flat, bounds, bounds.top + 830))

        val wide = IntArray(width * height) { white }
        rect(wide, Box(0, 720, width, 830), light)
        rounded(wide, Box(12, 778, 392, 818), 7, white)
        assertNull(chatPixels(wide, bounds, bounds.top + 830))

        val hidden = scene()
        rect(hidden.pixels, Box(42, hidden.field.top + 8, 282, hidden.field.bottom - 8), black)
        assertNull(chatPixels(hidden.pixels, bounds, bounds.top + hidden.bottom))
    }

    @Test fun rejectsInvalidGeometry() {
        assertNull(chatPixels(IntArray(0), bounds, bounds.bottom))
        assertNull(chatPixels(IntArray(width * height), bounds, bounds.top))
        assertNull(chatPixels(IntArray(width * height), bounds, bounds.bottom + 1))
        assertNull(chatPixels(IntArray(1), Box(4, 4, 3, 5), 5))
    }
}
