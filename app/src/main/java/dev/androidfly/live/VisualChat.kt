package dev.androidfly.live

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.util.Log
import androidx.core.graphics.createBitmap
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import dev.androidfly.driver.AndroidDriver
import dev.androidfly.driver.LiveEditor
import dev.androidfly.driver.WindowKind
import dev.androidfly.engine.Action
import dev.androidfly.engine.Box
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Screen
import dev.androidfly.engine.live.EditorProof
import dev.androidfly.engine.live.LiveFrame
import dev.androidfly.engine.live.LiveOperation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/** Redact focused input and verify exact message consent. Never generate navigation targets. */
internal class VisualChat(service: AccessibilityService, private val driver: AndroidDriver) : AutoCloseable {
    private val reader = lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val editor = LiveEditor(service)
    private var draft: String? = null
    private var lastStatus = ""

    class Observation(val proof: EditorProof?, val mask: Box?)

    fun forgetDraft() {
        draft = null
    }

    /** No text recognition runs while navigating. Only a focused field needs local readback. */
    suspend fun recognize(
        bitmap: Bitmap, source: Rect, screen: Screen, bounds: Box, obstacles: List<Box>,
        imeTop: Int?, inputFocused: Boolean,
    ): Observation {
        val width = bounds.right - bounds.left
        val height = bounds.bottom - bounds.top
        val bottom = imeTop ?: obstacles.filter { it.top > bounds.top + height * 3 / 4 &&
            it.right - it.left >= width / 2 }.minOfOrNull { it.top } ?: bounds.bottom
        val image = createBitmap(width, height)
        val canvas = Canvas(image)
        canvas.drawBitmap(bitmap, source, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        val pixels = IntArray(width * height)
        image.getPixels(pixels, 0, width, 0, 0, width, height)
        val field = chatPixels(pixels, bounds, bottom)
        val mask = field ?: if (screen.keyboardVisible || draft != null) {
            Box(bounds.left, maxOf(bounds.top, bottom - height / 9), bounds.right, bottom)
        } else null
        if (imeTop == null || !inputFocused || field == null) {
            image.recycle()
            return Observation(null, mask)
        }
        val value = withContext(Dispatchers.Main.immediate) {
            if (!focusedEditor(screen)) null else editor.read(screen.packageName, draft)
        }
        if (value == null) {
            image.recycle()
            return Observation(null, mask)
        }
        // Read only the visible title and label next to the masked field for consent checks.
        // Neither the recognized labels nor editor readback enter the accessibility tree.
        val black = Paint().apply { color = Color.BLACK }
        for (box in obstacles + field) {
            canvas.drawRect((box.left - bounds.left).toFloat(), (box.top - bounds.top).toFloat(),
                (box.right - bounds.left).toFloat(), (box.bottom - bounds.top).toFloat(), black)
        }
        canvas.drawRect(0f, height * .125f, width.toFloat(), (field.top - bounds.top).toFloat(), black)
        val labels = try {
            reader.value.process(InputImage.fromBitmap(image, 0)).await().textBlocks.flatMap { block ->
                block.lines.mapNotNull { line ->
                    val box = line.boundingBox ?: return@mapNotNull null
                    val text = line.text.trim()
                    if (text.isEmpty() || text.length > 80 || text.any { it.isISOControl() ||
                            it.category == CharCategory.FORMAT }) return@mapNotNull null
                    text to Box(bounds.left + box.left, bounds.top + box.top,
                        bounds.left + box.right, bounds.top + box.bottom)
                }
            }
        } catch (_: MlKitException) {
            Log.i("AndroidFlyLive", "Editor verification unavailable")
            emptyList()
        } finally {
            image.recycle()
        }
        val proof = EditorProof(screen, field, value, labels)
        val status = "editor=${editor.status}, verifiedField=true"
        if (lastStatus != status) {
            Log.i("AndroidFlyLive", "Editor check: $status")
            lastStatus = status
        }
        return Observation(proof, mask)
    }

    private fun focusedEditor(screen: Screen): Boolean {
        val window = driver.liveWindows?.current() ?: return false
        val matches = window.info.id == screen.windowId && window.info.focused && window.info.active &&
            window.root.packageName?.toString() == screen.packageName && window.above.count { it.kind == WindowKind.IME } == 1
        window.recycle()
        return matches
    }

    suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation.Semantic): Execution {
        val proof = frame.editor ?: return Execution.Stale
        val binding = operation.chat ?: return Execution.Stale
        if (Build.VERSION.SDK_INT < 34 || screen != proof.source || !focusedEditor(screen) ||
            !binding.permits(proof.verificationScreen, operation.action)) return Execution.Stale
        return when (val action = operation.action) {
            is Action.Type -> {
                val expected = action.target.value ?: return Execution.Stale
                if (expected.isNotEmpty() && expected != draft) return Execution.Stale
                val result = editor.insert(screen.packageName, expected, action.value) {
                    focusedEditor(screen) && (expected.isEmpty() || expected == draft)
                }
                if (result == Execution.Applied) draft = action.value
                result
            }
            is Action.Tap -> {
                val tap = operation.point ?: return Execution.Stale
                val body = draft ?: return Execution.Stale
                if (editor.read(screen.packageName, body) != body || !focusedEditor(screen)) return Execution.Stale
                driver.performLiveGesture(screen, frame.bounds, tap)
            }
            else -> Execution.Stale
        }
    }

    override fun close() {
        forgetDraft()
        if (reader.isInitialized()) reader.value.close()
    }
}
