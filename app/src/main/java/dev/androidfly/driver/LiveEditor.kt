package dev.androidfly.driver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.Build
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import dev.androidfly.engine.Execution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Scoped access to the current accessibility input connection. The caller must verify
 * the physical target window and its focus immediately before using this component.
 */
internal class LiveEditor(private val service: AccessibilityService) {
    /** Fixed categories only. Do not log editor metadata or text. */
    var status: String = "unavailable"
        private set

    fun read(targetPackage: String, expectedDraft: String? = null): String? {
        if (Build.VERSION.SDK_INT < 34) {
            status = "unsupported"
            return null
        }
        val captured = capture(targetPackage) ?: return null
        return try {
            val snapshot = captured.readNow()
            when {
                !captured.current() -> {
                    status = "changed"
                    null
                }
                snapshot == null -> {
                    status = "unavailable"
                    null
                }
                !snapshot.complete(expectedDraft) -> {
                    status = "incomplete"
                    null
                }
                else -> {
                    status = if (snapshot.offset == -1) "ready_unknown_offset" else "ready"
                    snapshot.text
                }
            }
        } catch (_: RuntimeException) {
            status = "unavailable"
            null
        }
    }

    @RequiresApi(34)
    suspend fun insert(
        targetPackage: String, expected: String, value: String, stillFocused: () -> Boolean,
    ): Execution {
        val captured = capture(targetPackage) ?: return Execution.Stale
        val outcome = insertEditor(captured, expected, value, stillFocused)
        status = outcome.status
        return outcome.result
    }

    @RequiresApi(34)
    private fun capture(targetPackage: String): Captured? {
        return try {
            val method = service.inputMethod
            val editor = method?.currentInputEditorInfo
            if (method == null || editor == null || !method.currentInputStarted) {
                status = "unavailable"
                return null
            }
            if (!editor.eligible(targetPackage)) {
                status = "ineligible"
                return null
            }
            val connection = method.currentInputConnection
            if (connection == null) {
                status = "unavailable"
                return null
            }
            val captured = Captured(targetPackage, method, editor, connection)
            if (!captured.current()) {
                status = "changed"
                return null
            }
            captured
        } catch (_: RuntimeException) {
            status = "unavailable"
            null
        }
    }

    @RequiresApi(34)
    private inner class Captured(
        val targetPackage: String,
        val method: InputMethod,
        val editor: EditorInfo,
        val connection: InputMethod.AccessibilityInputConnection,
    ) : EditableConnection {
        override fun current(): Boolean = service.inputMethod === method && method.currentInputStarted &&
            method.currentInputEditorInfo === editor && method.currentInputConnection != null &&
            editor.eligible(targetPackage)

        fun readNow(): EditorSnapshot? {
            val surrounding = connection.getSurroundingText(MAX_EDITOR_TEXT + 1, MAX_EDITOR_TEXT + 1, 0)
                ?: return null
            return EditorSnapshot(
                surrounding.text.toString(), surrounding.selectionStart, surrounding.selectionEnd, surrounding.offset,
            )
        }

        override suspend fun snapshot(): EditorSnapshot? = readNow()
        override fun selectAll(length: Int) = connection.setSelection(0, length)
        override fun commit(value: String) = connection.commitText(value, 1, null)
    }
}

private fun EditorInfo.eligible(targetPackage: String): Boolean =
    packageName == targetPackage && messageEditor(
        inputType, listOfNotNull(hintText, label, fieldName, privateImeOptions).map(CharSequence::toString),
    )

internal interface EditableConnection {
    fun current(): Boolean
    suspend fun snapshot(): EditorSnapshot?
    fun selectAll(length: Int)
    fun commit(value: String)
}

internal data class EditorInsertResult(val result: Execution, val status: String)

/**
 * Each selection belongs to one verified editor and is checked before any text is sent.
 * The caller supplies nonempty expected text only for its own previously verified draft.
 */
