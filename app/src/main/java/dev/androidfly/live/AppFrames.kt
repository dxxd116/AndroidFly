@file:Suppress("DEPRECATION")

package dev.androidfly.live

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.core.graphics.scale
import dev.androidfly.driver.AndroidDriver
import dev.androidfly.driver.WindowKind
import dev.androidfly.engine.Box
import dev.androidfly.engine.Screen
import dev.androidfly.engine.live.LiveFrame
import dev.androidfly.engine.live.EditorProof
import dev.androidfly.engine.restricted
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Produces in-memory images of the active application window selected for Live.
 * The caller owns the target selection, disclosure, and stopping the session.
 */
internal class AppFrames(
    private val service: AccessibilityService,
    private val driver: AndroidDriver,
    projection: MediaProjection?,
    private val video: Handler,
    private val onRevoked: () -> Unit,
) : AutoCloseable {
    private val windows = requireNotNull(driver.liveWindows)
    val chat = VisualChat(service, driver)
    private val mutex = Mutex()
    private val main = Handler(Looper.getMainLooper())
    private val videoDispatcher = video.asCoroutineDispatcher("AndroidFly video")
    // A callback can arrive after the session worker has been quit. Run it so
    // that it can close the supplied hardware buffer even in that case.
    private val videoExecutor = Executor { command -> if (!video.post(command)) command.run() }
    var issue: String? = null
        private set
    @Volatile private var closed = false
    private var lastWindowRequest = 0L
    private val projected = projection?.let { token ->
        ProjectionFrames(token, video) {
            main.post {
                if (!closed) {
                    closed = true
                    onRevoked()
                }
            }
        }
    }

    /** Returns null if the window, its privacy-sensitive fields, or capture rights changed. */
    suspend fun capture(screen: Screen): LiveFrame? = mutex.withLock {
        issue = "Screen access is no longer available."
        if (closed || screen.restricted()) return@withLock null
        if (projected == null) {
            if (Build.VERSION.SDK_INT < 34) return@withLock null
            val wait = MIN_WINDOW_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastWindowRequest)
            if (wait > 0) delay(wait)
        }
        issue = "The app window is covered or changed. Close other windows and try again."
        val before = currentWindow(screen) ?: return@withLock null
        if (!samePrivateFields(screen)) return@withLock null
        issue = "Android could not capture this app window."
        val raw = if (projected != null) {
            projected.capture(before.displayWidth, before.displayHeight, before.densityDpi, before.visible)
        } else {
            takeWindowScreenshot(screen.windowId)
        } ?: return@withLock null
        try {
            issue = "The app window changed during capture."
            if (closed || currentWindow(screen) != before || !samePrivateFields(screen)) return@withLock null
            val (aligned, result) = withContext(videoDispatcher) {
                val source = if (projected != null) {
                    Rect(0, 0, raw.width, raw.height).takeIf {
                        raw.width == before.visible.right - before.visible.left &&
                            raw.height == before.visible.bottom - before.visible.top
                    }
                } else windowSource(raw.width, raw.height, before.bounds, before.visible)
                if (source == null) false to null else {
                    val covered = before.obstacles + before.systemBars
                    val visual = if (projected == null && Build.VERSION.SDK_INT >= 34 &&
                        screen.elements.none { it.clickable || it.password || it.editable || it.labels.isNotEmpty() }
                    ) {
                        chat.recognize(raw, source, screen, before.visible, covered, before.imeTop, before.inputFocused)
                    } else null
                    val redactions = listOfNotNull(visual?.mask)
                    val masked = sensitiveAreas(screen, covered + redactions, before.visible, ceil(12f * before.density).toInt())
                    true to encodeFrame(raw, source, before.visible, masked, before.obstacles, visual?.proof, redactions)
                }
            }
            if (!aligned) {
                issue = "The image does not align with the app window. Try full-screen portrait mode."
                return@withLock null
            }
            if (closed || currentWindow(screen) != before || !samePrivateFields(screen)) return@withLock null
            issue = if (result == null) "The app image was blank, protected or too large to share." else null
            result
        } finally {
            recycleOnHandler(video, raw)
        }
    }

    private fun samePrivateFields(expected: Screen): Boolean {
        val current = driver.observe() ?: return false
        if (current.windowId != expected.windowId || current.packageName != expected.packageName ||
            current.restricted() || current.keyboardVisible != expected.keyboardVisible
        ) return false
        return current.elements.filter { it.editable || it.password } ==
            expected.elements.filter { it.editable || it.password }
    }

    private fun currentWindow(screen: Screen): WindowSnapshot? {
        if (screen.windowId < 0 || screen.packageName == service.packageName) return null
        val display = displaySize()
        val active = windows.current() ?: return null
        val activePackage = active.root.packageName?.toString()
        active.recycle()
        if (active.info.id != screen.windowId || activePackage != screen.packageName) return null
        val bounds = active.info.bounds
        val displayBounds = Box(0, 0, display.widthPixels, display.heightPixels)
        val visible = intersection(bounds, displayBounds) ?: return null
        val obstacles = mutableListOf<Box>()
        for (window in active.above) {
            val overlap = intersection(window.bounds, visible) ?: continue
            if (window.kind == WindowKind.APP || projected != null && window.kind == WindowKind.IME) return null
            if (projected != null && window.kind == WindowKind.SYSTEM && area(overlap) > area(visible) / 3) return null
            // Window screenshots exclude our toolbar. Projection still needs its pixels masked.
            if (projected != null || window.kind != WindowKind.ACCESSIBILITY) {
                // A microphone indicator can appear or disappear entirely inside an
                // already masked status bar. It doesn't change the usable app area.
                if (obstacles.any { intersection(it, overlap) == overlap }) continue
                obstacles.removeAll { intersection(it, overlap) == it }
                obstacles += overlap
            }
        }
        return WindowSnapshot(
            bounds, visible, obstacles.sortedWith(compareBy({ it.left }, { it.top }, { it.right }, { it.bottom })),
            systemBars(display), display.widthPixels, display.heightPixels, display.densityDpi, display.density,
            active.above.singleOrNull { it.kind == WindowKind.IME }?.bounds?.top,
            active.info.focused && active.info.active,
        )
    }

    private fun displaySize(): DisplayMetrics = DisplayMetrics().also {
        val manager = service.getSystemService(WindowManager::class.java)
        manager.defaultDisplay.getRealMetrics(it)
    }

    private fun systemBars(display: DisplayMetrics): List<Box> {
        if (Build.VERSION.SDK_INT >= 30) {
            val manager = service.getSystemService(WindowManager::class.java)
            val insets = manager.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return listOf(
                Box(0, 0, display.widthPixels, insets.top),
                Box(0, display.heightPixels - insets.bottom, display.widthPixels, display.heightPixels),
                Box(0, 0, insets.left, display.heightPixels),
                Box(display.widthPixels - insets.right, 0, display.widthPixels, display.heightPixels),
            ).filter { it.right > it.left && it.bottom > it.top }
        }
        // Android 10 has no WindowMetrics. Keep a conservative strip around the system
        // bars even if the accessibility API omitted one of the system windows.
        val status = ceil(48 * display.density).toInt()
        val navigation = ceil(64 * display.density).toInt()
        return buildList {
            add(Box(0, 0, display.widthPixels, status))
            add(Box(0, display.heightPixels - navigation, display.widthPixels, display.heightPixels))
            if (display.widthPixels > display.heightPixels) {
                add(Box(0, 0, navigation, display.heightPixels))
                add(Box(display.widthPixels - navigation, 0, display.widthPixels, display.heightPixels))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun takeWindowScreenshot(windowId: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < 34) return null
        repeat(2) { attempt ->
            lastWindowRequest = SystemClock.elapsedRealtime()
            val outcome = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
                suspendCancellableCoroutine<ScreenshotOutcome> { continuation ->
                    val callback = object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val hardware = result.hardwareBuffer
                            if (closed || !continuation.isActive || Looper.myLooper() != video.looper) {
                                hardware.close()
                                if (continuation.isActive) continuation.resume(ScreenshotOutcome.Failure)
                                return
                            }
                            val software = try {
                                val wrapped = Bitmap.wrapHardwareBuffer(hardware, result.colorSpace)
                                try {
                                    wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                } finally {
                                    wrapped?.recycle()
                                }
                            } catch (_: IllegalArgumentException) {
                                null
                            } catch (_: IllegalStateException) {
                                null
                            } finally {
                                hardware.close()
                            }
                            if (continuation.isActive) {
                                continuation.resume(
                                    software?.let(ScreenshotOutcome::Success) ?: ScreenshotOutcome.Failure,
                                ) { recycleOnHandler(video, software) }
                            } else recycleOnHandler(video, software)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (!continuation.isActive) return
                            continuation.resume(
                                if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
                                    ScreenshotOutcome.RateLimited else ScreenshotOutcome.Error(errorCode),
                            )
                        }
                    }
                    try {
                        service.takeScreenshotOfWindow(windowId, videoExecutor, callback)
                    } catch (_: SecurityException) {
                        if (continuation.isActive) continuation.resume(ScreenshotOutcome.Failure)
                    } catch (_: IllegalArgumentException) {
                        if (continuation.isActive) continuation.resume(ScreenshotOutcome.Failure)
                    }
                }
            } ?: return null
            when (outcome) {
                is ScreenshotOutcome.Success -> return outcome.bitmap
                ScreenshotOutcome.Failure -> return null
                is ScreenshotOutcome.Error -> {
                    issue = if (outcome.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                        "Android protects this app window from screen capture."
                    else "Android couldn’t capture this app window (error ${outcome.code})."
                    return null
                }
                ScreenshotOutcome.RateLimited -> {
                    issue = "Android temporarily limited screen capture. Please try again."
                    if (attempt == 0) delay(MIN_WINDOW_INTERVAL_MS)
                }
            }
        }
        return null
    }

    override fun close() {
        if (closed) return
        closed = true
        chat.close()
        projected?.close()
    }

    private companion object {
        const val MIN_WINDOW_INTERVAL_MS = 400L
        const val CAPTURE_TIMEOUT_MS = 3_000L
    }
}

