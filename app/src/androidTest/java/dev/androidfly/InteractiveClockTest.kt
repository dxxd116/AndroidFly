package dev.androidfly

import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.driver.AndroidDriver
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Planner
import dev.androidfly.engine.Task
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.rtc.LocalRealtimeServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Optional, interactive test for an isolated English emulator with Google Clock. The developer
 * enables accessibility, types the goal and accepts each review in the actual floating toolbar.
 * The test supplies only a temporary HTTPS endpoint and deterministic decisions based on IDs.
 */
@RunWith(AndroidJUnit4::class)
class InteractiveClockTest {
    @Test fun routeThroughRealtimeAndVerifyTheClockTab() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("interactiveClock") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val previousMode = app.useRealtime
        LocalRealtimeServer(::clockDecision).use { server ->
            val testProfile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "clock-fixture")
            withContext(Dispatchers.Main) {
                app.preferences.value = original.withProfile(testProfile)
                app.useRealtime = true
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    withTimeout(180_000) {
                        val service = app.service.filterNotNull().first()
                        // Mode changes must also close a paused request before it can share.
                        val closed = CompletableDeferred<Unit>()
                        withContext(Dispatchers.Main) {
                            service.run(Task.Assisted("Paused task", Planner { error("Unexpected request") },
                                "local fixture") { closed.complete(Unit) })
                            service.pause()
                            assertEquals(Phase.PAUSED, service.state.value.phase)
                            app.useRealtime = false
                            assertEquals(Phase.STOPPED, service.state.value.phase)
                        }
                        withTimeout(2_000) { closed.await() }
                        withContext(Dispatchers.Main) {
                            service.clear()
                            app.useRealtime = true
                        }

                        service.state.first { state -> state.phase.active }
                        val result = service.state.first { state -> !state.phase.active }
                        assertEquals(result.message, Phase.DONE, result.phase)
                        assertEquals(listOf("Open Clock", "Tap Stopwatch"), result.steps)
                        assertEquals(1, server.requests.size)
                        assertEquals(3, server.peers.single().received.count { event -> event == "response.create" })
                        val screen = withContext(Dispatchers.Main) { AndroidDriver(service).observe() }
                        assertEquals("com.google.android.deskclock", screen?.packageName)
                        assertTrue(screen!!.elements.any { node -> node.selected && "Stopwatch" in node.labels })
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    app.service.value?.stop()
                    app.preferences.value = original
                    app.useRealtime = previousMode
                }
            }
        }
    }

    private fun clockDecision(request: JSONObject): String {
        val stop = """{"type":"handoff","reason":"Expected the Clock demo on an English emulator."}"""
        if (request.optString("goal") != "Open Clock and tap Stopwatch") return stop
        return when (request.getJSONArray("previous_actions").length()) {
            0 -> {
                val app = request.getJSONArray("apps").choices().singleOrNull { it.optString("name") == "Clock" }
                    ?: return stop
                """{"type":"open","app_id":"${app.getString("id")}"}"""
            }
            1 -> {
                val tab = request.getJSONArray("elements").choices().singleOrNull {
                    it.optBoolean("clickable") && it.getJSONArray("labels").optString(0) == "Stopwatch"
                } ?: return """{"type":"handoff","reason":"Start this test with the Alarms tab selected in Google Clock."}"""
                """{"type":"tap","target_id":"${tab.getString("id")}"}"""
            }
            2 -> """{"type":"done","answer":"Stopwatch is open."}"""
            else -> stop
        }
    }

    private fun JSONArray.choices() = (0 until length()).map(::getJSONObject)
}
