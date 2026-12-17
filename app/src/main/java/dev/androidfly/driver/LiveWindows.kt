@file:Suppress("DEPRECATION")

package dev.androidfly.driver

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.util.forEach
import dev.androidfly.engine.Box
import dev.androidfly.engine.Screen
import dev.androidfly.engine.live.LiveHold
import dev.androidfly.engine.live.LiveOperation

/** A fresh, verified window on the phone. The caller owns both node references. */
internal class LiveTargetWindow(
    val info: LiveWindowInfo,
    val above: List<LiveWindowInfo>,
    val root: AccessibilityNodeInfo,
    val externalFocus: Boolean,
    val accessory: AccessibilityNodeInfo?,
) {
    fun recycle() {
        accessory?.recycle()
        root.recycle()
    }
}

/** Only Live has a user-selected package. Never use the virtual display as a source of content. */
internal class LiveWindows(private val service: AccessibilityService, private var target: String?) {
    private val display = service.getSystemService(WindowManager::class.java).defaultDisplay
    private val missing = LiveInterruption()
    private var selectedId: Int? = null
    private var lastState = ""
    var interrupted = false
        private set
    var muteWhileWaiting = false
        private set
    var accessoryMasked = false
        private set

    /** Old node IDs and missing-tree timers belong to the previous target only. */
    fun select(packageName: String) {
        target = packageName
        selectedId = null
        missing.reset()
        interrupted = true
        muteWhileWaiting = true
        accessoryMasked = false
        lastState = ""
    }

    fun waitForPrivatePrompt() {
        interrupted = true
        muteWhileWaiting = true
    }

    fun holdFor(screen: Screen, operation: LiveOperation): LiveHold? {
        val window = current() ?: return LiveHold.COVERED
        window.recycle()
        if (window.info.id != screen.windowId) return LiveHold.COVERED
        return liveActionHold(window.info, window.above, window.externalFocus, operation)
    }

