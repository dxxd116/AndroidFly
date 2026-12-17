package dev.androidfly.engine.live

import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Screen
import dev.androidfly.engine.TaskState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

/**
 * Exercises the session owner with synthetic speech and a fake chat screen.
 * No network, microphone, Android app, or actual messages are used.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveChatRunnerTest {
    private val chat = AppInfo("WeChat", "com.tencent.mm")
    private val bounds = Box(0, 0, 1000, 2000)
    private val recipient = "River"
    private val draft = "Good afternoon! Hope you're having a lovely day."
    private val goal = "Send River an afternoon greeting in WeChat"
    private val title = Element(1, listOf(recipient), Box(300, 80, 700, 170))
    private val composer = Element(
        2, listOf("Message"), Box(80, 1700, 780, 1840), editable = true, focused = true, value = "",
    )
    private val send = Element(3, listOf("Send"), Box(790, 1700, 960, 1840), clickable = true)
    private val navigate = Element(10, listOf("Conversations"), Box(100, 600, 350, 720), clickable = true)

    private inner class Fixture(scope: CoroutineScope) : LiveDevice, LiveModel {
        var current = Screen(chat.packageName, listOf(title, composer, send), windowId = 7)
        var pixel = 0
        var microphone = false
        var applySend = true
        var state = TaskState()
        var ends = 0
        var beforeReviewReply: suspend (String) -> Unit = {}
        var beforeChoice: suspend (LiveObservation) -> Unit = {}
        lateinit var speech: (SpeechSignal) -> Unit
        val transcript = mutableMapOf<String, String>()
        val decisions = ArrayDeque<LiveDecision>()
        val confirmations = mutableMapOf<String, LiveReviewReply>()
        val observations = mutableListOf<LiveObservation>()
        val appChoices = mutableListOf<LiveAppRequest>()
        val actions = mutableListOf<Action>()
        val gestures = mutableListOf<LiveOperation.Gesture>()
        val reviewCalls = mutableListOf<Triple<String, String, Boolean>>()
        val spoken = mutableListOf<String>()
        val recoveries = mutableListOf<LiveRecovery>()
        val events = mutableListOf<LiveEvent>()
        val runner = LiveRunner(
            scope, chat, this, this, Pace.FAST, { true }, { state = it }, { ends++ },
            onRecovery = { recoveries += it },
            onEvent = { events += it },
        )

        override val apps = listOf(chat)
        override fun observe(): Screen = current
        override suspend fun capture(screen: Screen): LiveFrame =
            LiveFrame(byteArrayOf(pixel.toByte()), bounds, 500, 1000, ByteArray(512) { pixel.toByte() })

        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            if (operation is LiveOperation.Gesture) {
                gestures += operation
                pixel += 30
                return Execution.Applied
            }
            val action = (operation as LiveOperation.Semantic).action
            actions += action
            current = when (action) {
                is Action.Type -> {
                    check(action.target.id == composer.id)
                    current.copy(elements = current.elements.map {
                        if (it.id == composer.id) it.copy(value = action.value) else it
                    })
                }
                is Action.Tap -> {
                    when (action.target.id) {
                        navigate.id -> current.copy(elements = current.elements.map {
                            if (it.id == navigate.id) it.copy(selected = true, clickable = false) else it
                        })
                        send.id -> {
                            val message = current.elements.single { it.id == composer.id }.value.orEmpty()
                            check(message.isNotBlank())
                            if (!applySend) current else current.copy(elements = current.elements.map {
                                if (it.id == composer.id) it.copy(value = "") else it
                            } + Element(4, listOf(message), Box(400, 1450, 920, 1580)))
                        }
                        else -> error("Unexpected tap")
                    }
                }
                else -> error("Unexpected action ${action::class.simpleName}")
            }
            pixel += 30
            return Execution.Applied
        }

        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { speech = onSpeech }
        override suspend fun transcribe(itemId: String): String = transcript.getValue(itemId)
        override suspend fun reviewReply(itemId: String, transcript: String, sending: Boolean): LiveReviewReply {
            reviewCalls += Triple(itemId, transcript, sending)
            beforeReviewReply(itemId)
            return confirmations.getValue(itemId)
        }
        override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice {
            appChoices += input
            return LiveAppChoice.Current
        }
        override suspend fun decide(input: LiveObservation): LiveDecision {
            observations += input
            beforeChoice(input)
            return decisions.removeFirstOrNull() ?: LiveDecision.Ask("What should I do next?")
        }
        override suspend fun speak(message: String) { spoken += message }
        override fun interrupt() = Unit
        override fun listen(enabled: Boolean) { microphone = enabled }
        override fun close() { microphone = false }

        fun say(item: String, text: String) {
            transcript[item] = text
            speech(SpeechSignal.Started)
            speech(SpeechSignal.Committed(item))
        }

        fun prepareMessage() {
            decisions += LiveDecision.Draft(composer.id, draft, recipient)
            decisions += LiveDecision.Tap(send.id)
        }

        val sent get() = actions.filterIsInstance<Action.Tap>().count { it.target.id == send.id }
        val typed get() = actions.filterIsInstance<Action.Type>()
    }

    @Test fun aDraftNeedsAFreshModelSendChoiceAndANewVoiceTurn() = runTest {
        val f = Fixture(this)
        f.prepareMessage()
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(2_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertEquals(2, f.observations.size)
        assertFalse(f.observations.first().draftReady)
        assertTrue(f.observations.last().draftReady)
        assertEquals(draft, f.observations.last().screen.elements.single { it.id == composer.id }.value)
        assertFalse(f.observations.first().frame.signature.contentEquals(f.observations.last().frame.signature))
        assertTrue(f.appChoices.isEmpty())
        assertTrue(f.state.review.orEmpty().contains(draft))
        assertTrue(LiveEvent.DRAFT_VERIFIED in f.events)
        assertTrue(LiveEvent.REVIEW_SEND in f.events)
        assertTrue(f.events.indexOf(LiveEvent.DRAFT_VERIFIED) < f.events.indexOf(LiveEvent.REVIEW_SEND))
        assertEquals(0, f.sent)
        f.runner.approve(f.state)
        advanceTimeBy(2_000)
        assertEquals(0, f.sent)
        f.confirmations["approval"] = LiveReviewReply.APPROVE
        f.say("approval", "确认发送")
        advanceTimeBy(3_000)
        assertEquals(1, f.sent)
        assertEquals(1, f.events.count { it == LiveEvent.SEND_VERIFIED })
        f.runner.stop()
    }

    @Test fun choosingDoneAfterDraftLeavesItUnsentWithoutStartingAReview() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Draft(composer.id, draft, recipient)
        f.decisions += LiveDecision.Done("Draft complete")
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(3_000)

        assertEquals(2, f.observations.size)
        assertTrue(f.observations.last().draftReady)
        assertEquals(draft, f.observations.last().screen.elements.single { it.id == composer.id }.value)
        assertEquals(draft, f.current.elements.single { it.id == composer.id }.value)
        assertEquals(1, f.typed.size)
        assertEquals(0, f.sent)
        assertTrue(f.appChoices.isEmpty())
        assertFalse(LiveEvent.REVIEW_SEND in f.events)
        assertTrue(f.reviewCalls.isEmpty())
        assertNotEquals(Phase.REVIEW, f.state.phase)
        assertTrue(f.microphone)
        f.runner.stop()
    }

    @Test fun newSpeechInABoundAppGoesToTheVisualModelWithoutAnAppPicker() = runTest {
        val f = Fixture(this)
        f.current = f.current.copy(elements = f.current.elements + navigate)
        f.decisions.addAll(listOf(
            LiveDecision.Done("Ready"),
            LiveDecision.Tap(navigate.id),
            LiveDecision.Done("Opened"),
        ))
        f.runner.start("")
        runCurrent()
        f.say("first", "Describe this screen")
        advanceTimeBy(1_500)
        assertEquals("first", f.observations.single().speechItemId)
        assertTrue(f.appChoices.isEmpty())

        f.say("next", "Open conversations")
        advanceTimeBy(3_000)
        assertTrue(f.observations.any { it.speechItemId == "next" && it.goal == "Open conversations" })
        assertEquals(1, f.actions.filterIsInstance<Action.Tap>().count { it.target.id == navigate.id })
        assertTrue(f.appChoices.isEmpty())
        assertEquals(0, f.sent)
        f.runner.stop()
    }

    @Test fun aNewUtteranceDuringReadbackOrWhileChoosingSendRevisesTheSameVerifiedDraft() = runTest {
        for (duringReadback in listOf(true, false)) {
            val f = Fixture(this)
            val replacement = "Good afternoon, enjoy the sunshine!"
            val redirect = "Clear the wording and enter $replacement"
            val waiting = CompletableDeferred<Unit>()
            f.beforeChoice = { if (it.goal == goal && it.draftReady) waiting.await() }
            f.decisions += LiveDecision.Draft(composer.id, draft, recipient)
            f.decisions += LiveDecision.Draft(composer.id, replacement, recipient)
            f.decisions += LiveDecision.Tap(send.id)
            f.runner.start("")
            runCurrent()
            f.say("task", goal)
            advanceTimeBy(if (duringReadback) 540 else 2_000)
            assertEquals(draft, f.typed.single().value)
            assertEquals(!duringReadback, LiveEvent.DRAFT_VERIFIED in f.events)
            assertFalse(LiveEvent.REVIEW_SEND in f.events)
            f.say("redirect", redirect)
            advanceTimeBy(3_000)
            waiting.complete(Unit)
            val rewrite = f.observations.first { it.goal == redirect && it.previousProposal?.text == draft }
            assertTrue(rewrite.draftReady)
            assertEquals(LiveFollowUp(goal, listOf(redirect)), rewrite.followUp)
            assertTrue(f.observations.last().draftReady)
            assertEquals(replacement, f.observations.last().screen.elements.single { it.id == composer.id }.value)
            assertTrue(f.appChoices.isEmpty())
            assertEquals(listOf(draft, replacement), f.typed.map { it.value })
            assertEquals(Phase.REVIEW, f.state.phase)
            assertTrue(f.state.review.orEmpty().contains(replacement))
            assertFalse(f.state.review.orEmpty().contains(draft))
            assertEquals(1, f.events.count { it == LiveEvent.DRAFT_REVISED })
            assertEquals(1, f.events.count { it == LiveEvent.REVIEW_SEND })
            assertTrue(f.reviewCalls.isEmpty())
            assertEquals(0, f.sent)
            f.confirmations["new-approval"] = LiveReviewReply.APPROVE
            f.say("new-approval", "Yes, send it")
            advanceTimeBy(4_000)
            assertEquals(1, f.sent)
            assertTrue(f.current.elements.any { it.labels == listOf(replacement) })
            f.runner.stop()
        }
    }

    @Test fun anAffirmativeWhileTypingCannotApproveAReviewThatHasNotAppeared() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Draft(composer.id, draft, recipient)
        f.decisions += LiveDecision.Tap(send.id)
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(540)
        assertEquals(1, f.typed.size)
        assertTrue(f.events.none { it == LiveEvent.REVIEW_SEND })
        f.confirmations["early"] = LiveReviewReply.APPROVE
        f.say("early", "Yes, send it")
        advanceTimeBy(5_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertEquals(1, f.events.count { it == LiveEvent.DRAFT_VERIFIED })
        assertEquals(1, f.events.count { it == LiveEvent.REVIEW_SEND })
        assertTrue(f.reviewCalls.isEmpty())
        assertEquals(0, f.sent)
        f.runner.stop()
    }

    @Test fun aQuestionAfterDraftCannotInventASendControl() = runTest {
        val f = Fixture(this)
        f.current = f.current.copy(elements = listOf(title, composer))
        f.decisions += LiveDecision.Draft(composer.id, draft, recipient)
        // A model-selected ID is not evidence that the control is actually visible.
        f.decisions += LiveDecision.Tap(send.id)
        f.decisions += LiveDecision.Ask("Can you check that the Send button is available?")
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(3_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(draft, f.typed.single().value)
        assertTrue(f.observations.last().draftReady)
        assertEquals(3, f.observations.size)
        assertTrue(f.events.none { it == LiveEvent.REVIEW_SEND })
        assertEquals(0, f.sent)
        f.runner.stop()
    }

    @Test fun blockedProposalKeepsVerifiedDraftForAFreshReviewWithoutReusingApproval() = runTest {
        val f = Fixture(this)
        val staleApproval = CompletableDeferred<Unit>()
        f.current = f.current.copy(elements = f.current.elements + navigate)
        f.decisions.addAll(listOf(
            LiveDecision.Draft(composer.id, draft, recipient),
            LiveDecision.Tap(send.id),
            LiveDecision.Tap(navigate.id), // A different control cannot use the draft binding.
            LiveDecision.Tap(send.id),
        ))
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(2_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        val oldReview = f.state
        assertEquals(1, f.events.count { it == LiveEvent.DRAFT_VERIFIED })
        assertEquals(1, f.typed.size)

        // An older affirmative is still in flight when the user redirects.
        f.beforeReviewReply = { if (it == "old-yes") withContext(NonCancellable) { staleApproval.await() } }
        f.confirmations["old-yes"] = LiveReviewReply.APPROVE
        f.say("old-yes", "Yes, send it")
        runCurrent()
        try {
            assertEquals(1, f.reviewCalls.size)
            f.confirmations["change"] = LiveReviewReply.CHANGE
            f.say("change", "Try the other control instead")
            advanceTimeBy(2_000)
            assertEquals(Phase.ASKING, f.state.phase)
            assertTrue(LiveRecovery.BLOCKED in f.recoveries)
            assertEquals(draft, f.current.elements.single { it.id == composer.id }.value)
            assertEquals(1, f.typed.size)
            assertEquals(0, f.sent)

            // A new voice instruction must ask the model to select Send again.
            f.say("retry", "Review the existing draft for River")
            advanceTimeBy(2_000)
            assertEquals(Phase.REVIEW, f.state.phase)
            assertNotSame(oldReview, f.state)
            assertTrue(f.observations.last().draftReady)
            assertEquals("retry", f.observations.last().speechItemId)
            assertTrue(f.state.review.orEmpty().contains(draft))
            assertEquals(1, f.typed.size)
            f.runner.approve(oldReview)
            staleApproval.complete(Unit)
            advanceTimeBy(1_000)
            assertEquals(0, f.sent)
            assertEquals(Phase.REVIEW, f.state.phase)

            f.confirmations["fresh-yes"] = LiveReviewReply.APPROVE
            f.say("fresh-yes", "Yes, send it")
            advanceTimeBy(3_000)
            assertEquals(1, f.sent)
            assertEquals(1, f.typed.size)
        } finally {
            staleApproval.complete(Unit)
            f.runner.stop()
        }
    }

    @Test fun turnOnlyModelFailureKeepsVerifiedDraftForAUserRequestedRewrite() = runTest {
        val f = Fixture(this)
        val replacement = "Good afternoon, River. Enjoy the sunshine!"
        var failed = false
        f.beforeChoice = {
            if (it.draftReady && !failed) {
                failed = true
                throw LiveFailure("Synthetic model turn failed", turnOnly = true)
            }
        }
        f.decisions.addAll(listOf(
            LiveDecision.Draft(composer.id, draft, recipient),
            LiveDecision.Draft(composer.id, replacement, recipient),
            LiveDecision.Tap(send.id),
        ))
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(2_000)
        assertTrue(failed)
        assertEquals(Phase.ASKING, f.state.phase)
        assertTrue(LiveRecovery.PROVIDER_TURN in f.recoveries)
        assertEquals(1, f.events.count { it == LiveEvent.DRAFT_VERIFIED })
        assertEquals(listOf(draft), f.typed.map { it.value })
        assertFalse(LiveEvent.REVIEW_SEND in f.events)
        assertEquals(0, f.sent)
        assertTrue(f.microphone)

        f.say("rewrite", "Change the draft to $replacement")
        advanceTimeBy(3_000)
        val rewriteInput = f.observations.first { it.speechItemId == "rewrite" }
        assertTrue(rewriteInput.draftReady)
        assertEquals(draft, rewriteInput.screen.elements.single { it.id == composer.id }.value)
        assertEquals(listOf(draft, replacement), f.typed.map { it.value })
        assertEquals(Phase.REVIEW, f.state.phase)
        assertTrue(f.state.review.orEmpty().contains(replacement))
        assertFalse(f.state.review.orEmpty().contains(draft))
        assertTrue(f.reviewCalls.isEmpty())
        assertEquals(0, f.sent)
        f.confirmations["fresh-yes"] = LiveReviewReply.APPROVE
        f.say("fresh-yes", "Yes, send it")
        advanceTimeBy(3_000)
        assertEquals(1, f.sent)
        assertTrue(f.current.elements.any { it.labels == listOf(replacement) })
        f.runner.stop()
    }

    @Test fun failedProposalCannotAdoptAChangedDraftOrDifferentChat() = runTest {
        for (change in listOf("text", "recipient", "window")) {
            val f = Fixture(this)
            f.current = f.current.copy(elements = f.current.elements + navigate)
            f.decisions.addAll(listOf(
                LiveDecision.Draft(composer.id, draft, recipient),
                LiveDecision.Tap(navigate.id),
                LiveDecision.Tap(send.id),
            ))
            f.runner.start("")
            runCurrent()
            f.say("task", goal)
            advanceTimeBy(2_000)
            assertEquals(change, Phase.ASKING, f.state.phase)
            assertTrue(change, LiveRecovery.BLOCKED in f.recoveries)
            f.current = f.current.copy(windowId = if (change == "window") 17 else 7,
                elements = f.current.elements.map { element -> when {
                    change == "text" && element.id == composer.id -> element.copy(value = "Manual text")
                    change == "recipient" && element.id == title.id -> element.copy(labels = listOf("Other"))
                    else -> element
                } })

            f.say("retry", "Review this draft")
            advanceTimeBy(2_000)
            assertNotEquals(change, Phase.REVIEW, f.state.phase)
            assertEquals(change, 0, f.sent)
            assertEquals(change, 1, f.typed.size)
            assertEquals(change, 0, f.events.count { it == LiveEvent.REVIEW_SEND })
            if (change == "text") {
                assertEquals("Manual text", f.current.elements.single { it.id == composer.id }.value)
            }
            f.runner.stop()
        }
    }

    @Test fun arbitraryPreexistingTextIsNeverAdoptedAsARecoveredDraft() = runTest {
        val f = Fixture(this)
        val existing = "A message entered manually"
        f.current = f.current.copy(elements = f.current.elements.map {
            if (it.id == composer.id) it.copy(value = existing) else it
        })
        f.decisions.addAll(listOf(
            LiveDecision.Tap(send.id),
            LiveDecision.Draft(composer.id, draft, recipient),
        ))
        f.runner.start("")
        runCurrent()
        f.say("task", "Review the message in this chat")
        advanceTimeBy(2_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertFalse(f.observations.last().draftReady)
        f.say("retry", "Change the message to $draft")
        advanceTimeBy(2_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertFalse(f.observations.last().draftReady)
        assertEquals(existing, f.current.elements.single { it.id == composer.id }.value)
        assertTrue(f.typed.isEmpty())
        assertEquals(0, f.sent)
        assertFalse(LiveEvent.REVIEW_SEND in f.events)
        f.runner.stop()
    }

    @Test fun anUnverifiedDispatchedSendCannotBeRecoveredOrRepeated() = runTest {
        val f = Fixture(this)
        f.applySend = false // Driver accepted the tap, but the chat gives no send evidence.
        f.prepareMessage()
        f.decisions += LiveDecision.Tap(send.id)
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(2_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        val oldReview = f.state
        f.confirmations["yes"] = LiveReviewReply.APPROVE
        f.say("yes", "Yes, send it")
        advanceTimeBy(12_000)
        assertEquals(1, f.sent)
        assertTrue(LiveEvent.SEND_DISPATCHED in f.events)
        assertTrue(LiveEvent.SEND_UNVERIFIED in f.events)
        assertTrue(LiveRecovery.UNVERIFIED in f.recoveries)
        assertEquals(draft, f.current.elements.single { it.id == composer.id }.value)

        f.say("retry", "Review the draft again")
        advanceTimeBy(2_000)
        f.runner.approve(oldReview)
        advanceTimeBy(1_000)
        assertFalse(f.observations.last().draftReady)
        assertNotEquals(Phase.REVIEW, f.state.phase)
        assertEquals(1, f.sent)
        assertEquals(1, f.typed.size)
        assertEquals(1, f.events.count { it == LiveEvent.REVIEW_SEND })
        assertTrue(f.microphone)
        f.runner.stop()
    }

    @Test fun askingForReplacementWordsKeepsTheDraftAndSupersedesTheFirstReview() = runTest {
        val f = Fixture(this)
        val replacement = "下午好，愿你有个好心情。"
        f.decisions += LiveDecision.Draft(composer.id, draft, recipient)
        f.decisions += LiveDecision.Tap(send.id)
        f.decisions += LiveDecision.Ask("What should I write instead?")
        f.decisions += LiveDecision.Draft(composer.id, replacement, recipient)
        f.decisions += LiveDecision.Tap(send.id)
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(2_000)
        val original = f.state
        f.confirmations["edit"] = LiveReviewReply.CHANGE
        f.say("edit", "Replace this with different wording.")
        advanceTimeBy(2_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(1, f.typed.size)
        f.say("new-words", replacement)
        advanceTimeBy(2_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertTrue(f.state.review.orEmpty().contains(replacement))
        assertEquals("What should I write instead?", f.observations.last().question)
        assertEquals(2, f.observations.last().followUp?.replies?.size)
        f.runner.approve(original)
        f.confirmations["no"] = LiveReviewReply.DECLINE
        f.say("no", "不要发送")
        advanceTimeBy(2_000)
        assertEquals(0, f.sent)
        assertEquals(replacement, f.current.elements.single { it.id == composer.id }.value)
        assertEquals(listOf(draft, replacement), f.typed.map { it.value })
        f.runner.stop()
    }

    @Test fun aManualEditOrDifferentChatBeforeARewriteRetiresTheBinding() = runTest {
        for (change in listOf("recipient", "text", "window")) {
            val f = Fixture(this)
            f.decisions += LiveDecision.Draft(composer.id, draft, recipient)
            f.decisions += LiveDecision.Tap(send.id)
            f.decisions += LiveDecision.Draft(composer.id, "Replacement", recipient)
            f.runner.start("")
            runCurrent()
            f.say("task", goal)
            advanceTimeBy(2_000)
            f.current = f.current.copy(windowId = if (change == "window") 17 else 7,
                elements = f.current.elements.map {
                    when {
                        change == "recipient" && it.id == title.id -> it.copy(labels = listOf("Other"))
                        change == "text" && it.id == composer.id -> it.copy(value = "Manual edit")
                        else -> it
                    }
                })
            f.confirmations["edit"] = LiveReviewReply.CHANGE
            f.say("edit", "Change it to Replacement")
            advanceTimeBy(2_000)
            assertEquals(change, 1, f.typed.size)
            assertEquals(change, 0, f.sent)
            assertEquals(change, 2, f.observations.size)
            assertTrue(change, LiveEvent.CHAT_CHANGED in f.events)
            assertTrue(f.microphone)
            f.runner.stop()
        }
    }

    @Test fun voiceCanApproveAnUnidentifiedNavigationTap() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(
            LiveDecision.TapAt(ImagePoint(500, 500)),
            LiveDecision.Done("Opened the requested page"),
        ))
        f.runner.start("")
        runCurrent()
        f.say("task", "Open the item in the middle of the screen")
        advanceTimeBy(1_500)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertTrue(f.gestures.isEmpty())

        f.confirmations["confirmation"] = LiveReviewReply.APPROVE
        f.say("confirmation", "Yes, go ahead")
        advanceTimeBy(4_000)
        assertEquals(listOf(Triple("confirmation", "Yes, go ahead", false)), f.reviewCalls)
        assertEquals(1, f.gestures.size)
        assertEquals(0, f.sent)
        assertTrue(f.microphone)
        f.runner.stop()
    }

    @Test fun englishAndChineseSpokenConfirmationSendExactlyOnce() = runTest {
        for (reply in listOf("Yes, send it", "确认发送")) {
            val f = Fixture(this)
            f.prepareMessage()
            f.runner.start("")
            runCurrent()
            f.say("task", goal)
            advanceTimeBy(3_000)

            assertEquals(reply, Phase.REVIEW, f.state.phase)
            assertTrue(reply, f.state.review.orEmpty().contains(recipient))
            assertTrue(reply, f.state.review.orEmpty().contains(draft))
            assertEquals(reply, 1, f.typed.size)
            assertEquals(reply, draft, f.typed.single().value)
            assertEquals(reply, 0, f.sent)
            assertTrue(reply, f.microphone)

            f.confirmations["confirmation"] = LiveReviewReply.APPROVE
            f.say("confirmation", reply)
            advanceTimeBy(4_000)
            assertEquals(reply, listOf(Triple("confirmation", reply, true)), f.reviewCalls)
            assertEquals(reply, 1, f.sent)
            assertEquals(reply, "", f.current.elements.single { it.id == composer.id }.value)
            assertTrue(reply, f.microphone)
            assertNotEquals(reply, Phase.FAILED, f.state.phase)
            advanceTimeBy(15_000)
            assertEquals(reply, 1, f.sent)
            f.runner.stop()
            assertFalse(reply, f.microphone)
        }
    }

    @Test fun aProviderCannotAuthorizeADenialAQuestionOrAnEdit() = runTest {
        val f = Fixture(this)
        f.prepareMessage()
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(3_000)
        f.runner.approve(f.state)
        runCurrent()
        assertEquals(0, f.sent)
        for ((index, text) in listOf("Yes", "Don't send it", "Send it?", "Send it to Alex instead",
            "不发送", "确认发送吗？", "改成晚上好再发送", "请".repeat(500)).withIndex()) {
            val id = "wrong-$index"
            f.confirmations[id] = LiveReviewReply.APPROVE
            f.say(id, text)
            advanceTimeBy(1_000)
            assertEquals(text, Phase.REVIEW, f.state.phase)
            assertEquals(text, 0, f.sent)
        }
        f.runner.stop()
    }

    @Test fun pendingAudioCannotExtendOrReviveAnExpiredReview() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.prepareMessage()
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(57_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        f.beforeReviewReply = { withContext(NonCancellable) { release.await() } }
        f.confirmations["late"] = LiveReviewReply.APPROVE
        f.say("late", "Yes, send it")
        advanceTimeBy(8_000)
        assertNotEquals(Phase.REVIEW, f.state.phase)
        release.complete(Unit)
        advanceTimeBy(3_000)
        assertEquals(0, f.sent)
        assertTrue(f.microphone)
        f.runner.stop()
    }

    @Test fun missingSpeechStartAndUnclearConfirmationCannotSend() = runTest {
        val f = Fixture(this)
        f.prepareMessage()
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(3_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        val oldReview = f.state

        f.transcript["unstarted"] = "Yes, send it"
        f.speech(SpeechSignal.Committed("unstarted"))
        runCurrent()
        assertTrue(f.reviewCalls.isEmpty())
        assertEquals(0, f.sent)

        f.speech(SpeechSignal.Started)
        f.runner.approve(oldReview)
        advanceTimeBy(1_500)
        assertEquals(0, f.sent)

        f.confirmations["unclear"] = LiveReviewReply.UNCLEAR
        f.transcript["unclear"] = "Maybe"
        f.speech(SpeechSignal.Committed("unclear"))
        advanceTimeBy(3_000)
        assertEquals(0, f.sent)
        assertEquals(listOf(Triple("unclear", "Maybe", true)), f.reviewCalls)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertNotSame(oldReview, f.state)
        f.runner.approve(oldReview)
        advanceTimeBy(1_000)
        assertEquals(0, f.sent)
        f.runner.stop()
    }

    @Test fun rejectingTheMessageCannotReuseTheOriginalReview() = runTest {
        val f = Fixture(this)
        f.prepareMessage()
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(3_000)
        val oldReview = f.state
        assertEquals(Phase.REVIEW, oldReview.phase)

        f.confirmations["declined"] = LiveReviewReply.DECLINE
        f.say("declined", "No, don't send it")
        advanceTimeBy(2_000)
        assertEquals(0, f.sent)
        assertEquals(listOf(Triple("declined", "No, don't send it", true)), f.reviewCalls)
        f.runner.approve(oldReview)
        advanceTimeBy(1_500)
        assertEquals(0, f.sent)
        assertTrue(f.microphone)
        f.runner.stop()
    }

    @Test fun changedRecipientOrDraftDuringConfirmationCannotBeSent() = runTest {
        for (change in listOf("recipient", "draft")) {
            val f = Fixture(this)
            val release = CompletableDeferred<Unit>()
            f.prepareMessage()
            f.runner.start("")
            runCurrent()
            f.say("task", goal)
            advanceTimeBy(3_000)
            val oldReview = f.state
            assertEquals(change, Phase.REVIEW, oldReview.phase)
            f.confirmations["confirmation"] = LiveReviewReply.APPROVE
            f.beforeReviewReply = { withContext(NonCancellable) { release.await() } }
            f.say("confirmation", "Yes, send it")
            runCurrent()
            assertEquals(change, 1, f.reviewCalls.size)

            // Values in editable fields may be masked from the screenshot.
            // Check that screen identities and the actual draft are revalidated
            // even when the image signature stays unchanged.
            f.current = f.current.copy(elements = f.current.elements.map { element ->
                when {
                    change == "recipient" && element.id == title.id -> element.copy(labels = listOf("Lake"))
                    change == "draft" && element.id == composer.id -> element.copy(value = "A different message")
                    else -> element
                }
            })
            release.complete(Unit)
            advanceTimeBy(4_000)
            assertEquals(change, 0, f.sent)
            f.runner.approve(oldReview)
            advanceTimeBy(1_500)
            assertEquals(change, 0, f.sent)
            f.runner.stop()
        }
    }

    @Test fun aLateApprovalCannotOverrideALaterVoiceRedirect() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.prepareMessage()
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(3_000)
        assertEquals(Phase.REVIEW, f.state.phase)

        f.beforeReviewReply = { item ->
            if (item == "old-confirmation") withContext(NonCancellable) { release.await() }
        }
        f.confirmations["old-confirmation"] = LiveReviewReply.APPROVE
        f.confirmations["redirect"] = LiveReviewReply.CHANGE
        f.say("old-confirmation", "Yes, send it")
        runCurrent()
        assertEquals(1, f.reviewCalls.size)
        f.say("redirect", "Actually, leave it unsent")
        runCurrent()
        release.complete(Unit)
        advanceTimeBy(4_000)
        assertEquals(0, f.sent)
        assertTrue(f.microphone)
        f.runner.stop()
    }

    @Test fun multipleClarificationRepliesKeepTheOriginalTaskAndComposeOneDraft() = runTest {
        val f = Fixture(this)
        f.current = f.current.copy(elements = f.current.elements + navigate)
        f.decisions.addAll(listOf(
            LiveDecision.Tap(navigate.id),
            LiveDecision.Ask("Which chat?"),
            LiveDecision.Ask("What style should the greeting have?"),
            LiveDecision.Draft(composer.id, draft, recipient),
            LiveDecision.Tap(send.id),
        ))
        f.runner.start("")
        runCurrent()
        f.say("task", goal)
        advanceTimeBy(1_500)
        assertEquals(Phase.ASKING, f.state.phase)
        f.say("first-answer", "River")
        advanceTimeBy(1_500)
        assertEquals(Phase.ASKING, f.state.phase)
        f.say("second-answer", "A friendly one")
        advanceTimeBy(3_000)

        val followUp = requireNotNull(f.observations.last().followUp)
        assertEquals(goal, followUp.task)
        assertTrue(followUp.replies.contains("River"))
        assertTrue(followUp.replies.contains("A friendly one"))
        assertTrue(f.observations.last().history.isNotEmpty())
        assertEquals(1, f.actions.filterIsInstance<Action.Tap>().count { it.target.id == navigate.id })
        assertEquals(Phase.REVIEW, f.state.phase)
        assertTrue(f.state.review.orEmpty().contains(recipient))
        assertTrue(f.state.review.orEmpty().contains(draft))
        assertEquals(1, f.typed.size)
        assertEquals(0, f.sent)
        f.runner.stop()
    }
}
