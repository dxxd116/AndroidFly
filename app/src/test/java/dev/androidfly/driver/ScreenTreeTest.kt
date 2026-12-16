package dev.androidfly.driver

import dev.androidfly.engine.Box
import dev.androidfly.engine.Direction
import dev.androidfly.engine.Screen
import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTreeTest {
    private fun node(
        id: Int,
        parent: Int? = null,
        labels: List<String> = emptyList(),
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        focused: Boolean = false,
        password: Boolean = false,
        enabled: Boolean = true,
        checked: Boolean? = null,
        value: String? = null,
        canSubmit: Boolean = false,
    ) = NodeRecord(
        id, parent, listOf(id), Box(id * 10, 0, id * 10 + 100, 100), labels,
        visible = true, clickable, editable, focused, scrollable, password, enabled,
        checked, selected = false, value, canSubmit, childCount = 0,
    )

    @Test fun selectedTabOwnsItsLabelEvenWhenTheSurroundingBarIsClickable() {
        val screen = projectScreen("app", 4, listOf(
            node(0, clickable = true),
            node(1, 0, listOf("世界时钟")).copy(selected = true, tab = true),
            node(2, 1, listOf("世界时钟")).copy(selected = true),
            node(3, 0, listOf("秒表"), clickable = true).copy(tab = true),
        ))
        val selected = screen.elements.single { it.selected }
        assertTrue(selected.tab)
        assertEquals(1, selected.id)
        assertEquals(listOf("世界时钟"), selected.labels)
        assertFalse(selected.clickable)
        assertTrue(screen.elements.single { it.id == 0 }.labels.isEmpty())
    }

    @Test fun clickableAncestorOwnsDescendantLabelsWithoutDuplicates() {
        val screen = projectScreen("app", 7, listOf(
            node(0, labels = listOf("Music"), clickable = true),
            node(1, parent = 0, labels = listOf("Music", "Play")),
            node(2, parent = 0, labels = listOf("Play")),
        ))
        assertEquals(1, screen.elements.size)
        assertEquals(listOf("Music", "Play"), screen.elements.single().labels)
        assertTrue(screen.elements.single().clickable)
        assertEquals(0, screen.elements.single().id)
    }

    @Test fun nestedControlsPreferDeeperDuplicateButSiblingMatchesRemain() {
        val screen = projectScreen("app", 7, listOf(
            node(0, labels = listOf("Like"), clickable = true),
            node(1, parent = 0, labels = listOf("Like"), clickable = true, checked = true),
            node(2, labels = listOf("Like"), clickable = true, checked = false),
        ))
        assertTrue(screen.elements.first { it.id == 0 }.labels.isEmpty())
        assertEquals(listOf(1, 2), screen.elements.filter { "Like" in it.labels }.map { it.id })
        assertEquals(true, screen.elements.first { it.id == 1 }.checked)
        assertEquals(false, screen.elements.first { it.id == 2 }.checked)
    }

    @Test fun disabledChildDoesNotHideEnabledAncestorLabel() {
        val screen = projectScreen("app", 7, listOf(
            node(0, labels = listOf("Next"), clickable = true),
            node(1, parent = 0, labels = listOf("Next"), clickable = true, enabled = false),
        ))
        assertEquals(listOf(0), screen.elements.filter { "Next" in it.labels }.map { it.id })
    }

    @Test fun editableValuesStayOutOfParentAndFieldLabels() {
        val screen = projectScreen("app", 7, listOf(
            node(0, labels = listOf("Search for private query"), clickable = true),
            node(1, parent = 0, labels = listOf("private query")),
            node(2, parent = 0, labels = listOf("Search box"), editable = true,
                focused = true, value = "private query", canSubmit = true),
        ))
        assertTrue(screen.elements.flatMap { it.labels }.none { "private query" in it })
        val field = screen.elements.single { it.editable }
        assertEquals(listOf("Search box"), field.labels)
        assertEquals("private query", field.value)
        assertTrue(field.focused)
        assertTrue(field.canSubmit)
    }

    @Test fun passwordNeverProducesLabelsOrValue() {
        val screen = projectScreen("app", 7, listOf(
            node(0, labels = listOf("Merged secret"), clickable = true),
            node(1, parent = 0, labels = listOf("Secret"), editable = true,
                password = true, value = "secret", canSubmit = false),
        ))
        assertTrue(screen.elements.flatMap { it.labels }.isEmpty())
        assertNull(screen.elements.single { it.password }.value)
    }

    @Test fun targetMustBelongToOriginalAndUnchangedWindowAndNode() {
        val screen = projectScreen("app", 7, listOf(node(0, labels = listOf("Send"), clickable = true)))
        val target = screen.elements.single()
        assertTrue(isCurrentTarget(screen, screen, target))
        assertFalse(isCurrentTarget(screen, screen.copy(windowId = 8), target))
        assertFalse(isCurrentTarget(screen, screen.copy(packageName = "other"), target))
        assertFalse(isCurrentTarget(screen, screen.copy(elements = listOf(target.copy(enabled = false))), target))
        assertFalse(isCurrentTarget(screen, screen.copy(elements = listOf(target.copy(password = true))), target))
        assertFalse(isCurrentTarget(screen, screen.copy(elements = listOf(target.copy(bounds = Box(0, 0, 99, 100)))), target))
        assertFalse(isCurrentTarget(screen, screen, target.copy(labels = listOf("forged"))))
        assertFalse(isCurrentTarget(Screen("app", listOf(target)), screen, target))
    }

    @Test fun changedEditableValueAndSubmitCapabilityInvalidateTarget() {
        val original = projectScreen("app", 7, listOf(node(0, editable = true, value = "old", canSubmit = true)))
        val field = original.elements.single()
        assertFalse(isCurrentTarget(original, original.copy(elements = listOf(field.copy(value = "new"))), field))
        assertFalse(isCurrentTarget(original, original.copy(elements = listOf(field.copy(canSubmit = false))), field))
    }

    @Test fun onlyTypingMayFollowTheSameFieldGainingFocus() {
        val original = projectScreen("app", 7, listOf(node(0, editable = true, value = "")))
        val field = original.elements.single()
        val focused = field.copy(focused = true, canSubmit = true)
        val current = original.copy(elements = listOf(focused))
        assertTrue(isCurrentTarget(original, current, field, typing = true))
        assertFalse(isCurrentTarget(original, current, field))
        assertFalse(isCurrentTarget(original, current.copy(elements = listOf(focused.copy(value = "user text"))), field, typing = true))
        assertFalse(isCurrentTarget(original, current.copy(windowId = 9), field, typing = true))
        assertFalse(isCurrentTarget(current, original, focused, typing = true))
    }

    @Test fun passwordInputVariationsAreRecognizedEvenWithoutPasswordFlag() {
        assertTrue(passwordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(passwordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD))
        assertTrue(passwordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(passwordInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(passwordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
        assertFalse(passwordInputType(InputType.TYPE_CLASS_NUMBER))
    }

    @Test fun siblingLabelsDoNotEchoAnEditableValue() {
        val screen = projectScreen("app", 7, listOf(
            node(0),
            node(1, parent = 0, labels = listOf("Value: private query")),
            node(2, parent = 0, labels = listOf("Search"), editable = true, value = "private query"),
        ))
        assertTrue(screen.elements.flatMap { it.labels }.none { "private query" in it })
        assertEquals("private query", screen.elements.single { it.editable }.value)
    }

    @Test fun separateClickableSearchResultsRemainLocallyAddressable() {
        val screen = projectScreen("app", 7, listOf(
            node(0),
            node(1, parent = 0, labels = listOf("Search"), editable = true, value = "battery"),
            node(2, parent = 0, clickable = true),
            node(3, parent = 2, labels = listOf("Battery Saver reminders")),
        ))
        assertEquals(listOf("Battery Saver reminders"), screen.elements.single { it.clickable }.labels)
        assertEquals(listOf("Search"), screen.elements.single { it.editable }.labels)
    }

    @Test fun swipeAvoidsKeyboardAndOverlaysAndRespectsDirection() {
        val area = Box(0, 0, 1000, 2000)
        val keyboard = Box(0, 1400, 1000, 2000)
        val overlay = Box(300, 100, 700, 400)
        val down = safeSwipe(area, listOf(keyboard, overlay), Direction.DOWN, 1f)!!
        assertTrue(down.startY > down.endY)
        assertTrue(down.startY < keyboard.top)
        assertTrue(down.startY > overlay.bottom && down.endY > overlay.bottom)
        val right = safeSwipe(area, listOf(keyboard), Direction.RIGHT, 1f)!!
        assertTrue(right.startX > right.endX)
        assertNotEquals(right.startX, right.endX)
        assertNull(safeSwipe(area, listOf(area), Direction.DOWN, 1f))
        assertNull(safeSwipe(area, List(33) { Box(2000, 2000, 2100, 2100) }, Direction.DOWN, 1f))
        assertNull(safeSwipe(Box(0, 0, 30, 30), emptyList(), Direction.DOWN, 1f))
    }
}
