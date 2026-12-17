package dev.androidfly

import android.accessibilityservice.AccessibilityService
import android.app.AppOpsManager
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.rtc.LocalRealtimeServer
import dev.androidfly.rtc.Loopback
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in muted emulator only. Stage Chrome on the local /keyboard fixture first.
 * The apps, clicks, screenshots and WebRTC connection are real. Speech and choices are scripted.
 */
@RunWith(AndroidJUnit4::class)
class LiveAppSwitchTest {
    @Test fun voiceAndManualAppSwitchUseOneLiveCall() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveAppSwitch") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val interactive = args.getString("interactivePicker") == "true"
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val planner = SwitchPlanner()
        LocalRealtimeServer(planner::plan).use { server ->
            planner.imageCount = { server.peers.firstOrNull()?.receivedImages?.size ?: 0 }
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "app-switch-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.FAST)
                    app.useRealtime = true
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                    val (chrome, clock) = withContext(Dispatchers.Main) {
                        access.clear()
                        val installed = access.driver.installedApps()
                        val chrome = installed.single { it.packageName == CHROME }
                        val clock = installed.single { it.packageName == CLOCK }
                        planner.chromeName = chrome.name
                        planner.clockName = clock.name
                        planner.unrelatedPackages = installed.map { it.packageName }.filterNot { it == CHROME || it == CLOCK }
                        access.startLiveWithPicker(chrome, profile)
                        chrome to clock
                    }
                    suspend fun awaitState(check: (TaskState) -> Boolean): TaskState {
                        val got = withTimeoutOrNull(45_000) {
                            access.state.first { state -> state.phase in
                                setOf(Phase.FAILED, Phase.STOPPED, Phase.REVIEW, Phase.ASKING) || check(state) }
                        }
                        val current = got ?: access.state.value
                        assertTrue("Unexpected Live state: $current; turns: ${planner.turns}", got != null && check(current))
                        return current
                    }
                    suspend fun awaitApp(packageName: String) = withTimeout(30_000) {
                        while (true) {
                            val current = withContext(Dispatchers.Main) { access.driver.observe() }
                            if (current?.packageName == packageName) break
                            delay(100)
                        }
                    }
                    awaitState { it.message == "Listening…" }
                    withContext(Dispatchers.Main) {
                        val page = checkNotNull(access.driver.observe())
                        assertEquals(CHROME, page.packageName)
                        assertTrue("Stage the local keyboard page before this test",
                            page.elements.any { "Harbor" in it.labels } && page.elements.any { "Orchard" in it.labels })
                    }
                    val remote = server.peers.single()
                    assertEquals("app-switch-live", remote.label)
                    remote.turn("open-clock", CLOCK_GOAL)
                    val clockDone = awaitState { it.message == "Clock opened" }
                    assertEquals(1, clockDone.steps.size)
                    awaitApp(CLOCK)
                    val voiceTurns = planner.turns.filter { it.goal == CLOCK_GOAL }
                    assertTrue("The current screen must select the app directory first", voiceTurns.size >= 2)
                    assertEquals(chrome.name, voiceTurns[0].app)
                    assertEquals("choose_app", voiceTurns[0].choice)
                    assertEquals("choose_app", voiceTurns[1].mode)
                    assertEquals(voiceTurns[0].images, voiceTurns[1].images)
                    assertTrue(voiceTurns.any { turn -> turn.app == chrome.name && turn.steps == 0 &&
                        turn.choice in turn.switches && turn.switches.size > 1 &&
                        turn.switchDescription.contains(clock.name, ignoreCase = true) })
                    assertTrue(voiceTurns.any { it.app == clock.name && it.steps == 1 && it.choice == "done" })
                    assertTrue("The switch menu exposed unrelated installed packages",
                        voiceTurns.all { !it.exposedInstalledApps && it.exposedPackages.isEmpty() })
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())