internal suspend fun insertEditor(
    editor: EditableConnection, expected: String, value: String, stillFocused: () -> Boolean,
): EditorInsertResult {
    fun stale(status: String) = EditorInsertResult(Execution.Stale, status)
    fun uncertain() = EditorInsertResult(
        Execution.Failed("Couldn’t confirm the draft edit. Please check the message before trying again."),
        "edit_unconfirmed",
    )
    if (value.isBlank() || value.length > MAX_EDITOR_TEXT ||
        value.any { it.isISOControl() && it != '\n' && it != '\t' } || expected.length > MAX_EDITOR_TEXT
    ) return stale("invalid")

    var selectionRequested = false
    var commitRequested = false
    try {
        currentCoroutineContext().ensureActive()
        if (!stillFocused() || !editor.current()) return stale("changed")
        val initial = editor.snapshot() ?: return stale("unavailable")
        yield()
        currentCoroutineContext().ensureActive()
        if (!stillFocused() || !editor.current() || !initial.complete(expected) || initial.text != expected) {
            return stale("changed")
        }

        if (expected.isNotEmpty() && !initial.allSelected()) {
            currentCoroutineContext().ensureActive()
            if (!stillFocused() || !editor.current()) return stale("changed")
            // setSelection also returns no result. Once requested, any ambiguous
            // outcome must stop this instruction rather than repeating selection.
            selectionRequested = true
            editor.selectAll(expected.length)
            val selected = withTimeoutOrNull(SELECTION_TIMEOUT_MS) {
                repeat(SELECTION_POLLS) {
                    delay(SELECTION_POLL_MS)
                    currentCoroutineContext().ensureActive()
                    if (!stillFocused() || !editor.current()) return@withTimeoutOrNull false
                    val next = editor.snapshot() ?: return@withTimeoutOrNull false
                    yield()
                    currentCoroutineContext().ensureActive()
                    if (!stillFocused() || !editor.current() || !next.complete(expected) || next.text != expected) {
                        return@withTimeoutOrNull false
                    }
                    if (next.allSelected()) return@withTimeoutOrNull true
                }
                false
            } == true
            if (!selected) return uncertain()
        }

        // Recheck the full content and selection at the last boundary before commit.
        currentCoroutineContext().ensureActive()
        if (!stillFocused() || !editor.current()) return if (selectionRequested) uncertain() else stale("changed")
        val last = editor.snapshot() ?: return if (selectionRequested) uncertain() else stale("unavailable")
        yield()
        currentCoroutineContext().ensureActive()
        if (!stillFocused() || !editor.current() || !last.complete(expected) || last.text != expected ||
            (expected.isNotEmpty() && !last.allSelected())
        ) return if (selectionRequested) uncertain() else stale("changed")

        // The accessibility API only queues this call. The caller verifies the result.
        commitRequested = true
        editor.commit(value)
        return EditorInsertResult(Execution.Applied, "queued")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        return if (selectionRequested || commitRequested) uncertain() else stale("unavailable")
    }
}

private const val SELECTION_POLL_MS = 100L
private const val SELECTION_POLLS = 6
private const val SELECTION_TIMEOUT_MS = 1_200L

internal const val MAX_EDITOR_TEXT = 600

/** Offset -1 is accepted only for a reported empty buffer or the already known draft. */
internal data class EditorSnapshot(val text: String, val start: Int, val end: Int, val offset: Int) {
    fun complete(expectedDraft: String?): Boolean {
        if (text.length > MAX_EDITOR_TEXT || start !in 0..text.length || end !in 0..text.length) return false
        return when (offset) {
            0 -> true
            -1 -> text.isEmpty() && start == 0 && end == 0 ||
                expectedDraft != null && text == expectedDraft
            else -> false
        }
    }

    fun allSelected(): Boolean = minOf(start, end) == 0 && maxOf(start, end) == text.length
}

/** Only ordinary text and message editor variations are eligible. */
internal fun messageEditor(inputType: Int, metadata: List<String>): Boolean {
    if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    if (variation !in setOf(
            InputType.TYPE_TEXT_VARIATION_NORMAL, InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
            InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE, InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT,
        )
    ) return false
    return metadata.none(PRIVATE_FIELD::containsMatchIn)
}

private val PRIVATE_FIELD = Regex(
    "(?i)\\b(?:password|passcode|passphrase|pin|otp|one[ -]?time|verification code|" +
        "security code|authentication code|credential|private key|secret key|cvv|cvc)\\b|" +
        "密码|口令|验证码|动态码|校验码|安全码|支付密码|密钥",
)
