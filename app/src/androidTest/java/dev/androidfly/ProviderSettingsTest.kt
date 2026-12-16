package dev.androidfly

import android.content.Context
import android.os.Build
import android.view.Choreographer
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.engine.realtime.OfferFormat
import dev.androidfly.engine.realtime.OPENAI_CALLS
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.rtc.LocalRealtimeServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clearing focus prevents a pending IME show request. Wait for the keyboard to be
 * hidden and the viewport to stop changing across frames before scrolling to a button.
 */
internal fun AndroidComposeTestRule<*, MainActivity>.settleInputViewport() {
    val settled = AtomicBoolean(false)
    var callback: Choreographer.FrameCallback? = null
    var choreographer: Choreographer? = null
    runOnUiThread {
        val decor = activity.window.decorView
        activity.currentFocus?.clearFocus()
        val input = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        input.hideSoftInputFromWindow(decor.windowToken, 0)
        var previousHeight = -1
        var stableFrames = 0
        val frames = Choreographer.getInstance()
        val listener = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val insets = ViewCompat.getRootWindowInsets(decor)
                val ime = WindowInsetsCompat.Type.ime()
                val hidden = insets != null && !insets.isVisible(ime) && insets.getInsets(ime).bottom == 0
                val height = decor.height
                stableFrames = if (hidden && height > 0 && height == previousHeight) stableFrames + 1 else 0
                previousHeight = height
                if (stableFrames >= 2) settled.set(true) else frames.postFrameCallback(this)
            }
        }
        callback = listener
        choreographer = frames
        frames.postFrameCallback(listener)
    }
    try {
        waitUntil(5_000) { settled.get() }
    } finally {
        runOnUiThread { callback?.let { choreographer?.removeFrameCallback(it) } }
    }
}

