package dev.androidfly.engine.live

import dev.androidfly.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveRunnerTest {
    private val clock = AppInfo("时钟", "com.android.deskclock")
    private val bounds = Box(0, 0, 1000, 2000)
    private val world = Element(1, listOf("世界时钟"), Box(100, 1510, 300, 1710), clickable = true)
    private val watch = Element(2, listOf("秒表"), Box(300, 1510, 500, 1710), clickable = true)
    private val start = Element(3, listOf("开始"), Box(300, 1000, 500, 1200), clickable = true)
    private val delete = Element(4, listOf("删除"), Box(300, 1200, 500, 1400), clickable = true)
    private val tabs = listOf(world, watch, start, delete)

    private inner class Fixture(val scope: CoroutineScope) : LiveModel, LiveDevice {
        var current = screen(2)
        var apply = true
        var unlocked = true
        var captureCount = 0
        var approvals = 0
        var closes = 0
        var ended = 0
        var interrupted = 0
        var mic = false
        var pixel = 0
        lateinit var speech: (SpeechSignal) -> Unit
        val decisions = ArrayDeque<LiveDecision>()
        val actions = mutableListOf<Int>()
        val inputs = mutableListOf<LiveObservation>()
        val spoken = mutableListOf<String>()
        var state = TaskState()
        var beforeDecision: suspend (Int) -> Unit = {}
        var beforeSpeak: suspend () -> Unit = {}
        var beforeCapture: (Int) -> Unit = {}
        var afterAction: ((Screen, Action.Tap) -> Screen)? = null
        val runner = LiveRunner(scope, clock, this, this, Pace.FAST, { unlocked },
            { state = it; if (it.phase == Phase.REVIEW) approvals++ }, { ended++ })

        fun screen(selected: Int) = Screen(clock.packageName,
            tabs.map { it.copy(tab = it.id in 1..2, selected = it.id == selected, clickable = it.id != selected) }, windowId = 7)
        override fun observe() = current
        override suspend fun capture(screen: Screen): LiveFrame {
            beforeCapture(++captureCount)
            return LiveFrame(byteArrayOf(pixel.toByte()), bounds, 500, 1000, ByteArray(512) { pixel.toByte() })
        }
        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            val tap = (operation as LiveOperation.Semantic).action as Action.Tap
            actions += tap.target.id
            if (apply) current = afterAction?.invoke(current, tap) ?: screen(tap.target.id)
            return Execution.Applied
        }
        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { speech = onSpeech }
        override suspend fun transcribe(itemId: String) = itemId
        override suspend fun decide(input: LiveObservation): LiveDecision {
            inputs += input
            val plan = decisions.removeFirst()
            beforeDecision(inputs.size)
            return plan
        }
        override fun interrupt() { interrupted++ }
        override suspend fun speak(message: String) { spoken += message; beforeSpeak() }
        override fun listen(enabled: Boolean) { mic = enabled }
        override fun close() { mic = false; closes++ }
        fun say(text: String) { speech(SpeechSignal.Started); speech(SpeechSignal.Committed(text)) }
    }

    @Test fun twoStepsUseFreshScreensAndOneSpokenTurnWithoutManualReviews() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("已返回秒表")))
        f.runner.start("")
        runCurrent()
        assertTrue(f.mic)
        assertEquals(0, f.captureCount)
        f.say("先点世界时钟，再点秒表。")
        advanceTimeBy(3000)
        assertEquals(listOf(1, 2), f.actions)
        assertEquals(0, f.approvals)
        assertEquals(listOf(2, 1, 2), f.inputs.map { it.screen.elements.single(Element::selected).id })
        assertEquals(listOf(0, 1, 2), f.inputs.map { it.history.size })
        assertTrue(f.captureCount >= 5)
        assertEquals(listOf("已返回秒表"), f.spoken)
        assertTrue(f.mic)
        advanceTimeBy(26_000)
        assertEquals(Phase.DONE, f.state.phase)
        assertFalse(f.mic)
        assertEquals(1, f.closes)
        assertEquals(1, f.ended)
    }

    @Test fun backgroundUpdatesDoNotPreventAnUnchangedNamedTabButMovingTheTabDoes() = runTest {
        for (moved in listOf(false, true)) {
            val f = Fixture(this)
            f.beforeDecision = change@{ count ->
                if (!moved && count > 1) return@change
                f.pixel += 50
                f.current = f.current.copy(elements = f.current.elements.map { element ->
                    when {
                        moved && element.id == 1 -> element.copy(bounds = element.bounds.copy(left = element.bounds.left + 1))
                        element.id == 3 -> element.copy(labels = listOf("Current time ${f.pixel}"))
                        else -> element
                    }
                })
            }
            f.decisions.addAll(if (moved) List(3) { LiveDecision.Tap(1) }
                else listOf(LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("Done")))
            val request = "请查看不同地区的时间，再打开测量经过时间的界面。"
            f.runner.start(request)
            advanceTimeBy(5000)
            assertEquals(request, f.inputs.first().goal)
            if (moved) {
                assertTrue(f.actions.isEmpty())
                assertEquals(Phase.FAILED, f.state.phase)
            } else {
                assertEquals(listOf(1, 2), f.actions)
                assertEquals(listOf("Done"), f.spoken)
            }
            f.runner.stop()
        }
    }

    @Test fun ambiguousSpeechGoesToTheModelAndItsQuestionSurvivesTheAnswer() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Ask("你想查看世界时间还是秒表？")
        f.runner.start("")
        runCurrent()
        f.say("5点秒钟")
        advanceTimeBy(2500)
        assertEquals(Phase.ASKING, f.state.phase)
        assertTrue(f.actions.isEmpty())
        assertEquals("5点秒钟", f.inputs.single().goal)
        assertTrue(f.mic)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("已切换")))
        f.say("看全球各地的时间")
        advanceTimeBy(2500)
        assertEquals("你想查看世界时间还是秒表？", f.inputs[1].question)
        assertEquals(listOf(1), f.actions)
        f.runner.stop()
    }

    @Test fun aTabAnimationCanPrecedeItsSelectedFlagWithoutRepeatingTheTap() = runTest {
        val f = Fixture(this)
        f.apply = false
        f.beforeCapture = { number ->
            if (number == 3) f.pixel = 90
            if (number == 4) {
                f.current = f.screen(1)
                f.apply = true
            }
        }
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("已完成")))
        f.runner.start("先点世界时钟，再点秒表。")
        advanceTimeBy(5000)
        assertEquals(listOf(1, 2), f.actions)
        assertEquals(listOf("已完成"), f.spoken)
        assertEquals(2, f.state.steps.size)
        f.runner.stop()
    }

    @Test fun aChangedImageAloneDoesNotVerifyANamedTab() = runTest {
        val f = Fixture(this)
        f.apply = false
        f.beforeCapture = { if (it >= 3) f.pixel = 100 }
        f.decisions += LiveDecision.Tap(1)
        f.runner.start("先点世界时钟，再点秒表。")
        advanceTimeBy(5000)
        assertEquals(Phase.FAILED, f.state.phase)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.steps.isEmpty())
    }

    @Test fun aParaphrasedTypedGoalCanDriveTwoModelChoicesWithoutNamingControls() = runTest {
        val f = Fixture(this)
        val request = "先看看各地的时间，然后进入测量经过时间的界面。"
        assertFalse(request.contains("世界时钟"))
        assertFalse(request.contains("秒表"))
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("已切换")))
        f.runner.start(request)
        advanceTimeBy(4000)
        assertEquals(listOf(1, 2), f.actions)
        assertEquals(listOf(2, 1, 2), f.inputs.map { it.screen.elements.single(Element::selected).id })
        assertEquals(listOf(0, 1, 2), f.inputs.map { it.history.size })
        assertTrue(f.inputs.all { it.goal == request })
        assertEquals(listOf("已切换"), f.spoken)
        assertEquals(0, f.approvals)
        f.runner.stop()
    }

    @Test fun repeatedVerifiedTabGetsOneReplanAndNeverFabricatesCompletion() = runTest {
        for (recover in listOf(true, false)) {
            val f = Fixture(this)
            f.decisions.addAll(listOf(
                LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Tap(1),
                if (recover) LiveDecision.Done("Done") else LiveDecision.Tap(1),
            ))
            f.runner.start("先看看各地的时间，然后进入测量经过时间的界面。")
            advanceTimeBy(5000)
            assertEquals(listOf(1, 2), f.actions)
            assertEquals(4, f.inputs.size)
            assertEquals(2, f.inputs[2].history.size)
            assertEquals(f.inputs[2].history, f.inputs[3].history)
            if (recover) {
                assertEquals(listOf("Done"), f.spoken)
            } else {
                assertEquals(Phase.FAILED, f.state.phase)
                assertEquals(2, f.state.steps.size)
                assertTrue(f.spoken.isEmpty())
            }
            f.runner.stop()
        }
    }

    @Test fun modelMayAnswerWithoutTappingAndCanAskAfterVerifiedSteps() = runTest {
        val answer = Fixture(this)
        val request = "请比较世界时钟和秒表的用途，不要操作屏幕。"
        answer.decisions += LiveDecision.Done("两个界面的用途不同。")
        answer.runner.start(request)
        advanceTimeBy(2000)
        assertTrue(answer.actions.isEmpty())
        assertEquals(request, answer.inputs.single().goal)
        assertEquals(listOf("两个界面的用途不同。"), answer.spoken)
        answer.runner.stop()

        val mixed = Fixture(this)
        mixed.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Ask("What next?")))
        mixed.runner.start("先点世界时钟，再点秒表，然后看一下计时结果。")
        advanceTimeBy(3500)
        assertEquals(2, mixed.inputs.last().history.size)
        assertEquals(Phase.ASKING, mixed.state.phase)
        mixed.runner.stop()
    }

    @Test fun voiceSupersedesEvenANonCancellableOldDecisionAndPersistsContext() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("已留在秒表")))
        f.beforeDecision = { if (it == 1) withContext(NonCancellable) { delay(2200) } }
        f.runner.start("打开世界时钟")
        advanceTimeBy(400)
        f.speech(SpeechSignal.Started)
        advanceTimeBy(200)
        f.speech(SpeechSignal.Committed("改成留在秒表"))
        advanceTimeBy(4000)
        assertEquals(2, f.inputs.size)
        assertEquals("打开世界时钟", f.inputs.last().previousGoal)
        assertEquals("改成留在秒表", f.inputs.last().goal)
        assertTrue(f.actions.isEmpty())
        assertEquals(listOf("已留在秒表"), f.spoken)
        f.say("停止。")
        runCurrent()
        assertFalse(f.mic)
        assertEquals(Phase.STOPPED, f.state.phase)
    }

    @Test fun aLocalOnsetFreezesThePreviewEvenBeforeServerVadArrives() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Tap(1)
        f.runner.start("点世界时钟")
        advanceTimeBy(380)
        f.runner.localSpeechStarted()
        advanceTimeBy(1600)
        assertTrue(f.actions.isEmpty())
        assertEquals(Phase.PAUSED, f.state.phase)
        f.say("停止")
        runCurrent()
        assertEquals(Phase.STOPPED, f.state.phase)
    }

    @Test fun emptySpeechDoesNotDispatchOrAskTheModelAndTheTaskCanResume() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Tap(1)
        f.runner.start("Show the current time in different places")
        advanceTimeBy(340)
        f.say("")
        advanceTimeBy(1000)
        assertEquals(Phase.PAUSED, f.state.phase)
        assertTrue(f.actions.isEmpty())
        assertEquals(1, f.inputs.size)
        assertTrue(f.mic)

        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.say("继续")
        advanceTimeBy(2500)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun providerInterpretsNaturalPauseResumeAndStopWithoutLosingTheTask() = runTest {
        val f = Fixture(this)
        val original = "Show me the current times in different places."
        val pause = "Could you hold that thought for a bit?"
        val resume = "Please carry on with the earlier request."
        val stop = "I think we're all finished for now."
        f.decisions.addAll(listOf(
            LiveDecision.Tap(1), LiveDecision.Pause, LiveDecision.Resume,
            LiveDecision.Tap(1), LiveDecision.Done("Done"),
        ))
        f.runner.start(original)
        advanceTimeBy(340)
        f.say(pause)
        advanceTimeBy(1500)
        assertEquals(Phase.PAUSED, f.state.phase)
        assertTrue(f.actions.isEmpty())
        assertTrue(f.mic)
        assertEquals(pause, f.inputs[1].goal)
        assertEquals(original, f.inputs[1].previousGoal)

        f.say(resume)
        advanceTimeBy(3000)
        assertEquals(resume, f.inputs[2].goal)
        assertEquals(listOf(1), f.actions)
        assertEquals(original, f.inputs.last().goal)
        assertEquals(listOf("Done"), f.spoken)

        f.decisions += LiveDecision.Stop
        f.say(stop)
        advanceTimeBy(1200)
        assertEquals(stop, f.inputs.last().goal)
        assertEquals(Phase.STOPPED, f.state.phase)
        assertFalse(f.mic)
        assertEquals(1, f.closes)
        assertEquals(1, f.ended)
    }

    @Test fun stoppingTheStopwatchIsAnAppActionRatherThanStoppingTheSession() = runTest {
        val f = Fixture(this)
        f.current = f.current.copy(elements = f.current.elements.map {
            if (it.id == start.id) it.copy(labels = listOf("停止")) else it
        })
        f.afterAction = { screen, tap ->
            screen.copy(elements = screen.elements.map {
                if (it.id == tap.target.id) it.copy(labels = listOf("开始")) else it
            })
        }
        f.decisions.addAll(listOf(LiveDecision.Tap(start.id), LiveDecision.Done("已停止秒表。")))
        f.runner.start("")
        runCurrent()
        f.say("请停止秒表的计时")
        advanceTimeBy(3000)
        assertEquals(listOf(start.id), f.actions)
        assertEquals(listOf("已停止秒表。"), f.spoken)
        assertTrue(f.mic)
        assertNotEquals(Phase.STOPPED, f.state.phase)
        f.runner.stop()
    }

    @Test fun manualPauseMutesAndIgnoresLateSpeechUntilExplicitResume() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("Tap World clock")
        advanceTimeBy(360)
        f.runner.pause()
        assertFalse(f.mic)
        f.say("start")
        advanceTimeBy(1500)
        assertTrue(f.actions.isEmpty())
        f.runner.resume()
        advanceTimeBy(1800)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.mic)
        assertEquals("Tap World clock", f.inputs.last().goal)
        f.runner.stop()
    }

    @Test fun voicePauseStillHearsResumeAndStopsOnVoiceDuringSpokenFeedback() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(1), LiveDecision.Done("完成")))
        f.beforeSpeak = { delay(8000) }
        f.runner.start("点世界时钟")
        advanceTimeBy(340)
        f.say("等一下。")
        advanceTimeBy(1500)
        assertTrue(f.actions.isEmpty())
        assertEquals(Phase.PAUSED, f.state.phase)
        assertTrue(f.mic)
        f.say("继续")
        advanceTimeBy(2000)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("完成"), f.spoken)
        f.say("Stop!")
        runCurrent()
        assertEquals(Phase.STOPPED, f.state.phase)
        assertFalse(f.mic)
        advanceUntilIdle()
        assertEquals(1, f.ended)
    }

    @Test fun previousApprovalCannotAuthorizeAnotherReview() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(4), LiveDecision.Tap(4)))
        f.runner.start("Tap delete")
        advanceTimeBy(600)
        val stale = f.state
        assertEquals(Phase.REVIEW, stale.phase)
        f.say("Tap delete again")
        advanceTimeBy(700)
        assertEquals(Phase.REVIEW, f.state.phase)
        f.runner.approve(stale)
        advanceTimeBy(800)
        assertTrue(f.actions.isEmpty())
        assertEquals(2, f.approvals)
        f.runner.stop()
        assertFalse(f.mic)
    }

    @Test fun unchangedEffectFailsClosedAndNeverRetriesTheSameTap() = runTest {
        val f = Fixture(this)
        f.apply = false
        f.decisions += LiveDecision.Tap(1)
        f.runner.start("Tap World clock")
        advanceTimeBy(4000)
        assertEquals(Phase.FAILED, f.state.phase)
        assertTrue(f.state.message.contains("verify"))
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.steps.isEmpty())
        assertTrue(f.spoken.isEmpty())
    }

    @Test fun switchedOrProtectedWindowIsNeverCapturedOrOperated() = runTest {
        val f = Fixture(this)
        f.current = f.current.copy(packageName = "different.app")
        f.runner.start("Tap World clock")
        runCurrent()
        assertEquals(Phase.FAILED, f.state.phase)
        assertEquals(0, f.captureCount)
        val other = Fixture(this)
        other.current = other.current.copy(elements = listOf(delete.copy(password = true)))
        other.runner.start("Tap delete")
        runCurrent()
        assertEquals(0, other.captureCount)
        assertFalse(other.mic)
    }

    @Test fun windowChangeWhileAwaitingPlanningInvalidatesResult() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Tap(1)
        f.beforeDecision = { f.current = f.current.copy(packageName = "com.android.settings") }
        f.runner.start("Tap World clock")
        advanceTimeBy(3000)
        assertEquals(Phase.FAILED, f.state.phase)
        assertTrue(f.actions.isEmpty())
        assertEquals(1, f.captureCount)
    }

    @Test fun freshFrameInvalidatesPixelOperationAndRequiresReplanning() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.TapAt(ImagePoint(900, 400)), LiveDecision.Ask("Which tab?")))
        f.runner.start("Tap the blue icon")
        advanceTimeBy(400)
        assertEquals(Phase.REVIEW, f.state.phase)
        f.pixel = 40
        f.runner.approve(f.state)
        advanceTimeBy(1000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertTrue(f.actions.isEmpty())
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.say("World clock")
        advanceTimeBy(2000)
        assertEquals("Which tab?", f.inputs.last().question)
        assertEquals(listOf(1), f.actions)
        f.runner.stop()
    }
}
