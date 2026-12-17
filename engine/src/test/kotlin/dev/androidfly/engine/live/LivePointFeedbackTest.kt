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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LivePointFeedbackTest {
    private val app = AppInfo("Sample", "example.sample")
    // The image endpoints map to the first and last pixels, inclusive.
    private val bounds = Box(0, 0, 1001, 2001)
    private val firstPoint = ImagePoint(800, 400)
    private val secondPoint = ImagePoint(750, 600)
    private val library = Element(1, listOf("Open library"), Box(50, 80, 400, 200), clickable = true)
    private val delete = Element(7, listOf("Delete"), Box(700, 700, 900, 900), clickable = true)

    private fun gesture(point: ImagePoint) = LiveOperation.Gesture(point.x, point.y * 2)

    private inner class Fixture(scope: CoroutineScope) : LiveDevice, LiveModel {
        var current = Screen(app.packageName, emptyList(), windowId = 1)
        var covered: ImagePoint? = null
        var focusedHold: ImagePoint? = null
        var semanticEffect: ((Screen, Action) -> Screen)? = null
        var gestureEffect: ((Screen, LiveOperation.Gesture) -> Screen)? = null
        var state = TaskState()
        var mic = false
        var connects = 0
        var closes = 0
        var ends = 0
        lateinit var speech: (SpeechSignal) -> Unit
        val transcripts = mutableMapOf<String, String>()
        val decisions = ArrayDeque<LiveDecision>()
        val observations = mutableListOf<LiveObservation>()
        val captures = mutableListOf<LiveFrame>()
        val operations = mutableListOf<LiveOperation>()
        val recoveries = mutableListOf<LiveRecovery>()
        val spoken = mutableListOf<String>()
        val runner = LiveRunner(scope, app, this, this, Pace.FAST, { true },
            { state = it }, { ends++ }, onRecovery = { recoveries += it })

        override fun observe(): Screen = current
        override suspend fun capture(screen: Screen): LiveFrame {
            val image = screen.windowId.toByte()
            return LiveFrame(byteArrayOf(image), bounds, 500, 1000, ByteArray(512) { image })
                .also { captures += it }
        }
        override fun holdFor(screen: Screen, operation: LiveOperation): LiveHold? {
            val point = operation as? LiveOperation.Gesture ?: return null
            return when (point) {
                covered?.let(::gesture) -> LiveHold.COVERED
                focusedHold?.let(::gesture) -> LiveHold.FOCUS
                else -> null
            }
        }
        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            operations += operation
            current = when (operation) {
                is LiveOperation.Semantic -> semanticEffect?.invoke(screen, operation.action) ?: screen
                is LiveOperation.Gesture -> gestureEffect?.invoke(screen, operation) ?: screen
                is LiveOperation.OpenWebsite -> error("Unexpected navigation")
            }
            return Execution.Applied
        }
        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { connects++; speech = onSpeech }
        override suspend fun transcribe(itemId: String): String = transcripts.getValue(itemId)
        override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice = error("Unexpected app choice")
        override suspend fun decide(input: LiveObservation): LiveDecision {
            observations += input
            return decisions.removeFirst()
        }
        override suspend fun speak(message: String) { spoken += message }
        override fun interrupt() = Unit
        override fun listen(enabled: Boolean) { mic = enabled }
        override fun close() { closes++; mic = false }
        fun say(itemId: String, text: String) {
            transcripts[itemId] = text
            speech(SpeechSignal.Started)
            speech(SpeechSignal.Committed(itemId))
        }
    }

    @Test fun unchangedRawTapIsReportedWithAFreshFrameAndPriorVerifiedHistory() = runTest {
        val f = Fixture(this)
        val goal = "Open the library and select the picture"
        f.current = f.current.copy(elements = listOf(library))
        f.semanticEffect = { screen, _ -> screen.copy(windowId = 2, elements = emptyList()) }
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.TapAt(firstPoint), LiveDecision.Ask("Which picture?")))
        f.runner.start("")
        runCurrent()
        f.say("voice-original", goal)
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertEquals(1, f.state.steps.size)
        val rawObservation = f.observations.last()
        val approved = f.state
        f.runner.approve(approved)
        advanceTimeBy(15_000)

        assertEquals(Phase.ASKING, f.state.phase)
        assertTrue("Which picture?" in f.spoken)
        assertEquals(2, f.operations.size)
        assertTrue(f.operations[0] is LiveOperation.Semantic)
        assertEquals(gesture(firstPoint), f.operations[1])
        val feedback = f.observations.last()
        assertEquals(goal, feedback.goal)
        assertEquals("voice-original", feedback.speechItemId)
        assertEquals(rawObservation.history, feedback.history)
        assertEquals(1, feedback.history.size)
        assertEquals(listOf(TapFeedback(firstPoint, TapOutcome.NO_VISIBLE_CHANGE)), feedback.tapFeedback)
        assertEquals(rawObservation.screen, feedback.screen)
        assertNotSame(rawObservation.frame, feedback.frame)
        assertEquals(1, f.state.steps.size)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        assertTrue(f.mic)
        f.runner.stop()
    }

    @Test fun aDifferentRawPointNeedsANewApprovalAfterTheFirstHasNoEffect() = runTest {
        val f = Fixture(this)
        f.gestureEffect = { screen, point ->
            if (point == gesture(secondPoint)) screen.copy(windowId = 2) else screen
        }
        f.decisions.addAll(listOf(
            LiveDecision.TapAt(firstPoint), LiveDecision.TapAt(secondPoint), LiveDecision.Done("Done"),
        ))
        f.runner.start("Select the picture")
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        val firstReview = f.state
        f.runner.approve(firstReview)
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertEquals(listOf(gesture(firstPoint)), f.operations)
        assertEquals(listOf(TapFeedback(firstPoint, TapOutcome.NO_VISIBLE_CHANGE)),
            f.observations.last().tapFeedback)
        assertTrue(f.observations.last().history.isEmpty())
        val secondReview = f.state
        assertNotSame(firstReview, secondReview)

        f.runner.approve(firstReview)
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertEquals(listOf(gesture(firstPoint)), f.operations)
        f.runner.approve(secondReview)
        advanceTimeBy(15_000)
        assertEquals(listOf(gesture(firstPoint), gesture(secondPoint)), f.operations)
        assertEquals(1, f.observations.last().history.size)
        assertTrue("Done" in f.spoken)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        assertTrue(f.mic)
        f.runner.stop()
    }

    @Test fun anIdenticalRawPointIsNeverDispatchedTwiceEvenIfItIsProposedAgain() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(
            LiveDecision.TapAt(firstPoint), LiveDecision.TapAt(firstPoint),
            LiveDecision.TapAt(firstPoint), LiveDecision.Ask("Which picture?"),
        ))
        f.runner.start("Select the picture")
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        f.runner.approve(f.state)
        advanceTimeBy(15_000)
        assertEquals(listOf(gesture(firstPoint)), f.operations)
        assertTrue(f.observations.drop(1).any {
            TapFeedback(firstPoint, TapOutcome.NO_VISIBLE_CHANGE) in it.tapFeedback && it.history.isEmpty()
        })
        if (f.state.phase == Phase.REVIEW) f.runner.approve(f.state)
        advanceTimeBy(15_000)
        assertEquals(listOf(gesture(firstPoint)), f.operations)
        assertTrue(f.state.phase.active)
        assertTrue(f.state.steps.isEmpty())
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        f.runner.stop()
    }

    @Test fun persistentCoverIsReportedAndTheOldPointNeverFiresAfterItClears() = runTest {
        val f = Fixture(this)
        f.gestureEffect = { screen, _ -> screen.copy(windowId = 2) }
        f.decisions.addAll(listOf(
            LiveDecision.TapAt(firstPoint), LiveDecision.TapAt(secondPoint), LiveDecision.Done("Done"),
        ))
        f.runner.start("Select the picture")
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        val firstReview = f.state
        f.covered = firstPoint
        f.runner.approve(firstReview)
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertTrue(f.operations.isEmpty())
        val feedback = f.observations.last()
        assertEquals("Select the picture", feedback.goal)
        assertTrue(feedback.history.isEmpty())
        assertEquals(listOf(TapFeedback(firstPoint, TapOutcome.COVERED)), feedback.tapFeedback)
        assertEquals(f.observations.first().screen, feedback.screen)
        assertNotSame(f.observations.first().frame, feedback.frame)
        val secondReview = f.state
        assertNotSame(firstReview, secondReview)

        f.runner.approve(firstReview)
        advanceTimeBy(15_000)
        assertTrue(f.operations.isEmpty())
        assertEquals(Phase.REVIEW, f.state.phase)
        f.runner.approve(secondReview)
        advanceTimeBy(15_000)
        assertEquals(listOf(gesture(secondPoint)), f.operations)
        assertTrue("Done" in f.spoken)
        f.covered = null
        advanceTimeBy(15_000)
        assertEquals(listOf(gesture(secondPoint)), f.operations)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        assertTrue(f.mic)
        f.runner.stop()
    }

    @Test fun focusHoldIsNotMisreportedAsAnObstructedPoint() = runTest {
        val f = Fixture(this)
        f.focusedHold = firstPoint
        f.decisions.addAll(listOf(LiveDecision.TapAt(firstPoint), LiveDecision.Ask("Which picture?")))
        f.runner.start("Select the picture")
        advanceTimeBy(15_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        f.runner.approve(f.state)
        advanceTimeBy(15_000)
        assertTrue(f.operations.isEmpty())
        assertEquals(1, f.observations.size)
        assertTrue(f.observations.single().tapFeedback.isEmpty())
        f.focusedHold = null
        advanceTimeBy(15_000)
        assertEquals(listOf(gesture(firstPoint)), f.operations)
        assertEquals(listOf(TapFeedback(firstPoint, TapOutcome.NO_VISIBLE_CHANGE)),
            f.observations.last().tapFeedback)
        assertEquals(Phase.ASKING, f.state.phase)
        f.runner.stop()
    }

    @Test fun briefCoverClearsAndTheOriginalApprovedTapCanFinishOnce() = runTest {
        val f = Fixture(this)
        f.covered = firstPoint
        f.gestureEffect = { screen, _ -> screen.copy(windowId = 2) }
        f.decisions.addAll(listOf(LiveDecision.TapAt(firstPoint), LiveDecision.Done("Done")))
        f.runner.start("Select the picture")
        advanceTimeBy(1_000)
        assertEquals(Phase.REVIEW, f.state.phase)
        f.runner.approve(f.state)
        advanceTimeBy(750)
        assertTrue(f.operations.isEmpty())
        f.covered = null
        advanceTimeBy(5_000)
        assertEquals(listOf(gesture(firstPoint)), f.operations)
        assertTrue(f.observations.all { it.tapFeedback.isEmpty() })
        assertTrue("Done" in f.spoken)
        f.runner.stop()
    }

    @Test fun threeMissesRequireHelpButLiveRemainsAvailableForANewGoal() = runTest {
        val f = Fixture(this)
        val points = listOf(firstPoint, secondPoint, ImagePoint(510, 920), ImagePoint(120, 630))
        f.decisions.addAll(points.map { LiveDecision.TapAt(it) })
        f.runner.start("Select the picture")
        repeat(3) {
            advanceTimeBy(12_000)
            assertEquals(Phase.REVIEW, f.state.phase)
            f.runner.approve(f.state)
        }
        advanceTimeBy(12_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(points.take(3).map(::gesture), f.operations)
        assertEquals(points.take(3), f.observations.last().tapFeedback.map { it.point })
        assertEquals(listOf(LiveRecovery.UNVERIFIED), f.recoveries)
        assertTrue(f.mic)
        f.decisions += LiveDecision.Done("A landscape")
        f.say("changed-goal", "Describe the picture")
        advanceTimeBy(10_000)
        assertEquals("Describe the picture", f.observations.last().goal)
        assertTrue(f.observations.last().tapFeedback.isEmpty())
        assertEquals(3, f.operations.size)
        assertEquals(1, f.connects)
        assertEquals("A landscape", f.spoken.last())
        f.runner.stop()
    }

    @Test fun namedAndSensitiveTapsDoNotEnterRawPointReplanning() = runTest {
        for (decision in listOf(LiveDecision.Tap(7), LiveDecision.TapAt(firstPoint))) {
            val f = Fixture(this)
            f.current = f.current.copy(elements = listOf(delete))
            f.decisions += decision
            f.runner.start("Delete the item")
            advanceTimeBy(15_000)
            assertEquals(Phase.REVIEW, f.state.phase)
            assertTrue(f.operations.isEmpty())
            f.runner.approve(f.state)
            advanceTimeBy(15_000)
            assertEquals(Phase.ASKING, f.state.phase)
            assertEquals(1, f.operations.size)
            val operation = f.operations.single() as LiveOperation.Semantic
            assertEquals(Action.Tap(delete), operation.action)
            assertEquals(1, f.observations.size)
            assertTrue(f.observations.single().tapFeedback.isEmpty())
            assertTrue(f.state.steps.isEmpty())
            assertEquals(listOf(LiveRecovery.UNVERIFIED), f.recoveries)
            assertEquals(1, f.connects)
            assertEquals(0, f.closes)
            f.runner.stop()
        }
    }
}
