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
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveBarTargetTest {
    private val wechat = AppInfo("微信", "com.tencent.mm")
    private val bounds = Box(100, 200, 1100, 2200)

    private inner class Fixture(scope: CoroutineScope, elements: List<Element> = emptyList()) : LiveDevice, LiveModel {
        var screen = Screen(wechat.packageName, elements, windowId = 7)
        var state = TaskState()
        var obstacle: Box? = null
        var pixel = 0
        var coveredChecks = 0
        var blockedAttempts = 0
        val decisions = ArrayDeque<LiveDecision>()
        val inputs = mutableListOf<LiveObservation>()
        val executions = mutableListOf<LiveOperation>()
        val capturesWithObstacle = mutableListOf<Boolean>()
        val executionCaptureHadObstacle = mutableListOf<Boolean>()
        val spoken = mutableListOf<String>()
        lateinit var speech: (SpeechSignal) -> Unit
        val runner = LiveRunner(scope, wechat, this, this, Pace.FAST, { true }, { state = it }, {})

        override val apps: List<AppInfo> get() = listOf(wechat)
        override fun observe(): Screen = screen
        override suspend fun capture(screen: Screen): LiveFrame {
            // The app-window image excludes the floating bar. The device still knows where it is.
            capturesWithObstacle += obstacle != null
            return LiveFrame(byteArrayOf(pixel.toByte()), bounds, 500, 1000, ByteArray(512) { pixel.toByte() })
        }
        override fun holdFor(screen: Screen, operation: LiveOperation): LiveHold? {
            val target = footprint(operation) ?: return null
            val covering = obstacle ?: return null
            if (!overlaps(target, covering)) return null
            coveredChecks++
            return LiveHold.COVERED
        }
        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            val target = footprint(operation)
            if (target != null && obstacle?.let { overlaps(target, it) } == true) {
                blockedAttempts++
                return Execution.Failed("Covered")
            }
            executionCaptureHadObstacle += capturesWithObstacle.last()
            executions += operation
            pixel = 100
            return Execution.Applied
        }
        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { speech = onSpeech }
        override suspend fun transcribe(itemId: String): String = itemId
        override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice = LiveAppChoice.Current
        override suspend fun decide(input: LiveObservation): LiveDecision {
            inputs += input
            return decisions.removeFirst()
        }
        override suspend fun speak(message: String) { spoken += message }
        override fun interrupt() = Unit
        override fun listen(enabled: Boolean) = Unit
        override fun close() = Unit
    }

    private fun footprint(operation: LiveOperation): Box? = when (operation) {
        is LiveOperation.Gesture -> Box(min(operation.x, operation.endX), min(operation.y, operation.endY),
            max(operation.x, operation.endX) + 1, max(operation.y, operation.endY) + 1)
        is LiveOperation.Semantic -> (operation.action as? Action.Tap)?.target?.bounds
        else -> null
    }

    private fun overlaps(a: Box, b: Box) = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    @Test fun coveringBarKeepsTheRawTapTargetVisibleUntilAFreshSafeDispatch() = runTest {
        val f = Fixture(this)
        val expected = Box(600, 1200, 601, 1201)
        f.obstacle = Box(590, 1190, 620, 1220)
        f.decisions.addAll(listOf(LiveDecision.TapAt(ImagePoint(500, 500)), LiveDecision.Done("Done")))
        f.runner.start("Tap the blue icon")
        advanceTimeBy(350)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertNotNull(f.state.review)
        assertEquals(expected, f.state.liveTarget)
        assertTrue(f.executions.isEmpty())

        f.runner.approve(f.state)
        runCurrent()
        assertEquals(expected, f.state.liveTarget)
        advanceTimeBy(600)
        assertTrue(f.coveredChecks > 0)
        assertEquals(expected, f.state.liveTarget)
        assertTrue(f.executions.isEmpty())
        assertEquals(0, f.blockedAttempts)

        f.obstacle = null
        advanceTimeBy(4500)
        assertEquals(listOf(LiveOperation.Gesture(600, 1200)), f.executions)
        assertEquals(listOf(false), f.executionCaptureHadObstacle)
        assertEquals(0, f.blockedAttempts)
        assertEquals(1, f.inputs.last().history.size)
        assertEquals(listOf("Done"), f.spoken)
        assertNull(f.state.liveTarget)
        f.runner.stop()
    }

    @Test fun reverseSwipeBoundsCoverBothEndpointsInReviewAndPreview() = runTest {
        val f = Fixture(this)
        val expected = Box(300, 800, 900, 1600)
        f.decisions.addAll(listOf(
            LiveDecision.Swipe(ImagePoint(800, 700), ImagePoint(200, 300)), LiveDecision.Done("Done"),
        ))
        f.runner.start("Swipe the visible content")
        advanceTimeBy(350)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertNotNull(f.state.review)
        assertEquals(expected, f.state.liveTarget)
        assertTrue(f.executions.isEmpty())
        f.runner.approve(f.state)
        runCurrent()
        assertEquals(expected, f.state.liveTarget)
        advanceTimeBy(4500)
        assertEquals(listOf(LiveOperation.Gesture(899, 1599, 300, 800)), f.executions)
        assertNull(f.state.liveTarget)
        f.runner.stop()
    }

    @Test fun rawTapAtEachWindowCornerHasANonemptyExclusiveBounds() = runTest {
        for ((point, expected) in listOf(
            ImagePoint(0, 0) to Box(100, 200, 101, 201),
            ImagePoint(1000, 1000) to Box(1099, 2199, 1100, 2200),
        )) {
            val f = Fixture(this)
            f.decisions += LiveDecision.TapAt(point)
            f.runner.start("Tap the visible icon")
            advanceTimeBy(350)
            assertEquals(Phase.REVIEW, f.state.phase)
            assertEquals(expected, f.state.liveTarget)
            assertTrue(f.executions.isEmpty())
            f.runner.stop()
            assertNull(f.state.liveTarget)
        }
    }

    @Test fun namedTapPreviewUsesTheExactElementBounds() = runTest {
        val control = Element(7, listOf("Discover"), Box(240, 480, 580, 700), clickable = true)
        val f = Fixture(this, listOf(control))
        f.decisions.addAll(listOf(LiveDecision.Tap(control.id), LiveDecision.Done("Done")))
        f.runner.start("Open Discover")
        advanceTimeBy(350)
        assertEquals(Phase.RUNNING, f.state.phase)
        assertEquals(control.bounds, f.state.liveTarget)
        assertTrue(f.executions.isEmpty())
        advanceTimeBy(4500)
        assertEquals(listOf(LiveOperation.Semantic(Action.Tap(control))), f.executions)
        assertEquals(listOf("Done"), f.spoken)
        assertNull(f.state.liveTarget)
        f.runner.stop()
    }

    @Test fun stoppingPausingOrVoiceCancellationClearsThePendingTarget() = runTest {
        for (kind in listOf("stop", "pause", "voice")) {
            val f = Fixture(this)
            f.decisions += LiveDecision.TapAt(ImagePoint(500, 500))
            f.runner.start("Tap the blue icon")
            advanceTimeBy(350)
            assertEquals(Phase.REVIEW, f.state.phase)
            assertNotNull(f.state.liveTarget)
            when (kind) {
                "stop" -> f.runner.stop()
                "pause" -> f.runner.pause()
                else -> f.speech(SpeechSignal.Started)
            }
            runCurrent()
            assertNull(f.state.liveTarget)
            assertTrue(f.executions.isEmpty())
            if (kind == "stop") assertEquals(Phase.STOPPED, f.state.phase)
            if (kind == "pause") assertEquals(Phase.PAUSED, f.state.phase)
            if (kind != "stop") f.runner.stop()
        }
    }

    @Test fun askingForFreshInputClearsThePreviouslyApprovedTarget() = runTest {
        val f = Fixture(this)
        val question = "What should I do next?"
        f.decisions.addAll(listOf(LiveDecision.TapAt(ImagePoint(500, 500)), LiveDecision.Ask(question)))
        f.runner.start("Tap the blue icon")
        advanceTimeBy(350)
        assertEquals(Phase.REVIEW, f.state.phase)
        assertNotNull(f.state.liveTarget)
        f.runner.approve(f.state)
        advanceTimeBy(4500)
        assertEquals(1, f.executions.size)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(listOf(question), f.spoken)
        assertNull(f.state.liveTarget)
        f.runner.stop()
    }
}
