package dev.androidfly

import android.os.Build
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.live.LiveOperation
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.rtc.LocalRealtimeServer
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in only. Stage /keyboard in the isolated emulator's browser. The IME must be enabled. */
@RunWith(AndroidJUnit4::class)
class LiveKeyboardTest {
    @Test fun twoVerifiedChoicesStartingWithAnOpenKeyboard() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val browser = args.getString("liveKeyboard")
        assumeTrue(browser == "com.android.chrome" || browser == "dev.androidfly.keyboardfixture")
        val allowDismissal = args.getString("allowKeyboardDismissal") == "true"
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val turns = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val targets = listOf("Harbor", "Pear")
        LocalRealtimeServer { context ->
            if (context.optString("mode") == "choose_app") return@LocalRealtimeServer """{"choice":"use_screen"}"""
            val step = context.getJSONArray("verified_steps").length()
            turns += step to context.optBoolean("keyboard_visible")
            val controls = context.getJSONArray("controls")
            val buttons = (0 until controls.length()).map(controls::getJSONObject)
                .filter { it.optBoolean("clickable") }
            val label = targets.getOrNull(step) ?: "Reset test"
            val button = buttons.singleOrNull { control ->
                val labels = control.getJSONArray("labels")
                (0 until labels.length()).any { labels.getString(it) == label }
            }
            when {
                button == null -> JSONObject().put("choice", "handoff").put("reason", "Expected the current test button")
                step == targets.size -> JSONObject().put("choice", "done").put("answer", "Selections verified")
                else -> JSONObject().put("choice", "tap_${button.getString("id")}")
            }.toString()
        }.use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "keyboard-live")
            withContext(Dispatchers.Main) {
                app.preferences.value = original.withProfile(profile).copy(pace = Pace.DELIBERATE)
                app.useRealtime = true
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                    val driver = withContext(Dispatchers.Main) {
                        access.clear()
                        val selected = access.driver.installedApps().single { it.packageName == browser }
                        access.startLiveWithPicker(selected, profile)
                        access.driver.forLive(selected)
                    }
                    suspend fun awaitMessage(message: String) = withTimeout(35_000) {
                        val state = access.state.first { it.message == message ||
                            it.phase in setOf(Phase.STOPPED, Phase.FAILED, Phase.PAUSED, Phase.REVIEW) }
                        assertEquals("Unexpected Live state: $state", message, state.message)
                        state
                    }
                    awaitMessage("Listening…")
                    withContext(Dispatchers.Main) {
                        // The native window can be ready before WebView publishes
                        // its controls to accessibility after an app switch.
                        val page = withTimeout(8_000) {
                            var snapshot = driver.observe()
                            while (snapshot == null || snapshot.elements.none { "Orchard" in it.labels } ||
                                snapshot.elements.none { "Meadow" in it.labels }
                            ) {
                                delay(100)
                                snapshot = driver.observe()
                            }
                            snapshot
                        }
                        assertEquals(browser, page.packageName)
                        if (!page.keyboardVisible) {
                            val field = page.elements.single { it.editable && !it.password &&
                                it.labels.any { label -> label.contains("Test field") || label.contains("Tap to open the keyboard") } }
                            val window = checkNotNull(driver.liveWindows?.current())
                            window.recycle()
                            val bounds = field.bounds
                            val tap = LiveOperation.Gesture((bounds.left + bounds.right) / 2, (bounds.top + bounds.bottom) / 2)
                            assertEquals(Execution.Applied, driver.performLiveGesture(page, window.info.bounds, tap))
                        }
                        withTimeout(8_000) {
                            while (driver.observe()?.keyboardVisible != true) delay(100)
                        }
                        if (access.state.value.phase == Phase.PAUSED) access.resume()
                    }
                    val remote = server.peers.single()
                    remote.userSpeech = "Choose Harbor, then choose Pear."
                    assertTrue(remote.send("""{"type":"input_audio_buffer.speech_started","item_id":"keyboard"}"""))
                    delay(180)
                    assertTrue(remote.send("""{"type":"input_audio_buffer.committed","item_id":"keyboard"}"""))
                    assertEquals(2, awaitMessage("Selections verified").steps.size)
                    Log.i("LiveKeyboardTest", "Verified steps and keyboard visibility: $turns")
                    // A change in keyboard geometry can require the same step to be planned again.
                    assertEquals(listOf(0, 1, 2), turns.map { it.first }.distinct())
                    assertTrue(turns.first().second)
                    if (!allowDismissal) assertTrue("Keyboard changed: $turns", turns.all { it.second })
                    assertTrue(remote.receivedImages.size >= 3)
                    withContext(Dispatchers.Main) {
                        val result = checkNotNull(driver.observe())
                        assertEquals(browser, result.packageName)
                        if (!allowDismissal) assertTrue(result.keyboardVisible)
                        assertTrue(result.elements.any { "Harbor · Pear" in it.labels })
                    }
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
}
