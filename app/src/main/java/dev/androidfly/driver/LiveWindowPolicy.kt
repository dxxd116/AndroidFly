package dev.androidfly.driver

import dev.androidfly.engine.Box

internal enum class WindowKind { APP, SYSTEM, IME, ACCESSIBILITY, OTHER }

internal data class LiveWindowInfo(
    val id: Int,
    val displayId: Int,
    val layer: Int,
    val kind: WindowKind,
    val active: Boolean,
    val focused: Boolean,
    val pip: Boolean,
    val bounds: Box,
)

internal data class LiveWindowChoice(val id: Int, val externalFocus: Boolean)

/**
 * Called only on the unobstructed application selected by selectLiveWindow.
 * On Xiaomi a virtual display can report focus at the same time as the phone.
 * A wrapper can report invisible while its activity is active and focused. Keep
 * the visibility requirement for the fallback where the phone lost focus.
 * Each control still has to be independently visible and reacquired for input.
 */
internal fun LiveWindowInfo.acceptsRoot(
    target: String, nodeWindowId: Int, nodePackage: String?, rootVisible: Boolean, externalFocus: Boolean,
): Boolean =
    displayId == 0 && kind == WindowKind.APP && nodeWindowId == id && nodePackage == target &&
        (!externalFocus || rootVisible || (active && focused))

/**
 * Choose a physical display's application window using metadata only. A second display
 * can take global focus while the phone remains visible, so report that separately.
 */
internal fun selectLiveWindow(windows: List<LiveWindowInfo>, displayBounds: Box): LiveWindowChoice? {
    if (!displayBounds.isValid()) return null
    val externalFocus = windows.any { it.displayId > 0 && it.kind == WindowKind.APP && it.focused }
    val physical = windows.filter { it.displayId == 0 }
    if (physical.any { !it.bounds.isValid() } || physical.map { it.id }.distinct().size != physical.size) return null
    val visible = physical.filter { it.bounds.intersects(displayBounds) }
    val apps = visible.filter { it.kind == WindowKind.APP }
    val surfaces = visible.filter { it.kind != WindowKind.APP }

    // A focused overlay or an active system surface can receive the user's input.
    // The app's nonfocused accessibility toolbar may be active while it is touched.
    if (surfaces.any { it.focused || (it.active && it.kind != WindowKind.ACCESSIBILITY) }) return null
    val bars = surfaces.filter { it.kind == WindowKind.SYSTEM && it.bounds.isNarrowEdgeBar(displayBounds) }

    val active = apps.filter { it.active }
    val focused = apps.filter { it.focused }
    if (active.size > 1 || focused.size > 1) return null
    if (active.isNotEmpty() && focused.isNotEmpty() && active.single().id != focused.single().id) return null
    val selected = active.singleOrNull() ?: focused.singleOrNull()
    if (selected != null) {
        if (selected.pip || apps.any { it.id != selected.id && it.layer >= selected.layer }) return null
        if (surfaces.any { it.blocks(selected, bars) }) return null
        return LiveWindowChoice(selected.id, externalFocus)
    }

    // In this special case Android has moved focus to another display. Do not infer
    // an app when a normal phone activity switch leaves no active window.
    if (!externalFocus || apps.size != 1) return null
    val fallback = apps.single()
    if (fallback.pip || !fallback.bounds.nearlyFills(displayBounds)) return null
    val keyboards = surfaces.filter { it.kind == WindowKind.IME }
    if (keyboards.size > 1 ||
        keyboards.singleOrNull()?.let { !it.isPassiveDockedIme(fallback, displayBounds, bars) } == true
    ) return null
    if (surfaces.any { it.blocks(fallback, bars) }) return null
    return LiveWindowChoice(fallback.id, externalFocus = true)
}

/**
 * A passive, bottom-docked keyboard remains an obstruction. Selection stays scoped
 * to the app. Only allow a gap below it when a known bottom navigation bar covers it.
 */
