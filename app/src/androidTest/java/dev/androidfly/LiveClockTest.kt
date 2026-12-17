package dev.androidfly

import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.rtc.LocalRealtimeServer
import dev.androidfly.rtc.Loopback
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
 * Explicit isolated-emulator test. The Android driver, screenshot, foreground service,
 * WebRTC, clock and overlay are real. Speech events and model proposals are generated here.
 */
@RunWith(AndroidJUnit4::class)
class LiveClockTest {
    @Test fun twoVerifiedTabsThenRedirectBeforeTheNextTap() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveClock") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val clock = "com.google.android.deskclock"
        val model = ClockFixture()
        LocalRealtimeServer(model::plan).use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "clock-live")
            withContext(Dispatchers.Main) {
                app.preferences.value = original.withProfile(profile).copy(pace = Pace.DELIBERATE)
                app.useRealtime = true
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                    withContext(Dispatchers.Main) {
                        access.clear()
                        val selected = access.driver.installedApps().single { it.packageName == clock }
                        access.startLiveWithPicker(selected, profile)
                    }
                    suspend fun awaitState(check: (TaskState) -> Boolean): TaskState {
                        val got = withTimeoutOrNull(35_000) {
                            access.state.first { state -> state.phase == Phase.FAILED ||
                                state.phase == Phase.STOPPED || state.phase == Phase.REVIEW || check(state) }
                        }
                        val current = got ?: access.state.value
                        assertTrue("Unexpected live state: " + current, got != null && check(current))
                        return current
                    }
                    suspend fun selected(tab: String) = withContext(Dispatchers.Main) {
                        access.driver.observe()?.elements?.any { it.selected && tab in it.labels } == true
                    }
                    awaitState { it.message == "Listening…" }
                    val remote = server.peers.single()
                    assertEquals("clock-live", remote.label)
                    val worldFirst = !selected("World Clock")
                    val steps = if (worldFirst) listOf("World Clock", "Stopwatch") else listOf("Stopwatch", "World Clock")
                    val initial = if (worldFirst) WORLD_FIRST else INTERVAL_FIRST
                    remote.turn("initial", initial)
                    val done = awaitState { it.message == "Verified " + initial }
                    assertEquals(2, done.steps.size)
                    assertTrue(selected(steps.last()))
                    assertTrue(remote.receivedImages.size >= 3 && remote.receivedImages.all { it in 256..1024 })
                    val firstChoices = model.records.filter { it.goal == initial }
                    assertTrue(firstChoices.any { it.choice.startsWith("tap_") && it.target == steps[0] && it.verified.isEmpty() })
                    assertTrue(firstChoices.any { it.choice.startsWith("tap_") && it.target == steps[1] &&
                        it.verified.size == 1 && it.verified[0].contains(steps[0]) && steps[0] in it.selected })
                    assertTrue(firstChoices.any { it.choice == "done" && it.verified.size == 2 &&
                        it.verified[0].contains(steps[0]) && it.verified[1].contains(steps[1]) && steps[1] in it.selected })

                    val timerSelected = AtomicBoolean(false)
                    val monitor = launch(Dispatchers.Main) {
                        while (isActive) {
                            if (access.driver.observe()?.elements?.any { it.selected && "Timers" in it.labels } == true) {
                                timerSelected.set(true)
                            }
                            delay(30)
                        }
                    }
                    try {
                        remote.turn("attempt", COUNTDOWN)
                        awaitState { it.message.startsWith("Tap ") && it.message.contains("Timers") }
                        val redirectedGoal = if (worldFirst) REDIRECT_WORLD else REDIRECT_INTERVAL
                        remote.turn("redirect", redirectedGoal)
                        val redirected = awaitState { it.message == "Verified " + redirectedGoal }
                        assertEquals(1, redirected.steps.size)
                        assertTrue(selected(steps.first()))
                        assertTrue(model.records.any { it.goal == COUNTDOWN && it.choice.startsWith("tap_") && it.target == "Timers" })
                        assertTrue(model.records.any { it.goal == redirectedGoal && it.choice.startsWith("tap_") && it.target == steps.first() })
                        assertTrue(model.records.any { it.goal == redirectedGoal && it.choice == "done" &&
                            it.verified.size == 1 && it.verified[0].contains(steps.first()) && steps.first() in it.selected })
                        assertFalse("The superseded countdown request selected Timers", timerSelected.get())
                        assertFalse(selected("Timers"))
                    } finally {
                        monitor.cancelAndJoin()
                    }
                    assertEquals(1, server.requests.size)
                    assertEquals(1, server.peers.size)
                    val verifiedBeforePause = access.state.value.steps.toList()
                    val choicesBeforePause = model.records.toList()
                    val imagesBeforePause = remote.receivedImages.size
                    val responsesBeforePause = remote.received.count { it == "response.create" }
                    remote.turn("stop", "停止")
                    val paused = awaitState { it.phase == Phase.PAUSED && it.message == "Heard stop · paused" }
                    assertEquals(verifiedBeforePause, paused.steps)
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())
                    assertEquals(choicesBeforePause, model.records.toList())
                    assertEquals(imagesBeforePause, remote.receivedImages.size)
                    assertEquals(responsesBeforePause + 1, remote.received.count { it == "response.create" })
                    assertTrue(selected(steps.first()))
                    assertFalse(selected("Timers"))

                    withContext(Dispatchers.Main) { access.resume() }
                    awaitState { it.phase == Phase.RUNNING && it.message == "Listening…" }
                    // Wait through a full action preview window to catch an accidentally resumed tap.
                    delay(Pace.DELIBERATE.previewMs + 300)
                    assertEquals(Phase.RUNNING, access.state.value.phase)
                    assertEquals(verifiedBeforePause, access.state.value.steps)
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())
                    assertEquals(choicesBeforePause, model.records.toList())
                    assertEquals(imagesBeforePause, remote.receivedImages.size)
                    assertEquals(responsesBeforePause + 1, remote.received.count { it == "response.create" })
                    assertTrue(selected(steps.first()))
                    assertFalse(selected("Timers"))

                    remote.turn("end", "结束实时控制")
                    val ended = awaitState { it.phase == Phase.STOPPED && it.message == "Live ended by voice" }
                    assertEquals(verifiedBeforePause, ended.steps)
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())
                    assertEquals(choicesBeforePause, model.records.toList())
                    assertEquals(imagesBeforePause, remote.receivedImages.size)
                    assertEquals(responsesBeforePause + 2, remote.received.count { it == "response.create" })
                    assertTrue(selected(steps.first()))
                    assertFalse(selected("Timers"))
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

    private data class Proposed(
        val goal: String,
        val choice: String,
        val target: String?,
        val verified: List<String>,
        val selected: List<String>,
    )

    /** The model fixture reasons from the observed controls and verified history. */
    private class ClockFixture {
        val records = CopyOnWriteArrayList<Proposed>()

        fun plan(context: JSONObject): String {
            if (context.optString("mode") == "choose_app") return """{"choice":"use_screen"}"""
            val goal = context.getString("goal")
            val steps = when (goal) {
                WORLD_FIRST -> listOf("World Clock", "Stopwatch")
                INTERVAL_FIRST -> listOf("Stopwatch", "World Clock")
                COUNTDOWN -> listOf("Timers")
                REDIRECT_WORLD -> listOf("World Clock")
                REDIRECT_INTERVAL -> listOf("Stopwatch")
                else -> return JSONObject().put("choice", "handoff").put("reason", "Unknown fixture request.").toString()
            }
            val history = context.getJSONArray("verified_steps")
            val verified = (0 until history.length()).map(history::getString)
            val controls = context.getJSONArray("controls")
            val options = (0 until controls.length()).map(controls::getJSONObject)
            fun labels(control: JSONObject): List<String> {
                val values = control.getJSONArray("labels")
                return (0 until values.length()).map(values::getString)
            }
            val selected = options.filter { it.optBoolean("selected") }.flatMap(::labels)
            val choices = context.getJSONObject("choices")
            fun handoff(reason: String): String {
                records += Proposed(goal, "handoff", null, verified, selected)
                return JSONObject().put("choice", "handoff").put("reason", reason).toString()
            }
            if (verified.size > steps.size || verified.indices.any { !verified[it].contains(steps[it]) }) {
                return handoff("The observed history does not match the requested sequence.")
            }
            if (verified.isNotEmpty() && steps[verified.lastIndex] !in selected) {
                return handoff("The previous tab is not selected.")
            }
            if (verified.size == steps.size) {
                if (!choices.has("done")) return handoff("Completion is not offered.")
                records += Proposed(goal, "done", null, verified, selected)
                return JSONObject().put("choice", "done").put("answer", "Verified $goal").toString()
            }
            val target = steps[verified.size]
            val button = options.singleOrNull { it.optBoolean("clickable") && target in labels(it) }
                ?: return handoff("The expected Clock control is unavailable.")
            val choice = "tap_${button.getString("id")}"
            if (!choices.has(choice)) return handoff("The expected Clock control is not offered.")
            records += Proposed(goal, choice, target, verified, selected)
            return JSONObject().put("choice", choice).toString()
        }
    }

    private companion object {
        const val WORLD_FIRST = "I'd like to see the time in another city, then get ready to measure an interval."
        const val INTERVAL_FIRST = "I need to measure an interval, then see the time in another city."
        const val COUNTDOWN = "I'd like to set a five-minute countdown next."
        const val REDIRECT_WORLD = "Actually, show the time in another city instead."
        const val REDIRECT_INTERVAL = "Actually, get me ready to measure an interval instead."
    }
}
