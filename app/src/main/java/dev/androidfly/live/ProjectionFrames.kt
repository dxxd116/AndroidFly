@file:Suppress("DEPRECATION")

package dev.androidfly.live

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import dev.androidfly.engine.Box
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Owns one consented MediaProjection and its display, surface and image buffers. */
internal class ProjectionFrames(
    private val projection: MediaProjection,
    private val handler: Handler,
    private val onRevoked: () -> Unit,
) : AutoCloseable {
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var displayWidth = 0
    private var displayHeight = 0
    private var density = 0
    private var pending: CancellableContinuation<Bitmap?>? = null
    private var closed = false

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (closed) return
            closed = true
            release()
            projection.unregisterCallback(this)
            onRevoked()
        }
    }

    init {
        projection.registerCallback(callback, handler)
    }

    /** Only one capture may be pending. The AppFrames caller serializes calls. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun capture(width: Int, height: Int, densityDpi: Int, visible: Box): Bitmap? =
        withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    handler.post {
                        if (pending === continuation) {
                            pending = null
                            reader?.setOnImageAvailableListener(null, null)
                        }
                    }
                }
                val posted = handler.post {
                    if (!continuation.isActive) return@post
                    if (closed || width <= 0 || height <= 0 || densityDpi <= 0 ||
                        visible.left < 0 || visible.top < 0 || visible.right > width || visible.bottom > height ||
                        visible.right <= visible.left || visible.bottom <= visible.top || !prepare(width, height, densityDpi)
                    ) {
                        continuation.resume(null)
                        return@post
                    }
                    val source = requireNotNull(reader)
                    val target = requireNotNull(display)
                    try {
                        while (true) (source.acquireLatestImage() ?: break).close()
                    } catch (_: IllegalStateException) {
                        continuation.resume(null)
                        return@post
                    }
                    pending = continuation
                    source.setOnImageAvailableListener({ available ->
                        if (pending !== continuation || !continuation.isActive) return@setOnImageAvailableListener
                        val image = try { available.acquireLatestImage() } catch (_: IllegalStateException) { null }
                        if (image != null) {
                            available.setOnImageAvailableListener(null, null)
                            if (pending === continuation) pending = null
                            val bitmap = try {
                                if (image.width == width && image.height == height) image.toBitmap(visible) else null
                            } catch (_: IllegalStateException) {
                                null
                            } finally {
                                image.close()
                            }
                            continuation.resume(bitmap) { recycleOnHandler(handler, bitmap) }
                        }
                    }, handler)
                    // Reattaching requests a current composition even when the app is otherwise static.
                    try {
                        target.setSurface(null)
                        target.setSurface(source.surface)
                    } catch (_: IllegalStateException) {
                        source.setOnImageAvailableListener(null, null)
                        pending = null
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
                if (!posted && continuation.isActive) continuation.resume(null)
            }
        }

    private fun prepare(width: Int, height: Int, densityDpi: Int): Boolean {
        if (display != null && displayWidth == width && displayHeight == height && density == densityDpi) return true
        val next = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val current = display
        try {
            if (current == null) {
                display = projection.createVirtualDisplay(
                    "AndroidFly Live", width, height, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, handler,
                ) ?: run {
                    next.close()
                    return false
                }
            } else {
                current.setSurface(null)
                current.resize(width, height, densityDpi)
                current.setSurface(next.surface)
            }
        } catch (_: SecurityException) {
            next.close()
            return false
        } catch (_: IllegalStateException) {
            next.close()
            return false
        }
        reader?.close()
        reader = next
        displayWidth = width
        displayHeight = height
        density = densityDpi
        return true
    }

    private fun release() {
        val waiting = pending
        pending = null
        reader?.setOnImageAvailableListener(null, null)
        if (waiting?.isActive == true) waiting.resume(null)
        display?.let {
            try {
                it.setSurface(null)
            } catch (_: IllegalStateException) {
                // Android can tear down a virtual display before invoking onStop.
            }
            it.release()
        }
        display = null
        reader?.close()
        reader = null
    }

    override fun close() {
        if (Looper.myLooper() == handler.looper) closeOnVideo()
        else if (!handler.post(::closeOnVideo)) closeOnVideo()
    }

    private fun closeOnVideo() {
        if (closed) return
        closed = true
        release()
        projection.unregisterCallback(callback)
        projection.stop()
    }

    private companion object {
        const val CAPTURE_TIMEOUT_MS = 3_000L
    }
}

/** Copy only the chosen window because the platform may add stride padding. */
private fun Image.toBitmap(visible: Box): Bitmap? {
    val plane = planes.singleOrNull() ?: return null
    val cropWidth = visible.right - visible.left
    val cropHeight = visible.bottom - visible.top
    val packed = copyRgbaWindow(plane.buffer, plane.pixelStride, plane.rowStride, width, height, visible) ?: return null
    try {
        val bitmap = createBitmap(cropWidth, cropHeight, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
        return bitmap
    } finally {
        packed.fill(0)
    }
}

/** Copy an approved window out of an RGBA display plane without copying adjacent pixels. */
internal fun copyRgbaWindow(
    source: ByteBuffer,
    pixelStride: Int,
    rowStride: Int,
    width: Int,
    height: Int,
    visible: Box,
): ByteArray? {
    if (width <= 0 || height <= 0 || pixelStride != 4 || rowStride.toLong() < width.toLong() * 4 ||
        visible.left < 0 || visible.top < 0 || visible.right > width || visible.bottom > height ||
        visible.right <= visible.left || visible.bottom <= visible.top
    ) return null
    val cropWidth = visible.right - visible.left
    val cropHeight = visible.bottom - visible.top
    val bytes = cropWidth.toLong() * cropHeight * 4
    if (bytes > 32_000_000L) return null
    val origin = source.position()
    val lastEnd = origin.toLong() + (visible.bottom - 1).toLong() * rowStride + visible.right.toLong() * 4
    if (lastEnd > source.limit()) return null
    val buffer = source.duplicate()
    val rowBytes = cropWidth * 4
    val packed = ByteArray(bytes.toInt())
    for (row in 0 until cropHeight) {
        val start = origin.toLong() + (visible.top + row).toLong() * rowStride + visible.left.toLong() * 4
        buffer.position(start.toInt())
        buffer.get(packed, row * rowBytes, rowBytes)
    }
    return packed
}
