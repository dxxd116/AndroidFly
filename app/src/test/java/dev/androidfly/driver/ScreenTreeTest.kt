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
        visible: Boolean = true,
        widget: String? = null,
    ) = NodeRecord(
        id, parent, listOf(id), Box(id * 10, 0, id * 10 + 100, 100), labels,
        visible, clickable, editable, focused, scrollable, password, enabled,
        checked, selected = false, value, canSubmit, childCount = 0, widget = widget,
    )

    @Test fun retainedListRowsPreserveTheirNearestParentAndOriginalLabels() {
        val root = node(0, scrollable = true, widget = "ListView")
        val omittedContainer = node(1, parent = 0)
        val first = node(2, parent = 1, clickable = true, widget = "LinearLayout").copy(path = listOf(4, 7, 2))
        val second = node(5, parent = 0, clickable = true, widget = "LinearLayout")
        val screen = projectScreen("app", 7, listOf(root, omittedContainer, first,
            node(3, parent = 2, labels = listOf("First title"), widget = "TextView"),
            node(4, parent = 2, labels = listOf("First preview"), widget = "TextView"),
            second, node(6, parent = 5, labels = listOf("Second title"), widget = "TextView")))
        val list = screen.elements.single { it.id == 0 }
        val row1 = screen.elements.single { it.id == 2 }
        val row2 = screen.elements.single { it.id == 5 }
        assertNull(list.parentId)
        assertEquals("ListView", list.widget)
        assertEquals(list.id, row1.parentId)
        assertEquals(list.id, row2.parentId)
        assertEquals("LinearLayout", row1.widget)
        assertEquals(listOf("First title", "First preview"), row1.labels)
        assertEquals(listOf("Second title"), row2.labels)
        assertEquals(listOf(4, 7, 2), first.path)
        val retained = screen.elements.map { it.id }.toSet()
        assertTrue(screen.elements.all { it.parentId == null || it.parentId in retained })
    }

    @Test fun invisibleAndOmittedAncestorsResolveToVisibleRetainedParent() {
        val screen = projectScreen("app", 7, listOf(
            node(0, scrollable = true, widget = "ListView"),
            node(1, parent = 0, visible = false, widget = "FrameLayout"),
            node(2, parent = 1, clickable = true, widget = "LinearLayout"),
            node(3, parent = 2, widget = "FrameLayout"),
            node(4, parent = 3, labels = listOf("Open"), clickable = true, widget = "Button"),
            node(5, parent = 999, labels = listOf("Orphan"), clickable = true, widget = "Button"),
        ))
        assertEquals(listOf(0, 2, 4, 5), screen.elements.map { it.id })
        assertEquals(0, screen.elements.single { it.id == 2 }.parentId)
        assertEquals(2, screen.elements.single { it.id == 4 }.parentId)
        assertNull(screen.elements.single { it.id == 5 }.parentId)
        assertEquals("Button", screen.elements.single { it.id == 4 }.widget)
    }

    @Test fun noninteractiveContainersPreserveListRowGrouping() {
        val screen = projectScreen("app", 7, listOf(
            node(0, widget = "FrameLayout").copy(childCount = 1),
            node(1, parent = 0, scrollable = true, widget = "ListView").copy(childCount = 2),
            node(2, parent = 1, widget = "LinearLayout").copy(childCount = 2),
            node(3, parent = 2, labels = listOf("First title"), widget = "TextView"),
            node(4, parent = 2, labels = listOf("First preview"), widget = "TextView"),
            node(5, parent = 1, widget = "LinearLayout").copy(childCount = 2),
            node(6, parent = 5, labels = listOf("Second title"), widget = "TextView"),
            node(7, parent = 5, labels = listOf("Second preview"), widget = "TextView"),
        ))
        assertEquals((0..7).toList(), screen.elements.map { it.id })
        assertNull(screen.elements.single { it.id == 0 }.parentId)
        assertEquals(0, screen.elements.single { it.id == 1 }.parentId)
        assertEquals(1, screen.elements.single { it.id == 2 }.parentId)
        assertEquals(2, screen.elements.single { it.id == 3 }.parentId)
        assertEquals(2, screen.elements.single { it.id == 4 }.parentId)
        assertEquals(1, screen.elements.single { it.id == 5 }.parentId)
        assertEquals(5, screen.elements.single { it.id == 6 }.parentId)
        assertEquals(5, screen.elements.single { it.id == 7 }.parentId)
        assertTrue(screen.elements.none { it.clickable || it.editable })
        assertEquals(listOf("First title"), screen.elements.single { it.id == 3 }.labels)
        assertEquals(listOf("First preview"), screen.elements.single { it.id == 4 }.labels)
    }

    @Test fun emptyGroupingContainersDoNotCreateActionableScreenElements() {
        val screen = projectScreen("app", 7, listOf(
            node(0, widget = "FrameLayout").copy(childCount = 1),
            node(1, parent = 0, widget = "LinearLayout").copy(childCount = 1),
            node(2, parent = 1, widget = "TextView"),
        ))
        assertTrue(screen.elements.isEmpty())
    }

    @Test fun editableAndPasswordDescendantsNeverExposePrivateContent() {
        val screen = projectScreen("app", 7, listOf(
            node(0, widget = "FrameLayout").copy(childCount = 2),
            node(1, parent = 0, labels = listOf("Merged private value"), clickable = true, widget = "LinearLayout")
                .copy(childCount = 2),
            node(2, parent = 1, labels = listOf("Search"), editable = true, value = "private value", widget = "EditText")
                .copy(childCount = 2),
            node(3, parent = 2, labels = listOf("private value"), widget = "TextView"),
            node(4, parent = 2, labels = listOf("private child action"), clickable = true, widget = "Button"),
            node(5, parent = 1, labels = listOf("secret"), editable = true, password = true, value = "secret", widget = "EditText")
                .copy(childCount = 1),
            node(6, parent = 5, labels = listOf("secret"), clickable = true, widget = "TextView"),
            node(7, parent = 0, labels = listOf("Public"), clickable = true, widget = "Button"),
        ))
        assertTrue(screen.elements.none { it.id in setOf(3, 4, 6) })
        assertTrue(screen.elements.flatMap { it.labels }.none { it.contains("private") || it.contains("secret") })
        val field = screen.elements.single { it.id == 2 }
        val password = screen.elements.single { it.id == 5 }
        assertEquals(1, field.parentId)
        assertEquals(1, password.parentId)
        assertEquals("private value", field.value)
        assertNull(password.value)
        assertEquals(listOf("Public"), screen.elements.single { it.id == 7 }.labels)
    }

    @Test fun changedParentOrWidgetInvalidatesAReacquiredTarget() {
        val screen = projectScreen("app", 7, listOf(
            node(0, scrollable = true, widget = "ListView"),
            node(1, parent = 0, labels = listOf("Open"), clickable = true, widget = "Button"),
        ))
        val target = screen.elements.single { it.id == 1 }
        val moved = screen.copy(elements = screen.elements.map { if (it.id == 1) it.copy(parentId = null) else it })
        val changedWidget = screen.copy(elements = screen.elements.map { if (it.id == 1) it.copy(widget = "TextView") else it })
        assertTrue(isCurrentTarget(screen, screen, target))
        assertFalse(isCurrentTarget(screen, moved, target))
        assertFalse(isCurrentTarget(screen, changedWidget, target))
    }

    @Test fun frameworkWidgetNamesExcludePackagesAndCustomClasses() {
        assertEquals("TextView", frameworkWidget("android.widget.TextView"))
        assertEquals("EditText", frameworkWidget(StringBuilder("android.widget.EditText")))
        assertEquals("ListView", frameworkWidget("android.widget.ListView"))
        assertEquals("ViewGroup", frameworkWidget("android.view.ViewGroup"))
        assertEquals("WebView", frameworkWidget("android.webkit.WebView"))
        for (value in listOf(null, "", "TextView", "com.example.PrivateView",
                "androidx.recyclerview.widget.RecyclerView", "com.example.android.widget.TextView",
                "android.widget.CustomAppView", "android.widget.TextView\$Private", "android.view.Window",
                "android.webkit.WebViewClient", "android.widget.TextView.extra", "android.widget.TextView\n")) {
            assertNull(value, frameworkWidget(value))
        }
    }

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
