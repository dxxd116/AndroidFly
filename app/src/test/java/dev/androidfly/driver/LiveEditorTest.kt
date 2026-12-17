package dev.androidfly.driver

import android.text.InputType
import dev.androidfly.engine.Execution
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class LiveEditorTest {
    @Test fun knownOffsetAllowsOnlyWholeBoundedTextAndValidSelections() {
        assertTrue(EditorSnapshot("", 0, 0, 0).complete(null))
        assertTrue(EditorSnapshot("Hello", 3, 3, 0).complete(null))
        assertTrue(EditorSnapshot("Hello", 5, 0, 0).complete(null))
        assertFalse(EditorSnapshot("Hello", -1, 2, 0).complete(null))
        assertFalse(EditorSnapshot("Hello", 0, 6, 0).complete(null))
        assertFalse(EditorSnapshot("Hello", 0, 5, 1).complete("Hello"))
        assertTrue(EditorSnapshot("a".repeat(600), 600, 600, 0).complete(null))
        assertFalse(EditorSnapshot("a".repeat(601), 0, 0, 0).complete(null))
    }

    @Test fun unknownOffsetAllowsOnlyEmptyOrTheKnownDraft() {
        assertTrue(EditorSnapshot("", 0, 0, -1).complete(null))
        assertTrue(EditorSnapshot("你好", 2, 2, -1).complete("你好"))
        assertFalse(EditorSnapshot("你好", 2, 2, -1).complete(null))
        assertFalse(EditorSnapshot("你好", 2, 2, -1).complete("您好"))
        assertFalse(EditorSnapshot("", 0, 1, -1).complete(null))
        assertFalse(EditorSnapshot("", 0, 0, -2).complete(""))
    }

    @Test fun completeSelectionIsRequiredForReplacementInEitherDirection() {
        assertTrue(EditorSnapshot("Greeting", 0, 8, 0).allSelected())
        assertTrue(EditorSnapshot("Greeting", 8, 0, 0).allSelected())
        assertFalse(EditorSnapshot("Greeting", 0, 7, 0).allSelected())
        assertFalse(EditorSnapshot("Greeting", 8, 8, 0).allSelected())
        assertTrue(EditorSnapshot("", 0, 0, 0).allSelected())
    }

    @Test fun allowsOrdinaryMessagesAndRejectsCredentialsOrOtherEditors() {
        assertTrue(messageEditor(InputType.TYPE_CLASS_TEXT, listOf("Message")))
        assertTrue(messageEditor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE, emptyList()))
        assertTrue(messageEditor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT, emptyList()))
        assertFalse(messageEditor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, emptyList()))
        assertFalse(messageEditor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, emptyList()))
        assertFalse(messageEditor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, emptyList()))
        assertFalse(messageEditor(InputType.TYPE_CLASS_TEXT, listOf("验证码")))
        assertFalse(messageEditor(InputType.TYPE_CLASS_TEXT, listOf("Password")))
        assertFalse(messageEditor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER, listOf("Search")))
        assertFalse(messageEditor(InputType.TYPE_CLASS_NUMBER, emptyList()))
        assertFalse(messageEditor(InputType.TYPE_CLASS_PHONE, emptyList()))
        assertFalse(messageEditor(InputType.TYPE_NULL, emptyList()))
    }

    @Test fun emptyEditorIsWrittenOnceWithoutSelectingAnything() = runBlocking {
        val editor = FakeEditor(listOf(EditorSnapshot("", 0, 0, -1)))
        val result = insertEditor(editor, "", "Good afternoon", { true })
        assertEquals(Execution.Applied, result.result)
        assertEquals("queued", result.status)
        assertEquals(listOf("Good afternoon"), editor.commits)
        assertTrue(editor.selections.isEmpty())
        assertEquals(2, editor.reads)
    }

    @Test fun replacementSelectsOnceAndCommitsOnlyAfterExactFullSelection() = runBlocking {
        val initial = EditorSnapshot("你好😀", 4, 4, -1)
        val selected = EditorSnapshot("你好😀", 0, 4, -1)
        val editor = FakeEditor(listOf(initial, initial, selected, selected))
        val result = insertEditor(editor, initial.text, "新的问候", { true })
        assertEquals(Execution.Applied, result.result)
        assertEquals(listOf(4), editor.selections)
        assertEquals(listOf("新的问候"), editor.commits)
        assertEquals(4, editor.reads)
    }

    @Test fun alreadySelectedDraftDoesNotRequestAnotherSelection() = runBlocking {
        val selected = EditorSnapshot("First", 5, 0, 0)
        val editor = FakeEditor(listOf(selected))
        assertEquals(Execution.Applied, insertEditor(editor, "First", "Second", { true }).result)
        assertTrue(editor.selections.isEmpty())
        assertEquals(listOf("Second"), editor.commits)
        assertEquals(2, editor.reads)
    }

    @Test fun unexpectedTextOrInvalidInputNeverSelectsOrCommits() = runBlocking {
        val editor = FakeEditor(listOf(EditorSnapshot("someone else's text", 0, 19, 0)))
        assertEquals(Execution.Stale, insertEditor(editor, "My draft", "Replacement", { true }).result)
        assertEquals(Execution.Stale, insertEditor(editor, "My draft", "", { true }).result)
        assertEquals(Execution.Stale, insertEditor(editor, "My draft", "a".repeat(601), { true }).result)
        assertTrue(editor.selections.isEmpty())
        assertTrue(editor.commits.isEmpty())
        assertEquals(1, editor.reads)
    }

    @Test fun lossOfFocusBeforeSelectionStopsWithoutMutation() = runBlocking {
        val editor = FakeEditor(listOf(EditorSnapshot("Draft", 5, 5, -1)))
        var calls = 0
        val result = insertEditor(editor, "Draft", "Replacement") { ++calls < 2 }
        assertEquals(Execution.Stale, result.result)
        assertTrue(editor.selections.isEmpty())
        assertTrue(editor.commits.isEmpty())
    }

    @Test fun focusOrEditorChangeAfterSelectionFailsWithoutCommit() = runBlocking {
        for (loseFocus in listOf(true, false)) {
            val editor = FakeEditor(listOf(EditorSnapshot("Draft", 5, 5, -1)))
            var focused = true
            editor.onSelect = { if (loseFocus) focused = false else editor.active = false }
            val result = insertEditor(editor, "Draft", "Replacement") { focused }
            assertTrue(result.result is Execution.Failed)
            assertEquals("edit_unconfirmed", result.status)
            assertEquals(listOf(5), editor.selections)
            assertTrue(editor.commits.isEmpty())
        }
    }

    @Test fun changedOrUnavailableReadbackAfterSelectionNeverCommits() = runBlocking {
        val initial = EditorSnapshot("Draft", 5, 5, -1)
        for (next in listOf(EditorSnapshot("Edited", 0, 6, -1), null)) {
            val editor = FakeEditor(listOf(initial, next))
            val result = insertEditor(editor, "Draft", "Replacement", { true })
            assertTrue(result.result is Execution.Failed)
            assertEquals(listOf(5), editor.selections)
            assertTrue(editor.commits.isEmpty())
        }
    }

    @Test fun unconfirmedSelectionStopsRatherThanRepeatingIt() = runBlocking {
        val editor = FakeEditor(listOf(EditorSnapshot("Draft", 5, 5, -1)))
        val result = insertEditor(editor, "Draft", "Replacement", { true })
        assertTrue(result.result is Execution.Failed)
        assertEquals(listOf(5), editor.selections)
        assertTrue(editor.commits.isEmpty())
        assertTrue(editor.reads in 2..7)
    }

    @Test fun textChangingAtTheLastCheckCannotBeOverwritten() = runBlocking {
        val selected = EditorSnapshot("Draft", 0, 5, -1)
        val editor = FakeEditor(listOf(selected, EditorSnapshot("Changed", 0, 7, -1)))
        val result = insertEditor(editor, "Draft", "Replacement", { true })
        assertEquals(Execution.Stale, result.result)
        assertTrue(editor.selections.isEmpty())
        assertTrue(editor.commits.isEmpty())
    }

    @Test fun cancellationDuringSelectionNeverCommits() = runBlocking {
        val editor = FakeEditor(listOf(EditorSnapshot("Draft", 5, 5, -1)))
        val job = launch { insertEditor(editor, "Draft", "Replacement", { true }) }
        while (editor.selections.isEmpty()) yield()
        assertEquals(listOf(5), editor.selections)
        job.cancelAndJoin()
        assertTrue(editor.commits.isEmpty())
    }

    @Test fun cancellationQueuedDuringTheLastReadRunsBeforeCommit() = runBlocking {
        val editor = FakeEditor(listOf(EditorSnapshot("", 0, 0, -1)))
        lateinit var worker: Job
        editor.onSnapshot = {
            if (editor.reads == 2) launch { worker.cancel() }
        }
        worker = launch { insertEditor(editor, "", "Greeting", { true }) }
        worker.join()
        assertTrue(worker.isCancelled)
        assertEquals(2, editor.reads)
        assertTrue(editor.commits.isEmpty())
    }

    @Test fun uncertainSelectionOrCommitErrorsAreNotRetried() = runBlocking {
        val initial = EditorSnapshot("Draft", 5, 5, -1)
        val selectionError = FakeEditor(listOf(initial)).apply { failSelection = true }
        assertTrue(insertEditor(selectionError, "Draft", "Replacement", { true }).result is Execution.Failed)
        assertEquals(listOf(5), selectionError.selections)
        assertTrue(selectionError.commits.isEmpty())

        val selected = EditorSnapshot("Draft", 0, 5, -1)
        val commitError = FakeEditor(listOf(selected)).apply { failCommit = true }
        assertTrue(insertEditor(commitError, "Draft", "Replacement", { true }).result is Execution.Failed)
        assertEquals(listOf("Replacement"), commitError.commits)
    }

    private class FakeEditor(private val snapshots: List<EditorSnapshot?>) : EditableConnection {
        var active = true
        var reads = 0
        var failSelection = false
        var failCommit = false
        var onSelect: () -> Unit = {}
        var onSnapshot: () -> Unit = {}
        val selections = mutableListOf<Int>()
        val commits = mutableListOf<String>()

        override fun current() = active
        override suspend fun snapshot(): EditorSnapshot? {
            val current = snapshots[minOf(reads++, snapshots.lastIndex)]
            onSnapshot()
            return current
        }
        override fun selectAll(length: Int) {
            selections += length
            onSelect()
            if (failSelection) error("Synthetic selection failure")
        }
        override fun commit(value: String) {
            commits += value
            if (failCommit) error("Synthetic commit failure")
        }
    }
}
