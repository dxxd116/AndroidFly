package dev.androidfly.engine.live

import dev.androidfly.engine.Action
import dev.androidfly.engine.Box
import dev.androidfly.engine.Screen

/**
 * Local only. A screen image masks editable text and a conversation can change
 * without Android changing the window ID or the location of the Send button.
 */
class ChatBinding internal constructor(
    private val app: String,
    private val windowId: Int,
    private val bounds: Box,
    internal val recipient: String,
    internal val text: String,
) {
    internal fun sameChat(screen: Screen): Boolean =
        screen.packageName == app && screen.windowId == windowId &&
            chatRecipient(screen, bounds, recipient) == recipient

    internal fun ready(screen: Screen): Boolean =
        sameChat(screen) && chatComposer(screen, bounds)?.value == text

    /** Rechecked in the Android driver on the same capture used to reacquire the control. */
    fun permits(screen: Screen, action: Action): Boolean = when (action) {
        is Action.Type -> sameChat(screen) && chatComposer(screen, bounds) == action.target && action.value == text
        is Action.Tap -> ready(screen) && chatSendButton(screen, bounds) == action.target
        else -> false
    }

    internal fun cleared(screen: Screen): Boolean =
        sameChat(screen) && chatComposer(screen, bounds)?.value == ""
}
