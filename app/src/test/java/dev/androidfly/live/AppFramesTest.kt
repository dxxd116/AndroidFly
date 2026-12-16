package dev.androidfly.live

import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppFramesTest {
    @Test fun clipsAndPadsPrivateFieldsAndOverlayBoundsToTheSharedWindow() {
        val window = Box(100, 200, 900, 1800)
        val screen = Screen("example.app", listOf(
            Element(1, listOf("Search"), Box(250, 600, 650, 800), editable = true, value = "private"),
            Element(2, emptyList(), Box(80, 900, 200, 1000), password = true),
            Element(3, listOf("Safe control"), Box(400, 1100, 500, 1200), clickable = true),
            Element(4, emptyList(), Box(950, 600, 1000, 700), editable = true),
        ))
        val areas = sensitiveAreas(screen, listOf(Box(100, 200, 900, 300)), window, 12)
        assertEquals(
            listOf(Box(238, 588, 662, 812), Box(100, 888, 212, 1012), Box(100, 200, 900, 312)),
            areas,
        )
    }

    @Test fun doesNotTreatTouchingRectanglesAsAnOverlap() {
        val window = Box(100, 100, 200, 200)
        assertNull(intersection(window, Box(200, 110, 220, 120)))
        assertNull(intersection(window, Box(110, 200, 120, 210)))
        assertEquals(Box(150, 150, 200, 200), intersection(window, Box(150, 150, 220, 220)))
    }

    @Test fun copiesOnlyTheSelectedProjectionWindowAcrossPaddedRows() {
        val bytes = ByteArray(3 + 20 * 3) { it.toByte() }
        val source = ByteBuffer.wrap(bytes).apply { position(3) }
        val cropped = copyRgbaWindow(source, 4, 20, 4, 3, Box(1, 1, 3, 3))
        assertArrayEquals((27..34).map(Int::toByte).plus((47..54).map(Int::toByte)).toByteArray(), cropped)
        assertEquals(3, source.position())
        assertNull(copyRgbaWindow(source, 4, 20, 4, 3, Box(1, 1, 5, 3)))
        assertNull(copyRgbaWindow(source, 3, 20, 4, 3, Box(1, 1, 3, 3)))
        val truncated = ByteBuffer.wrap(bytes, 0, 50).apply { position(3) }
        assertNull(copyRgbaWindow(truncated, 4, 20, 4, 3, Box(1, 1, 3, 3)))
    }
}
