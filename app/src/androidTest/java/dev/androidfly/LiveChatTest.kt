package dev.androidfly

import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.driver.AndroidDriver
import dev.androidfly.engine.Action
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Screen
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.live.availableLiveApps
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The opt-in emulator test uses a network-free chat fixture and the real Live UI,
 * Android accessibility and WebRTC. Provider decisions and speech are scripted.
 */
@RunWith(AndroidJUnit4::class)
class LiveChatTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun voiceConfirmationSendsOneComposedGreeting() = runBlocking<Unit> {
        exerciseConfirmation(approve = true)
    }

    @Test fun voiceDeclineLeavesTheDraftUnsent() = runBlocking<Unit> {
        exerciseConfirmation(approve = false)
    }

    @Test fun changedDraftInvalidatesVoiceApproval() = runBlocking<Unit> {
        exerciseConfirmation(approve = true, changeDraft = true)
    }

    private suspend fun exerciseConfirmation(approve: Boolean, changeDraft: Boolean = false) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveChat") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 &&
            (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val planner = ChatPlanner(approve)
        LocalRealtimeServer(planner::plan).use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "chat-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.FAST)
                    app.useRealtime = true
                }
                val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                withContext(Dispatchers.Main) {
                    app.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(CHAT, "$CHAT.Chat").putExtra("reset", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                }
                withTimeout(15_000) {
                    while (!withContext(Dispatchers.Main) {
                            access.driver.observe()?.let { screen ->
                                screen.packageName == CHAT && screen.elements.any { "River" in it.labels }
                            } == true
                        }) delay(100)
                }

                ActivityScenario.launch(MainActivity::class.java).use {
                    val driver = withContext(Dispatchers.Main) {
                        access.clear()
                        val fixture = availableLiveApps(access.driver.installedApps())
                            .single { it.packageName == CHAT }
                        planner.appName = fixture.name
                        access.driver.forLive(fixture)
                    }
                    ui.onNodeWithText("Live control").performScrollTo().performClick()
                    ui.onNodeWithTag("live-spoken-feedback").performScrollTo().performClick()
                    ui.onNodeWithTag("start-live").performScrollTo().performClick()
                    val remote = withTimeout(25_000) {
                        while (server.peers.isEmpty()) delay(50)
                        server.peers.single()
                    }
                    awaitState(access, planner) { it.message == "Listening…" }
                    assertEquals("chat-live", remote.label)
                    remote.turn("greeting", GOAL)

                    val review = awaitState(access, planner) { it.phase == Phase.REVIEW }
                    val reviewText = checkNotNull(review.review)
                    assertTrue("The review must identify the recipient: $reviewText", reviewText.contains(RECIPIENT))
                    assertTrue("The review must show the draft: $reviewText", reviewText.contains(DRAFT))
                    val unsent = screen(driver)
                    assertEquals(CHAT, unsent.packageName)
                    assertTrue("The draft was not entered with Android accessibility",
                        unsent.elements.any { it.editable && it.value == DRAFT })
                    assertTrue("The fixture sent before confirmation",
                        unsent.elements.any { "Sent count 0" in it.labels })
                    assertTrue(planner.records.any { it.choice.startsWith("draft_e") })
                    assertTrue(planner.records.any { it.choice.startsWith("tap_e") && it.label == "Send" })
                    delay(Pace.FAST.previewMs + 500)
                    assertEquals("The pending message changed without a decision", review, access.state.value)
                    assertTrue(screen(driver).elements.any { "Sent count 0" in it.labels })

                    if (changeDraft) {
                        val current = screen(driver)
                        val field = current.elements.single { it.editable }
                        val changed = withContext(Dispatchers.Main) {
                            driver.perform(current, Action.Type(field, CHANGED_DRAFT))
                        }
                        assertEquals(Execution.Applied, changed)
                        withTimeout(5_000) {
                            while (screen(driver).elements.none { it.editable && it.value == CHANGED_DRAFT }) delay(60)
                        }
                    }

                    remote.turn("confirmation", if (approve) "Yes, send it" else "No, do not send it")
                    withTimeout(25_000) {
                        while (planner.confirmations.isEmpty()) delay(50)
                    }
                    val confirmation = planner.confirmations.single()
                    assertEquals(if (approve) "Yes, send it" else "No, do not send it", confirmation.reply)
                    assertTrue("The classifier wasn't told this is a send", confirmation.sending)
                    assertEquals(if (approve) "APPROVE" else "DECLINE", confirmation.result)
                    if (approve && !changeDraft) {
                        withTimeout(45_000) {
                            while (withContext(Dispatchers.Main) {
                                    driver.observe()?.elements?.none { "Sent count 1" in it.labels } != false
                                }) {
                                assertTrue("Live failed after confirmation: ${access.state.value}",
                                    access.state.value.phase !in setOf(Phase.FAILED, Phase.STOPPED))
                                delay(100)
                            }
                        }
                        val sent = screen(driver)
                        assertTrue("The sent fixture message did not match the draft",
                            sent.elements.any { "Last sent $DRAFT" in it.labels })
                        assertTrue("The draft was not cleared after sending",
                            sent.elements.any { it.editable && it.value.isNullOrEmpty() })
                        delay(Pace.FAST.previewMs + 1_500)
                        assertTrue("The same message was sent more than once",
                            screen(driver).elements.any { "Sent count 1" in it.labels })
                        assertEquals(FlyService.Input.TAP, withContext(Dispatchers.Main) { access.lastLiveInput })
                    } else {
                        delay(Pace.FAST.previewMs + 1_500)
                        val declined = screen(driver)
                        assertTrue("Declining sent the message", declined.elements.any { "Sent count 0" in it.labels })
                        assertTrue("Declining unexpectedly removed the draft",
                            declined.elements.any { it.editable && it.value == if (changeDraft) CHANGED_DRAFT else DRAFT })
                    }
                    assertSame(remote, server.peers.single())
                    assertEquals(1, server.requests.size)
                    withContext(Dispatchers.Main) { access.stop() }
                    withTimeout(10_000) { access.state.first { it.phase == Phase.STOPPED } }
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

    private suspend fun screen(driver: AndroidDriver): Screen = withContext(Dispatchers.Main) {
        checkNotNull(driver.observe()) { "The chat fixture was not visible" }
    }

    private suspend fun awaitState(
        access: FlyService, planner: ChatPlanner, expected: (TaskState) -> Boolean,
    ): TaskState {
        val result = withTimeoutOrNull(60_000) {
            access.state.first {
                expected(it) || it.phase in setOf(Phase.FAILED, Phase.STOPPED, Phase.ASKING) ||
                    (it.phase == Phase.REVIEW && !expected(it))
            }
        }
        val current = result ?: access.state.value
        if (result == null || !expected(result)) {
            val fixture = withContext(Dispatchers.Main) {
                access.driver.observe()?.takeIf { it.packageName == CHAT }
            }
            fail("Unexpected Live state $current, proposals ${planner.records}, choices ${planner.lastMenu}, fixture $fixture")
        }
        return current
    }

    private suspend fun Loopback.turn(id: String, text: String) {
        userSpeech = text
        assertTrue(send("""{"type":"input_audio_buffer.speech_started","item_id":"$id"}"""))
        delay(180)
        assertTrue(send("""{"type":"input_audio_buffer.committed","item_id":"$id"}"""))
    }

    private data class Proposal(val choice: String, val label: String, val steps: Int)
    private data class Confirmation(val reply: String, val sending: Boolean, val result: String)

    private class ChatPlanner(private val approve: Boolean) {
        @Volatile var appName = ""
        @Volatile var lastMenu = ""
        val records = CopyOnWriteArrayList<Proposal>()
        val confirmations = CopyOnWriteArrayList<Confirmation>()

        fun plan(context: JSONObject): String {
            if (context.optString("mode") == "review_reply") {
                val result = if (approve) "APPROVE" else "DECLINE"
                confirmations += Confirmation(context.optString("reply"), context.optBoolean("sending"), result)
                return result
            }
            val choices = context.getJSONObject("choices")
            val steps = context.getJSONArray("verified_steps").length()
            if (context.optString("mode") == "choose_app") {
                val choice = choices.keys().asSequence().firstOrNull {
                    it.startsWith("app_") && choices.optString(it) == appName
                }
                val action = if (choice == null) {
                    JSONObject().put("choice", "ask").put("question", "Which chat app?")
                } else JSONObject().put("choice", choice)
                records += Proposal(action.getString("choice"), appName, steps)
                return action.toString()
            }

            val controls = context.getJSONArray("controls")
            lastMenu = choices.keys().asSequence().joinToString() + " obscured=" + context.optBoolean("some_controls_obscured")
            fun control(label: String) = (0 until controls.length()).map(controls::getJSONObject)
                .singleOrNull { item ->
                    val labels = item.getJSONArray("labels")
                    (0 until labels.length()).any { labels.getString(it) == label }
                }
            fun tap(label: String): JSONObject? {
                val target = control(label) ?: return null
                val choice = "tap_${target.getString("id")}"
                return if (choices.has(choice)) JSONObject().put("choice", choice) else null
            }
            val draft = choices.keys().asSequence().singleOrNull { it.startsWith("draft_e") }
            val sendProposed = records.any { it.label == "Send" && it.choice.startsWith("tap_e") }
            val (action, label) = when {
                sendProposed -> JSONObject().put("choice", "done").put("answer", "Message sent") to "done"
                context.optBoolean("draft_ready") -> (tap("Send") ?: handoff()) to "Send"
                draft != null -> JSONObject().put("choice", draft).put("text", DRAFT)
                    .put("recipient", RECIPIENT) to "draft"
                else -> (tap("River") ?: handoff()) to "River"
            }
            records += Proposal(action.getString("choice"), label, steps)
            return action.toString()
        }

        private fun handoff() = JSONObject().put("choice", "handoff").put("reason", "Fixture control unavailable.")
    }

    private companion object {
        const val CHAT = "dev.androidfly.chatfixture"
        const val RECIPIENT = "River"
        const val GOAL = "Send River a friendly afternoon greeting in Test Chat."
        const val DRAFT = "Good afternoon! Wishing you a lovely day."
        const val CHANGED_DRAFT = "This draft changed."
    }
}
