package dev.androidfly.driver

import dev.androidfly.engine.Box
import kotlin.math.abs

/**
 * Extend the keyboard obstruction to include its adjacent Chrome accessory.
 * The caller verifies Chrome ownership and the accessory's native subtree.
 */
internal fun chromeKeyboardAccessory(
    ime: LiveWindowInfo,
    app: LiveWindowInfo,
    bar: Box,
    display: Box,
): LiveWindowInfo? {
    if (ime.kind != WindowKind.IME || app.kind != WindowKind.APP ||
        ime.displayId != 0 || app.displayId != 0 || ime.id < 0 || app.id < 0 || ime.id == app.id ||
        ime.layer <= app.layer || ime.active || ime.focused || ime.pip || app.pip
    ) return null
    val keyboard = ime.bounds
    val window = app.bounds
    if (!keyboard.validAccessoryBox() || !window.validAccessoryBox() ||
        !bar.validAccessoryBox() || !display.validAccessoryBox()
    ) return null

    // Window bounds are rounded independently on scaled displays.
    if (!nearAccessoryEdge(window.left, display.left) || !nearAccessoryEdge(window.right, display.right) ||
        !nearAccessoryEdge(keyboard.left, display.left) || !nearAccessoryEdge(keyboard.right, display.right) ||
        !nearAccessoryEdge(bar.left, display.left) || !nearAccessoryEdge(bar.right, display.right) ||
        !nearAccessoryEdge(keyboard.bottom, display.bottom) || !nearAccessoryEdge(bar.bottom, keyboard.top)
    ) return null
    if (window.top.toLong() < display.top.toLong() - 1 || window.bottom.toLong() > display.bottom.toLong() + 1 ||
        keyboard.top.toLong() < display.top.toLong() - 1 || bar.top.toLong() < display.top.toLong() - 1 ||
        bar.left.toLong() < window.left.toLong() - 1 || bar.right.toLong() > window.right.toLong() + 1 ||
        bar.top.toLong() < window.top.toLong() - 1 || bar.bottom.toLong() > window.bottom.toLong() + 1 ||
        bar.top >= keyboard.top
    ) return null

    val displayHeight = display.bottom.toLong() - display.top.toLong()
    val keyboardHeight = keyboard.bottom.toLong() - keyboard.top.toLong()
    val barHeight = bar.bottom.toLong() - bar.top.toLong()
    // Exclude a full-screen IME and panels substantially larger than a keyboard accessory.
    if (keyboardHeight * 8 < displayHeight || keyboardHeight * 10 >= displayHeight * 9 ||
        barHeight * 6 > displayHeight || barHeight > keyboardHeight
    ) return null

    return ime.copy(bounds = Box(
        minOf(keyboard.left, bar.left), bar.top, maxOf(keyboard.right, bar.right), keyboard.bottom,
    ))
}

private fun Box.validAccessoryBox() = left < right && top < bottom

private fun nearAccessoryEdge(a: Int, b: Int) = abs(a.toLong() - b.toLong()) <= 1L
