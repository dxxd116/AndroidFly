package dev.androidfly

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.view.accessibility.AccessibilityEvent
import dev.androidfly.driver.AndroidDriver
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Task
import dev.androidfly.engine.TaskRunner
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.live.LiveRecovery
import dev.androidfly.live.LiveForegroundService
import dev.androidfly.live.LiveLaunch
import dev.androidfly.live.checkLiveAccess
import dev.androidfly.ui.FloatingControls
import java.io.FileDescriptor
import java.io.PrintWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** In-process chooser identity, invalidated on dismissal or whenever the Live call ends. */
internal class LivePicker(val target: AppInfo?, val apps: List<AppInfo>) {
    var shown = false
}

class FlyService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val available = MutableStateFlow(false)
    internal val driver = AndroidDriver(this)
    private val runner = TaskRunner(scope, driver, "dev.androidfly", ::unlocked)
    private var controls: FloatingControls? = null
    private var assisted = false
    private val visible = MutableStateFlow(TaskState())
    val state = visible.asStateFlow()
    private var pendingLive: LiveLaunch? = null
    private var live: LiveForegroundService? = null
    private val picker = MutableStateFlow<LivePicker?>(null)
    internal val livePicker = picker.asStateFlow()
    internal val canSwitchLiveApp get() = live?.canSwitchApp == true
    private var accessCheck: Job? = null
    internal val checkingAccess get() = accessCheck != null
    private var addedLiveFlags = 0
    // Only fixed categories from the most recent call, retained in this process.
    internal enum class Input { TAP, TYPE, BACK, GESTURE, WEBSITE, SWITCH_APP, RETURN_APP }
    internal var lastLiveInput: Input? = null
    internal var lastRecovery: LiveRecovery? = null

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        val state = visible.value
        writer.println("live=${live != null} phase=${state.phase} verified=${state.steps.size}" +
            " lastLiveInput=$lastLiveInput lastRecovery=$lastRecovery")
    }

    internal fun unlocked() = power.isInteractive && !keyguard.isKeyguardLocked

    private val lockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            available.value = intent.action == Intent.ACTION_USER_PRESENT && unlocked()
            if (!available.value) stopAll("Stopped when the screen locked")
        }
    }

    override fun onServiceConnected() {
        if (controls != null) return
        available.value = unlocked()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(lockReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(lockReceiver, filter)
        controls = FloatingControls(this)
        scope.launch {
            runner.state.collect { task ->
                if (live == null && pendingLive == null && !checkingAccess) visible.value = task
            }
        }
        fly.service.value = this
        scope.launch {
            var lastResult: TaskState? = null
            combine(state, fly.preferences, fly.composing, available, livePicker) { current, prefs, composing, awake, choosing ->
                when {
                    composing || !awake || choosing != null -> null
                    current.phase == Phase.IDLE || current === lastResult -> if (prefs.pinned) TaskState() else null
                    else -> current
                }
            }.collectLatest { current ->
                controls?.render(current)
                if (current != null && !current.phase.active && current.phase != Phase.IDLE) {
                    lastResult = current
                    delay(if (current.phase == Phase.FAILED || current.message.length > 16) 8500 else 3700)
                    controls?.render(if (fly.preferences.value.pinned) TaskState() else null)
                }
            }
        }
    }

    // Local checks never request the input connection. Restore only bits added by Live.
    internal fun configureLiveTree(target: AppInfo?) {
        if (Build.VERSION.SDK_INT < 34) return
        // Only Chrome's native address verification uses the expanded browser hierarchy.
        // Respect other apps' hidden subtrees. Request input only during a selected Live session.
        val flags = when {
            target?.packageName == "com.android.chrome" -> AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            target != null && live != null -> AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
            else -> 0
        }
        val info = serviceInfo
        val initial = info.flags and addedLiveFlags.inv()
        addedLiveFlags = flags and initial.inv()
        if (info.flags != (initial or flags)) {
            info.flags = initial or flags
            serviceInfo = info
        }
    }

    internal fun checkAccess(target: AppInfo): String? {
        if (!unlocked() || !fly.composing.value) return "Open AndroidFly on an unlocked phone."
        if (state.value.phase.active || live != null || pendingLive != null) return "Stop the current task first."
        runner.clear()
        available.value = true
        assisted = false
        val check = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            configureLiveTree(target)
            checkLiveAccess(target) { visible.value = it }
        }
        accessCheck = check
        check.invokeOnCompletion {
            configureLiveTree(null)
            accessCheck = null
            if (visible.value.phase.active) visible.value = TaskState()
        }
        check.start()
        return null
    }

    internal fun startLive(request: LiveLaunch): String? {
        if (!unlocked() || !fly.composing.value) return "Open AndroidFly on an unlocked phone."
        if (state.value.phase.active || live != null || pendingLive != null) return "Stop the current task first."
        if (Build.VERSION.SDK_INT < 29) return "Live needs Android 10 or later."
        if (fly.preferences.value.active != request.profile) return "The provider changed. Please try again."
        runner.clear()
        available.value = true
        assisted = true
        pendingLive = request
        visible.value = TaskState(Phase.RUNNING, "Starting Live…", liveDetail = "Live · Microphone off")
        val intent = Intent(this, LiveForegroundService::class.java).putExtra(LiveForegroundService.SESSION, request.id)
        try {
            startForegroundService(intent)
        } catch (_: RuntimeException) {
            pendingLive = null
            visible.value = TaskState()
            return "Android couldn’t start Live. Check microphone access and try again."
        }
        scope.launch {
            delay(10_000)
            if (pendingLive === request) stopAll("Android did not start the Live service.")
        }
        return null
    }

    internal fun claimLive(id: String?, host: LiveForegroundService): LiveLaunch? {
        val request = pendingLive?.takeIf { it.id == id } ?: return null
        pendingLive = null
        live = host
        lastLiveInput = null
        lastRecovery = null
        configureLiveTree(null)
        return request
    }

    internal fun liveState(host: LiveForegroundService, task: TaskState) {
        if (live === host) visible.value = task
    }

    internal fun liveEnded(host: LiveForegroundService) {
        if (live === host) {
            picker.value = null
            configureLiveTree(null)
            live = null
        }
    }

    fun run(task: Task) {
        accessCheck?.cancel()
        if (live != null || pendingLive != null) stopAll("Starting another task")
        available.value = unlocked()
        assisted = task is Task.Assisted
        runner.start(task, fly.preferences.value.pace)
    }

    fun onProviderChanged() {
        if (assisted && state.value.phase.active) stopAll("Stopped when the provider changed")
    }

    fun pause() {
        if (live != null) live?.pause() else runner.pause()
    }

    fun onOutsideTouch() {
        if (checkingAccess) return
        if (live != null) live?.outsideTouch() else if (!runner.dispatchingGesture) runner.pause()
    }

    fun resume() {
        if (live != null) live?.resume() else runner.resume()
    }

    private fun stopAll(reason: String) {
        accessCheck?.cancel()
        if (pendingLive != null) {
            pendingLive = null
            visible.value = TaskState(Phase.STOPPED, reason)
        }
        live?.stop(reason)
        runner.stop(reason)
    }

    fun stop() = stopAll("Stopped")
    fun clear() {
        stopAll("Stopped")
        runner.clear()
        visible.value = TaskState()
    }

    fun approve(shown: TaskState = state.value) {
        if (state.value !== shown) return
        if (live != null) live?.approve(shown) else runner.approve()
    }
    fun continueFromEditor(reply: String? = null) {
        val waiting = state.value
        scope.launch {
            fly.composing.first { !it }
            if (state.value !== waiting) return@launch
            if (reply == null) resume() else runner.answer(reply)
        }
    }

    fun showComposer() {
        if (!unlocked()) return
        pause()
        startActivity(Intent(this, CommandActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    internal fun showLiveApps() {
        val host = live ?: return
        val selected = host.currentApp
        if (!unlocked() || !host.canSwitchApp || picker.value != null) return
        host.pause()
        val pending = LivePicker(selected, host.apps)
        picker.value = pending
        startActivity(Intent(this, LiveAppActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.ActivityOptions.makeBasic().setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY).toBundle())
        // Some phones suppress an activity launch from an overlay. Never strand the
        // user without the paused bar if the chooser did not actually appear.
        scope.launch {
            delay(5_000)
            if (!pending.shown) dismissLivePicker(pending)
        }
    }

    internal fun dismissLivePicker(pending: LivePicker) {
        if (picker.value === pending) picker.value = null
    }

    internal fun chooseLiveApp(pending: LivePicker, app: AppInfo) {
        if (picker.value !== pending || !unlocked()) return
        picker.value = null
        live?.switchApp(app)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event content is stored. The runner reads the active tree only during a user task.
        if (live == null && !checkingAccess && state.value.phase.active && event?.packageName != packageName) runner.screenChanged()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controls?.reposition()
    }

    // Android requests that accessibility feedback be interrupted. It does not
    // mean the selected app has stopped. Live independently verifies each step.
    override fun onInterrupt() {
        if (live == null && pendingLive == null && !checkingAccess) runner.stop("Interrupted by Android")
    }

    override fun onDestroy() {
        if (fly.service.value === this) fly.service.value = null
        if (controls != null) unregisterReceiver(lockReceiver)
        stopAll("Accessibility disconnected")
        scope.cancel()
        controls?.destroy()
        controls = null
        super.onDestroy()
    }
}

/** A user-added Quick Settings tile opens a short-lived composer above the current app. */
class FlyTile : TileService() {
    // API 28–33 only have the Intent overload. All newer releases use a PendingIntent.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    override fun onClick() {
        super.onClick()
        if (isLocked) return
        val target = if (fly.service.value == null) MainActivity::class.java else CommandActivity::class.java
        val intent = Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_IMMUTABLE))
        } else startActivityAndCollapse(intent)
    }
}
