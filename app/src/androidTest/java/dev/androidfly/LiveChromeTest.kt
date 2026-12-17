package dev.androidfly

import android.os.Build
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in only. Stage a different page in a signed-out emulator Chrome. Visits the real website. */
@RunWith(AndroidJUnit4::class)
class LiveChromeTest {
    @Test fun openSpokenWebsiteInRealChrome() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveChrome") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val choices = CopyOnWriteArrayList<String>()
        LocalRealtimeServer { context ->
            if (context.optString("mode") == "choose_app") return@LocalRealtimeServer """{"choice":"use_screen"}"""
            val menu = context.getJSONObject("choices")
            val steps = context.getJSONArray("verified_steps").length()
            val action = when {
                steps == 0 && menu.has("open_website") && context.getString("goal") == "Open google.com." ->
                    JSONObject().put("choice", "open_website")
                steps == 1 && !menu.has("open_website") && context.optBoolean("requested_website_visible") ->
                    JSONObject().put("choice", "done").put("answer", "Website verified")
                else -> JSONObject().put("choice", "handoff").put("reason", "Unexpected website state")
            }
            choices += action.getString("choice")
            action.toString()
        }.use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "website-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.FAST)
                    app.useRealtime = true
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                    val driver = withContext(Dispatchers.Main) {
                        access.clear()
                        val chrome = access.driver.installedApps().single { it.packageName == "com.android.chrome" }
                        access.startLiveWithPicker(chrome, profile)
                        access.driver.forLive(chrome)
                    }
                    suspend fun awaitMessage(message: String) {
                        val got = withTimeoutOrNull(40_000) {
                            access.state.first { it.message == message || it.phase in
                                setOf(Phase.FAILED, Phase.ASKING, Phase.STOPPED, Phase.PAUSED, Phase.REVIEW) }
                        }
                        assertEquals("Live state: ${access.state.value.phase}, choices: $choices", message, got?.message)
                    }
                    awaitMessage("Listening…")
                    val remote = server.peers.single()
                    remote.userSpeech = "Open google.com."
                    assertTrue(remote.send("""{"type":"input_audio_buffer.speech_started","item_id":"website"}"""))
                    delay(180)
                    assertTrue(remote.send("""{"type":"input_audio_buffer.committed","item_id":"website"}"""))
                    awaitMessage("Website verified")
                    assertEquals(1, access.state.value.steps.size)
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())
                    withContext(Dispatchers.Main) {
                        val page = checkNotNull(driver.observe())
                        assertEquals("com.android.chrome", page.packageName)
                        assertTrue(page.browserHost in setOf("google.com", "www.google.com"))
                        assertTrue("Expected the Google document, not a browser error",
                            page.elements.any { e -> e.labels.any { it == "Google" } })
                    }
                    Log.i("LiveChromeTest", "Chrome address and Google page verified, choices=$choices")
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

    /** Stage the harmless local /keyboard page in emulator Chrome before starting this test. */
    @Test fun focusNativeAddressFieldInRealChrome() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveChromeFocus") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val turns = CopyOnWriteArrayList<AddressTurn>()
        val goal = "Focus the address bar."
        LocalRealtimeServer { context ->
            if (context.optString("mode") == "choose_app") return@LocalRealtimeServer """{"choice":"use_screen"}"""
            val controls = context.getJSONArray("controls")
            val address = (0 until controls.length()).map(controls::getJSONObject)
                .singleOrNull { it.optString("role") == "address_bar" }
            val steps = context.getJSONArray("verified_steps").length()
            val focused = address?.optBoolean("focused") == true
            val action = when {
                context.getString("goal") != goal || address == null ->
                    JSONObject().put("choice", "handoff").put("reason", "Address field not offered")
                address.getJSONArray("labels").length() != 0 ->
                    JSONObject().put("choice", "handoff").put("reason", "Address field labels must be private")
                steps == 0 && !focused &&
                    context.getJSONObject("choices").has("tap_${address.getString("id")}") ->
                    JSONObject().put("choice", "tap_${address.getString("id")}")
                steps == 1 && focused ->
                    JSONObject().put("choice", "done").put("answer", "Address focus verified")
                else -> JSONObject().put("choice", "handoff").put("reason", "Unexpected address field state")
            }
            turns += AddressTurn(steps, focused, action.getString("choice"))
            action.toString()
        }.use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "address-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.FAST)
                    app.useRealtime = true
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                    val driver = withContext(Dispatchers.Main) {
                        access.clear()
                        val chrome = access.driver.installedApps().single { it.packageName == "com.android.chrome" }
                        access.startLiveWithPicker(chrome, profile)
                        access.driver.forLive(chrome)
                    }
                    suspend fun awaitMessage(message: String) {
                        val got = withTimeoutOrNull(40_000) {
                            access.state.first { it.message == message || it.phase in
                                setOf(Phase.FAILED, Phase.ASKING, Phase.STOPPED, Phase.PAUSED, Phase.REVIEW) }
                        }
                        assertEquals("Live state: ${access.state.value.phase}, turns: $turns", message, got?.message)
                    }
                    awaitMessage("Listening…")
                    withContext(Dispatchers.Main) {
                        val page = checkNotNull(driver.observe())
                        assertEquals("com.android.chrome", page.packageName)
                        assertTrue("Stage the keyboard test page first", page.elements.any { "Harbor" in it.labels })
                        val address = page.elements.singleOrNull { it.id == page.browserAddressId }
                        assertNotNull("Native address field was not identified", address)
                        assertTrue(checkNotNull(address).editable)
                        assertFalse(address.focused)
                    }
                    val remote = server.peers.single()
                    remote.userSpeech = goal
                    assertTrue(remote.send("""{"type":"input_audio_buffer.speech_started","item_id":"address-focus"}"""))
                    delay(180)
                    assertTrue(remote.send("""{"type":"input_audio_buffer.committed","item_id":"address-focus"}"""))
                    awaitMessage("Address focus verified")
                    assertEquals(1, access.state.value.steps.size)
                    assertTrue(turns.any { it.steps == 0 && !it.focused && it.choice.startsWith("tap_") })
                    assertTrue(turns.any { it.steps == 1 && it.focused && it.choice == "done" })
                    assertEquals(1, server.requests.size)
                    assertSame(remote, server.peers.single())
                    withContext(Dispatchers.Main) {
                        val page = checkNotNull(driver.observe())
                        assertEquals("com.android.chrome", page.packageName)
                        val address = page.elements.singleOrNull { it.id == page.browserAddressId }
                        assertNotNull("Native address field was lost after focus", address)
                        assertTrue(checkNotNull(address).editable)
                        assertTrue(address.focused)
                    }
                    Log.i("LiveChromeTest", "Chrome native address focus verified")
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

    private data class AddressTurn(val steps: Int, val focused: Boolean, val choice: String)
}
