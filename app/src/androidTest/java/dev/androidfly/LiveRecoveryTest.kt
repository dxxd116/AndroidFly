package dev.androidfly

import android.content.Intent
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
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in, muted emulator only. Uses a native view in the separate Browser fixture,
 * actual accessibility clicks and screenshots, and a scripted local WebRTC peer.
 */
@RunWith(AndroidJUnit4::class)
class LiveRecoveryTest {
    @Test fun unchangedAcceptedClickWaitsForNewSpeechWithoutEndingTheCall() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveRecovery") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val planner = RecoveryPlanner()
        LocalRealtimeServer(planner::plan).use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "recovery-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.DELIBERATE)
                    app.useRealtime = true
                }
                val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                withContext(Dispatchers.Main) {
                    val fixture = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(BROWSER, "$BROWSER.Browser")
                        .putExtra("liveRecovery", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    app.startActivity(fixture)
                }
                withTimeout(15_000) {
                    while (true) {
                        val ready = withContext(Dispatchers.Main) {
                            access.driver.observe()?.let { screen ->
                                screen.packageName == BROWSER &&
                                    screen.elements.any { "Quiet action" in it.labels } &&
                                    screen.elements.any { "Change result" in it.labels }
                            } == true
                        }
                        if (ready) break
                        delay(100)
                    }
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    val driver = withContext(Dispatchers.Main) {
                        access.clear()
                        val selected = access.driver.installedApps().single { it.packageName == BROWSER }
                        access.startLiveWithPicker(selected, profile)
                        access.driver.forLive(selected)
                    }
                    suspend fun awaitState(check: (TaskState) -> Boolean): TaskState {
                        val got = withTimeoutOrNull(35_000) {
                            access.state.first { state -> state.phase == Phase.FAILED ||
                                state.phase == Phase.STOPPED || state.phase == Phase.REVIEW || check(state) }
                        }
                        val current = got ?: access.state.value
                        assertTrue("Unexpected Live state: $current", got != null && check(current))
                        return current
                    }
                    suspend fun observed(label: String) = withContext(Dispatchers.Main) {
                        driver.observe()?.elements?.any { label in it.labels } == true
                    }
                    awaitState { it.message == "Listening…" }
                    assertTrue(observed("No result yet"))
                    val remote = server.peers.single()
                    assertEquals("recovery-live", remote.label)
                    remote.turn("quiet", QUIET_GOAL)
                    val waiting = awaitState { it.phase == Phase.ASKING }
                    assertTrue("An unchanged click must not be verified", waiting.steps.isEmpty())
                    assertTrue("The fixture should still show its initial result", observed("No result yet"))
                    assertTrue(planner.records.any { it.goal == QUIET_GOAL && it.choice.startsWith("tap_") })
                    val requestsAtWait = planner.records.toList()
                    val imagesAtWait = remote.receivedImages.size

                    // Allow another preview interval to catch unintended replanning or repeated input.
                    delay(Pace.DELIBERATE.previewMs + 1_000)
                    assertEquals(Phase.ASKING, access.state.value.phase)
                    assertTrue(access.state.value.steps.isEmpty())
                    assertEquals(requestsAtWait, planner.records.toList())
                    assertEquals(imagesAtWait, remote.receivedImages.size)
                    assertSame(remote, server.peers.single())
                    assertEquals(1, server.requests.size)

                    remote.turn("change", CHANGE_GOAL)
                    val completed = awaitState { it.message == COMPLETED }
                    assertEquals(1, completed.steps.size)
                    assertTrue(completed.steps.single().contains("Change result"))
                    // The fixture reveals the invisible first click only after the second.
                    assertTrue(observed("Quiet taps 1. Change taps 1."))
                    assertTrue(planner.records.any { it.goal == CHANGE_GOAL && it.choice.startsWith("tap_") })
                    assertTrue(planner.records.any { it.goal == CHANGE_GOAL && it.choice == "done" && it.steps == 1 })
                    assertSame(remote, server.peers.single())
                    assertEquals(1, server.requests.size)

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

    private data class Proposal(val goal: String, val choice: String, val steps: Int)

    private class RecoveryPlanner {
        val records = CopyOnWriteArrayList<Proposal>()

        fun plan(context: JSONObject): String {
            if (context.optString("mode") == "choose_app") return """{"choice":"use_screen"}"""
            val goal = context.getString("goal")
            val steps = context.getJSONArray("verified_steps").length()
            if (goal == CHANGE_GOAL && steps == 1) {
                records += Proposal(goal, "done", steps)
                return JSONObject().put("choice", "done").put("answer", COMPLETED).toString()
            }
            val target = when (goal) {
                QUIET_GOAL -> "Quiet action"
                CHANGE_GOAL -> "Change result"
                else -> null
            }
            val controls = context.getJSONArray("controls")
            val button = (0 until controls.length()).map(controls::getJSONObject).singleOrNull { control ->
                val labels = control.getJSONArray("labels")
                control.optBoolean("clickable") && (0 until labels.length()).any { labels.getString(it) == target }
            }
            if (target == null || steps != 0 || button == null) {
                records += Proposal(goal, "handoff", steps)
                return JSONObject().put("choice", "handoff").put("reason", "The test control is unavailable.").toString()
            }
            val choice = "tap_${button.getString("id")}"
            records += Proposal(goal, choice, steps)
            return JSONObject().put("choice", choice).toString()
        }
    }

    private companion object {
        const val BROWSER = "dev.androidfly.keyboardfixture"
        const val QUIET_GOAL = "Press quiet action"
        const val CHANGE_GOAL = "Press change result"
        const val COMPLETED = "Recovery result verified"
    }
}