private fun LiveWindowInfo.isPassiveDockedIme(
    app: LiveWindowInfo,
    display: Box,
    bars: List<LiveWindowInfo>,
): Boolean {
    if (active || focused || pip || layer <= app.layer || !bounds.intersects(app.bounds) ||
        bounds.nearlyFills(display)
    ) return false
    val leftGap = bounds.left.toLong() - display.left.toLong()
    val rightGap = display.right.toLong() - bounds.right.toLong()
    val bottomGap = display.bottom.toLong() - bounds.bottom.toLong()
    if (leftGap !in -1L..1L || rightGap !in -1L..1L || bottomGap < -1L ||
        bounds.top < display.top || bounds.top >= display.bottom
    ) return false
    if (bottomGap <= 1L) return true
    return bars.any { bar ->
        val barBounds = bar.bounds
        val barLeftGap = barBounds.left.toLong() - display.left.toLong()
        val barRightGap = display.right.toLong() - barBounds.right.toLong()
        val barBottomGap = display.bottom.toLong() - barBounds.bottom.toLong()
        barLeftGap in -1L..1L && barRightGap in -1L..1L && barBottomGap in -1L..1L &&
            barBounds.top > bounds.top && barBounds.top.toLong() - bounds.bottom.toLong() <= 1L
    }
}

private fun LiveWindowInfo.blocks(app: LiveWindowInfo, bars: List<LiveWindowInfo>): Boolean {
    if (layer < app.layer || !bounds.intersects(app.bounds)) return false
    return when (kind) {
        // The microphone indicator can be a separate system window entirely inside
        // the status bar. Both windows remain masked and excluded from gestures.
        WindowKind.SYSTEM -> bars.none { bar ->
            bar.bounds.left <= bounds.left && bar.bounds.top <= bounds.top &&
                bar.bounds.right >= bounds.right && bar.bounds.bottom >= bounds.bottom
        }
        WindowKind.OTHER -> true
        // The gesture and screenshot paths check the exact occluded area separately.
        WindowKind.ACCESSIBILITY, WindowKind.IME -> false
        WindowKind.APP -> true
    }
}

private fun Box.isValid() = left < right && top < bottom

private fun Box.intersects(other: Box) =
    left < other.right && right > other.left && top < other.bottom && bottom > other.top

private fun Box.nearlyFills(display: Box): Boolean {
    val visibleWidth = minOf(right, display.right).toLong() - maxOf(left, display.left).toLong()
    val visibleHeight = minOf(bottom, display.bottom).toLong() - maxOf(top, display.top).toLong()
    val displayWidth = display.right.toLong() - display.left.toLong()
    val displayHeight = display.bottom.toLong() - display.top.toLong()
    // Permit up to ten percent combined insets on either axis for bars and cutouts.
    return visibleWidth * 10 >= displayWidth * 9 && visibleHeight * 10 >= displayHeight * 9
}

private fun Box.isNarrowEdgeBar(display: Box): Boolean {
    val clippedLeft = maxOf(left, display.left)
    val clippedTop = maxOf(top, display.top)
    val clippedRight = minOf(right, display.right)
    val clippedBottom = minOf(bottom, display.bottom)
    val width = clippedRight.toLong() - clippedLeft.toLong()
    val height = clippedBottom.toLong() - clippedTop.toLong()
    val displayWidth = display.right.toLong() - display.left.toLong()
    val displayHeight = display.bottom.toLong() - display.top.toLong()
    // On a scaled Xiaomi display, accessibility rounds the last edge one pixel inward.
    val horizontal = width * 10 >= displayWidth * 9 && height * 10 <= displayHeight &&
        (clippedTop - display.top <= 1 || display.bottom - clippedBottom <= 1)
    val vertical = height * 10 >= displayHeight * 9 && width * 10 <= displayWidth &&
        (clippedLeft - display.left <= 1 || display.right - clippedRight <= 1)
    return horizontal || vertical
}
