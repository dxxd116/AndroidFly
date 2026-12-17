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
import dev.androidfly.driver.LiveEditor
import dev.androidfly.engine.LiveReview
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A muted emulator, a local chat fixture and a local WebRTC peer. The fixture hides
 * its descendants from accessibility. Model choices and speech are scripted.
 */
@RunWith(AndroidJUnit4::class)
class VisualLiveChatTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun voiceApprovalSendsOneVisualChatDraft() = runBlocking<Unit> {
        exercise(list = false, approve = true, revise = false)
    }

    @Test fun voiceRefusalKeepsVisualChatDraftUnsent() = runBlocking<Unit> {
        exercise(list = false, approve = false, revise = false)
    }

    @Test fun voiceRevisionIsReviewedAndSentOnce() = runBlocking<Unit> {
        exercise(list = false, approve = true, revise = true)
    }

    @Test fun voiceRefusalKeepsRevisedDraftUnsent() = runBlocking<Unit> {
        exercise(list = false, approve = false, revise = true)
    }

    @Test fun voiceOpensThirdVisibleConversationThenDeclinesGreeting() = runBlocking<Unit> {
        exercise(list = true, approve = false, revise = false)
    }

    @Test fun missedEditorTapKeepsGreetingAndUsesNewScreenBeforeReview() = runBlocking<Unit> {
        exercise(list = false, approve = false, revise = false, missEditor = true)
    }

    private suspend fun exercise(list: Boolean, approve: Boolean, revise: Boolean, missEditor: Boolean = false) {
        val arguments = InstrumentationRegistry.getArguments()
        val enabled = arguments.getString("liveVisualChat") == "true" ||
            list && arguments.getString("liveVisualList") == "true"
        assumeTrue(enabled && arguments.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 &&
            (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val planner = ScriptedPlanner(list, approve, revise, missEditor)
        LocalRealtimeServer(planner::plan).use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "visual-live")
            try {
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.FAST)
                    app.useRealtime = true
                }
                val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                withContext(Dispatchers.Main) {
                    app.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(CHAT, CHAT + ".Chat")
                        .putExtra("visualChat", true)
                        .putExtra("visualList", list)
                        .putExtra("reset", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                }
                withTimeout(15_000) {
                    while (!withContext(Dispatchers.Main) { access.driver.observe()?.packageName == CHAT }) delay(100)
                }

                ActivityScenario.launch(MainActivity::class.java).use {
                    withContext(Dispatchers.Main) {
                        access.clear()
                        planner.appName = availableLiveApps(access.driver.installedApps())
                            .single { it.packageName == CHAT }.name
                    }
                    ui.onNodeWithText("Live control").performScrollTo().performClick()
                    ui.onNodeWithTag("live-spoken-feedback").performScrollTo().performClick()
                    ui.onNodeWithTag("start-live").performScrollTo().performClick()
                    val remote = withTimeout(25_000) {
                        while (server.peers.isEmpty()) delay(50)
                        server.peers.single()
                    }
                    planner.peer = remote
                    awaitState(access, planner) { it.message == "Listening…" }
                    assertEquals("visual-live", remote.label)

                    if (list) {
                        remote.turn("open-list", OPEN_GOAL)
                        awaitState(access, planner) { it.message == LIST_OPENED }
                        assertEquals("The first request should choose one app", 1, planner.appChoices.size)
                        assertTrue("The first request selected an unrelated app", planner.appChoices.single())
                        remote.turn("third-conversation", THIRD_GOAL)
                        val opened = awaitNavigation(access, planner, remote) { it.message == THIRD_OPENED }
                        assertEquals("The third conversation should require one verified action", 1, opened.steps.size)
                        val ordinalTaps = planner.screens.filter { it.stage == Stage.ORDINAL && it.choice == "tap_at" }
                        val blankTaps = ordinalTaps.filter { it.x == BLANK_X && it.y == BLANK_Y }
                        assertTrue("The harmless initial tap was not proposed", blankTaps.isNotEmpty())
                        val thirdTaps = ordinalTaps.filter { it.x == THIRD_X && it.y == THIRD_Y }
                        assertTrue("The third conversation was not selected", thirdTaps.isNotEmpty())
                        assertTrue("An unexpected location was selected", ordinalTaps.all {
                            it.x == BLANK_X && it.y == BLANK_Y || it.x == THIRD_X && it.y == THIRD_Y
                        })
                        val retry = thirdTaps.first()
                        assertTrue("The retry lacked a fresh image, real tree or controls",
                            retry.image && retry.tree && retry.controls && !retry.synthetic)
                        assertTrue("The retry lost the original instruction", retry.goalPreserved)
                        assertEquals("A failed tap was counted as a completed step", 0, retry.steps)
                        assertTrue("The model did not receive the no-change feedback",
                            retry.tapFeedback.contains(TapFeedback(BLANK_X, BLANK_Y, "no_visible_change")))
                        assertTrue("The retry did not include a subsequent image",
                            retry.imageOrdinal > blankTaps.first().imageOrdinal)

                        val blankReview = planner.navigationReviews.lastOrNull { index ->
                            planner.screens[index].let {
                                it.stage == Stage.ORDINAL && it.x == BLANK_X && it.y == BLANK_Y
                            }
                        }
                        val thirdReview = planner.navigationReviews.firstOrNull { index ->
                            planner.screens[index].let {
                                it.stage == Stage.ORDINAL && it.x == THIRD_X && it.y == THIRD_Y
                            }
                        }
                        assertNotNull("The initial location had no navigation review", blankReview)
                        assertNotNull("The second location had no dedicated navigation review", thirdReview)
                        assertTrue("The corrected location was reviewed before the no-effect tap",
                            requireNotNull(blankReview) < requireNotNull(thirdReview))
                        assertEquals("The follow-up requested another app", 1, planner.appChoices.size)
                    }

                    remote.turn("greeting", CHAT_GOAL)
                    val firstReview = awaitNavigation(access, planner, remote) {
                        it.phase == Phase.REVIEW && it.review.orEmpty().contains(DRAFT)
                    }
                    assertTrue("The review must identify the visible recipient",
                        firstReview.review.orEmpty().contains(RECIPIENT))
                    assertEquals("The message was sent before confirmation",
                        0, firstReview.steps.count { it == SENT_STEP })
                    assertTrue("The expected draft was not in the focused fixture editor",
                        readActiveEditor(access, DRAFT) == DRAFT)
                    assertTrue("The model did not choose the editor location", planner.screens.any {
                        it.stage == Stage.MESSAGE && it.choice == "tap_at" && it.x == EDITOR_X && it.y == EDITOR_Y
                    })
                    if (missEditor) {
                        val refocus = planner.screens.first { it.choice == "tap_at" && it.x == EDITOR_X }
                        assertEquals(Stage.MESSAGE, refocus.stage)
                        assertEquals(0, refocus.steps)
                        assertEquals(listOf(TapFeedback(BLANK_X, BLANK_Y, "no_visible_change")), refocus.tapFeedback)
                        assertTrue("The new frame must expose the privacy mask, without inventing a tree node",
                            refocus.editorMasked && !refocus.synthetic && refocus.image && refocus.tree)
                        assertTrue("The two image taps must have distinct approvals",
                            planner.navigationReviews.distinct().size >= 2)
                        assertTrue("A successful focus must retire the missed point",
                            planner.screens.filter { it.choice == "draft_focused" }.all { it.tapFeedback.isEmpty() })
                    }
                    val firstDraftIndex = planner.screens.indexOfLast {
                        it.stage == Stage.MESSAGE && it.choice == "draft_focused" && !it.revised
                    }
                    val firstReviewIndex = planner.screens.indexOfLast { it.choice == "review_send" }
                    assertTrue("The model did not draft before requesting review", firstDraftIndex >= 0 &&
                        firstReviewIndex > firstDraftIndex)
                    val firstReviewRequest = planner.screens[firstReviewIndex]
                    assertTrue("Send review was not offered on a fresh draft-ready observation",
                        firstReviewRequest.draftReady && firstReviewRequest.reviewSendOffered &&
                            firstReviewRequest.image && firstReviewRequest.tree && firstReviewRequest.controls &&
                            firstReviewRequest.imageOrdinal > planner.screens[firstDraftIndex].imageOrdinal)
                    assertNull("Review must not include an x coordinate", firstReviewRequest.x)
                    assertNull("Review must not include a y coordinate", firstReviewRequest.y)
                    assertEquals("Review must contain only its choice", 1, firstReviewRequest.argumentCount)
                    assertTrue("Send review was offered before a verified draft", planner.screens.all {
                        it.draftReady || !it.reviewSendOffered
                    })
                    assertTrue("The retired coordinate-based Send option was offered", planner.screens.none {
                        it.legacySendOffered
                    })
                    assertEquals("A follow-up requested another app", 1, planner.appChoices.size)

                    val expectedDraft = if (revise) {
                        remote.turn("revision", CHANGE_REQUEST)
                        withTimeout(25_000) {
                            while (planner.replies.none { it.sending && it.result == "CHANGE" }) delay(50)
                        }
                        val revisedReview = awaitNavigation(access, planner, remote) {
                            it.phase == Phase.REVIEW && it.review.orEmpty().contains(REVISED_DRAFT)
                        }
                        assertTrue("The revised review lost the recipient",
                            revisedReview.review.orEmpty().contains(RECIPIENT))
                        assertFalse("The revised review still shows the old draft",
                            revisedReview.review.orEmpty().contains(DRAFT))
                        assertTrue("The focused editor did not contain the replacement",
                            readActiveEditor(access, REVISED_DRAFT) == REVISED_DRAFT)
                        val revisedRequest = planner.screens.lastOrNull {
                            it.choice == "draft_focused" && it.revised
                        }
                        assertNotNull("The replacement was not proposed", revisedRequest)
                        assertTrue("The replacement lost the original task or reply",
                            requireNotNull(revisedRequest).originalTask && revisedRequest.changedReply)
                        val revisedDraftIndex = planner.screens.indexOfLast {
                            it.choice == "draft_focused" && it.revised
                        }
                        val revisedReviewIndex = planner.screens.indexOfLast { it.choice == "review_send" }
                        assertTrue("The replacement was not independently reviewed after readback",
                            revisedDraftIndex >= 0 && revisedReviewIndex > revisedDraftIndex)
                        val revisedReviewRequest = planner.screens[revisedReviewIndex]
                        assertTrue("The replacement review lacked a fresh draft-ready observation",
                            revisedReviewRequest.draftReady && revisedReviewRequest.reviewSendOffered &&
                                revisedReviewRequest.image && revisedReviewRequest.tree && revisedReviewRequest.controls &&
                                revisedReviewRequest.imageOrdinal > planner.screens[revisedDraftIndex].imageOrdinal)
                        assertNull("Replacement review must not include an x coordinate", revisedReviewRequest.x)
                        assertNull("Replacement review must not include a y coordinate", revisedReviewRequest.y)
                        assertEquals("Replacement review must contain only its choice", 1,
                            revisedReviewRequest.argumentCount)
                        assertEquals(0, revisedReview.steps.count { it == SENT_STEP })
                        withContext(Dispatchers.Main) { access.approve(firstReview) }
                        delay(Pace.FAST.previewMs + 1_000)
                        assertEquals("An old approval changed the revised review", Phase.REVIEW, access.state.value.phase)
                        assertEquals("An old approval sent the message", 0,
                            access.state.value.steps.count { it == SENT_STEP })
                        assertTrue("An old approval changed the replacement",
                            readActiveEditor(access, REVISED_DRAFT) == REVISED_DRAFT)
                        REVISED_DRAFT
                    } else DRAFT

                    val priorReplies = planner.replies.count { it.sending }
                    remote.turn("confirmation", if (approve) "Yes, send it" else "No, do not send it")
                    withTimeout(25_000) {
                        while (planner.replies.count { it.sending } <= priorReplies) delay(50)
                    }
                    val confirmation = planner.replies.last { it.sending }
                    assertEquals(if (approve) "APPROVE" else "DECLINE", confirmation.result)
                    if (approve) {
                        val completed = awaitState(access, planner) { it.steps.contains(SENT_STEP) }
                        assertEquals("The send was verified more than once", 1,
                            completed.steps.count { it == SENT_STEP })
                        withTimeout(10_000) {
                            while (readActiveEditor(access, expectedDraft) != "") delay(100)
                        }
                    } else {
                        awaitState(access, planner) {
                            it.phase == Phase.RUNNING && it.message == "Message left unsent"
                        }
                        assertTrue("The declined draft changed", readActiveEditor(access, expectedDraft) == expectedDraft)
                        assertEquals(0, access.state.value.steps.count { it == SENT_STEP })
                    }
                    delay(Pace.FAST.previewMs + 2_000)
                    assertEquals(if (approve) 1 else 0, access.state.value.steps.count { it == SENT_STEP })
                    assertEquals("An extra app selection was requested", 1, planner.appChoices.size)
                    assertTrue("No screen decision was received", planner.screens.isNotEmpty())
                    assertTrue("Every screen request must include its image, tree and controls: " + planner.screens,
                        planner.screens.all { it.image && it.tree && it.controls && !it.synthetic })
                    assertTrue("Send review was offered without a verified draft", planner.screens.all {
                        it.draftReady || !it.reviewSendOffered
                    })
                    assertTrue("The retired coordinate-based Send option was offered", planner.screens.none {
                        it.legacySendOffered
                    })
                    assertEquals("The peer did not receive one image for every screen decision",
                        planner.screens.size, remote.receivedImages.size)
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

    /** Approve coordinate navigation reviews, but leave message-send review for the test. */
    private suspend fun awaitNavigation(
        access: FlyService, planner: ScriptedPlanner, remote: Loopback, expected: (TaskState) -> Boolean,
    ): TaskState = withTimeout(90_000) {
        var lastReviewedProposal = -1
        while (true) {
            val state = access.state.value
            if (expected(state)) return@withTimeout state
            if (state.phase in setOf(Phase.FAILED, Phase.STOPPED, Phase.ASKING)) {
                fail("Unexpected navigation state phase=" + state.phase + ", steps=" + state.steps.size +
                    ", proposals=" + planner.screens)
            }
            if (state.phase == Phase.REVIEW && state.liveReview == LiveReview.NAVIGATION) {
                val proposal = planner.screens.indexOfLast { it.choice == "tap_at" }
                assertTrue("A navigation review has no corresponding proposal", proposal >= 0)
                if (proposal != lastReviewedProposal) {
                    lastReviewedProposal = proposal
                    planner.navigationReviews += proposal
                    remote.turn("navigation-$proposal", "Yes, go ahead")
                }
            }
            delay(100)
        }
        error("Unreachable")
    }

    private suspend fun readActiveEditor(access: FlyService, expected: String): String? =
        withContext(Dispatchers.Main) {
            val screen = access.driver.observe()
            if (screen?.packageName != CHAT || !screen.keyboardVisible ||
                access.inputMethod?.currentInputStarted != true
            ) return@withContext null
            LiveEditor(access).read(CHAT, expected)
        }

    private suspend fun awaitState(
        access: FlyService, planner: ScriptedPlanner, expected: (TaskState) -> Boolean,
    ): TaskState {
        val result = withTimeoutOrNull(90_000) {
            access.state.first {
                expected(it) || it.phase in setOf(Phase.FAILED, Phase.STOPPED, Phase.ASKING)
            }
        }
        val current = result ?: access.state.value
        if (result == null || !expected(result)) {
            val (lastInput, recovery) = withContext(Dispatchers.Main) {
                access.lastLiveInput to access.lastRecovery
            }
            fail("Unexpected Live state phase=" + current.phase + ", steps=" + current.steps.size +
                ", review=" + (current.review != null) + ", lastInput=" + lastInput +
                ", recovery=" + recovery + ", proposals=" + planner.screens)
        }
        return current
    }

    private suspend fun Loopback.turn(id: String, text: String) {
        userSpeech = text
        assertTrue(send("""{"type":"input_audio_buffer.speech_started","item_id":"$id"}"""))
        delay(180)
        assertTrue(send("""{"type":"input_audio_buffer.committed","item_id":"$id"}"""))
    }

    private enum class Stage { OPEN, ORDINAL, MESSAGE, OTHER }
    private data class TapFeedback(val x: Int, val y: Int, val outcome: String)
    private data class ScreenRequest(
        val stage: Stage,
        val choice: String,
        val x: Int?,
        val y: Int?,
        val image: Boolean,
        val tree: Boolean,
        val controls: Boolean,
        val synthetic: Boolean,
        val revised: Boolean,
        val originalTask: Boolean,
        val changedReply: Boolean,
        val goalPreserved: Boolean,
        val steps: Int,
        val tapFeedback: List<TapFeedback>,
        val imageOrdinal: Int,
        val editorMasked: Boolean,
        val draftReady: Boolean,
        val reviewSendOffered: Boolean,
        val legacySendOffered: Boolean,
        val argumentCount: Int,
    )
    private data class ReviewResult(val sending: Boolean, val result: String)

    private class ScriptedPlanner(
        private val list: Boolean, private val approve: Boolean, private val revise: Boolean,
        private val missEditor: Boolean,
    ) {
        @Volatile var appName = ""
        @Volatile var peer: Loopback? = null
        val appChoices = CopyOnWriteArrayList<Boolean>()
        val screens = CopyOnWriteArrayList<ScreenRequest>()
        val replies = CopyOnWriteArrayList<ReviewResult>()
        val navigationReviews = CopyOnWriteArrayList<Int>()

        fun plan(context: JSONObject): String {
            if (context.optString("mode") == "review_reply") {
                val sending = context.optBoolean("sending")
                val result = when {
                    !sending -> "APPROVE"
                    revise && context.optString("reply") == CHANGE_REQUEST -> "CHANGE"
                    approve -> "APPROVE"
                    else -> "DECLINE"
                }
                replies += ReviewResult(sending, result)
                return result
            }
            val choices = context.getJSONObject("choices")
            if (context.optString("mode") == "choose_app") {
                val target = choices.keys().asSequence().firstOrNull {
                    it.startsWith("app_") && choices.optString(it) == appName
                }
                val selection = when {
                    appChoices.isEmpty() && target != null -> target
                    choices.has("use_screen") -> "use_screen"
                    else -> "ask"
                }
                appChoices += selection == target
                return if (selection == "ask") JSONObject().put("choice", "ask")
                    .put("question", "Which app?").toString()
                else JSONObject().put("choice", selection).toString()
            }

            val stage = when (context.optString("goal")) {
                OPEN_GOAL -> Stage.OPEN
                THIRD_GOAL -> Stage.ORDINAL
                CHAT_GOAL, CHANGE_REQUEST -> Stage.MESSAGE
                else -> Stage.OTHER
            }
            val tree = context.optJSONObject("accessibility_tree")
            val controls = context.optJSONArray("controls")
            val hasTree = tree != null && tree.optJSONArray("roots") != null && tree.optJSONObject("children") != null
            val hasControls = controls != null
            val imageOrdinal = peer?.receivedImages?.size ?: 0
            val hasImage = imageOrdinal == screens.size + 1
            val synthetic = syntheticObservation(tree) || syntheticObservation(controls)
            val ready = context.optBoolean("draft_ready")
            val keyboard = context.optBoolean("keyboard_visible")
            val previous = context.optJSONArray("user_replies")
            val changed = previous != null &&
                (0 until previous.length()).any { previous.optString(it) == CHANGE_REQUEST }
            val originalTask = context.optString("original_task") == CHAT_GOAL
            val revisedIssued = screens.any { it.choice == "draft_focused" && it.revised }
            val steps = context.optJSONArray("verified_steps")?.length() ?: 0
            val feedbackArray = context.optJSONArray("tap_feedback")
            val feedback = if (feedbackArray == null) emptyList() else {
                (0 until feedbackArray.length()).mapNotNull { feedbackArray.optJSONObject(it) }.map {
                    TapFeedback(it.optInt("x", -1), it.optInt("y", -1), it.optString("outcome"))
                }
            }
            val noChange = TapFeedback(BLANK_X, BLANK_Y, "no_visible_change") in feedback
            val masks = context.getJSONObject("frame").optJSONArray("masked_regions")
            val editorMasked = masks != null && (0 until masks.length()).any {
                val box = masks.getJSONArray(it)
                EDITOR_X in box.getInt(0)..box.getInt(2) && EDITOR_Y in box.getInt(1)..box.getInt(3)
            }
            val blankAttempts = screens.count {
                it.stage == Stage.ORDINAL && it.choice == "tap_at" && it.x == BLANK_X && it.y == BLANK_Y
            }

            val action = when {
                list && stage == Stage.OPEN && choices.has("done") ->
                    JSONObject().put("choice", "done").put("answer", LIST_OPENED)
                list && stage == Stage.ORDINAL && steps > 0 && choices.has("done") ->
                    JSONObject().put("choice", "done").put("answer", THIRD_OPENED)
                list && stage == Stage.ORDINAL && choices.has("tap_at") && blankAttempts == 0 ->
                    JSONObject().put("choice", "tap_at").put("x", BLANK_X).put("y", BLANK_Y)
                list && stage == Stage.ORDINAL && choices.has("tap_at") && noChange ->
                    JSONObject().put("choice", "tap_at").put("x", THIRD_X).put("y", THIRD_Y)
                list && stage == Stage.ORDINAL && choices.has("tap_at") && blankAttempts < 3 ->
                    JSONObject().put("choice", "tap_at").put("x", BLANK_X).put("y", BLANK_Y)
                missEditor && stage == Stage.MESSAGE && !keyboard && !noChange && choices.has("tap_at") ->
                    JSONObject().put("choice", "tap_at").put("x", BLANK_X).put("y", BLANK_Y)
                stage == Stage.MESSAGE && !keyboard && choices.has("tap_at") ->
                    JSONObject().put("choice", "tap_at").put("x", EDITOR_X).put("y", EDITOR_Y)
                stage == Stage.MESSAGE && keyboard && changed && !revisedIssued && choices.has("draft_focused") ->
                    JSONObject().put("choice", "draft_focused").put("text", REVISED_DRAFT).put("recipient", RECIPIENT)
                stage == Stage.MESSAGE && keyboard && !ready && choices.has("draft_focused") ->
                    JSONObject().put("choice", "draft_focused").put("text", DRAFT).put("recipient", RECIPIENT)
                stage == Stage.MESSAGE && keyboard && ready && choices.has("review_send") ->
                    JSONObject().put("choice", "review_send")
                choices.has("wait") && screens.takeLast(3).count { it.choice == "wait" } < 3 ->
                    JSONObject().put("choice", "wait")
                else -> JSONObject().put("choice", "handoff").put("reason", "The fixture control is unavailable.")
            }
            screens += ScreenRequest(stage, action.getString("choice"),
                if (action.has("x")) action.getInt("x") else null,
                if (action.has("y")) action.getInt("y") else null,
                hasImage, hasTree, hasControls, synthetic, changed, originalTask, changed,
                context.optString("goal") == THIRD_GOAL, steps, feedback, imageOrdinal, editorMasked,
                ready, choices.has("review_send"), choices.has("send_at"), action.length())
            return action.toString()
        }

        /** Synthetic fixture names must come from the image, never a fabricated tree. */
        private fun syntheticObservation(value: Any?): Boolean = when (value) {
            is JSONObject -> value.keys().asSequence().any { key ->
                val child = value.opt(key)
                val syntheticId = if (key == "id" || key == "parent" || key == "source_id") {
                    child?.toString()?.removePrefix("e")?.toIntOrNull()?.let { it in 1_000_000..1_000_999 } == true
                } else false
                syntheticId || key == "role" && child == "conversation" || syntheticObservation(child)
            }
            is JSONArray -> (0 until value.length()).any { syntheticObservation(value.opt(it)) }
            is String -> value in setOf("River", "Lake", "Sky", "Pine", "Field", "Conversation")
            else -> false
        }
    }

    private companion object {
        const val CHAT = "dev.androidfly.chatfixture"
        const val RECIPIENT = "River"
        const val OPEN_GOAL = "Open Test Chat"
        const val THIRD_GOAL = "打开第三个对话"
        const val CHAT_GOAL = "Send this chat a friendly afternoon greeting."
        const val DRAFT = "Good afternoon!"
        const val REVISED_DRAFT = "Wishing you a wonderful afternoon!"
        const val CHANGE_REQUEST = "Change it to say Wishing you a wonderful afternoon!"
        const val LIST_OPENED = "Test Chat opened"
        const val THIRD_OPENED = "Third chat opened"
        const val SENT_STEP = "Sent message"

        // Model-chosen points for the 1080x2400, 420 dpi emulator fixture, normalized to 0..1000.
        // The fifth row ends around y=512 and the tabs start below y=900.
        const val BLANK_X = 500
        const val BLANK_Y = 700
        const val THIRD_X = 500
        const val THIRD_Y = 304
        const val EDITOR_X = 400
        const val EDITOR_Y = 943
    }
}
