package dev.androidfly.driver

import dev.androidfly.engine.Action
import dev.androidfly.engine.Box
import dev.androidfly.engine.Screen
import dev.androidfly.engine.live.LiveHold
import dev.androidfly.engine.live.LiveOperation
import dev.androidfly.engine.restricted
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** The observation and the app-window bounds must still be exactly the ones used to plan. */
internal fun currentLiveScreen(expected: Screen, current: Screen, expectedBounds: Box, currentBounds: Box): Boolean =
    sameWindow(expected, current) && expected == current && expectedBounds == currentBounds &&
        !current.restricted()

/** A node action is addressed directly to the selected app, unlike a raw gesture.
 * Only our own non-focusable toolbar is absent from Android's window screenshot.
 */
internal fun coveredNode(bounds: Box, above: List<LiveWindowInfo>) = above.any {
    val other = it.bounds
    it.kind != WindowKind.ACCESSIBILITY && bounds.left < other.right && bounds.right > other.left &&
        bounds.top < other.bottom && bounds.bottom > other.top
}

internal fun liveActionHold(
    phone: LiveWindowInfo, above: List<LiveWindowInfo>, externalFocus: Boolean, operation: LiveOperation,
): LiveHold? {
    val covered = when (operation) {
        is LiveOperation.OpenWebsite -> false // An explicit package and display, no global keyboard input.
        is LiveOperation.Gesture -> above.any { segmentTouchesBox(operation, it.bounds) }
        is LiveOperation.Semantic -> when (val action = operation.action) {
            is Action.Type -> {
                if (!phone.focused) return LiveHold.FOCUS
                coveredNode(action.target.bounds, above)
            }
            is Action.Submit -> {
                if (!phone.focused) return LiveHold.FOCUS
                coveredNode(action.target.bounds, above)
            }
            Action.Back, Action.Home -> {
                if (externalFocus || !phone.focused) return LiveHold.FOCUS
                false
            }
            is Action.Tap -> coveredNode(action.target.bounds, above)
            else -> false
        }
    }
    return if (covered) LiveHold.COVERED else null
}

/**
 * A linear gesture stays inside the window and safe display area when both endpoints do.
 * Windows above the app are treated as closed rectangles, including their edges.
 */
internal fun safeLiveGesture(
    bounds: Box,
    safeDisplay: Box,
    obstacles: List<Box>,
    motion: LiveOperation.Gesture,
): Boolean {
    if (!validBox(bounds) || !validBox(safeDisplay) || obstacles.size > 32 || obstacles.any { !validBox(it) }) {
        return false
    }
    val startInside = inside(bounds, motion.x, motion.y) && inside(safeDisplay, motion.x, motion.y)
    val endInside = inside(bounds, motion.endX, motion.endY) && inside(safeDisplay, motion.endX, motion.endY)
    if (!startInside || !endInside) return false
    return obstacles.none { segmentTouchesBox(motion, it) }
}

private fun validBox(box: Box) = box.left < box.right && box.top < box.bottom

private fun inside(box: Box, x: Int, y: Int) =
    x >= box.left && x < box.right && y >= box.top && y < box.bottom

/** Liang–Barsky clipping, using doubles to avoid overflow in coordinate differences. */
private fun segmentTouchesBox(motion: LiveOperation.Gesture, box: Box): Boolean {
    val x = motion.x.toDouble()
    val y = motion.y.toDouble()
    val dx = motion.endX.toDouble() - x
    val dy = motion.endY.toDouble() - y
    var enter = 0.0
    var exit = 1.0
    val sides = listOf(
        -dx to (x - box.left), dx to (box.right - x),
        -dy to (y - box.top), dy to (box.bottom - y),
    )
    for ((direction, distance) in sides) {
        if (direction == 0.0) {
            if (distance < 0.0) return false
        } else {
            val crossing = distance / direction
            if (direction < 0) enter = maxOf(enter, crossing) else exit = minOf(exit, crossing)
            if (enter > exit) return false
        }
    }
    return true
}

/**
 * Android cannot cancel an admitted gesture. Keep later operations out until its callback
 * arrives, including after cancellation of the coroutine which requested it.
 */
internal class LiveGestureAdmission {
    private val lock = Any()
    private var pending: Any? = null

    val inProgress: Boolean get() = synchronized(lock) { pending != null }

    suspend fun dispatch(send: (complete: (Boolean) -> Unit) -> Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            val token = Any()
            var cancelled = false
            continuation.invokeOnCancellation {
                synchronized(lock) { cancelled = true }
            }
            synchronized(lock) {
                if (pending != null) {
                    if (continuation.isActive) continuation.resume(false)
                    return@suspendCancellableCoroutine
                }
                if (cancelled || !continuation.isActive) return@suspendCancellableCoroutine
                pending = token
                val accepted = send { success ->
                    val matched = synchronized(lock) {
                        if (pending === token) {
                            pending = null
                            true
                        } else false
                    }
                    if (matched && continuation.isActive) continuation.resume(success)
                }
                if (!accepted && pending === token) {
                    pending = null
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        }
}
