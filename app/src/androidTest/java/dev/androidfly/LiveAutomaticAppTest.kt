package dev.androidfly

import android.os.Build
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.engine.live.availableLiveApps
import dev.androidfly.rtc.LocalRealtimeServer
import dev.androidfly.rtc.Loopback
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in muted emulator only. Stage Chrome on the local /keyboard fixture first.
 * Android apps, screenshots, input and WebRTC are real. Speech and choices are scripted.
 */
@RunWith(AndroidJUnit4::class)
class LiveAutomaticAppTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun unboundVoiceClarifiesThenChoosesChromeAndRedirectsToClock() = runBlocking<Unit> {
        requireAutomaticEmulator()
        withAutomaticLive(initial = "", clockSteps = 1) { session ->
            val (access, peer, server, planner, chrome, clock) = session
            session.awaitMessage("Listening…")
            assertEquals("automatic-live", peer.label)
            withTimeout(10_000) { session.app.composing.first { !it } }
            delay(800)
            assertTrue("An unbound call must not send images before an instruction", peer.receivedImages.isEmpty())
            assertTrue("An unbound call must not ask the model before an instruction", planner.records.isEmpty())
            assertNull("An unbound call must not operate an app before an instruction",
                withContext(Dispatchers.Main) { access.lastLiveInput })

            peer.turn("ambiguous", AMBIGUOUS)
            val clarification = session.awaitMessage(QUESTION)
            assertEquals(Phase.ASKING, clarification.phase)
            assertTrue(clarification.steps.isEmpty())
            assertTrue(peer.receivedImages.isEmpty())
            assertNull("Asking must not operate another app", withContext(Dispatchers.Main) { access.lastLiveInput })
            val ask = planner.records.single { it.mode == "choose_app" && it.goal == AMBIGUOUS }
            session.assertChooser(ask, expected = "ask")
            assertTrue("There should be no current app during clarification", ask.app.isBlank())
            assertEquals(0, ask.images)
            assertFalse(ask.hasScreen)

            // The scripted provider selects Chrome from the app names without an exact
            // app name in this follow-up. The following two actions run in real Chrome.
            peer.turn("harbor-pear", CHROME_GOAL)
            val done = session.awaitMessage("Harbor and Pear selected")
            assertEquals(2, done.steps.size)
            assertTrue(done.steps[0].contains("Harbor"))
            assertTrue(done.steps[1].contains("Pear"))
            val chooseChrome = planner.records.single { it.mode == "choose_app" && it.goal == CHROME_GOAL }
            session.assertChooser(chooseChrome, expected = chrome.name)
            assertTrue("Chrome should be the first selected app", chooseChrome.app.isBlank())
            assertEquals(0, chooseChrome.steps)
            assertEquals(0, chooseChrome.images)
            assertFalse(chooseChrome.hasScreen)
            val chromeFrames = planner.records.filter { it.mode != "choose_app" && it.goal == CHROME_GOAL }
            assertTrue(chromeFrames.any { it.app == chrome.name && it.steps == 0 && it.choice.startsWith("tap_") })
            assertTrue(chromeFrames.any { it.app == chrome.name && it.steps == 1 && it.choice.startsWith("tap_") })
            assertTrue(chromeFrames.any { it.app == chrome.name && it.steps == 2 && it.choice == "done" })
            withContext(Dispatchers.Main) {
                val page = checkNotNull(access.driver.observe())
                assertEquals(CHROME, page.packageName)
                assertTrue("Chrome did not show the requested result", page.elements.any { "Harbor · Pear" in it.labels })
            }
            assertEquals(1, server.requests.size)
            assertSame(peer, server.peers.single())

            // The provider sees Chrome first, then chooses the text-only app directory.
            val imagesBeforeRedirect = peer.receivedImages.size
            assertTrue(imagesBeforeRedirect >= 3)
            peer.turn("alarms-redirect", CLOCK_GOAL)
            val alarms = session.awaitMessage("Alarms ready")
            assertTrue(alarms.steps.size in 1..2)
            val chooseClock = planner.records.single { it.mode == "choose_app" && it.goal == CLOCK_GOAL }
            session.assertChooser(chooseClock, expected = clock.name)
            val redirect = planner.records.filter { it.goal == CLOCK_GOAL }
            assertTrue("The redirect did not first inspect Chrome", redirect.size >= 2)
            assertEquals("choose_app", redirect[0].choice)
            assertEquals(chrome.name, redirect[0].app)
            assertTrue(redirect[0].images > imagesBeforeRedirect)
            assertEquals(redirect[0].images, chooseClock.images)
            assertEquals(chooseClock, redirect[1])
            assertFalse(chooseClock.hasScreen)
            val clockFrames = planner.records.filter { it.mode != "choose_app" && it.goal == CLOCK_GOAL }
            assertTrue("The real app change must be one verified step",
                clockFrames.any { it.app == clock.name && it.steps == 1 })
            session.assertAlarmScreen()
            session.assertScreenEvidence()
            assertEquals(1, server.requests.size)
            assertSame(peer, server.peers.single())
        }
    }

    @Test fun unboundTypedStartupSelectsClockWithoutCountingTheOpen() = runBlocking<Unit> {
        requireAutomaticEmulator()
        withAutomaticLive(initial = CLOCK_GOAL, clockSteps = 0) { session ->
            val (_, peer, server, planner, _, clock) = session
            val done = session.awaitMessage("Alarms ready")
            assertEquals("automatic-live", peer.label)
            val selection = planner.records.single { it.mode == "choose_app" && it.goal == CLOCK_GOAL }
            session.assertChooser(selection, expected = clock.name)
            assertEquals(0, selection.steps)
            assertEquals(0, selection.images)
            assertFalse(selection.hasScreen)
            val clockFrames = planner.records.filter { it.mode != "choose_app" && it.goal == CLOCK_GOAL }
            assertTrue("Opening the first automatically chosen app must not count as a step",
                clockFrames.any { it.app == clock.name && it.steps == 0 })
            assertTrue(done.steps.size in 0..1)
            session.assertAlarmScreen()
            session.assertScreenEvidence()
            assertEquals(1, server.requests.size)
            assertSame(peer, server.peers.single())
        }
    }

    @Test fun oneSpokenGoalFinishesInAnotherAppWithoutASecondVoiceTurn() = runBlocking<Unit> {
        requireAutomaticEmulator()
        withAutomaticLive(initial = "", clockSteps = 3) { session ->
            val (_, peer, server, planner, chrome, clock) = session
            session.awaitMessage("Listening…")
            peer.turn("two-apps", CROSS_APP_GOAL)
            val done = session.awaitMessage("Alarms ready")
            assertTrue(done.steps.size in 3..4)
            assertTrue(done.steps[0].contains("Harbor"))
            assertTrue(done.steps[1].contains("Pear"))
            assertTrue(done.steps[2].contains(clock.name))
            val selections = planner.records.filter { it.mode == "choose_app" }
            assertEquals(2, selections.size)
            session.assertChooser(selections.first(), chrome.name)
            session.assertChooser(selections.last(), clock.name)
            assertEquals(0, selections.first().images)
            assertEquals(2, selections.last().steps)
            assertEquals(chrome.name, selections.last().app)
            val finalDirectory = planner.records.indexOf(selections.last())
            assertTrue(finalDirectory > 0)
            val handoff = planner.records[finalDirectory - 1]
            assertEquals("choose_app", handoff.choice)
            assertEquals(handoff.images, selections.last().images)
            assertTrue(planner.records.all { it.goal == CROSS_APP_GOAL })
            assertTrue(planner.records.filter { it.mode != "choose_app" }.all { it.apps.isEmpty() })
            session.assertAlarmScreen()
            session.assertScreenEvidence()
            assertEquals(1, server.requests.size)
            assertSame(peer, server.peers.single())
        }
    }

    private fun requireAutomaticEmulator() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveAutomatic") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
    }

    private suspend fun withAutomaticLive(initial: String, clockSteps: Int, run: suspend (Session) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val planner = Planner(clockSteps)
        LocalRealtimeServer(planner::plan).use { server ->
            planner.imageCount = { server.peers.firstOrNull()?.receivedImages?.size ?: 0 }
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "automatic-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.FAST)
                    app.useRealtime = true
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                    val installed = withContext(Dispatchers.Main) {
                        access.clear()
                        val apps = availableLiveApps(access.driver.installedApps())
                        planner.apps = apps
                        planner.chromeName = apps.single { it.packageName == CHROME }.name
                        planner.clockName = apps.single { it.packageName == CLOCK }.name
                        apps
                    }
                    ui.onNodeWithText("Live control").performScrollTo().performClick()
                    ui.onNodeWithTag("choose-live-app").assertDoesNotExist()
                    if (initial.isNotBlank()) {
                        ui.onNodeWithTag("live-instruction").performScrollTo().performTextInput(initial)
                    }
                    ui.onNodeWithTag("live-spoken-feedback").performScrollTo().performClick()
                    ui.onNodeWithTag("start-live").performScrollTo().performClick()
                    val peer = withTimeout(25_000) {
                        while (server.peers.isEmpty()) delay(50)
                        server.peers.single()
                    }
                    val session = Session(access, peer, server, planner,
                        installed.single { it.packageName == CHROME }, installed.single { it.packageName == CLOCK },
                        app, installed)
                    run(session)
                    withContext(Dispatchers.Main) { access.stop() }
                    session.awaitPhase(Phase.STOPPED)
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

    private data class Session(
        val access: FlyService, val peer: Loopback, val server: LocalRealtimeServer,
        val planner: Planner, val chrome: AppInfo, val clock: AppInfo,
        val app: FlyApp, val installed: List<AppInfo>,
    ) {
        suspend fun awaitMessage(message: String): TaskState {
            val got = withTimeoutOrNull(60_000) {
                access.state.first { state -> state.message == message ||
                    state.phase in setOf(Phase.FAILED, Phase.STOPPED, Phase.PAUSED, Phase.REVIEW) ||
                    (state.phase == Phase.ASKING && message != QUESTION) }
            }
            val current = got ?: access.state.value
            assertNotNull("Timed out waiting for $message; state: $current; records: ${planner.records}", got)
            assertEquals("Unexpected Live state: $current; records: ${planner.records}", message, got?.message)
            return requireNotNull(got)
        }

        suspend fun awaitPhase(phase: Phase): TaskState = withTimeout(10_000) {
            access.state.first { it.phase == phase }
        }

        fun assertChooser(record: Record, expected: String) {
            assertEquals("choose_app", record.mode)
            assertTrue("App chooser included screen data", !record.hasScreen)
            assertFalse("App chooser sent an image", record.newImage)
            assertTrue("App chooser leaked package names: ${record.packages}", record.packages.isEmpty())
            assertEquals("App chooser should offer every eligible installed label",
                installed.map { it.name }.sorted(), record.apps.values.sorted())
            if (expected == "ask") assertEquals("ask", record.choice)
            else assertEquals(expected, record.apps[record.choice])
        }

        fun assertScreenEvidence() {
            val screens = planner.records.filter { it.mode != "choose_app" }
            assertTrue("The call did not send any screen requests", screens.isNotEmpty())
            assertTrue("Each screen decision must include a new screenshot and accessibility tree: $screens",
                screens.all { it.newImage && it.treeRoots > 0 && it.treeChildren >= 0 && it.treeLinked })
            assertTrue("The app directory must not contain screen data or an image",
                planner.records.filter { it.mode == "choose_app" }.all { !it.newImage && !it.hasScreen })
        }

        suspend fun assertAlarmScreen() = withContext(Dispatchers.Main) {
            val screen = checkNotNull(access.driver.observe())
            assertEquals(CLOCK, screen.packageName)
            assertTrue("Clock did not show the Alarms tab selected",
                screen.elements.any { it.selected && it.labels.any(::alarmLabel) })
        }
    }

    private suspend fun Loopback.turn(id: String, text: String) {
        userSpeech = text
        assertTrue(send("""{"type":"input_audio_buffer.speech_started","item_id":"$id"}"""))
        delay(180)
        assertTrue(send("""{"type":"input_audio_buffer.committed","item_id":"$id"}"""))
    }

    private data class Record(
        val mode: String, val goal: String, val app: String, val steps: Int, val choice: String,
        val apps: Map<String, String>, val images: Int, val hasScreen: Boolean, val packages: List<String>,
        val newImage: Boolean, val treeRoots: Int, val treeChildren: Int, val treeLinked: Boolean,
    )

    private class Planner(private val clockSteps: Int) {
        @Volatile var apps: List<AppInfo> = emptyList()
        @Volatile var chromeName = ""
        @Volatile var clockName = ""
        @Volatile var imageCount: () -> Int = { 0 }
        private var lastImages = 0
        val records = CopyOnWriteArrayList<Record>()

        fun plan(context: JSONObject): String {
            val mode = context.optString("mode")
            val goal = context.getString("goal")
            val target = context.optString("app")
            val steps = context.getJSONArray("verified_steps").length()
            val choices = context.getJSONObject("choices")
            val offeredApps = choices.keys().asSequence().filter { it.startsWith("app_") }
                .associateWith(choices::getString)
            fun choose(name: String): JSONObject {
                val choice = offeredApps.entries.singleOrNull { it.value == name }?.key
                return if (choice != null) JSONObject().put("choice", choice)
                else JSONObject().put("choice", "ask").put("question", "The requested app is unavailable.")
            }
            fun handoff() = JSONObject().put("choice", "handoff").put("reason", "Unexpected fixture state.")
            fun control(label: (String) -> Boolean): JSONObject? {
                val controls = context.getJSONArray("controls")
                return (0 until controls.length()).map(controls::getJSONObject).singleOrNull { item ->
                    val labels = item.getJSONArray("labels")
                    (item.optBoolean("selected") || choices.has("tap_" + item.getString("id"))) &&
                        (0 until labels.length()).any { label(labels.getString(it)) }
                }
            }
            val action = when {
                mode == "choose_app" && goal == AMBIGUOUS ->
                    JSONObject().put("choice", "ask").put("question", QUESTION)
                mode == "choose_app" && goal == CROSS_APP_GOAL && target == chromeName &&
                    context.optBoolean("next_app_for_remaining_steps") && steps == 2 -> choose(clockName)
                mode == "choose_app" && goal == CROSS_APP_GOAL && steps == 0 -> choose(chromeName)
                mode == "choose_app" && goal == CHROME_GOAL -> choose(chromeName)
                mode == "choose_app" && goal == CLOCK_GOAL -> choose(clockName)
                mode == "choose_app" -> JSONObject().put("choice", "ask").put("question", "Which app?")
                goal == CLOCK_GOAL && target == chromeName && steps == 0 && choices.has("choose_app") ->
                    JSONObject().put("choice", "choose_app")
                (goal == CHROME_GOAL || goal == CROSS_APP_GOAL) && target == chromeName && steps in 0..1 -> {
                    val label = if (steps == 0) "Harbor" else "Pear"
                    val item = control { it == label }
                    val choice = item?.let { "tap_${it.getString("id")}" }
                    if (choice != null && choices.has(choice)) JSONObject().put("choice", choice) else handoff()
                }
                goal == CHROME_GOAL && target == chromeName && steps == 2 ->
                    JSONObject().put("choice", "done").put("answer", "Harbor and Pear selected")
                goal == CROSS_APP_GOAL && target == chromeName && steps == 2 && choices.has("choose_app") ->
                    JSONObject().put("choice", "choose_app")
                (goal == CLOCK_GOAL || goal == CROSS_APP_GOAL) && target == clockName -> {
                    val alarm = control(::alarmLabel)
                    when {
                        alarm?.optBoolean("selected") == true ->
                            JSONObject().put("choice", "done").put("answer", "Alarms ready")
                        steps == clockSteps && alarm != null -> {
                            val choice = "tap_${alarm.getString("id")}"
                            if (choices.has(choice)) JSONObject().put("choice", choice) else handoff()
                        }
                        else -> handoff()
                    }
                }
                else -> handoff()
            }
            val serialized = context.toString()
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
            records += Record(mode, goal, target, steps, action.getString("choice"), offeredApps,
                images, context.has("frame") || context.has("controls") || context.has("accessibility_tree"),
                apps.map { it.packageName }.filter { it in serialized }, newImage,
                roots?.length() ?: 0, children?.length() ?: -1,
                roots != null && children != null && childArrays && references.all { it in ids })
            return action.toString()
        }
    }

    private companion object {
        const val CHROME = "com.android.chrome"
        const val CLOCK = "com.google.android.deskclock"
        const val AMBIGUOUS = "Help me choose something."
        const val QUESTION = "What would you like to do?"
        const val CHROME_GOAL = "Choose Harbor then Pear."
        const val CLOCK_GOAL = "Show my alarms."
        const val CROSS_APP_GOAL = "In my browser choose Harbor then Pear, then show my alarms."
        fun alarmLabel(label: String) = label.equals("Alarms", ignoreCase = true) || label.equals("Alarm", ignoreCase = true)
    }
}