private sealed interface ScreenshotOutcome {
    data class Success(val bitmap: Bitmap) : ScreenshotOutcome
    data class Error(val code: Int) : ScreenshotOutcome
    data object Failure : ScreenshotOutcome
    data object RateLimited : ScreenshotOutcome
}

/** Return a bitmap to the video worker, including when a coroutine is cancelled. */
internal fun recycleOnHandler(handler: Handler, bitmap: Bitmap?) {
    if (bitmap != null && !handler.post(bitmap::recycle)) bitmap.recycle()
}

private data class WindowSnapshot(
    val bounds: Box,
    val visible: Box,
    val obstacles: List<Box>,
    val systemBars: List<Box>,
    val displayWidth: Int,
    val displayHeight: Int,
    val densityDpi: Int,
    val density: Float,
    val imeTop: Int?,
    val inputFocused: Boolean,
)

private fun area(box: Box) = (box.right - box.left).toLong() * (box.bottom - box.top)

internal fun intersection(first: Box, second: Box): Box? {
    val result = Box(maxOf(first.left, second.left), maxOf(first.top, second.top),
        minOf(first.right, second.right), minOf(first.bottom, second.bottom))
    return result.takeIf { it.right > it.left && it.bottom > it.top }
}

/** Strictly align the window buffer with physical window bounds before masking or acting. */
internal fun windowSource(width: Int, height: Int, bounds: Box, visible: Box): Rect? {
    val windowWidth = bounds.right - bounds.left
    val windowHeight = bounds.bottom - bounds.top
    if (width <= 0 || height <= 0 || windowWidth <= 0 || windowHeight <= 0 ||
        intersection(bounds, visible) != visible
    ) return null
    val scaleX = width.toDouble() / windowWidth
    val scaleY = height.toDouble() / windowHeight
    if (abs(scaleX - scaleY) > max(scaleX, scaleY) * .03) return null
    val left = floor((visible.left - bounds.left) * scaleX).toInt()
    val top = floor((visible.top - bounds.top) * scaleY).toInt()
    val right = ceil((visible.right - bounds.left) * scaleX).toInt()
    val bottom = ceil((visible.bottom - bounds.top) * scaleY).toInt()
    return Rect(left, top, right, bottom).takeIf {
        left >= 0 && top >= 0 && right <= width && bottom <= height && right > left && bottom > top
    }
}

