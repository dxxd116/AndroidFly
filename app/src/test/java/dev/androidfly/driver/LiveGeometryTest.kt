package dev.androidfly.driver

import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import dev.androidfly.engine.live.LiveOperation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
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
        val restricted = normal.copy(packageName = "com.android.systemui")
        assertFalse(currentLiveScreen(restricted, restricted, bounds, bounds))
        val password = normal.copy(elements = listOf(Element(2, emptyList(), bounds, password = true)))
        assertFalse(currentLiveScreen(password, password, bounds, bounds))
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
