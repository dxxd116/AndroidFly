@file:Suppress("DEPRECATION")

package dev.androidfly.driver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.net.toUri
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Direction
import dev.androidfly.engine.Driver
import dev.androidfly.engine.Element
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Screen
import dev.androidfly.engine.live.LiveOperation
import dev.androidfly.engine.restricted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Accessibility backend. All calls, including the continuation after a gesture, use the main thread. */
class AndroidDriver private constructor(
    private val service: AccessibilityService,
    private val liveGesture: LiveGestureAdmission,
    internal val liveWindows: LiveWindows?,
) : Driver {
    constructor(service: AccessibilityService) : this(service, LiveGestureAdmission(), null)

    /** The relaxed focus rule is confined to this Live request. Gesture admission stays shared. */
    internal fun forLive(target: AppInfo? = null) =
        AndroidDriver(service, liveGesture, LiveWindows(service, target?.packageName))

    private data class Launchable(val app: AppInfo, val component: ComponentName)

    private data class WindowRoot(
        val id: Int,
        val packageName: String,
        val displayId: Int,
        val bounds: Box,
        val obstacles: List<Box>,
        val root: AccessibilityNodeInfo,
        val keyboardVisible: Boolean,
        val inputFocused: Boolean = true,
        val above: List<LiveWindowInfo> = emptyList(),
        val accessory: AccessibilityNodeInfo? = null,
    )

    private data class Capture(
        val screen: Screen,
        val displayId: Int,
        val bounds: Box,
        val obstacles: List<Box>,
        val nodes: Map<Int, NodeRecord>,
    )

    /**
     * Android may finish an admitted gesture after its awaiting coroutine is cancelled.
     * The caller can defer redirects until its callback arrives.
     */
    val liveGestureInProgress: Boolean get() = liveGesture.inProgress

    private fun launchables(): List<Launchable> {
        val manager = service.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return manager.queryIntentActivities(query, 0).asSequence()
            .filter { result ->
                val activity = result.activityInfo
                activity != null && activity.exported && activity.enabled &&
                    activity.applicationInfo.enabled && activity.packageName != service.packageName
            }
            .map { result ->
                val activity = result.activityInfo
                val name = result.loadLabel(manager).toString().trim()
                Launchable(AppInfo(name, activity.packageName), ComponentName(activity.packageName, activity.name))
            }
            .filter { it.app.name.isNotEmpty() }
            .sortedWith(compareBy<Launchable> { it.app.name.lowercase(Locale.ROOT) }
                .thenBy { it.app.packageName }.thenBy { it.component.className })
            .groupBy { it.app.packageName }
            .values.map { activities ->
                if (activities.size == 1) return@map activities.single()
                val preferred = manager.getLaunchIntentForPackage(activities.first().app.packageName)?.component
                activities.firstOrNull { it.component == preferred } ?: activities.first()
            }
            .sortedWith(compareBy<Launchable> { it.app.name.lowercase(Locale.ROOT) }
                .thenBy { it.app.packageName })
            .toList()
    }

    override fun installedApps(): List<AppInfo> = launchables().map { it.app }

    override fun isHomePackage(packageName: String): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launcher = service.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
        return launcher?.activityInfo?.packageName == packageName
    }

    /** Select the active application window; accessibility overlays and keyboards are not trees. */
    private fun foreground(): WindowRoot? {
        if (liveWindows != null) {
            val window = liveWindows.current() ?: return null
            return WindowRoot(
                window.info.id, window.root.packageName.toString(), window.info.displayId, window.info.bounds,
                window.above.take(33).map { it.bounds }, window.root, window.above.any { it.kind == WindowKind.IME },
                window.info.focused, window.above, window.accessory,
            )
        }
        val windows = service.windows
        val app = windows.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
            .maxWithOrNull(compareBy<AccessibilityWindowInfo> { it.isActive }
                .thenBy { it.isFocused }.thenBy { it.layer })
        val root = app?.root
        val packageName = root?.packageName?.toString()
        val result = if (app != null && root != null && !packageName.isNullOrEmpty() &&
            packageName != service.packageName
        ) {
            val bounds = Rect().also(app::getBoundsInScreen).toBox()
            val obstacles = windows.asSequence()
                .filter { it.id != app.id && it.layer > app.layer }
                .sortedByDescending { it.layer }
                .take(33)
                .map { window -> Rect().also(window::getBoundsInScreen).toBox() }
                .toList()
            val keyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.layer > app.layer }
            val displayId = if (Build.VERSION.SDK_INT >= 30) app.displayId else Display.DEFAULT_DISPLAY
            WindowRoot(app.id, packageName, displayId, bounds, obstacles, root, keyboard)
        } else {
            root?.recycle()
            null
        }
        windows.forEach { it.recycle() }
        return result
    }

    override fun observe(): Screen? = capture()?.screen

    private fun capture(): Capture? {
        val window = foreground() ?: return null
        val records = mutableListOf<NodeRecord>()
        var reads = 0
        val chrome = liveWindows != null && window.packageName == "com.android.chrome"
        var locationBar: Int? = null
        var browserAddressId: Int? = null
        var browserHost: String? = null
        var document = false
        var loading = false

        fun visit(node: AccessibilityNodeInfo, parent: Int?, path: List<Int>, depth: Int, webContent: Boolean = false) {
            // Only the exact verified and masked native toolbar is excluded. Keep the
            // original child indexes in paths so reacquisition cannot hit a sibling.
            if (node == window.accessory || records.size >= MAX_NODES) {
                node.recycle()
                return
            }
            val id = records.size
            val record = readNode(node, id, parent, path, window.bounds)
            records += record
            val web = webContent || (chrome && node.className == "android.webkit.WebView")
            if (chrome && !webContent) {
                // Chrome also exposes page-authored IDs. Only trust the native location
                // bar outside the document, with a displayed address rather than a draft.
                if (web && record.visible && record.childCount > 0) document = true
                if (!web) when (node.viewIdResourceName) {
                    "com.android.chrome:id/location_bar" -> locationBar = id
                    "com.android.chrome:id/toolbar_progress_bar" -> if (record.visible) loading = true
                    "com.android.chrome:id/url_bar" -> if (parent != null && parent == locationBar &&
                        record.visible && record.editable && !record.password
                    ) {
                        browserAddressId = id
                        if (!record.focused) {
                            val address = record.value.orEmpty().trim().removePrefix("https://")
                            browserHost = "https://$address".toUri().host?.lowercase()
                        }
                    }
                }
            }
            if (depth < MAX_DEPTH) {
                val children = minOf(record.childCount, MAX_CHILD_READS - reads)
                for (index in 0 until children) {
                    if (records.size >= MAX_NODES) break
                    reads++
                    node.getChild(index)?.let { visit(it, id, path + index, depth + 1, web) }
                }
            }
            node.recycle()
        }

        visit(window.root, null, emptyList(), 0)
        window.accessory?.recycle()
        return Capture(
            projectScreen(window.packageName, window.id, records).copy(
                keyboardVisible = window.keyboardVisible,
                browserAddressId = browserAddressId,
                browserHost = browserHost?.takeIf { document && !loading && records.none { node ->
                    node.labels.any { it.startsWith("ERR_") || it.startsWith("DNS_PROBE_") }
                } },
            ),
            window.displayId,
            window.bounds,
            window.obstacles,
            records.associateBy { it.id },
        )
    }

    private fun readNode(
        node: AccessibilityNodeInfo,
        id: Int,
        parent: Int?,
        path: List<Int>,
        windowBounds: Box,
    ): NodeRecord {
        val rawBounds = Rect().also(node::getBoundsInScreen).toBox()
        val bounds = intersect(rawBounds, windowBounds)
        val password = node.isPassword || passwordInputType(node.inputType)
        val editable = node.isEditable
        val showingHint = editable && node.isShowingHintText
        val value = if (editable && !password) {
            if (showingHint) "" else node.text?.toString().orEmpty()
        } else null
        val description = if (!password) node.contentDescription?.toString() else null
        val normalizedValue = value?.trim()?.replace(WHITESPACE, " ")
        val labels = if (password) emptyList() else listOfNotNull(
            description?.takeUnless {
                editable && !normalizedValue.isNullOrEmpty() &&
                    it.trim().replace(WHITESPACE, " ").contains(normalizedValue, ignoreCase = true)
            },
            if (!editable || showingHint) node.text?.toString() else null,
            node.hintText?.toString(),
        ).map { it.trim().replace(WHITESPACE, " ").take(MAX_LABEL_LENGTH) }
            .filter { it.isNotEmpty() }.distinctBy { it.lowercase(Locale.ROOT) }
        val actions = node.actionList.map { it.id }.toSet()
        return NodeRecord(
            id = id,
            parentId = parent,
            path = path,
            bounds = bounds,
            labels = labels,
            visible = node.isVisibleToUser && bounds.right > bounds.left && bounds.bottom > bounds.top,
            clickable = node.isClickable || AccessibilityNodeInfo.ACTION_CLICK in actions,
            editable = editable,
            focused = node.isFocused,
            scrollable = node.isScrollable || actions.any { it in SCROLL_ACTIONS },
            password = password,
            enabled = node.isEnabled,
            checked = if (node.isCheckable) node.isChecked else null,
            selected = node.isSelected,
            value = value,
            canSubmit = !password && editable && Build.VERSION.SDK_INT >= 30 &&
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id in actions,
            childCount = node.childCount,
            tab = node.className == "android.app.ActionBar\$Tab" ||
                AccessibilityNodeInfoCompat.wrap(node).roleDescription?.toString()?.lowercase(Locale.ROOT) in TAB_ROLES,
            widget = frameworkWidget(node.className),
        )
    }

    /** Reacquire by path and compare the node itself once more immediately before acting. */
    private fun reacquire(capture: Capture, record: NodeRecord, needsFocus: Boolean = false): AccessibilityNodeInfo? {
        val window = foreground() ?: return null
        window.accessory?.recycle()
        if (window.displayId != capture.displayId || window.id != capture.screen.windowId ||
            window.packageName != capture.screen.packageName ||
            window.bounds != capture.bounds || (needsFocus && !window.inputFocused) ||
            coveredNode(record.bounds, window.above)
        ) {
            window.root.recycle()
            return null
        }
        var node = window.root
        for (index in record.path) {
            val child = node.getChild(index)
            node.recycle()
            node = child ?: return null
        }
        if (!node.refresh() || readNode(node, record.id, record.parentId, record.path, window.bounds) != record) {
            node.recycle()
            return null
        }
        return node
    }

    private fun onTarget(
        expected: Screen,
        target: Element,
        typing: Boolean = false,
        needsFocus: Boolean = typing,
        chatAction: LiveOperation.Semantic? = null,
        action: (AccessibilityNodeInfo) -> Execution,
    ): Execution {
        val current = capture() ?: return Execution.Stale
        if (current.screen.restricted() || !isCurrentTarget(expected, current.screen, target, typing)) {
            return Execution.Stale
        }
        if (chatAction?.chat?.permits(current.screen, chatAction.action) == false) return Execution.Stale
        if (!target.enabled) return Execution.Failed("This control is disabled.")
        if (target.password) return Execution.Failed("Password fields cannot be controlled.")
        val record = current.nodes[target.id] ?: return Execution.Stale
        val node = reacquire(current, record, needsFocus) ?: return Execution.Stale
        return try {
            action(node)
        } finally {
            node.recycle()
        }
    }

    /** The model chooses only the bound website. Never forward page text to an intent. */
    internal suspend fun openWebsite(expected: Screen, website: LiveOperation.OpenWebsite): Execution {
        currentCoroutineContext().ensureActive()
        if (liveWindows == null || liveGesture.inProgress || expected.packageName != "com.android.chrome") return Execution.Stale
        val current = observe() ?: return Execution.Stale
        if (!sameWindow(expected, current) || current.restricted() || website.matches(current)) return Execution.Stale
        val intent = Intent(Intent.ACTION_VIEW, "https://${website.host}/".toUri())
            .setPackage(expected.packageName)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            service.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
            Execution.Applied
        } catch (_: ActivityNotFoundException) {
            Execution.Failed("Chrome couldn’t open the website.")
        } catch (_: SecurityException) {
            Execution.Failed("Android didn’t allow Chrome to open the website.")
        }
    }

    internal fun openApp(target: AppInfo, returning: Boolean = false): Execution {
        val app = launchables().singleOrNull { it.app == target } ?: return Execution.Stale
        val intent = Intent.makeMainActivity(app.component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!returning && target.packageName == "com.android.settings") intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return try {
            if (liveWindows == null) service.startActivity(intent)
            else service.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
            Execution.Applied
        } catch (_: ActivityNotFoundException) {
            Execution.Failed("The app is no longer launchable.")
        } catch (_: SecurityException) {
            Execution.Failed("Android did not allow the app to launch.")
        }
    }

    override suspend fun perform(expected: Screen, action: Action): Execution =
        perform(expected, LiveOperation.Semantic(action))

    internal suspend fun perform(expected: Screen, operation: LiveOperation.Semantic): Execution {
        val action = operation.action
        currentCoroutineContext().ensureActive()
        if (liveGesture.inProgress) return Execution.Stale
        return when (action) {
            is Action.Open -> openApp(action.app)
            is Action.Tap -> onTarget(expected, action.target, chatAction = operation) { node ->
                when {
                    action.target.clickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK) -> Execution.Applied
                    !action.target.clickable && action.target.editable &&
                        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) -> Execution.Applied
                    else -> Execution.Failed("The app did not accept the click.")
                }
            }
            is Action.Type -> onTarget(expected, action.target, typing = true, chatAction = operation) { node ->
                when {
                    !action.target.editable -> Execution.Failed("This is not an editable field.")
                    !node.isFocused && !node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ->
                        Execution.Failed("The field could not be focused.")
                    !focusedFieldStillCurrent(expected, action.target, node) -> Execution.Stale
                    else -> {
                        val args = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.value)
                        }
                        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) Execution.Applied
                        else Execution.Failed("The app did not accept the text.")
                    }
                }
            }
            is Action.Submit -> onTarget(expected, action.target, needsFocus = true) { node ->
                when {
                    !action.target.editable || !node.isFocused -> Execution.Failed("Focus an editable field first.")
                    Build.VERSION.SDK_INT < 30 -> Execution.Failed("Submitting from the keyboard needs Android 11 or later.")
                    node.actionList.none { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id } ->
                        Execution.Failed("This field does not expose a keyboard action.")
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) -> Execution.Applied
                    else -> Execution.Failed("The app did not accept the keyboard action.")
                }
            }
            is Action.Point -> onTarget(expected, action.target) { Execution.Applied }
            is Action.Scroll -> scroll(expected, action)
            Action.Back, Action.Home -> {
                val current = capture()?.screen ?: return Execution.Stale
                if (!sameWindow(expected, current)) return Execution.Stale
                // Global navigation cannot be directed to an individual window or display.
                if (liveWindows != null) {
                    val window = liveWindows.current() ?: return Execution.Stale
                    window.recycle()
                    if (window.info.id != expected.windowId) return Execution.Stale
                    if (window.externalFocus || !window.info.focused) {
                        return Execution.Stale
                    }
                }
                val global = if (action == Action.Back) AccessibilityService.GLOBAL_ACTION_BACK
                else AccessibilityService.GLOBAL_ACTION_HOME
                if (service.performGlobalAction(global)) Execution.Applied
                else Execution.Failed("Android did not accept the navigation action.")
            }
        }
    }

    /**
     * Dispatch a user-approved visual gesture only against the unchanged app window.
     * All coordinates are device pixels, already mapped from the approved image.
     */
    suspend fun performLiveGesture(
        expected: Screen,
        bounds: Box,
        motion: LiveOperation.Gesture,
    ): Execution = withContext(Dispatchers.Main.immediate) {
        currentCoroutineContext().ensureActive()
        if (liveGesture.inProgress) return@withContext Execution.Stale
        val current = capture() ?: return@withContext Execution.Stale
        if (current.displayId != Display.DEFAULT_DISPLAY ||
            !currentLiveScreen(expected, current.screen, bounds, current.bounds)
        ) return@withContext Execution.Stale

        val safeDisplay = liveDisplayArea() ?: return@withContext Execution.Stale
        if (!safeLiveGesture(bounds, safeDisplay, current.obstacles, motion)) {
            return@withContext Execution.Failed("The gesture crosses a system area or another window.")
        }
        currentCoroutineContext().ensureActive()
        val swipe = motion.x != motion.endX || motion.y != motion.endY
        val path = Path().apply {
            moveTo(motion.x.toFloat(), motion.y.toFloat())
            if (swipe) lineTo(motion.endX.toFloat(), motion.endY.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .apply { if (Build.VERSION.SDK_INT >= 30) setDisplayId(Display.DEFAULT_DISPLAY) }
            .addStroke(GestureDescription.StrokeDescription(path, 0, if (swipe) GESTURE_DURATION_MS else TAP_DURATION_MS))
            .build()
        val completed = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            liveGesture.dispatch { complete ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) = complete(true)

                    override fun onCancelled(gestureDescription: GestureDescription) = complete(false)
                }
                try {
                    service.dispatchGesture(gesture, callback, null)
                } catch (_: SecurityException) {
                    false
                }
            }
        }
        if (completed == true) Execution.Applied else Execution.Failed("The gesture did not complete.")
    }

    /** Exclude system bars, cutouts and system gesture areas even when they are hidden. */
    private fun liveDisplayArea(): Box? {
        val manager = service.getSystemService(WindowManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.maximumWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.systemGestures(),
            )
            val rect = metrics.bounds
            return Box(rect.left + insets.left, rect.top + insets.top,
                rect.right - insets.right, rect.bottom - insets.bottom)
        }
        val display = manager.defaultDisplay
        if (!display.isValid || display.displayId != Display.DEFAULT_DISPLAY) return null
        val size = Point().also(display::getSize)
        val margin = (48 * service.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        val cutout = if (Build.VERSION.SDK_INT >= 29) display.cutout else null
        return Box(
            maxOf(margin, cutout?.safeInsetLeft ?: 0),
            maxOf(margin, cutout?.safeInsetTop ?: 0),
            size.x - maxOf(margin, cutout?.safeInsetRight ?: 0),
            size.y - maxOf(margin, cutout?.safeInsetBottom ?: 0),
        )
    }

    private suspend fun scroll(expected: Screen, action: Action.Scroll): Execution {
        var current = capture() ?: return Execution.Stale
        if (!sameWindow(expected, current.screen) || current.screen.restricted()) return Execution.Stale
        val target = action.target ?: current.screen.elements.asSequence()
            .filter { it.scrollable && it.enabled && !it.password }
            .sortedWith(compareByDescending<Element> { it.focused }
                .thenByDescending { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) })
            .firstOrNull()

        if (target != null) {
            if (!isCurrentTarget(expected, current.screen, target)) return Execution.Stale
            if (!target.scrollable || !target.enabled || target.password) {
                return Execution.Failed("This control cannot be scrolled.")
            }
            val beforeAttempt = current.screen
            val node = reacquire(current, current.nodes[target.id] ?: return Execution.Stale) ?: return Execution.Stale
            val accepted = try {
                val actions = node.actionList.map { it.id }.toSet()
                scrollActions(action.direction).firstOrNull { it in actions }?.let(node::performAction) == true
            } finally {
                node.recycle()
            }
            if (accepted) return Execution.Applied
            // A rejected semantic action can still race an app update; check again before a gesture.
            current = capture() ?: return Execution.Stale
            if (current.screen != beforeAttempt || !isCurrentTarget(expected, current.screen, target)) return Execution.Stale
        }

        currentCoroutineContext().ensureActive()
        if (target == null) {
            current = capture() ?: return Execution.Stale
            if (!sameWindow(expected, current.screen) || current.screen.restricted()) return Execution.Stale
        }
        val metrics = service.resources.displayMetrics
        val display = Box(0, 0, metrics.widthPixels, metrics.heightPixels)
        val area = intersect(intersect(target?.bounds ?: current.bounds, current.bounds), display)
        val swipe = safeSwipe(area, current.obstacles, action.direction, metrics.density)
            ?: return Execution.Failed("There is no unobstructed area to scroll.")
        val path = Path().apply {
            moveTo(swipe.startX, swipe.startY)
            lineTo(swipe.endX, swipe.endY)
        }
        val gesture = GestureDescription.Builder()
            .apply { if (Build.VERSION.SDK_INT >= 30) setDisplayId(Display.DEFAULT_DISPLAY) }
            .addStroke(GestureDescription.StrokeDescription(path, 0, GESTURE_DURATION_MS)).build()
        val completed = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
                if (!service.dispatchGesture(gesture, callback, null) && continuation.isActive) {
                    continuation.resume(false)
                }
            }
        }
        return if (completed == true) Execution.Applied else Execution.Failed("The scroll gesture did not complete.")
    }

    private fun editableValue(node: AccessibilityNodeInfo): String =
        if (node.isShowingHintText) "" else node.text?.toString().orEmpty()

    private fun focusedFieldStillCurrent(expected: Screen, target: Element, node: AccessibilityNodeInfo): Boolean {
        val window = foreground() ?: return false
        val currentWindow = window.id == expected.windowId && window.packageName == expected.packageName &&
            window.inputFocused && !coveredNode(target.bounds, window.above)
        window.accessory?.recycle()
        window.root.recycle()
        if (!currentWindow || !node.refresh() || !node.isFocused || !node.isEnabled ||
            node.isPassword || passwordInputType(node.inputType) || !node.isEditable
        ) return false
        val bounds = intersect(Rect().also(node::getBoundsInScreen).toBox(), window.bounds)
        return bounds == target.bounds && editableValue(node) == target.value
    }

    private fun scrollActions(direction: Direction): List<Int> = when (direction) {
        Direction.UP -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        Direction.DOWN -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        Direction.LEFT -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id)
        Direction.RIGHT -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id)
    }

    private companion object {
        val TAB_ROLES = setOf("tab", "标签页", "标签", "选项卡", "標籤頁", "分頁")
        const val MAX_NODES = 500
        const val MAX_CHILD_READS = 800
        const val MAX_DEPTH = 32
        const val MAX_LABEL_LENGTH = 200
        const val TAP_DURATION_MS = 80L
        const val GESTURE_DURATION_MS = 250L
        const val GESTURE_TIMEOUT_MS = 1_500L
        val WHITESPACE = Regex("\\s+")
        val SCROLL_ACTIONS = setOf(
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id,
        )
    }
}

private fun Rect.toBox() = Box(left, top, right, bottom)

private fun intersect(first: Box, second: Box): Box = Box(
    maxOf(first.left, second.left), maxOf(first.top, second.top),
    minOf(first.right, second.right), minOf(first.bottom, second.bottom),
)

internal fun passwordInputType(inputType: Int): Boolean {
    val kind = inputType and InputType.TYPE_MASK_CLASS
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (kind) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}