    fun current(): LiveTargetWindow? {
        val target = target ?: return null
        muteWhileWaiting = false
        accessoryMasked = false
        if (!display.isValid || display.displayId != Display.DEFAULT_DISPLAY || display.state != Display.STATE_ON) {
            return unavailable("display unavailable")
        }
        val size = DisplayMetrics().also(display::getRealMetrics)
        val bounds = Box(0, 0, size.widthPixels, size.heightPixels)
        val windows = if (Build.VERSION.SDK_INT >= 30) {
            buildList { service.windowsOnAllDisplays.forEach { _, windows -> addAll(windows) } }
        } else service.windows
        try {
            val info = windows.map { it.describe() }
            val choice = selectLiveWindow(info, bounds) ?: return unavailable(
                "ambiguous or covered phone window, keyboard=" +
                    info.any { it.displayId == Display.DEFAULT_DISPLAY && it.kind == WindowKind.IME },
                temporary = true,
            )
            val index = info.indexOfFirst { it.displayId == Display.DEFAULT_DISPLAY && it.id == choice.id }
            val selected = info[index]
            val root = windows[index].root ?: return unavailable("window tree unavailable",
                temporary = choice.id != selectedId || missing.missingTree(choice.id, SystemClock.elapsedRealtime()),
                missingRoot = choice.id == selectedId)
            missing.reset()
            val actual = root.packageName?.toString()
            if (actual != null && actual != target) {
                root.recycle()
                selectedId = null
                // Never inspect a foreign tree. Another activity being in front says
                // nothing about the health of the app the user chose.
                muteWhileWaiting = true
                return unavailable("waiting for selected phone app",
                    temporary = service.packageManager.getLaunchIntentForPackage(target) != null)
            }
            val rootVisible = root.isVisibleToUser
            if (!selected.acceptsRoot(target, root.windowId, actual, rootVisible, choice.externalFocus)) {
                val reason = when {
                    root.windowId != selected.id -> "phone root window ID changed"
                    actual == null -> "phone root package unavailable"
                    else -> "phone root hidden with external focus, focused=${selected.focused}, active=${selected.active}"
                }
                root.recycle()
                return unavailable(reason, temporary = true)
            }
            selectedId = choice.id
            val above = info.filter { it.displayId == Display.DEFAULT_DISPLAY && it.layer > selected.layer }.toMutableList()
            // Chrome draws autofill shortcuts in the app window, just above the IME. Exclude
            // that native subtree and its pixels together. Never exempt matching page text.
            var accessory: AccessibilityNodeInfo? = null
            if (target == "com.android.chrome" && Build.VERSION.SDK_INT >= 34) {
                val bars = root.findAccessibilityNodeInfosByViewId(CHROME_ACCESSORY)
                    .filter { it.isVisibleToUser }.ifEmpty {
                        // Some Chrome builds report the native ids when traversing a
                        // window, but the window root cannot resolve them by name.
                        if (above.any { it.kind == WindowKind.IME }) root.nativeAccessories() else emptyList()
                    }
                if (bars.isNotEmpty()) {
                    val ime = above.singleOrNull { it.kind == WindowKind.IME }
                    val bar = bars.singleOrNull()
                    val native = bar?.isNativeChromeBar(root) == true
                    val covered = if (ime != null && bar != null && native) {
                        val rect = Rect().also(bar::getBoundsInScreen)
                        chromeKeyboardAccessory(ime, selected, Box(rect.left, rect.top, rect.right, rect.bottom), bounds)
                    } else null
                    if (covered == null) {
                        root.recycle()
                        return unavailable("Chrome keyboard toolbar changing, native=$native, ime=${ime != null}", temporary = true)
                    }
                    above[above.indexOfFirst { it.id == covered.id }] = covered
                    accessory = bar
                }
            }
            interrupted = false
            accessoryMasked = accessory != null
            report("phone target verified, focused=${selected.focused}, active=${selected.active}, " +
                "externalFocus=${choice.externalFocus}, rootVisible=$rootVisible, keyboard=${above.any { it.kind == WindowKind.IME }}, " +
                "autofillMasked=${accessory != null}, children=${root.childCount > 0}")
            return LiveTargetWindow(selected, above, root, choice.externalFocus, accessory)
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    private fun AccessibilityNodeInfo.nativeAccessories(): List<AccessibilityNodeInfo> {
        var remaining = 128
        val bars = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (node.className?.toString() == "android.webkit.WebView" || depth > 12) return
            if (node.viewIdResourceName == CHROME_ACCESSORY && node.isVisibleToUser) {
                bars += node
                return
            }
            for (i in 0 until node.childCount) {
                if (--remaining < 0) break
                node.getChild(i)?.let { visit(it, depth + 1) }
            }
        }
        visit(this, 0)
        return bars
    }

    // A web author can choose DOM ids. Require the browser's native coordinator and
    // walk back to the selected root without crossing a WebView or another window.
    private fun AccessibilityNodeInfo.isNativeChromeBar(root: AccessibilityNodeInfo): Boolean {
        if (packageName?.toString() != target || windowId != root.windowId || isEditable || isPassword ||
            className?.toString() != "android.widget.LinearLayout"
        ) return false
        var ancestor = parent ?: return false
        if (ancestor.viewIdResourceName != "com.android.chrome:id/coordinator") return false
        repeat(16) {
            if (ancestor.windowId != root.windowId || ancestor.className?.toString() == "android.webkit.WebView") return false
            if (ancestor == root) return true
            ancestor = ancestor.parent ?: return false
        }
        return false
    }

    private fun AccessibilityWindowInfo.describe(): LiveWindowInfo {
        val screen = if (Build.VERSION.SDK_INT >= 30) displayId else Display.DEFAULT_DISPLAY
        val kind = when (type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> WindowKind.APP
            AccessibilityWindowInfo.TYPE_SYSTEM -> WindowKind.SYSTEM
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowKind.IME
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> {
                val overlay = if (screen == Display.DEFAULT_DISPLAY) root else null
                val own = overlay?.packageName?.toString() == service.packageName
                overlay?.recycle()
                if (own) WindowKind.ACCESSIBILITY else WindowKind.OTHER
            }
            else -> WindowKind.OTHER
        }
        val rect = Rect().also(::getBoundsInScreen)
        return LiveWindowInfo(id, screen, layer, kind, isActive, isFocused, isInPictureInPictureMode,
            Box(rect.left, rect.top, rect.right, rect.bottom))
    }

    private fun unavailable(reason: String, temporary: Boolean = false, missingRoot: Boolean = false): LiveTargetWindow? {
        if (!missingRoot) missing.reset()
        interrupted = temporary
        report(reason)
        return null
    }

    private fun report(state: String) {
        if (lastState == state) return
        lastState = state
        Log.i("AndroidFlyLive", "Window: $state")
    }

    private companion object {
        const val CHROME_ACCESSORY = "com.android.chrome:id/keyboard_accessory"
    }
}
