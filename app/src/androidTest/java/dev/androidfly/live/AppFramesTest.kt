package dev.androidfly.live

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.FlyApp
import dev.androidfly.MainActivity
import dev.androidfly.engine.Action
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Screen
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppFramesTest {
    @Test fun slowVideoCaptureDoesNotBlockMainAndACancelledCaptureCanRecover() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val browser = args.getString("liveKeyboard")
        assumeTrue(args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        assumeTrue(browser == "com.android.chrome" || browser == "dev.androidfly.keyboardfixture")
        val targetPackage = requireNotNull(browser)
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val thread = HandlerThread("AndroidFly frame test").apply { start() }
        val handler = Handler(thread.looper)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var frames: AppFrames? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                val driver = withContext(Dispatchers.Main) {
                    val target = access.driver.installedApps().single { it.packageName == targetPackage }
                    assertEquals(Execution.Applied, access.driver.perform(Screen("", emptyList()), Action.Open(target)))
                    access.driver.forLive(target)
                }
                val activeFrames = withContext(Dispatchers.Main) { AppFrames(access, driver, null, handler) {} }
                frames = activeFrames
                handler.post {
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                assertTrue(started.await(3, TimeUnit.SECONDS))
                // During launch the window or its editable fields can change before
                // capture starts. Retry only until the first real screenshot callback
                // is queued behind our latch. Handler.post uses message code zero.
                val stalled = async(Dispatchers.Main) {
                    while (true) {
                        val screen = driver.observe()
                        if (screen != null) {
                            val frame = activeFrames.capture(screen)
                            if (frame != null || handler.hasMessages(0)) break
                        }
                        delay(100)
                    }
                }
                withTimeout(6_500) {
                    while (!handler.hasMessages(0) && !stalled.isCompleted) delay(20)
                }
                assertTrue("No screenshot callback reached the video queue", handler.hasMessages(0))
                delay(750)
                assertFalse("Capture finished before releasing the video worker. ${activeFrames.issue}", stalled.isCompleted)
                // Cancellation uses the same main-thread path as a spoken interruption.
                withTimeout(1_500) { stalled.cancelAndJoin() }
                release.countDown()
                delay(600)
                val next = withTimeout(12_000) {
                    while (true) {
                        val current = withContext(Dispatchers.Main) { driver.observe() }
                        val captured = current?.let {
                            withContext(Dispatchers.Main) { activeFrames.capture(it) }
                        }
                        if (captured != null) return@withTimeout captured
                        delay(250)
                    }
                    error("No frame after cancelling capture")
                }
                assertNotNull("A fresh capture should work after cancellation", next)
            }
        } finally {
            release.countDown()
            withContext(Dispatchers.Main) { frames?.close() }
            thread.quitSafely()
            thread.join(3_000)
        }
    }

    @Test fun keyboardPixelsAndEditableTextStayBlackWhileTheButtonRegionRemainsVisible() {
        val bounds = Box(0, 0, 1079, 2399)
        val ime = Box(0, 1511, 1079, 2399)
        val field = Element(4, emptyList(), Box(100, 420, 990, 570), editable = true, value = "example")
        val screen = Screen("com.android.chrome", listOf(field), 4537, keyboardVisible = true)
        val image = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        try {
            val masked = sensitiveAreas(screen, listOf(ime), bounds, 30)
            val frame = requireNotNull(encodeFrame(image, Rect(0, 0, 1080, 2400), bounds, masked, listOf(ime)))
            assertEquals(listOf(ime), frame.obscured)
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size))
            try {
                fun intensity(y: Int) = Color.red(decoded.getPixel(decoded.width / 2, y * decoded.height / 2399))
                assertTrue(intensity(500) < 10)
                assertTrue(intensity(1100) > 240)
                assertTrue(intensity(1511) < 10)
                assertTrue(intensity(2110) < 10)
            } finally {
                decoded.recycle()
            }
        } finally {
            image.recycle()
        }
    }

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
