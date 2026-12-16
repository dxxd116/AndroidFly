package dev.androidfly.driver

import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen

/** A transient copy of the parts of a node that are safe to inspect. No Android nodes are kept. */
internal data class NodeRecord(
    val id: Int,
    val parentId: Int?,
    val path: List<Int>,
    val bounds: Box,
    val labels: List<String>,
    val visible: Boolean,
    val clickable: Boolean,
    val editable: Boolean,
    val focused: Boolean,
    val scrollable: Boolean,
    val password: Boolean,
    val enabled: Boolean,
    val checked: Boolean?,
    val selected: Boolean,
    val value: String?,
    val canSubmit: Boolean,
    val childCount: Int,
    val tab: Boolean = false,
)

private const val MAX_LABELS_PER_ELEMENT = 20

/**
 * Fold passive child labels into their nearest clickable owner. Interactive children remain
 * separate controls. Values of editable descendants are never copied into a parent's labels.
 */
internal fun projectScreen(packageName: String, windowId: Int, nodes: List<NodeRecord>): Screen {
    val byId = nodes.associateBy { it.id }
    val privateAncestors = mutableSetOf<Int>()
    val privateValues = mutableMapOf<Int, MutableList<String>>()
    for (node in nodes) {
        if (node.password || (node.editable && !node.value.isNullOrEmpty())) {
            val privateValue = if (node.password) null else node.value
                ?.trim()?.replace(Regex("\\s+"), " ")?.take(200)?.takeIf { it.isNotEmpty() }
            var parentId = node.parentId
            while (parentId != null) {
                privateAncestors += parentId
                if (privateValue != null) privateValues.getOrPut(parentId) { mutableListOf() } += privateValue
                parentId = byId[parentId]?.parentId
            }
        }
    }

    val labelsByOwner = mutableMapOf<Int, MutableList<String>>()
    for (node in nodes) {
        if (!node.visible || node.password) continue
        // An accessibility container can itself expose a merged version of a child's value.
        val labels = if (node.id in privateAncestors && !node.editable) emptyList() else node.labels
        if (labels.isEmpty()) continue
        var owner = node
        if (!node.clickable && !node.editable && !node.scrollable && !node.tab) {
            var parent = node.parentId?.let(byId::get)
            while (parent != null) {
                if (!parent.visible || parent.editable) break
                // Some tab bars remove ACTION_CLICK from the selected item. Keep
                // its label and selection together instead of folding into the bar.
                if (parent.clickable || parent.tab) {
                    owner = parent
                    break
                }
                if (parent.scrollable) break
                parent = parent.parentId?.let(byId::get)
            }
        }
        val destination = labelsByOwner.getOrPut(owner.id) { mutableListOf() }
        for (label in labels) {
            if (destination.size >= MAX_LABELS_PER_ELEMENT) break
            // A separate search result may legitimately contain the query. Preserve it for local
            // commands. The model boundary removes matching values across the whole screen.
            val scope = if (owner.clickable || owner.editable) owner.id else owner.parentId ?: owner.id
            if (privateValues[scope].orEmpty().any { label.contains(it, ignoreCase = true) }) continue
            if (destination.none { it.equals(label, ignoreCase = true) }) destination += label
        }
    }

    // Duplicate semantics are common in merged accessibility trees. Prefer the deeper control
    // when an ancestor and a descendant expose the same label; preserve matching siblings.
    for (node in nodes) {
        val childLabels = labelsByOwner[node.id] ?: continue
        var parent = node.parentId?.let(byId::get)
        while (parent != null) {
            val ancestorLabels = labelsByOwner[parent.id]
            if (node.enabled || !parent.enabled) {
                ancestorLabels?.removeAll { ancestorLabel ->
                    childLabels.any { it.equals(ancestorLabel, ignoreCase = true) }
                }
            } else if (ancestorLabels != null) {
                childLabels.removeAll { childLabel ->
                    ancestorLabels.any { it.equals(childLabel, ignoreCase = true) }
                }
            }
            parent = parent.parentId?.let(byId::get)
        }
    }

    val elements = nodes.mapNotNull { node ->
        if (!node.visible) return@mapNotNull null
        val labels = labelsByOwner[node.id].orEmpty().toList()
        if (labels.isEmpty() && !node.clickable && !node.editable && !node.focused && !node.scrollable && !node.password) {
            return@mapNotNull null
        }
        Element(
            id = node.id,
            labels = labels,
            bounds = node.bounds,
            clickable = node.clickable,
            editable = node.editable,
            focused = node.focused,
            scrollable = node.scrollable,
            password = node.password,
            enabled = node.enabled,
            checked = node.checked,
            selected = node.selected,
            value = if (node.editable && !node.password) node.value else null,
            canSubmit = node.canSubmit,
            tab = node.tab,
        )
    }
    return Screen(packageName, elements, windowId)
}

internal fun sameWindow(expected: Screen, current: Screen): Boolean =
    expected.windowId >= 0 && expected.windowId == current.windowId &&
        expected.packageName == current.packageName

internal fun isCurrentTarget(expected: Screen, current: Screen, target: Element, typing: Boolean = false): Boolean {
    if (!sameWindow(expected, current) || expected.elements.singleOrNull { it.id == target.id } != target) return false
    val now = current.elements.singleOrNull { it.id == target.id } ?: return false
    if (now == target) return true
    // Search fields can gain focus and advertise IME_ENTER as the keyboard finishes opening.
    // Still require the original value, position, labels and every other property to match.
    return typing && target.editable && !target.focused && now.focused &&
        now == target.copy(focused = true, canSubmit = now.canSubmit)
}
