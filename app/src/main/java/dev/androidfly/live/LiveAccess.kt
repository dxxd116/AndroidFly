package dev.androidfly.live

import android.os.Build
import android.util.Log
import dev.androidfly.FlyService
import dev.androidfly.driver.AndroidDriver
import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Screen
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.live.LiveScreenRestriction
import dev.androidfly.engine.live.liveScreenRestriction
import dev.androidfly.fly
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Both the local check and Live read the same freshly scoped phone window. */
internal fun FlyService.readLiveScreen(driver: AndroidDriver, target: AppInfo): Screen? {
    if (Build.VERSION.SDK_INT >= 33) clearCache()
    val screen = driver.observe() ?: return null
    // A mixed tree during a keyboard animation is not proof of a login screen.
    // Do not share it or act on it. Wait for the next verified observation.
    if (liveScreenRestriction(target, screen) == LiveScreenRestriction.POSSIBLE_CREDENTIAL_PROMPT) {
        requireNotNull(driver.liveWindows).waitForPrivatePrompt()
        return null
    }
    return screen
}

/** No provider, microphone or actions inside the chosen app. */
internal suspend fun FlyService.checkLiveAccess(target: AppInfo, publish: (TaskState) -> Unit) {
    val scoped = driver.forLive(target)
    val windows = requireNotNull(scoped.liveWindows)
    fun show(message: String) {
        publish(TaskState(Phase.RUNNING, message, liveDetail = "Local check · Microphone off"))
    }
    show("Opening " + target.name)
    if (scoped.perform(Screen("", emptyList()), Action.Open(target)) != Execution.Applied) {
        publish(TaskState(Phase.FAILED, "Could not open " + target.name))
        return
    }
    var last = ""
    var lastControls = ""
    withTimeoutOrNull(20_000) {
        fly.composing.first { !it }
        delay(350)
        while (unlocked() && !fly.composing.value) {
            val screen = readLiveScreen(scoped, target)
            val restriction = screen?.let { liveScreenRestriction(target, it) }
            val status = when {
                screen == null && windows.muteWhileWaiting -> "Waiting for a clear screen"
                screen == null -> "Waiting for app access"
                restriction != null -> "Private screen"
                screen.elements.none { it.clickable || it.editable || it.labels.isNotEmpty() } ->
                    "Window visible · No controls exposed"
                windows.accessoryMasked -> "Ready · Keyboard and toolbar masked"
                screen.keyboardVisible -> "Ready · Keyboard masked"
                else -> "Ready"
            }
            if (last != status) {
                show(status)
                Log.i("AndroidFlyLive", "Local check: $status")
                last = status
            }
            if (screen != null && restriction == null) {
                // A window can be available for screenshots but expose no usable
                // controls. Report the distinction without retaining any content.
                val controls = "labels=${screen.elements.any { it.labels.isNotEmpty() }}, " +
                    "buttons=${screen.elements.any { it.clickable }}, editor=${screen.elements.any { it.editable }}"
                if (lastControls != controls) {
                    Log.i("AndroidFlyLive", "Local controls: $controls")
                    lastControls = controls
                }
            }
            delay(450)
        }
    }
    Log.i("AndroidFlyLive", "Local check finished")
    publish(TaskState(Phase.DONE, if (last.isBlank()) "App access unavailable" else last))
}
