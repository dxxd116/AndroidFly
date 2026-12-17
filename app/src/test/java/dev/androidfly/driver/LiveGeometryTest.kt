package dev.androidfly.driver

import dev.androidfly.engine.Action
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import dev.androidfly.engine.live.LiveHold
import dev.androidfly.engine.live.LiveOperation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveGeometryTest {
    private val bounds = Box(100, 200, 900, 1800)
    private val display = Box(20, 80, 980, 1900)
    private val normal = Screen(
        "example.clock",
        listOf(Element(1, listOf("World clock"), Box(110, 300, 400, 400), clickable = true)),
        windowId = 42,
    )

    @Test fun gesturesRequireTheSameForegroundWindowAndFullObservation() {
        assertTrue(currentLiveScreen(normal, normal, bounds, bounds))
        assertFalse(currentLiveScreen(normal, normal.copy(windowId = 43), bounds, bounds))
        assertFalse(currentLiveScreen(normal, normal.copy(packageName = "example.other"), bounds, bounds))
        assertFalse(currentLiveScreen(normal.copy(windowId = -1), normal.copy(windowId = -1), bounds, bounds))
        assertFalse(currentLiveScreen(normal, normal.copy(elements = emptyList()), bounds, bounds))
        assertFalse(currentLiveScreen(normal, normal, bounds, bounds.copy(right = 899)))
        assertFalse(currentLiveScreen(normal, normal.copy(keyboardVisible = true), bounds, bounds))
        val typing = normal.copy(keyboardVisible = true)
        assertTrue(currentLiveScreen(typing, typing, bounds, bounds))
        val restricted = normal.copy(packageName = "com.android.systemui")
        assertFalse(currentLiveScreen(restricted, restricted, bounds, bounds))
        val password = normal.copy(elements = listOf(Element(2, emptyList(), bounds, password = true)))
        assertFalse(currentLiveScreen(password, password, bounds, bounds))
    }

    @Test fun foreignFocusHoldsTypingAndGlobalNavigationButNotAnUnobstructedTap() {
        val phone = LiveWindowInfo(4537, 0, 0, WindowKind.APP, false, false, false, Box(0, 0, 1079, 2399))
        val ime = LiveWindowInfo(4510, 0, 1, WindowKind.IME, false, false, false, Box(0, 1511, 1079, 2399))
        val button = normal.elements.single()
        val field = button.copy(editable = true, focused = true)
        fun hold(action: Action, focused: Boolean = false, external: Boolean = true) =
            liveActionHold(phone.copy(focused = focused), listOf(ime), external, LiveOperation.Semantic(action))
        assertNull(hold(Action.Tap(button)))
        assertEquals(LiveHold.FOCUS, hold(Action.Type(field, "test")))
        assertEquals(LiveHold.FOCUS, hold(Action.Submit(field)))
        assertNull(hold(Action.Type(field, "test"), focused = true))
        assertEquals(LiveHold.FOCUS, hold(Action.Back, focused = true))
        assertEquals(LiveHold.FOCUS, hold(Action.Home))
        assertNull(hold(Action.Back, focused = true, external = false))
        val covered = field.copy(bounds = Box(20, 1450, 800, 1512))
        assertEquals(LiveHold.COVERED, hold(Action.Tap(covered)))
        assertEquals(LiveHold.COVERED, hold(Action.Type(covered, "test"), focused = true))
        assertNull(hold(Action.Tap(button.copy(bounds = Box(20, 1450, 800, 1511)))))
    }

    @Test fun gesturesAboveKeyboardAreAllowedButCrossingKeyboardOrToolbarWaits() {
        val phone = LiveWindowInfo(1, 0, 0, WindowKind.APP, false, false, false, bounds)
        val ime = LiveWindowInfo(2, 0, 1, WindowKind.IME, false, false, false, Box(0, 1400, 1000, 2000))
        val bar = ime.copy(id = 3, layer = 2, kind = WindowKind.ACCESSIBILITY, bounds = Box(100, 250, 900, 400))
        fun hold(motion: LiveOperation.Gesture) = liveActionHold(phone, listOf(ime, bar), true, motion)
        assertNull(hold(LiveOperation.Gesture(200, 550)))
        assertEquals(LiveHold.COVERED, hold(LiveOperation.Gesture(200, 1000, 600, 1500)))
        assertEquals(LiveHold.COVERED, hold(LiveOperation.Gesture(400, 320)))
        assertEquals(LiveHold.COVERED, hold(LiveOperation.Gesture(500, 1400)))
    }

    @Test fun bothEndpointsMustStayInsideTheAppAndSafeDisplay() {
        assertTrue(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(100, 200)))
        assertTrue(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(899, 1799)))
        assertTrue(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(200, 300, 800, 1700)))
        assertFalse(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(99, 300)))
        assertFalse(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(900, 300)))
        assertFalse(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(200, 1800)))
        assertFalse(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(200, 300, 901, 300)))
        assertFalse(safeLiveGesture(bounds, Box(150, 250, 850, 1750), emptyList(), LiveOperation.Gesture(110, 300)))
        assertFalse(safeLiveGesture(bounds, Box(150, 250, 850, 1750), emptyList(), LiveOperation.Gesture(200, 300, 851, 300)))
    }

    @Test fun entirePathMustAvoidEveryOverlayAndKeyboardWindow() {
        val overlay = Box(400, 600, 600, 900)
        assertFalse(safeLiveGesture(bounds, display, listOf(overlay), LiveOperation.Gesture(500, 700)))
        assertFalse(safeLiveGesture(bounds, display, listOf(overlay), LiveOperation.Gesture(200, 700, 800, 700)))
        assertFalse(safeLiveGesture(bounds, display, listOf(overlay), LiveOperation.Gesture(800, 700, 200, 700)))
        assertFalse(safeLiveGesture(bounds, display, listOf(overlay), LiveOperation.Gesture(500, 400, 500, 1000)))
        assertFalse(safeLiveGesture(bounds, display, listOf(overlay), LiveOperation.Gesture(200, 400, 700, 1000)))
        // A stroke touching a window boundary is treated as obstructed.
        assertFalse(safeLiveGesture(bounds, display, listOf(overlay), LiveOperation.Gesture(200, 600, 400, 600)))
        assertTrue(safeLiveGesture(bounds, display, listOf(overlay), LiveOperation.Gesture(200, 300, 800, 300)))

        val keyboard = Box(0, 1200, 1000, 2000)
        assertTrue(safeLiveGesture(bounds, display, listOf(keyboard), LiveOperation.Gesture(200, 300, 200, 1100)))
        assertFalse(safeLiveGesture(bounds, display, listOf(keyboard), LiveOperation.Gesture(200, 300, 200, 1300)))
        // The bounding boxes overlap, but the diagonal path does not touch the overlay.
        assertTrue(safeLiveGesture(bounds, display, listOf(Box(150, 700, 300, 850)),
            LiveOperation.Gesture(200, 200, 800, 800)))
    }

    @Test fun unknownGeometryAndExcessiveWindowCountsFailClosed() {
        val motion = LiveOperation.Gesture(200, 300)
        assertFalse(safeLiveGesture(Box(0, 0, 0, 100), display, emptyList(), motion))
        assertFalse(safeLiveGesture(bounds, Box(0, 0, 100, 0), emptyList(), motion))
        assertFalse(safeLiveGesture(bounds, display, listOf(Box(0, 0, 0, 0)), motion))
        assertTrue(safeLiveGesture(bounds, display, List(32) { Box(1000, 2000, 1100, 2100) }, motion))
        assertFalse(safeLiveGesture(bounds, display, List(33) { Box(1000, 2000, 1100, 2100) }, motion))
        assertFalse(safeLiveGesture(bounds, display, emptyList(), LiveOperation.Gesture(Int.MIN_VALUE, Int.MAX_VALUE)))
    }

    @Test fun cancellationKeepsTheStrokeInProgressUntilAndroidSettlesIt() = runBlocking {
        val admission = LiveGestureAdmission()
        lateinit var oldCallback: (Boolean) -> Unit
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            admission.dispatch { callback -> oldCallback = callback; true }
        }
        assertTrue(admission.inProgress)
        first.cancelAndJoin()
        assertTrue(admission.inProgress)
        var dispatched = false
        assertFalse(admission.dispatch { dispatched = true; true })
        assertFalse(dispatched)

        oldCallback(true)
        assertFalse(admission.inProgress)
        lateinit var newCallback: (Boolean) -> Unit
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            admission.dispatch { callback -> newCallback = callback; true }
        }
        assertTrue(admission.inProgress)
        oldCallback(false)
        assertTrue(admission.inProgress)
        newCallback(true)
        assertTrue(second.await())
        assertFalse(admission.inProgress)
    }

    @Test fun rejectedOrCancelledAndroidStrokesReleaseTheirAdmission() = runBlocking {
        val admission = LiveGestureAdmission()
        assertFalse(admission.dispatch { false })
        assertFalse(admission.inProgress)
        lateinit var callback: (Boolean) -> Unit
        val rejected = async(start = CoroutineStart.UNDISPATCHED) {
            admission.dispatch { done -> callback = done; true }
        }
        assertTrue(admission.inProgress)
        callback(false)
        assertFalse(rejected.await())
        assertFalse(admission.inProgress)
    }
}