/** Exercises the real composer and preferences. Network tests use an emulator-only HTTPS peer. */
@RunWith(AndroidJUnit4::class)
class ProviderSettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as FlyApp
    private lateinit var original: Preferences
    private var previousMode = false

    @Before fun setUp() {
        ui.runOnIdle {
            original = app.preferences.value
            previousMode = app.useRealtime
            app.preferences.value = Preferences()
            app.useRealtime = false
        }
    }

    @After fun restorePreferences() {
        ui.runOnIdle {
            app.configure(original)
            app.useRealtime = previousMode
        }
    }

    private fun activateAfterInput(label: String) {
        ui.settleInputViewport()
        val action = ui.onNodeWithText(label)
        ui.waitUntil(5_000) { action.performScrollTo().isDisplayed() }
        action.assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun assertRetiredOptionsAbsent() {
        // These old labels and messages appear here only to verify they are gone.
        listOf(
            "Client secret",
            "client secret",
            "Token server",
            "token server",
            "Server token (optional)",
            "Get a fresh client secret for each call from your own server.",
        ).forEach { text ->
            assertTrue(ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty())
        }
        ui.onNodeWithTag("Ephemeral client secret").assertDoesNotExist()
        ui.onNodeWithTag("Token server URL").assertDoesNotExist()
        ui.onNodeWithTag("Server token (optional)").assertDoesNotExist()
    }

    @Test fun freshOpenAiSetupDefaultsToApiKeyAndRetiredOptionsAreAbsent() {
        assumeTrue(!app.hasSavedKey)
        ui.onNodeWithText("Local").performClick()
        ui.onNodeWithText("OpenAI Realtime").performClick()
        ui.onNodeWithText("API key").assertIsSelected()
        ui.onNodeWithTag("OpenAI API key").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertFalse(app.preferences.value.openAi.useApiKey) }
        assertRetiredOptionsAbsent()
        ui.onNodeWithText("USB Mac").performScrollTo().performClick()
        ui.onNodeWithText("USB Mac").assertIsSelected()
        ui.onNodeWithText("Waiting for Mac…").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("OpenAI API key").assertDoesNotExist()
        assertRetiredOptionsAbsent()
        ui.onNodeWithText("API key").performScrollTo().performClick()
        ui.onNodeWithText("API key").assertIsSelected()
        ui.onNodeWithTag("OpenAI API key").performScrollTo().assertIsDisplayed()
        assertRetiredOptionsAbsent()
        ui.onNodeWithText("Custom WebRTC").performScrollTo().performClick()
        ui.onNodeWithTag("WebRTC endpoint").performScrollTo().assertIsDisplayed()
        assertRetiredOptionsAbsent()
    }

    @Test fun switchingProviderDraftPreservesCustomSettingsAndClearsCredentials() {
        ui.onNodeWithText("Local").performClick()
        ui.onNodeWithText("Custom WebRTC").performClick()
        ui.onNodeWithTag("WebRTC endpoint").performTextReplacement("https://fixture.invalid/session?model={model}")
        activateAfterInput("Multipart")
        ui.onNodeWithTag("Model").performTextReplacement("example-voice")
        ui.onNodeWithTag("Data channel label").performTextReplacement("fixture-events")
        ui.onNodeWithTag("Bearer token (optional)").performTextReplacement("test-credential")
        activateAfterInput("Use Custom WebRTC")
        ui.onNodeWithText("Custom").assertIsDisplayed()
        ui.runOnIdle {
            val saved = app.preferences.value
            assertEquals(Provider.CUSTOM, saved.selected)
            assertEquals("example-voice", saved.active.model)
            assertEquals("fixture-events", saved.active.dataChannel)
            assertEquals(OfferFormat.MULTIPART, saved.active.format)
            assertEquals("test-credential", saved.active.token)
            val disk = app.getSharedPreferences("controls", Context.MODE_PRIVATE).all.values.joinToString()
            assertFalse(disk.contains("fixture.invalid"))
            assertFalse(disk.contains("test-credential"))
        }

        ui.onNodeWithText("Custom").performClick()
        ui.onNodeWithText("Provider settings").performClick()
        ui.onNodeWithText("OpenAI Realtime").performScrollTo().performClick()
        assertRetiredOptionsAbsent()
        ui.onNodeWithText("Custom WebRTC").performScrollTo().performClick()
        ui.onNodeWithTag("WebRTC endpoint").assertTextContains("https://fixture.invalid/session?model={model}")
        ui.onNodeWithTag("Bearer token (optional)").assertTextContains("•".repeat("test-credential".length))
        ui.onNodeWithText("Clear temporary credentials").performScrollTo().performClick()
        ui.onNodeWithText("Local").assertIsDisplayed()
        ui.runOnIdle {
            val saved = app.preferences.value
            assertTrue(saved.openAi.token.isEmpty())
            assertTrue(saved.custom.token.isEmpty())
            assertTrue(saved.custom.endpoint.isEmpty())
            assertEquals("example-voice", saved.active.model)
            assertFalse(app.useRealtime)
        }
    }

    @Test fun usbPairingRequiresVisibleOpenAiSetupAndDoesNotPersistCredentials() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        LocalRealtimeServer().use { server ->
            val bearer = "b".repeat(64)
            val code = "af1_${server.port}_${server.pin}_$bearer"
            fun pair(): Boolean {
                val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                    "am broadcast --user current -a dev.androidfly.PAIR_USB -p dev.androidfly --es code $code",
                )
                return android.os.ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use {
                    it.readText().contains("result=42")
                }
            }
            ui.onNodeWithText("Local").performClick()
            ui.onNodeWithText("OpenAI Realtime").performClick()
            ui.onNodeWithText("USB Mac").assertIsDisplayed()
            assertFalse(pair())
            ui.onNodeWithText("USB Mac").performClick()
            ui.onNodeWithText("Waiting for Mac…").assertIsDisplayed()
            assertTrue(pair())
            ui.onNodeWithText("Pairing code received").assertIsDisplayed()
            ui.onNodeWithText("API key").performClick()
            assertFalse(pair())
            ui.onNodeWithText("USB Mac").performClick()
            ui.onNodeWithText("Waiting for Mac…").assertIsDisplayed()
            assertTrue(pair())
            activateAfterInput("Test connection")
            ui.waitUntil(30_000) { ui.onAllNodesWithText("WebRTC test passed").fetchSemanticsNodes().isNotEmpty() }
            val request = server.requests.single()
            assertEquals("/call?model=gpt-realtime-2.1", request.path)
            assertEquals("Bearer $bearer", request.getHeader("Authorization"))
            assertEquals(listOf("session.update"), server.peers.single().received)
            activateAfterInput("Use OpenAI Realtime")
            ui.onNodeWithText("OpenAI").assertIsDisplayed()
            assertFalse(pair())
            ui.runOnIdle {
                val prefs = app.preferences.value
                assertTrue(prefs.openAi.useUsb)
                assertEquals(code, prefs.openAi.token)
                assertTrue(prefs.withoutCredentials().openAi.token.isEmpty())
                val saved = app.getSharedPreferences("controls", Context.MODE_PRIVATE)
                assertTrue(saved.getBoolean("openAiUsb", false))
                assertFalse(saved.all.toString().contains(bearer))
            }
        }
    }

    @Test fun clearingCredentialsPreservesPlainUrlsAndModelsButRemovesQueryUrls() {
        val plainEndpoint = "https://fixture.invalid/rtc"
        ui.runOnIdle {
            val initial = Preferences()
            app.configure(initial.copy(
                openAi = initial.openAi.copy(model = "keep-openai-model"),
                custom = initial.custom.copy(endpoint = plainEndpoint, model = "test-model", token = "volatile-token"),
                selected = Provider.CUSTOM,
            ))
            app.useRealtime = true
        }
        ui.onNodeWithText("Custom").performClick()
        ui.onNodeWithText("Provider settings").performClick()
        ui.onNodeWithText("Clear temporary credentials").performScrollTo().performClick()
        ui.onNodeWithText("Local").assertIsDisplayed()
        ui.runOnIdle {
            val saved = app.preferences.value
            assertEquals("keep-openai-model", saved.openAi.model)
            assertEquals(plainEndpoint, saved.custom.endpoint)
            assertEquals("test-model", saved.custom.model)
            assertTrue(saved.custom.token.isEmpty())
            assertEquals(plainEndpoint, app.getSharedPreferences("controls", Context.MODE_PRIVATE).getString("endpoint", null))
            assertFalse(app.getSharedPreferences("controls", Context.MODE_PRIVATE).all.toString().contains("volatile"))
            app.configure(saved.copy(custom = saved.custom.copy(endpoint = "$plainEndpoint?key=volatile")))
            app.useRealtime = true
        }
        ui.onNodeWithText("Custom").performClick()
        ui.onNodeWithText("Provider settings").performClick()
        ui.onNodeWithText("Clear temporary credentials").performScrollTo().performClick()
        ui.onNodeWithText("Local").assertIsDisplayed()
        ui.runOnIdle {
            val saved = app.preferences.value
            assertEquals("", saved.custom.endpoint)
            assertEquals("test-model", saved.custom.model)
            assertEquals("keep-openai-model", saved.openAi.model)
            assertFalse(app.getSharedPreferences("controls", Context.MODE_PRIVATE).all.toString().contains("volatile"))
        }
    }

    @Test fun rejectsApiKeysInOtherFieldsAndInsecureCustomEndpointsBeforeConnecting() {
        LocalRealtimeServer().use { server ->
            val apiKeyError = "Choose OpenAI Realtime to use an API key or a paired Mac."
            val endpointError = "Enter a valid HTTPS endpoint without credentials or a fragment."
            ui.onNodeWithText("Local").performSemanticsAction(SemanticsActions.OnClick)
            ui.onNodeWithText("Custom WebRTC").performSemanticsAction(SemanticsActions.OnClick)
            ui.onNodeWithTag("WebRTC endpoint").performTextReplacement(OPENAI_CALLS)
            ui.onNodeWithTag("Model").performTextReplacement("test-voice")
            for (credential in listOf("sk-fixture", "ek_fixture")) {
                ui.onNodeWithTag("Bearer token (optional)").performTextReplacement(credential)
                ui.onNodeWithTag("Bearer token (optional)").assertTextContains("•".repeat(credential.length))
                assertTrue(ui.onAllNodesWithText(apiKeyError).fetchSemanticsNodes().isEmpty())
                // Saving validates locally and makes no network request.
                activateAfterInput("Use Custom WebRTC")
                ui.onNodeWithText(apiKeyError).performScrollTo().assertIsDisplayed()
            }
            assertRetiredOptionsAbsent()
            val insecureEndpoint = server.endpoint.substringBefore('?').replaceFirst("https://", "http://")
            ui.onNodeWithTag("WebRTC endpoint").performTextReplacement(insecureEndpoint)
            ui.onNodeWithTag("WebRTC endpoint").assertTextContains(insecureEndpoint)
            ui.onNodeWithTag("Model").performTextReplacement("test-voice")
            ui.onNodeWithTag("Model").assertTextContains("test-voice")
            assertTrue(ui.onAllNodesWithText(endpointError).fetchSemanticsNodes().isEmpty())
            activateAfterInput("Test connection")
            ui.onNodeWithText(endpointError).performScrollTo().assertIsDisplayed()
            ui.onNodeWithTag("Model").performTextReplacement("test-voice-2")
            assertTrue(ui.onAllNodesWithText(endpointError).fetchSemanticsNodes().isEmpty())
            activateAfterInput("Use Custom WebRTC")
            ui.onNodeWithText(endpointError).performScrollTo().assertIsDisplayed()
            assertTrue(server.requests.isEmpty())
            assertTrue(server.peers.isEmpty())
            assertTrue(ui.onAllNodesWithText("Cancel connection test").fetchSemanticsNodes().isEmpty())
            ui.runOnIdle {
                assertEquals(Preferences(), app.preferences.value)
                assertFalse(app.useRealtime)
            }
        }
    }

    @Test fun realHttpsProbeAndVoiceDraftStayOnTheChosenEndpoint() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        LocalRealtimeServer().use { server ->
            ui.onNodeWithText("Local").performClick()
            ui.onNodeWithText("Custom WebRTC").performClick()
            ui.onNodeWithTag("WebRTC endpoint").performTextReplacement(server.endpoint)
            ui.onNodeWithTag("Model").performTextReplacement("example-voice")
            ui.onNodeWithTag("Data channel label").performTextReplacement("fixture-events")
            ui.onNodeWithTag("Bearer token (optional)").performTextReplacement("test-credential")
            activateAfterInput("Test connection")
            ui.waitUntil(30_000) { ui.onAllNodesWithText("WebRTC test passed").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf("session.update"), server.peers.single().received)
            val probe = server.requests.single()
            assertEquals("/rtc?model=example-voice", probe.path)
            assertEquals("Bearer test-credential", probe.getHeader("Authorization"))
            assertEquals("application/sdp", probe.getHeader("Content-Type"))
            assertTrue(probe.body.clone().readUtf8().contains("m=application "))
            ui.onNodeWithText("Use Custom WebRTC").performScrollTo().performClick()
            ui.onNodeWithContentDescription("Speak").performClick()
            ui.onNodeWithText("Speak over WebRTC").assertIsDisplayed()
            ui.onNodeWithText("Continue").performClick()
            ui.waitUntil(30_000) { ui.onAllNodesWithText("Finish").fetchSemanticsNodes().isNotEmpty() }
            val peer = server.peers.last()
            assertEquals("fixture-events", peer.label)
            runBlocking {
                withTimeout(8_000) { while (peer.receivedAudioBytes() == 0L) delay(100) }
            }
            ui.onNodeWithText("Finish").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("Open Clock").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("instruction").assertTextEquals("Open Clock")
            // No action or screen request can occur before an explicit Run.
            ui.onNodeWithTag("instruction").performTextReplacement("Open Settings")
            ui.onNodeWithTag("instruction").assertTextEquals("Open Settings")
            assertEquals(listOf("session.update", "input_audio_buffer.clear", "input_audio_buffer.commit",
                "response.create"), peer.received)
            ui.onNodeWithText("Custom").performClick()
            ui.onNodeWithText("Local commands").performClick()
            ui.onNodeWithText("Local").assertIsDisplayed()
            assertEquals(2, server.requests.size)
        }
    }
}