                    // Exercise both the paused service bridge and, optionally, the real
                    // Apps button while listening. In both cases wait for the actual picker.
                    val clearedBefore = remote.received.count { it == "input_audio_buffer.clear" }
                    val turnsBeforePicker = planner.turns.toList()
                    val imagesBeforePicker = remote.receivedImages.size
                    if (interactive) {
                        withTimeout(90_000) { access.livePicker.filterNotNull().first() }
                    } else {
                        withContext(Dispatchers.Main) {
                            access.pause()
                            access.showLiveApps()
                        }
                    }
                    awaitState { it.phase == Phase.PAUSED }
                    withTimeout(6_000) {
                        while (remote.received.count { it == "input_audio_buffer.clear" } <= clearedBefore) delay(50)
                    }
                    withTimeout(15_000) {
                        while (true) {
                            val resumed = withContext(Dispatchers.Main) {
                                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                                    .any { it.javaClass.name == "dev.androidfly.LiveAppActivity" }
                            }
                            if (resumed) break
                            delay(100)
                        }
                    }
                    val picker = withTimeout(10_000) { access.livePicker.filterNotNull().first() }
                    assertEquals(clock, picker.target)
                    val selected = picker.apps.single { it.packageName == CHROME }
                    if (interactive) {
                        withTimeout(90_000) { access.livePicker.first { it == null } }
                    } else withContext(Dispatchers.Main) { access.chooseLiveApp(picker, selected) }
                    awaitApp(CHROME)
                    val listening = awaitState { it.message == "Listening…" && it.phase == Phase.RUNNING }
                    assertTrue("Manual selection should clear old verified steps", listening.steps.isEmpty())
                    delay(Pace.FAST.previewMs + 1_000)
                    assertEquals(turnsBeforePicker, planner.turns.toList())
                    assertEquals(imagesBeforePicker, remote.receivedImages.size)
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())

                    remote.turn("harbor", HARBOR_GOAL)
                    val harborDone = awaitState { it.message == "Harbor selected" }
                    assertEquals(1, harborDone.steps.size)
                    assertTrue(harborDone.steps.single().contains("Harbor"))
                    withContext(Dispatchers.Main) {
                        val page = checkNotNull(access.driver.observe())
                        assertEquals(CHROME, page.packageName)
                        assertTrue("Chrome did not advance to fruit selection", page.elements.any { "Pear" in it.labels })
                    }
                    val harborTurns = planner.turns.filter { it.goal == HARBOR_GOAL }
                    assertTrue("A task in the current app must start with the current screen",
                        harborTurns.isNotEmpty() && harborTurns.first().mode != "choose_app")
                    assertTrue("The Harbor task should not open the app directory",
                        harborTurns.none { it.mode == "choose_app" })
                    assertTrue(harborTurns.any { it.app == chrome.name && it.steps == 0 && it.choice.startsWith("tap_") })
                    assertTrue(harborTurns.any { it.app == chrome.name && it.steps == 1 && it.choice == "done" })
                    assertTrue("A fresh instruction carried context from Clock",
                        harborTurns.all { !it.previousGoal && !it.previousQuestion })
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())
                    planner.assertEvidence()
                    withContext(Dispatchers.Main) { access.stop() }
                    awaitState { it.phase == Phase.STOPPED }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    app.service.value?.stop()
                    app.preferences.value = original
                    app.useRealtime = oldMode
                }
            }
        }
    }

    /**
     * With interactiveResume=true, the test logs each READY marker and waits up to
     * 90 seconds for the corresponding real UI tap on the isolated emulator.
     */
    @Test fun dashboardAndFloatingResumeRestoreHiddenChrome() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveResume") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val interactive = args.getString("interactiveResume") == "true"
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val planner = SwitchPlanner()
        val ops = app.getSystemService(AppOpsManager::class.java)
        fun recording() = ops.isOpActive(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), app.packageName)
        LocalRealtimeServer(planner::plan).use { server ->
            planner.imageCount = { server.peers.firstOrNull()?.receivedImages?.size ?: 0 }
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "resume-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.FAST)
                    app.useRealtime = true
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                    withContext(Dispatchers.Main) {
                        access.clear()
                        val installed = access.driver.installedApps()
                        val chrome = installed.single { it.packageName == CHROME }
                        val clock = installed.single { it.packageName == CLOCK }
                        planner.chromeName = chrome.name
                        planner.clockName = clock.name
                        planner.unrelatedPackages = installed.map { it.packageName }.filterNot { it == CHROME || it == CLOCK }
                        access.startLiveWithPicker(chrome, profile)
                    }
                    suspend fun awaitState(check: (TaskState) -> Boolean): TaskState {
                        val got = withTimeoutOrNull(45_000) {
                            access.state.first { state -> state.phase in
                                setOf(Phase.FAILED, Phase.STOPPED, Phase.REVIEW, Phase.ASKING) || check(state) }
                        }
                        val current = got ?: access.state.value
                        assertTrue("Unexpected Live state: $current; turns: ${planner.turns}", got != null && check(current))
                        return current
                    }
                    suspend fun awaitRecording(enabled: Boolean) = withTimeout(10_000) {
                        while (recording() != enabled) delay(50)
                    }
                    suspend fun awaitForeground(packageName: String) = withTimeout(30_000) {
                        while (true) {
                            if (withContext(Dispatchers.Main) { access.driver.observe()?.packageName } == packageName) break
                            delay(50)
                        }
                    }
                    awaitState { it.message == "Listening…" }
                    awaitForeground(CHROME)
                    awaitRecording(true)
                    withContext(Dispatchers.Main) {
                        val page = checkNotNull(access.driver.observe())
                        assertTrue("Stage the local keyboard page before this test",
                            page.elements.any { "Harbor" in it.labels } && page.elements.any { "Orchard" in it.labels })
                    }
                    val remote = server.peers.single()
                    assertEquals("resume-live", remote.label)

                    suspend fun pauseAndGoHome() {
                        val clearCount = remote.received.count { it == "input_audio_buffer.clear" }
                        withContext(Dispatchers.Main) { access.pause() }
                        awaitState { it.phase == Phase.PAUSED }
                        withTimeout(6_000) {
                            while (remote.received.count { it == "input_audio_buffer.clear" } <= clearCount) delay(50)
                        }
                        awaitRecording(false)
                        assertTrue(withContext(Dispatchers.Main) {
                            access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        })
                        withTimeout(20_000) {
                            while (true) {
                                val atHome = withContext(Dispatchers.Main) {
                                    access.driver.observe()?.packageName?.let(access.driver::isHomePackage) == true
                                }
                                if (atHome) break
                                delay(50)
                            }
                        }
                        assertFalse("The microphone restarted while Chrome was hidden", recording())
                    }
                    suspend fun assertHiddenSpeechIgnored(id: String) {
                        val events = remote.received.count { it == "response.create" }
                        val choices = planner.turns.toList()
                        remote.turn(id, HARBOR_GOAL)
                        delay(800)
                        assertEquals(Phase.PAUSED, access.state.value.phase)
                        assertFalse(recording())
                        assertEquals(events, remote.received.count { it == "response.create" })
                        assertEquals(choices, planner.turns.toList())
                    }
                    suspend fun resumeUsing(windowType: Int, marker: String) {
                        assertFalse(recording())
                        val firstRecordingApp = CompletableDeferred<String?>()
                        val watcher = launch(Dispatchers.Main) {
                            while (isActive) {
                                if (recording()) {
                                    firstRecordingApp.complete(access.driver.observe()?.packageName)
                                    break
                                }
                                delay(20)
                            }
                        }
                        try {
                            Log.i("LiveResumeTest", marker)
                            if (!interactive) {
                                assertTrue("Could not click $marker Resume through accessibility",
                                    access.clickLiveControl(windowType, "Resume"))
                            }
                            val firstApp = withTimeout(if (interactive) 90_000 else 35_000) { firstRecordingApp.await() }
                            assertEquals("Microphone restarted before Chrome returned", CHROME, firstApp)
                            awaitForeground(CHROME)
                            awaitState { it.phase == Phase.RUNNING }
                            assertTrue(recording())
                            assertSame(remote, server.peers.single())
                            assertEquals(1, server.requests.size)
                        } finally {
                            watcher.cancelAndJoin()
                        }
                    }

                    pauseAndGoHome()
                    // MainActivity is singleTop. Reusing its task won't create a new
                    // instance for Instrumentation.startActivitySync to wait for.
                    app.startActivity(Intent(app, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                    ))
                    withTimeout(15_000) { app.composing.first { it } }
                    assertHiddenSpeechIgnored("hidden-dashboard")
                    val beforeDashboardResume = planner.turns.toList()
                    resumeUsing(AccessibilityWindowInfo.TYPE_APPLICATION, "DASHBOARD_RESUME_READY")
                    delay(Pace.FAST.previewMs + 500)
                    assertEquals("Dashboard Resume replayed a previous request", beforeDashboardResume, planner.turns.toList())

                    remote.turn("harbor-after-dashboard", HARBOR_GOAL)
                    val harbor = awaitState { it.message == "Harbor selected" }
                    assertEquals(1, harbor.steps.size)
                    assertTrue(harbor.steps.single().contains("Harbor"))
                    withContext(Dispatchers.Main) {
                        val page = checkNotNull(access.driver.observe())
                        assertEquals(CHROME, page.packageName)
                        assertTrue(page.elements.any { "Pear" in it.labels })
                    }

                    pauseAndGoHome()
                    assertHiddenSpeechIgnored("hidden-floating")
                    val beforeFloatingResume = planner.turns.toList()
                    resumeUsing(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "FLOATING_RESUME_READY")
                    delay(Pace.FAST.previewMs + 500)
                    assertEquals("Floating Resume replayed a previous request", beforeFloatingResume, planner.turns.toList())
                    remote.turn("clock-after-floating", CLOCK_GOAL)
                    val clock = awaitState { it.message == "Clock opened" }
                    assertEquals(1, clock.steps.size)
                    awaitForeground(CLOCK)
                    val clockTurns = planner.turns.filter { it.goal == CLOCK_GOAL }
                    assertTrue(clockTurns.size >= 2)
                    assertEquals("choose_app", clockTurns[0].choice)
                    assertEquals("choose_app", clockTurns[1].mode)
                    assertEquals(clockTurns[0].images, clockTurns[1].images)
                    assertTrue(planner.turns.any { it.goal == CLOCK_GOAL && it.app == planner.chromeName &&
                        it.choice in it.switches && it.switchDescription == planner.clockName })
                    assertTrue(planner.turns.any { it.goal == CLOCK_GOAL && it.app == planner.clockName &&
                        it.steps == 1 && it.choice == "done" })
                    assertSame(remote, server.peers.single())
                    assertEquals(1, server.requests.size)
                    planner.assertEvidence()
                    Log.i("LiveResumeTest", "RESUME_VERIFIED")
                    withContext(Dispatchers.Main) { access.stop() }
                    awaitState { it.phase == Phase.STOPPED }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    app.service.value?.stop()
                    app.preferences.value = original
                    app.useRealtime = oldMode
                }
            }
        }
    }

    private suspend fun Loopback.turn(id: String, text: String) {
        userSpeech = text
        assertTrue(send("""{"type":"input_audio_buffer.speech_started","item_id":"$id"}"""))
        delay(180)
        assertTrue(send("""{"type":"input_audio_buffer.committed","item_id":"$id"}"""))
    }

    private data class Turn(
        val goal: String, val app: String, val steps: Int, val choice: String,
        val switches: List<String>, val switchDescription: String,
        val exposedInstalledApps: Boolean, val exposedPackages: List<String>,
        val previousGoal: Boolean, val previousQuestion: Boolean,
        val mode: String, val images: Int, val newImage: Boolean, val hasScreen: Boolean,
        val treeRoots: Int, val treeChildren: Int, val treeLinked: Boolean,
    )

    private class SwitchPlanner {
        @Volatile var chromeName = ""
        @Volatile var clockName = ""
        @Volatile var unrelatedPackages = emptyList<String>()
        @Volatile var imageCount: () -> Int = { 0 }
        private var lastImages = 0
        val turns = CopyOnWriteArrayList<Turn>()

        fun assertEvidence() {
            val screens = turns.filter { it.mode != "choose_app" }
            assertTrue("The call did not send a screen request", screens.isNotEmpty())
            assertTrue("Every screen decision needs a new screenshot and linked accessibility tree: $screens",
                screens.all { it.newImage && it.treeRoots > 0 && it.treeChildren >= 0 && it.treeLinked })
            assertTrue("The app directory must not contain a screenshot or tree",
                turns.filter { it.mode == "choose_app" }.all { !it.newImage && !it.hasScreen })
        }

        fun plan(context: JSONObject): String {
            val goal = context.getString("goal")
            val target = context.optString("app")
            val steps = context.getJSONArray("verified_steps").length()
            val choices = context.getJSONObject("choices")
            val switches = choices.keys().asSequence().filter { it.startsWith("app_") }.toList()
            val clockId = switches.singleOrNull { choices.getString(it) == clockName }
            val description = clockId?.let(choices::getString).orEmpty()
            val action = when {
                context.optString("mode") == "choose_app" && goal == CLOCK_GOAL && target == chromeName &&
                    steps == 0 && clockId != null -> JSONObject().put("choice", clockId)
                context.optString("mode") == "choose_app" -> JSONObject().put("choice", "use_screen")
                goal == CLOCK_GOAL && target == chromeName && steps == 0 && choices.has("choose_app") ->
                    JSONObject().put("choice", "choose_app")
                goal == CLOCK_GOAL && target == clockName && steps == 1 ->
                    JSONObject().put("choice", "done").put("answer", "Clock opened")
                goal == HARBOR_GOAL && target == chromeName && steps == 0 -> {
                    val controls = context.getJSONArray("controls")
                    val harbor = (0 until controls.length()).map(controls::getJSONObject).singleOrNull { control ->
                        val labels = control.getJSONArray("labels")
                        control.optBoolean("clickable") && (0 until labels.length()).any { labels.getString(it) == "Harbor" }
                    }
                    val choice = harbor?.let { "tap_${it.getString("id")}" }
                    if (choice != null && choices.has(choice)) JSONObject().put("choice", choice)
                    else JSONObject().put("choice", "handoff").put("reason", "The Harbor control is unavailable")
                }
                goal == HARBOR_GOAL && target == chromeName && steps == 1 ->
                    JSONObject().put("choice", "done").put("answer", "Harbor selected")
                else -> JSONObject().put("choice", "handoff").put("reason", "Unexpected app switch state")
            }
            val serialized = context.toString()
            val mode = context.optString("mode")
            val images = imageCount()
            val newImage = images > lastImages
            lastImages = images
            val tree = context.optJSONObject("accessibility_tree")
            val roots = tree?.optJSONArray("roots")
            val children = tree?.optJSONObject("children")
            val controls = context.optJSONArray("controls")
            val ids = (0 until (controls?.length() ?: 0)).map { controls!!.getJSONObject(it).optString("id") }.toSet()
            val references = mutableListOf<String>()
            if (roots != null) for (i in 0 until roots.length()) references += roots.getString(i)
            var childArrays = true
            if (children != null) for (parent in children.keys().asSequence()) {
                references += parent
                val descendants = children.optJSONArray(parent)
                if (descendants == null) childArrays = false
                else for (i in 0 until descendants.length()) references += descendants.getString(i)
            }
            turns += Turn(goal, target, steps, action.getString("choice"), switches, description,
                context.has("apps") || context.has("installed_apps") || context.has("installed_packages"),
                unrelatedPackages.filter { it in serialized }, context.has("previous_goal"), context.has("previous_question"),
                mode, images, newImage, context.has("frame") || context.has("controls") || context.has("accessibility_tree"),
                roots?.length() ?: 0, children?.length() ?: -1,
                roots != null && children != null && childArrays && references.all { it in ids })
            return action.toString()
        }
    }

    private companion object {
        const val CHROME = "com.android.chrome"
        const val CLOCK = "com.google.android.deskclock"
        const val CLOCK_GOAL = "Open Clock"
        const val HARBOR_GOAL = "Select Harbor"
    }
}
