package dev.androidfly

import android.view.accessibility.AccessibilityNodeInfo
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Phase
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.live.LiveLaunch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** Tests that need a particular starting window use the real in-session manual override. */
internal suspend fun FlyService.startLiveWithPicker(app: AppInfo, profile: RealtimeProfile) {
    assertNull(startLive(LiveLaunch("", false, profile)))
    withTimeout(30_000) {
        val listening = state.first { it.message == "Listening…" || !it.phase.active }
        assertEquals("Listening…", listening.message)
        assertNull(lastLiveInput)
        showLiveApps()
        val picker = checkNotNull(livePicker.value)
        while (!picker.shown && livePicker.value === picker) delay(50)
        assertTrue(picker.shown)
        assertNull(picker.target)
        assertTrue(app in picker.apps)
        assertEquals(Phase.PAUSED, state.value.phase)
        chooseLiveApp(picker, app)
    }
}

/** Query from the instrumentation thread so Compose can serve its own accessibility
 * callbacks on main. Walk the Compose virtual nodes to find the clickable ancestor. */
internal suspend fun FlyService.clickLiveControl(type: Int, label: String): Boolean =
    withTimeoutOrNull(12_000) {
        fun findControl(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                findControl(child)?.let { return it }
            }
            return null
        }
        var clicked = false
        while (!clicked) {
            clicked = windows.asSequence().filter { it.type == type }
                .mapNotNull { it.root }
                .filter { it.packageName?.toString() == packageName }
                .mapNotNull { findControl(it) }
                .flatMap { generateSequence(it) { node -> node.parent } }
                .any {
                    it.isVisibleToUser && it.isEnabled && it.isClickable &&
                        it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            if (!clicked) delay(150)
        }
        true
    } ?: false
