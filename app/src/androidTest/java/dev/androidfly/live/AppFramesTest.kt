package dev.androidfly.live

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppFramesTest {
    @Test fun redactsInputAndOverlaysBeforeCompressingTheVisibleApp() {
        val image = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        try {
            val bounds = Box(100, 200, 900, 1800)
            val input = Box(250, 600, 650, 800)
            val overlay = Box(100, 200, 900, 300)
            val screen = Screen("example.app", listOf(
                Element(1, listOf("Search"), input, editable = true, value = "private text"),
            ), windowId = 5)
            val masked = sensitiveAreas(screen, listOf(overlay), bounds, 12)
            assertEquals(listOf(Box(238, 588, 662, 812), Box(100, 200, 900, 312)), masked)
            val frame = requireNotNull(encodeFrame(image, Rect(0, 0, 400, 800), bounds, masked))
            assertEquals(bounds, frame.bounds)
            assertTrue(frame.jpeg.size <= 34_000)
            assertEquals(512, frame.signature.size)
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size))
            try {
                assertEquals(frame.width, decoded.width)
                assertEquals(frame.height, decoded.height)
                fun pixel(x: Int, y: Int) = decoded.getPixel(
                    (x - bounds.left) * decoded.width / (bounds.right - bounds.left),
                    (y - bounds.top) * decoded.height / (bounds.bottom - bounds.top),
                )
                assertTrue(Color.red(pixel(400, 700)) < 10)
                assertTrue(Color.red(pixel(400, 250)) < 10)
                assertTrue(Color.red(pixel(400, 1000)) > 240)
            } finally {
                decoded.recycle()
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun mapsAClippedWindowAndRejectsDistortedBufferGeometry() {
        val bounds = Box(100, 200, 1300, 2200)
        val visible = Box(300, 400, 1100, 2000)
        assertEquals(Rect(100, 100, 500, 900), windowSource(600, 1000, bounds, visible))
        assertNull(windowSource(600, 1200, bounds, visible))
        assertNull(windowSource(600, 1000, bounds, Box(99, 200, 1100, 2000)))
    }

    @Test fun boundsOutputSizeForHighlyDetailedScreensAndDetectsChange() {
        val random = Random(1)
        val source = Bitmap.createBitmap(1024, 768, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(source.width * source.height) { random.nextInt() or Color.BLACK }
        source.setPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        try {
            val bounds = Box(0, 0, source.width, source.height)
            val first = requireNotNull(encodeFrame(source, Rect(0, 0, source.width, source.height), bounds, emptyList()))
            val repeated = requireNotNull(encodeFrame(source, Rect(0, 0, source.width, source.height), bounds, emptyList()))
            assertTrue(first.jpeg.size in 1..34_000)
            assertTrue(first.width >= 256 && first.height >= 192)
            assertArrayEquals(first.signature, repeated.signature)
            Canvas(source).drawColor(Color.BLUE)
            val changed = requireNotNull(encodeFrame(source, Rect(0, 0, source.width, source.height), bounds, emptyList()))
            assertNotEquals(first.signature.toList(), changed.signature.toList())
            assertNotNull(BitmapFactory.decodeByteArray(first.jpeg, 0, first.jpeg.size)?.also { it.recycle() })
        } finally {
            source.recycle()
        }
    }

    @Test fun rejectsACompletelyBlackProtectedFrame() {
        val source = Bitmap.createBitmap(320, 640, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLACK)
        try {
            assertNull(encodeFrame(source, Rect(0, 0, 320, 640), Box(0, 0, 320, 640), emptyList()))
        } finally {
            source.recycle()
        }
    }
}