/** Pad private input bounds and system surfaces before reducing the image. */
internal fun sensitiveAreas(screen: Screen, obscured: List<Box>, bounds: Box, padding: Int): List<Box> =
    (screen.elements.filter { it.editable || it.password }.map { it.bounds } + obscured).mapNotNull { box ->
        intersection(Box(box.left - padding, box.top - padding, box.right + padding, box.bottom + padding), bounds)
    }

/** JPEG and signature only exist in memory. The output coordinates describe the visible window. */
internal fun encodeFrame(
    source: Bitmap, sourceRect: Rect, bounds: Box, masked: List<Box>, obscured: List<Box> = emptyList(),
    editor: EditorProof? = null, redactedAreas: List<Box> = emptyList(),
): LiveFrame? {
    val width = bounds.right - bounds.left
    val height = bounds.bottom - bounds.top
    if (width <= 0 || height <= 0 || sourceRect.isEmpty) return null
    val scale = minOf(1.0, MAX_FRAME_EDGE.toDouble() / max(width, height))
    var bitmap = createBitmap(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()),
        Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        canvas.drawBitmap(source, sourceRect, RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()),
            Paint(Paint.FILTER_BITMAP_FLAG))
        val black = Paint().apply { color = Color.BLACK }
        for (box in masked) {
            val left = floor((box.left - bounds.left).toDouble() * bitmap.width / width).toFloat()
            val top = floor((box.top - bounds.top).toDouble() * bitmap.height / height).toFloat()
            val right = ceil((box.right - bounds.left).toDouble() * bitmap.width / width).toFloat()
            val bottom = ceil((box.bottom - bounds.top).toDouble() * bitmap.height / height).toFloat()
            canvas.drawRect(left, top, right, bottom, black)
        }
        while (true) {
            for (quality in listOf(82, 72, 62, 52, 42, 32)) {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) return null
                if (output.size() <= MAX_JPEG_BYTES) {
                    val small = bitmap.scale(SIGNATURE_WIDTH, SIGNATURE_HEIGHT)
                    val signature = try {
                        ByteArray(SIGNATURE_WIDTH * SIGNATURE_HEIGHT) { index ->
                            val pixel = small[index % SIGNATURE_WIDTH, index / SIGNATURE_WIDTH]
                            ((299 * Color.red(pixel) + 587 * Color.green(pixel) + 114 * Color.blue(pixel)) / 1000).toByte()
                        }
                    } finally {
                        if (small !== bitmap) small.recycle()
                    }
                    // A fully black projection can be a protected window. It is not actionable.
                    if (signature.all { (it.toInt() and 0xff) <= 1 }) return null
                    return LiveFrame(output.toByteArray(), bounds, bitmap.width, bitmap.height, signature, obscured, editor, redactedAreas)
                }
            }
            if (max(bitmap.width, bitmap.height) <= MIN_FRAME_EDGE) return null
            val reduced = bitmap.scale(max(1, (bitmap.width * .8).roundToInt()),
                max(1, (bitmap.height * .8).roundToInt()), true)
            if (reduced === bitmap) return null
            bitmap.recycle()
            bitmap = reduced
        }
    } finally {
        bitmap.recycle()
    }
}

private const val MAX_FRAME_EDGE = 1024
private const val MIN_FRAME_EDGE = 256
private const val MAX_JPEG_BYTES = 34_000
private const val SIGNATURE_WIDTH = 16
private const val SIGNATURE_HEIGHT = 32
