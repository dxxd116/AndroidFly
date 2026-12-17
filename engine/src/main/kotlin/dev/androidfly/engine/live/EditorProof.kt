package dev.androidfly.engine.live

import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen

/**
 * Private readback for a focused, otherwise inaccessible editor. The model only receives the
 * original Android tree. Negative IDs are local to verification and cannot identify a tap.
 */
class EditorProof(
    val source: Screen, field: Box, value: String, labels: List<Pair<String, Box>>,
) {
    val verificationScreen = source.copy(elements = buildList {
        add(Element(FIELD, listOf("Message"), field, editable = true, focused = true, value = value))
        labels.forEachIndexed { index, (text, bounds) ->
            val send = text.equals("send", true) || text == "发送"
            add(Element(-2 - index, listOf(text), bounds, clickable = send))
        }
    })

    companion object {
        const val FIELD = -1
    }
}
