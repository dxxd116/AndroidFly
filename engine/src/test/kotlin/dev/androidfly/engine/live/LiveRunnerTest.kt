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
        var failedCaptures = 0
        var approvals = 0
        var connects = 0
        var closes = 0
        var ended = 0
        var interrupted = 0
        var mic = false
        var pixel = 0
        var missing = false
        var transientWindow = false
        override var requiresHiddenKeyboard = false
        var hold: LiveHold? = null
        var holdTargetId: Int? = null
        lateinit var speech: (SpeechSignal) -> Unit
        val decisions = ArrayDeque<LiveDecision>()
        val actions = mutableListOf<Int>()
        val inputs = mutableListOf<LiveObservation>()
        val spoken = mutableListOf<String>()
        val transcripts = mutableMapOf<String, String>()
        val transcribedItems = mutableListOf<String>()
        val stopConfirmations = mutableListOf<String>()
        val observedHolds = mutableListOf<Pair<Int?, LiveHold>>()
        var state = TaskState()
        var beforeDecision: suspend (Int) -> Unit = {}
        var beforeTranscribe: suspend (String) -> Unit = {}
        var beforeSpeak: suspend () -> Unit = {}
        var beforeCapture: (Int) -> Unit = {}
        var afterAction: ((Screen, Action.Tap) -> Screen)? = null
        var plan: ((LiveObservation) -> LiveDecision)? = null
        var confirmedStop = true
        var executionResult: Execution = Execution.Applied
        val runner = LiveRunner(scope, clock, this, this, Pace.FAST, { unlocked },
            { state = it; if (it.phase == Phase.REVIEW) approvals++ }, { ended++ })

        fun screen(selected: Int) = Screen(clock.packageName,
            tabs.map { it.copy(tab = it.id in 1..2, selected = it.id == selected, clickable = it.id != selected) }, windowId = 7)
        override val windowInterrupted: Boolean get() = transientWindow
        override fun observe(): Screen? = if (missing) null else current
        override fun holdFor(screen: Screen, operation: LiveOperation): LiveHold? {
            val tap = (operation as? LiveOperation.Semantic)?.action as? Action.Tap
            val reason = hold.takeIf { holdTargetId == null || tap?.target?.id == holdTargetId }
            if (reason != null) observedHolds += tap?.target?.id to reason
            return reason
        }
        override suspend fun capture(screen: Screen): LiveFrame? {
            beforeCapture(++captureCount)
            if (failedCaptures > 0) {
                failedCaptures--
                return null
            }
            return LiveFrame(byteArrayOf(pixel.toByte()), bounds, 500, 1000, ByteArray(512) { pixel.toByte() })
        }
        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            val tap = (operation as LiveOperation.Semantic).action as Action.Tap
            actions += tap.target.id
            if (executionResult != Execution.Applied) return executionResult
            if (apply) current = afterAction?.invoke(current, tap) ?: screen(tap.target.id)
            return Execution.Applied
        }
        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { connects++; speech = onSpeech }
        override suspend fun transcribe(itemId: String): String {
            transcribedItems += itemId
            beforeTranscribe(itemId)
            val text = transcripts[itemId] ?: itemId
            return if (text.contains("[inaudible]", ignoreCase = true)) "" else text
        }
        override suspend fun confirmStop(itemId: String): Boolean {
            stopConfirmations += itemId
            return confirmedStop
        }
        override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice = error("No app catalog")
        override suspend fun decide(input: LiveObservation): LiveDecision {
            inputs += input
            val selected = plan?.invoke(input) ?: decisions.removeFirst()
            beforeDecision(inputs.size)
            return selected
        }
        override fun interrupt() { interrupted++ }
        override suspend fun speak(message: String) { spoken += message; beforeSpeak() }
        override fun listen(enabled: Boolean) { mic = enabled }
        override fun close() { mic = false; closes++ }
        fun say(text: String) { speech(SpeechSignal.Started); speech(SpeechSignal.Committed(text)) }
        fun sayItem(itemId: String, transcript: String) {
            transcripts[itemId] = transcript
            speech(SpeechSignal.Started)
            speech(SpeechSignal.Committed(itemId))
        }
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
        assertTrue(f.state.phase.active)
        assertTrue(f.mic)
        assertEquals(0, f.closes)
        assertEquals(0, f.ended)
        f.runner.stop()
    }

    @Test fun idleListeningAnswersClarificationsAndPausesStayOpenUntilStopped() = runTest {
        for (waiting in listOf("listening", "answered", "clarification", "manual pause", "voice pause")) {
            val f = Fixture(this)
            f.runner.start("")
            runCurrent()
            when (waiting) {
                "answered" -> {
                    f.decisions += LiveDecision.Done("First answer")
                    f.say("Describe the screen")
                    advanceTimeBy(1_500)
                }
                "clarification" -> {
                    f.decisions += LiveDecision.Ask("Which tab?")
                    f.say("Open a tab")
                    advanceTimeBy(1_500)
                }
                "manual pause" -> f.runner.pause()
                "voice pause" -> {
                    f.say("pause")
                    runCurrent()
                }
            }
            val phase = f.state.phase
            assertEquals(waiting, if (waiting == "clarification") Phase.ASKING else
                if (waiting.endsWith("pause")) Phase.PAUSED else Phase.RUNNING, phase)
            val captures = f.captureCount
            val decisions = f.inputs.size
            advanceTimeBy(125_000)
            assertEquals(waiting, phase, f.state.phase)
            assertEquals(waiting, captures, f.captureCount)
            assertEquals(waiting, decisions, f.inputs.size)
            assertEquals(waiting, 0, f.closes)
            assertEquals(waiting, 0, f.ended)
            assertEquals(waiting, waiting != "manual pause", f.mic)

            when (waiting) {
                "manual pause" -> f.runner.resume()
                "voice pause" -> {
                    f.say("resume")
                    runCurrent()
                }
            }
            f.decisions += LiveDecision.Done("Follow-up answer")
            f.say("Describe this screen")
            advanceTimeBy(1_500)
            assertEquals(waiting, "Follow-up answer", f.spoken.last())
            assertEquals(waiting, 1, f.connects)
            assertTrue(waiting, f.mic)
            f.runner.stop()
        }
    }

    @Test fun speechItemFollowsOnlyItsOwnGoalAcrossMultipleStepsAndNoise() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Typed done")))
        f.runner.start("View world time")
        advanceTimeBy(2500)
        assertEquals(listOf(null, null), f.inputs.map { it.speechItemId })

        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Tap(1), LiveDecision.Done("Voice done")))
        f.sayItem("voice-a", "Open the stopwatch, then return to world time")
        advanceTimeBy(3500)
        assertEquals(listOf("voice-a", "voice-a", "voice-a"), f.inputs.drop(2).map { it.speechItemId })
        assertEquals(listOf(1, 2, 1), f.actions)

        val priorInputs = f.inputs.size
        for ((itemId, transcript) in listOf("noise-empty" to "", "noise-inaudible" to "[inaudible]")) {
            f.sayItem(itemId, transcript)
            advanceTimeBy(1000)
            assertEquals(priorInputs, f.inputs.size)
            assertEquals(listOf(1, 2, 1), f.actions)
            assertTrue(f.stopConfirmations.isEmpty())
        }
        f.decisions += LiveDecision.Done("Next done")
        f.sayItem("voice-b", "Describe the current screen")
        advanceTimeBy(1500)
        assertEquals("voice-b", f.inputs.last().speechItemId)
        assertEquals(listOf("Typed done", "Voice done", "Next done"), f.spoken)
        f.runner.stop()
    }

    @Test fun pausingAndResumingASpokenGoalKeepsItsOriginalSpeechItem() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(
            LiveDecision.Tap(1), LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("Done"),
        ))
        f.runner.start("")
        runCurrent()
        f.sayItem("voice-original", "View world time and then the stopwatch")
        advanceTimeBy(340)
        assertEquals("voice-original", f.inputs.single().speechItemId)
        f.runner.pause()
        assertFalse(f.mic)
        assertTrue(f.actions.isEmpty())
        f.runner.resume()
        advanceTimeBy(3500)
        assertEquals(listOf(1, 2), f.actions)
        assertTrue(f.inputs.all { it.speechItemId == "voice-original" })
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun spokenPauseAndResumeDoNotReplaceTheOriginalGoalAudio() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("")
        runCurrent()
        f.sayItem("voice-original", "View world time")
        advanceTimeBy(340)
        f.sayItem("pause-command", "等一下")
        runCurrent()
        assertEquals(Phase.PAUSED, f.state.phase)
        assertTrue(f.actions.isEmpty())
        f.sayItem("resume-command", "继续")
        advanceTimeBy(3500)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.inputs.all { it.speechItemId == "voice-original" })
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun aClarificationAnswerUsesItsOwnAudioWithoutReusingThePriorItem() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Ask("Which tab?"), LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("")
        runCurrent()
        f.sayItem("voice-question", "Open a clock tab")
        advanceTimeBy(1200)
        assertEquals(Phase.ASKING, f.state.phase)
        f.sayItem("voice-answer", "World clock")
        advanceTimeBy(3000)
        assertEquals(listOf("voice-question", "voice-answer", "voice-answer"), f.inputs.map { it.speechItemId })
        assertEquals("Which tab?", f.inputs[1].question)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("Which tab?", "Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun noiseDuringASpokenGoalNeverReplacesTheOriginalSpeechItem() = runTest {
        for ((itemId, transcript) in listOf("noise-empty" to "", "noise-inaudible" to "[inaudible]")) {
            val f = Fixture(this)
            f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
            f.runner.start("")
            runCurrent()
            f.sayItem("voice-original", "View world time")
            advanceTimeBy(340)
            assertEquals("voice-original", f.inputs.single().speechItemId)
            f.sayItem(itemId, transcript)
            advanceTimeBy(3500)
            assertEquals(listOf(1), f.actions)
            assertTrue(f.inputs.all { it.speechItemId == "voice-original" })
            assertTrue(f.inputs.none { it.speechItemId == itemId })
            assertTrue(f.stopConfirmations.isEmpty())
            assertEquals(listOf("Done"), f.spoken)
            f.runner.stop()
        }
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
            f.plan = { input ->
                when (input.history.size) {
                    0 -> LiveDecision.Tap(1)
                    1 -> LiveDecision.Tap(2)
                    else -> LiveDecision.Done("Done")
                }
            }
            val request = "请查看不同地区的时间，再打开测量经过时间的界面。"
            f.runner.start(request)
            advanceTimeBy(5000)
            assertEquals(request, f.inputs.first().goal)
            if (moved) {
                assertTrue(f.actions.isEmpty())
                assertTrue(f.state.phase.active)
                assertTrue(f.inputs.size >= 3)
                f.beforeDecision = {}
                advanceTimeBy(5000)
            }
            assertEquals(listOf(1, 2), f.actions)
            assertEquals(listOf("Done"), f.spoken)
            f.runner.stop()
        }
    }

    @Test fun openingKeyboardBeforeVoiceIsNotATakeoverButTouchDuringAnActionPauses() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        f.runner.outsideTouch()
        f.current = f.current.copy(keyboardVisible = true)
        assertTrue(f.mic)
        assertEquals(Phase.RUNNING, f.state.phase)
        f.decisions += LiveDecision.Tap(1)
        f.say("Switch views")
        advanceTimeBy(340)
        f.runner.outsideTouch()
        advanceTimeBy(2000)
        assertFalse(f.mic)
        assertEquals(Phase.PAUSED, f.state.phase)
        assertTrue(f.actions.isEmpty())
        f.runner.stop()
    }

    @Test fun aSlowPageGetsLocalChecksBeforeAnotherDecision() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(List(4) { LiveDecision.Wait } + listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("Switch views")
        advanceTimeBy(10_000)
        assertTrue(f.actions.isEmpty())
        assertTrue(f.state.phase.active)
        assertTrue(f.captureCount > f.inputs.size)
        advanceTimeBy(8000)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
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

    @Test fun slowTabSelectionIsVerifiedWithoutRepeatingTheAcceptedTap() = runTest {
        val f = Fixture(this)
        f.afterAction = { previous, tap ->
            if (tap.target.id == 1) {
                launch {
                    delay(3_600)
                    f.current = f.screen(1)
                }
                previous
            } else {
                f.screen(tap.target.id)
            }
        }
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.runner.start("Show world time, then open the stopwatch")
        advanceTimeBy(3_500)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.steps.isEmpty())
        assertEquals(1, f.inputs.size)
        advanceTimeBy(5_000)
        assertEquals(listOf(1, 2), f.actions)
        assertEquals(2, f.inputs.last().history.size)
        assertEquals(listOf("Done"), f.spoken)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        f.runner.stop()
    }

    @Test fun aChangedImageAloneDoesNotVerifyANamedTab() = runTest {
        val f = Fixture(this)
        f.apply = false
        f.beforeCapture = { if (it >= 3) f.pixel = 100 }
        f.decisions += LiveDecision.Tap(1)
        f.runner.start("先点世界时钟，再点秒表。")
        advanceTimeBy(12_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.steps.isEmpty())
        assertTrue(f.mic)
        assertEquals(0, f.closes)
        f.runner.stop()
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
                assertEquals(Phase.ASKING, f.state.phase)
                assertEquals(2, f.state.steps.size)
                assertTrue(f.spoken.isEmpty())
                assertTrue(f.mic)
                assertEquals(0, f.closes)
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
        f.say("结束实时控制")
        runCurrent()
        assertFalse(f.mic)
        assertEquals(Phase.STOPPED, f.state.phase)
    }

    @Test fun aLocalOnsetFreezesThePreviewThenRecoversWhenServerVadNeverArrives() = runTest {
        for (slowDecision in listOf(false, true)) {
            val f = Fixture(this)
            f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
            f.beforeDecision = { if (slowDecision && it == 1) withContext(NonCancellable) { delay(2200) } }
            f.runner.start("点世界时钟")
            advanceTimeBy(380)
            f.runner.localSpeechStarted()
            advanceTimeBy(1100)
            assertTrue(f.actions.isEmpty())
            advanceTimeBy(4500)
            assertEquals(listOf(1), f.actions)
            assertEquals(listOf("Done"), f.spoken)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
    }

    @Test fun emptySpeechResumesTheActiveGoalWithoutTreatingNoiseAsARequest() = runTest {
        val f = Fixture(this)
        val original = "Show the current time in different places"
        f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
        f.runner.start(original)
        advanceTimeBy(340)
        f.say("")
        runCurrent()
        assertTrue(f.actions.isEmpty())
        advanceTimeBy(4000)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        assertTrue(f.inputs.all { it.goal == original })
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun noiseAfterAnAppliedActionRetainsVerificationAndNeverRepeatsTheTap() = runTest {
        for (serverVad in listOf(false, true)) {
            val f = Fixture(this)
            f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
            f.afterAction = { _, tap ->
                f.missing = true
                f.transientWindow = true
                f.screen(tap.target.id)
            }
            f.runner.start("View the time in different places")
            advanceTimeBy(900)
            assertEquals(listOf(1), f.actions)
            assertTrue(f.state.steps.isEmpty())
            if (serverVad) f.say("") else f.runner.localSpeechStarted()
            advanceTimeBy(1500)
            assertEquals(listOf(1), f.actions)
            assertTrue(f.state.steps.isEmpty())
            f.missing = false
            f.transientWindow = false
            advanceTimeBy(4500)
            assertEquals(listOf(1), f.actions)
            assertEquals(1, f.inputs.last().history.size)
            assertEquals(listOf("Done"), f.spoken)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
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
        assertTrue(f.inputs.last().allowSessionControls)
        assertEquals(Phase.PAUSED, f.state.phase)
        assertEquals("Possible stop · paused", f.state.message)
        assertFalse(f.mic)
        assertEquals(0, f.closes)
        assertEquals(0, f.ended)
        val inputs = f.inputs.size
        f.runner.resume()
        advanceTimeBy(1500)
        assertTrue(f.mic)
        assertEquals(inputs, f.inputs.size)
        assertEquals(listOf(1), f.actions)
        assertEquals(1, f.connects)
        f.decisions += LiveDecision.Done("Ready")
        f.say("Describe the current display")
        advanceTimeBy(1500)
        assertEquals("Ready", f.spoken.last())
        assertEquals(1, f.connects)
        f.say("Stop Live")
        runCurrent()
        assertEquals(Phase.STOPPED, f.state.phase)
        assertFalse(f.mic)
        assertEquals(1, f.closes)
        assertEquals(1, f.ended)
    }

    @Test fun shortVoiceStopsPauseAndResumeListeningWithoutReplayingTheOldGoal() = runTest {
        for (word in listOf("stop", "Stop!", "停止", "停止。", "cancel")) {
            val f = Fixture(this)
            f.decisions += LiveDecision.Tap(1)
            f.beforeDecision = { if (it == 1) withContext(NonCancellable) { delay(2200) } }
            f.runner.start("View the time in different places")
            advanceTimeBy(340)
            assertEquals(1, f.inputs.size)
            assertFalse(f.inputs.single().allowSessionControls)
            f.say(word)
            runCurrent()
            assertEquals(listOf(word), f.stopConfirmations)
            assertEquals(word, Phase.PAUSED, f.state.phase)
            assertEquals("Heard stop · paused", f.state.message)
            assertFalse(f.mic)
            assertEquals(0, f.closes)
            assertEquals(0, f.ended)
            f.say("继续")
            advanceTimeBy(500)
            assertEquals(Phase.PAUSED, f.state.phase)
            assertFalse(f.mic)

            f.runner.resume()
            advanceTimeBy(3000)
            assertTrue(f.mic)
            assertTrue(f.actions.isEmpty())
            assertEquals(1, f.inputs.size)
            assertEquals(1, f.connects)
            f.decisions += LiveDecision.Done("Ready")
            f.say("Describe the current screen")
            advanceTimeBy(1500)
            assertEquals("Ready", f.spoken.last())
            assertTrue(f.inputs.last().allowSessionControls)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
    }

    @Test fun unconfirmedShortStopClearsTheOldGoalAndWaitsForANewInstruction() = runTest {
        for (activeGoal in listOf(false, true)) {
            val f = Fixture(this)
            val oldGoal = "View world time"
            val freshGoal = "Describe the current screen"
            f.confirmedStop = false
            f.plan = { if (it.goal == oldGoal) LiveDecision.Tap(1) else LiveDecision.Done("Ready") }
            f.beforeDecision = { if (activeGoal && it == 1) withContext(NonCancellable) { delay(2200) } }
            f.runner.start(if (activeGoal) oldGoal else "")
            if (activeGoal) advanceTimeBy(340) else runCurrent()
            val priorInputs = f.inputs.size
            val priorCaptures = f.captureCount
            f.sayItem("false-stop", "stop")
            advanceTimeBy(3000)
            assertEquals(listOf("false-stop"), f.stopConfirmations)
            assertTrue(f.actions.isEmpty())
            assertEquals(priorInputs, f.inputs.size)
            assertEquals(priorCaptures, f.captureCount)
            assertTrue(f.state.phase.active)
            assertTrue(f.mic)
            assertEquals(0, f.closes)
            assertEquals(1, f.connects)

            f.sayItem("fresh-voice", freshGoal)
            advanceTimeBy(2000)
            assertTrue(f.actions.isEmpty())
            assertEquals(freshGoal, f.inputs.last().goal)
            assertEquals("fresh-voice", f.inputs.last().speechItemId)
            assertEquals(listOf("Ready"), f.spoken)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
    }

    @Test fun explicitEndSessionPhrasesNeverRequireShortStopConfirmation() = runTest {
        for (phrase in listOf("Stop Live", "end the session", "结束实时控制")) {
            val f = Fixture(this)
            f.confirmedStop = false
            f.runner.start("")
            runCurrent()
            f.sayItem("end-item", phrase)
            runCurrent()
            assertTrue(f.stopConfirmations.isEmpty())
            assertTrue(f.actions.isEmpty())
            assertEquals(Phase.STOPPED, f.state.phase)
            assertFalse(f.mic)
            assertEquals(1, f.closes)
            assertEquals(1, f.ended)
        }
    }

    @Test fun unexpectedProviderStopOnTypedOrLaterStepStillPausesWithoutReplaying() = runTest {
        for (afterStep in listOf(false, true)) {
            val f = Fixture(this)
            f.decisions.addAll(if (afterStep) listOf(LiveDecision.Tap(1), LiveDecision.Stop) else listOf(LiveDecision.Stop))
            f.runner.start("View the time in different places")
            advanceTimeBy(2000)
            assertFalse(f.inputs.last().allowSessionControls)
            assertEquals(Phase.PAUSED, f.state.phase)
            assertEquals("Possible stop · paused", f.state.message)
            assertFalse(f.mic)
            assertEquals(0, f.closes)
            val completed = if (afterStep) listOf(1) else emptyList()
            assertEquals(completed, f.actions)
            val inputs = f.inputs.size
            f.runner.resume()
            advanceTimeBy(1800)
            assertEquals(completed, f.actions)
            assertEquals(inputs, f.inputs.size)
            assertTrue(f.mic)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
    }

    @Test fun sessionControlsAreOffForTypedAndLaterDecisionsIncludingAReplan() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("Typed done")))
        f.runner.start("View world time and then open the stopwatch")
        advanceTimeBy(3000)
        assertEquals(listOf(false, false, false), f.inputs.map { it.allowSessionControls })

        f.beforeDecision = { count ->
            if (count == 4) f.current = f.current.copy(elements = f.current.elements.map {
                if (it.id == 1) it.copy(bounds = it.bounds.copy(left = it.bounds.left + 1)) else it
            })
        }
        f.decisions.addAll(listOf(
            LiveDecision.Tap(1), LiveDecision.Tap(1), LiveDecision.Tap(2), LiveDecision.Done("Voice done"),
        ))
        f.say("切换到世界时钟，然后返回秒表")
        advanceTimeBy(6000)
        assertEquals(listOf(true, false, false, false), f.inputs.drop(3).map { it.allowSessionControls })
        assertEquals(listOf(1, 2, 1, 2), f.actions)
        assertEquals(listOf("Typed done", "Voice done"), f.spoken)
        f.runner.stop()
    }

    @Test fun shortStopDuringAReviewInvalidatesTheApprovalBeforeResuming() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Tap(4)
        f.runner.start("Tap delete")
        advanceTimeBy(350)
        assertEquals(Phase.REVIEW, f.state.phase)
        val oldReview = f.state
        f.say("cancel")
        runCurrent()
        assertEquals(Phase.PAUSED, f.state.phase)
        assertFalse(f.mic)
        f.runner.approve(oldReview)
        f.runner.resume()
        advanceTimeBy(1800)
        assertTrue(f.actions.isEmpty())
        assertEquals(1, f.inputs.size)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun shortStopInterruptsSpokenFeedbackAndResumeDoesNotReplayIt() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Done("Done")
        f.beforeSpeak = { delay(8000) }
        f.runner.start("Describe the current screen")
        advanceTimeBy(500)
        assertEquals(listOf("Done"), f.spoken)
        val priorInterruptions = f.interrupted
        f.say("Stop!")
        runCurrent()
        assertEquals(Phase.PAUSED, f.state.phase)
        assertEquals("Heard stop · paused", f.state.message)
        assertFalse(f.mic)
        assertTrue(f.interrupted > priorInterruptions)
        assertEquals(0, f.closes)

        f.runner.resume()
        advanceTimeBy(9000)
        assertEquals(listOf("Done"), f.spoken)
        assertEquals(1, f.inputs.size)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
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

    @Test fun resumeWhileWaitingForAnAnswerRestoresTheQuestionWithoutRepeatingTheRequest() = runTest {
        val f = Fixture(this)
        val prompt = "Which tab?"
        f.decisions.addAll(listOf(LiveDecision.Ask(prompt), LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("Open the tab")
        advanceTimeBy(1000)
        assertEquals(Phase.ASKING, f.state.phase)
        f.runner.pause()
        f.runner.windowObscured(true)
        val captures = f.captureCount
        f.runner.resume()
        advanceTimeBy(2000)
        assertTrue(f.mic)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(prompt, f.state.message)
        assertEquals(listOf(prompt), f.spoken)
        assertEquals(1, f.inputs.size)
        assertEquals(captures, f.captureCount)
        assertTrue(f.actions.isEmpty())

        f.say("World clock")
        advanceTimeBy(3000)
        assertEquals(prompt, f.inputs[1].question)
        assertEquals("Open the tab", f.inputs[1].previousGoal)
        assertEquals(listOf(1), f.actions)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun aVoicePausedCallKeepsTheResumeControlWhileCovered() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        f.say("pause")
        runCurrent()
        f.runner.windowObscured(true)
        assertEquals(Phase.PAUSED, f.state.phase)
        assertFalse(f.mic)
        f.runner.resume()
        assertTrue(f.mic)
        assertEquals(Phase.RUNNING, f.state.phase)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun voicePauseStillHearsResumeAndEndsExplicitlyDuringSpokenFeedback() = runTest {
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
        f.say("Stop Live")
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

    @Test fun expiredReviewKeepsListeningAndCannotAuthorizeTheOldStep() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Tap(4)
        f.runner.start("Tap delete")
        advanceTimeBy(1_000)
        val expired = f.state
        assertEquals(Phase.REVIEW, expired.phase)
        advanceTimeBy(61_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertTrue(f.actions.isEmpty())
        assertTrue(f.mic)
        assertEquals(0, f.closes)

        val captures = f.captureCount
        val decisions = f.inputs.size
        f.runner.approve(expired)
        advanceTimeBy(2_000)
        assertEquals(captures, f.captureCount)
        assertEquals(decisions, f.inputs.size)
        assertTrue(f.actions.isEmpty())

        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.sayItem("new-request", "Choose world clock")
        advanceTimeBy(3_500)
        assertEquals(listOf(1), f.actions)
        assertEquals("new-request", f.inputs.last().speechItemId)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        f.runner.stop()
    }

    @Test fun invalidChoicesWaitForANewInstructionWithoutClosingTheCall() = runTest {
        for (failure in listOf("stale", "disabled")) {
            val f = Fixture(this)
            if (failure == "stale") {
                f.decisions.addAll(List(3) { LiveDecision.Tap(999) })
            } else {
                f.current = f.current.copy(elements = f.current.elements.map {
                    if (it.id == 1) it.copy(enabled = false) else it
                })
                f.decisions += LiveDecision.Tap(1)
            }
            f.runner.start("Open world clock")
            advanceTimeBy(4_000)
            assertEquals(failure, Phase.ASKING, f.state.phase)
            assertTrue(failure, f.actions.isEmpty())
            assertTrue(failure, f.state.steps.isEmpty())
            assertTrue(failure, f.mic)
            assertEquals(failure, 0, f.closes)
            val captures = f.captureCount
            val decisions = f.inputs.size
            advanceTimeBy(10_000)
            assertEquals(failure, captures, f.captureCount)
            assertEquals(failure, decisions, f.inputs.size)

            f.current = f.screen(2)
            f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
            f.sayItem("new-$failure", "Choose world clock")
            advanceTimeBy(3_500)
            assertEquals(failure, listOf(1), f.actions)
            assertEquals(failure, 1, f.connects)
            assertEquals(failure, 0, f.closes)
            f.runner.stop()
        }
    }

    @Test fun rejectedInputWaitsForANewInstructionWithoutRetrying() = runTest {
        val f = Fixture(this)
        f.executionResult = Execution.Failed("Input could not be delivered")
        f.decisions += LiveDecision.Tap(1)
        f.runner.start("Open world clock")
        advanceTimeBy(3_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.steps.isEmpty())
        assertTrue(f.mic)
        assertEquals(0, f.closes)
        val captures = f.captureCount
        val decisions = f.inputs.size
        advanceTimeBy(10_000)
        assertEquals(captures, f.captureCount)
        assertEquals(decisions, f.inputs.size)
        assertEquals(listOf(1), f.actions)

        f.executionResult = Execution.Applied
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.sayItem("new-request", "Choose world clock")
        advanceTimeBy(3_500)
        assertEquals(listOf(1, 1), f.actions)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        f.runner.stop()
    }

    @Test fun unchangedEffectKeepsListeningWithoutRetryingUntilANewInstruction() = runTest {
        val f = Fixture(this)
        f.apply = false
        f.decisions += LiveDecision.Tap(1)
        f.runner.start("Tap World clock")
        advanceTimeBy(12_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertTrue(listOf("verif", "confirm", "result").any { f.state.message.contains(it, ignoreCase = true) })
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.steps.isEmpty())
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        assertEquals(0, f.ended)
        assertTrue(f.mic)

        val captures = f.captureCount
        val decisions = f.inputs.size
        advanceTimeBy(120_000)
        assertEquals(captures, f.captureCount)
        assertEquals(decisions, f.inputs.size)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.mic)

        f.sayItem("noise", "[inaudible]")
        advanceTimeBy(500)
        f.sayItem("resume", "continue")
        advanceTimeBy(2_000)
        assertEquals(captures, f.captureCount)
        assertEquals(decisions, f.inputs.size)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.phase.active)
        assertTrue(f.mic)

        f.apply = true
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.sayItem("new-request", "Choose world clock")
        advanceTimeBy(3_500)
        assertEquals(listOf(1, 1), f.actions)
        assertEquals(1, f.inputs.last().history.size)
        assertEquals("new-request", f.inputs.last().speechItemId)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        assertTrue(f.mic)
        f.runner.stop()
    }

    @Test fun modelPauseWhileVerifyingAnAcceptedActionCannotReplayThatAction() = runTest {
        val f = Fixture(this)
        f.apply = false
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Pause))
        f.runner.start("Show world time")
        advanceTimeBy(1000)
        assertEquals(listOf(1), f.actions)
        f.say("Could you give me a moment before going on?")
        advanceTimeBy(1000)
        assertEquals(Phase.PAUSED, f.state.phase)
        f.say("continue")
        advanceTimeBy(12_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(listOf(1), f.actions)
        assertTrue(f.state.steps.isEmpty())
        assertEquals(2, f.inputs.size)
        f.runner.stop()
    }

    @Test fun turnTimeoutWhileTranscribingAllowsTheNextInstructionWithoutResumingOldWork() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        f.beforeTranscribe = { throw LiveFailure("No reply", turnOnly = true) }
        f.say("First")
        runCurrent()
        assertEquals(Phase.ASKING, f.state.phase)
        assertTrue(f.mic)
        assertTrue(f.actions.isEmpty())
        f.beforeTranscribe = {}
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.say("Choose world clock")
        advanceTimeBy(3000)
        assertEquals(listOf(1), f.actions)
        assertEquals(1, f.connects)
        assertEquals(0, f.closes)
        f.runner.stop()
    }

    @Test fun separateInstructionsDoNotAccumulateATerminalSessionActionLimit() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        repeat(2 * MAX_STEPS + 1) { index ->
            f.decisions.addAll(listOf(LiveDecision.Tap(index % 2 + 1), LiveDecision.Done("Done")))
            f.say("Select the other tab")
            advanceTimeBy(2000)
            assertEquals("Done", f.state.message)
        }
        assertEquals(2 * MAX_STEPS + 1, f.actions.size)
        assertEquals(1, f.connects)
        assertTrue(f.mic)
        f.runner.stop()
    }

    @Test fun unresponsiveAppStillEndsTheSessionAfterRepeatedWaits() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(List(5) { LiveDecision.Wait })
        f.runner.start("Wait for the page")
        advanceTimeBy(45_000)
        assertEquals(Phase.FAILED, f.state.phase)
        assertTrue(f.state.message.contains("respond", ignoreCase = true))
        assertTrue(f.actions.isEmpty())
        assertFalse(f.mic)
        assertEquals(1, f.closes)
        assertEquals(1, f.ended)
    }

    @Test fun providerFailureAndPhoneLockStillEndTheSession() = runTest {
        val failed = Fixture(this)
        failed.runner.start("")
        runCurrent()
        failed.speech(SpeechSignal.Failed("Realtime connection ended"))
        runCurrent()
        assertEquals(Phase.FAILED, failed.state.phase)
        assertFalse(failed.mic)
        assertEquals(1, failed.closes)
        assertEquals(1, failed.ended)

        val locked = Fixture(this)
        locked.decisions += LiveDecision.Tap(1)
        locked.beforeDecision = { locked.unlocked = false }
        locked.runner.start("Open world clock")
        advanceTimeBy(2_000)
        assertEquals(Phase.FAILED, locked.state.phase)
        assertTrue(locked.actions.isEmpty())
        assertFalse(locked.mic)
        assertEquals(1, locked.closes)
        assertEquals(1, locked.ended)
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

    @Test fun transientMissingWindowBeforeDispatchWaitsAndExecutesOnceAfterRecovery() = runTest {
        val f = Fixture(this)
        f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
        f.beforeDecision = { if (it == 1) { f.missing = true; f.transientWindow = true } }
        f.runner.start("View the time in different places")
        advanceTimeBy(1800)
        assertTrue(f.actions.isEmpty())
        assertNotEquals(Phase.FAILED, f.state.phase)
        assertNotEquals(Phase.STOPPED, f.state.phase)
        assertTrue(f.mic)

        f.missing = false
        f.transientWindow = false
        advanceTimeBy(4500)
        assertEquals(listOf(1), f.actions)
        assertEquals(1, f.inputs.last().history.size)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun committedSpeechFinishesTranscribingButWaitsForCoverToClearBeforeActing() = runTest {
        val f = Fixture(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val goal = "View world time"
        f.beforeTranscribe = { itemId ->
            if (itemId == "voice-covered") {
                started.complete(Unit)
                release.await()
            }
        }
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("")
        runCurrent()
        f.sayItem("voice-covered", goal)
        runCurrent()
        assertTrue(started.isCompleted)
        f.missing = true
        f.transientWindow = true
        f.runner.windowObscured(true)
        assertFalse(f.mic)
        release.complete(Unit)
        advanceTimeBy(1500)
        assertTrue(f.actions.isEmpty())
        assertTrue(f.inputs.isEmpty())
        assertEquals(0, f.captureCount)
        assertEquals(0, f.closes)

        f.missing = false
        f.transientWindow = false
        f.runner.windowObscured(false)
        advanceTimeBy(4000)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf(goal, goal), f.inputs.map { it.goal })
        assertEquals(listOf("voice-covered", "voice-covered"), f.inputs.map { it.speechItemId })
        assertTrue(f.transcribedItems.all { it == "voice-covered" })
        assertEquals(listOf("Done"), f.spoken)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun speechNotCommittedBeforeARealCoverCanNeverAuthorizeAnAction() = runTest {
        for (deliveredWhileCovered in listOf(false, true)) {
            val f = Fixture(this)
            f.runner.start("")
            runCurrent()
            f.transcripts["late-commit"] = "View world time"
            f.speech(SpeechSignal.Started)
            f.missing = true
            f.transientWindow = true
            f.runner.windowObscured(true)
            if (deliveredWhileCovered) f.speech(SpeechSignal.Committed("late-commit"))
            advanceTimeBy(1000)
            assertTrue(f.actions.isEmpty())
            assertTrue(f.inputs.isEmpty())
            assertEquals(0, f.captureCount)

            f.missing = false
            f.transientWindow = false
            f.runner.windowObscured(false)
            if (!deliveredWhileCovered) f.speech(SpeechSignal.Committed("late-commit"))
            advanceTimeBy(1500)
            assertTrue(f.transcribedItems.isEmpty())
            assertTrue(f.inputs.isEmpty())
            assertTrue(f.actions.isEmpty())
            assertTrue(f.mic)
            assertEquals(0, f.closes)
            f.runner.stop()
        }
    }

    @Test fun longOverlayMutesAndResumesWithoutRepeatingTheStepOrUsingHiddenSpeech() = runTest {
        val f = Fixture(this)
        f.afterAction = { _, action ->
            f.missing = true
            f.transientWindow = true
            f.screen(action.target.id)
        }
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("World clock")
        advanceTimeBy(1500)
        assertEquals(listOf(1), f.actions)
        f.runner.windowObscured(true)
        assertFalse(f.mic)
        val count = f.captureCount
        f.say("Stop Live")
        advanceTimeBy(4500)
        assertEquals(count, f.captureCount)
        assertEquals(0, f.closes)
        f.missing = false
        f.transientWindow = false
        f.runner.windowObscured(false)
        advanceTimeBy(2000)
        assertTrue(f.mic)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        assertEquals(1, f.inputs.last().history.size)
        f.runner.stop()
    }

    @Test fun coveredPendingGoalSurvivesMoreThanFiveMinutesAndCompletesAfterRestore() = runTest {
        val f = Fixture(this)
        f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
        f.beforeDecision = { if (it == 1) { f.missing = true; f.transientWindow = true } }
        f.runner.start("View the time in different places")
        advanceTimeBy(350)
        assertEquals(1, f.inputs.size)
        assertTrue(f.actions.isEmpty())
        f.runner.windowObscured(true)
        assertFalse(f.mic)
        val captures = f.captureCount
        advanceTimeBy(6 * 60_000L)
        assertTrue(f.state.phase.active)
        assertEquals(0, f.closes)
        assertEquals(0, f.ended)
        assertTrue(f.actions.isEmpty())
        assertEquals(captures, f.captureCount)

        f.missing = false
        f.transientWindow = false
        f.runner.windowObscured(false)
        advanceTimeBy(5000)
        assertTrue(f.mic)
        assertEquals(listOf(1), f.actions)
        assertEquals(1, f.inputs.last().history.size)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun coveredListeningSurvivesInactivityAndAcceptsVoiceAfterRestore() = runTest {
        val f = Fixture(this)
        f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
        f.runner.start("")
        runCurrent()
        assertTrue(f.mic)
        f.missing = true
        f.transientWindow = true
        f.runner.windowObscured(true)
        assertFalse(f.mic)
        f.say("结束实时控制")
        advanceTimeBy(75_000)
        assertTrue(f.state.phase.active)
        assertEquals(0, f.closes)
        assertEquals(0, f.captureCount)
        assertTrue(f.inputs.isEmpty())

        f.missing = false
        f.transientWindow = false
        f.runner.windowObscured(false)
        runCurrent()
        assertTrue(f.mic)
        f.say("View the time in different places")
        advanceTimeBy(4000)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun repeatedCaptureFailuresRecoverBeforeAndAfterDispatchWithoutReplay() = runTest {
        for (failAfterDispatch in listOf(false, true)) {
            val f = Fixture(this)
            f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
            if (failAfterDispatch) {
                f.afterAction = { _, tap ->
                    f.failedCaptures = 5
                    f.screen(tap.target.id)
                }
            } else f.failedCaptures = 5
            f.runner.start("View the time in different places")
            advanceTimeBy(20_000)
            assertEquals("afterDispatch=$failAfterDispatch", listOf(1), f.actions)
            assertTrue(f.captureCount >= 8)
            assertEquals(0, f.failedCaptures)
            assertEquals(1, f.inputs.last().history.size)
            assertEquals(listOf("Done"), f.spoken)
            f.runner.stop()
        }
    }

    @Test fun obscuredApprovalMustUseAFreshSnapshotAfterTheTargetChanges() = runTest {
        for (approvalMoment in listOf("none", "covered", "before")) {
            val f = Fixture(this)
            f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(4) else LiveDecision.Done("Done") }
            f.runner.start("Tap the requested control")
            advanceTimeBy(350)
            assertEquals(Phase.REVIEW, f.state.phase)
            val oldReview = f.state
            if (approvalMoment == "before") {
                f.runner.approve(oldReview)
                runCurrent()
            }
            f.missing = true
            f.transientWindow = true
            f.runner.windowObscured(true)
            if (approvalMoment == "covered") f.runner.approve(oldReview)
            val captures = f.captureCount
            advanceTimeBy(75_000)
            assertTrue(f.state.phase.active)
            assertEquals(0, f.closes)
            assertEquals(captures, f.captureCount)
            assertTrue(f.actions.isEmpty())
            assertFalse(f.mic)

            f.current = f.current.copy(elements = f.current.elements.map {
                if (it.id == 4) it.copy(labels = listOf("发送"), bounds = it.bounds.copy(left = it.bounds.left + 20)) else it
            })
            f.missing = false
            f.transientWindow = false
            f.runner.windowObscured(false)
            advanceTimeBy(2500)
            assertTrue(f.actions.isEmpty())
            assertEquals(Phase.REVIEW, f.state.phase)
            val freshReview = f.state
            assertNotSame(oldReview, freshReview)
            f.runner.approve(oldReview)
            advanceTimeBy(700)
            assertTrue(f.actions.isEmpty())
            assertEquals(Phase.REVIEW, f.state.phase)

            f.runner.approve(freshReview)
            advanceTimeBy(3000)
            assertEquals(listOf(4), f.actions)
            assertEquals(listOf("Done"), f.spoken)
            f.runner.stop()
        }
    }

    @Test fun clearingAnObstructionCannotUndoAnExplicitPause() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        f.runner.windowObscured(true)
        f.runner.pause()
        f.runner.windowObscured(false)
        assertFalse(f.mic)
        assertEquals(Phase.PAUSED, f.state.phase)
        f.runner.resume()
        assertTrue(f.mic)
        f.runner.stop()
    }

    @Test fun projectionWaitsForKeyboardDismissalWithoutSharingAnyImages() = runTest {
        val f = Fixture(this)
        f.requiresHiddenKeyboard = true
        f.current = f.current.copy(keyboardVisible = true)
        f.decisions.addAll(listOf(LiveDecision.Tap(1), LiveDecision.Done("Done")))
        f.runner.start("World clock")
        advanceTimeBy(4000)
        assertEquals(0, f.captureCount)
        assertTrue(f.actions.isEmpty())
        assertTrue(f.mic)
        f.current = f.current.copy(keyboardVisible = false)
        advanceTimeBy(3000)
        assertEquals(listOf(1), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun transientMissingWindowAfterDispatchVerifiesWithoutRepeatingTheAppliedAction() = runTest {
        val f = Fixture(this)
        f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
        f.afterAction = { _, tap ->
            f.missing = true
            f.transientWindow = true
            f.screen(tap.target.id)
        }
        f.runner.start("View the time in different places")
        advanceTimeBy(2100)
        assertEquals(listOf(1), f.actions)
        assertEquals(1, f.inputs.size)
        assertTrue(f.state.steps.isEmpty())
        assertNotEquals(Phase.FAILED, f.state.phase)
        assertNotEquals(Phase.STOPPED, f.state.phase)

        f.missing = false
        f.transientWindow = false
        advanceTimeBy(4500)
        assertEquals(listOf(1), f.actions)
        assertEquals(1, f.inputs.last().history.size)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun focusAndCoveredHoldsPreserveCompletedHistoryAndNeverReplayIt() = runTest {
        for (reason in listOf(LiveHold.FOCUS, LiveHold.COVERED)) {
            val f = Fixture(this)
            f.hold = reason
            f.holdTargetId = 2
            f.plan = {
                when (it.history.size) {
                    0 -> LiveDecision.Tap(1)
                    1 -> LiveDecision.Tap(2)
                    else -> LiveDecision.Done("Done")
                }
            }
            f.runner.start("First look at world time, then open the stopwatch")
            advanceTimeBy(2200)
            assertEquals(listOf(1), f.actions)
            assertEquals(1, f.state.steps.size)
            assertTrue(f.observedHolds.contains(2 to reason))
            assertNotEquals(Phase.FAILED, f.state.phase)
            assertNotEquals(Phase.STOPPED, f.state.phase)

            f.hold = null
            advanceTimeBy(4500)
            assertEquals(listOf(1, 2), f.actions)
            assertEquals(2, f.inputs.last().history.size)
            assertEquals(listOf("Done"), f.spoken)
            f.runner.stop()
        }
    }

    @Test fun changedTargetAfterAReleaseRequiresAFreshApproval() = runTest {
        val f = Fixture(this)
        f.plan = { if (it.history.isEmpty()) LiveDecision.Tap(4) else LiveDecision.Done("Done") }
        f.runner.start("Tap the requested control")
        advanceTimeBy(350)
        assertEquals(Phase.REVIEW, f.state.phase)
        val oldReview = f.state
        f.runner.approve(oldReview)
        runCurrent()
        f.hold = LiveHold.FOCUS
        f.holdTargetId = 4
        advanceTimeBy(1500)
        assertTrue(f.actions.isEmpty())
        assertTrue(f.observedHolds.contains(4 to LiveHold.FOCUS))

        f.current = f.current.copy(elements = f.current.elements.map {
            if (it.id == 4) it.copy(labels = listOf("发送"), bounds = it.bounds.copy(left = it.bounds.left + 20)) else it
        })
        f.hold = null
        advanceTimeBy(2000)
        assertEquals(Phase.REVIEW, f.state.phase)
        val newReview = f.state
        assertNotSame(oldReview, newReview)
        f.runner.approve(oldReview)
        advanceTimeBy(700)
        assertTrue(f.actions.isEmpty())
        assertEquals(Phase.REVIEW, f.state.phase)

        f.runner.approve(newReview)
        advanceTimeBy(3000)
        assertEquals(listOf(4), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun explicitVoiceAndManualStopDuringAHoldPreventAllLaterDispatch() = runTest {
        for (voice in listOf(false, true)) {
            val f = Fixture(this)
            f.hold = LiveHold.COVERED
            f.plan = { LiveDecision.Tap(1) }
            f.runner.start("View the time in different places")
            advanceTimeBy(1300)
            assertTrue(f.observedHolds.any { it.second == LiveHold.COVERED })
            assertTrue(f.actions.isEmpty())
            if (voice) f.say("end the session") else f.runner.stop()
            runCurrent()
            assertEquals(Phase.STOPPED, f.state.phase)
            assertFalse(f.mic)
            f.hold = null
            advanceTimeBy(3000)
            assertTrue(f.actions.isEmpty())
            assertEquals(1, f.closes)
            assertEquals(1, f.ended)
        }
    }

    @Test fun voiceRedirectionDuringAHoldDiscardsThePreviouslyPlannedAction() = runTest {
        val f = Fixture(this)
        val original = "View the time in different places"
        val redirect = "请留在当前页面。"
        f.hold = LiveHold.FOCUS
        f.plan = { if (it.goal == original) LiveDecision.Tap(1) else LiveDecision.Done("Done") }
        f.runner.start(original)
        advanceTimeBy(1300)
        assertTrue(f.observedHolds.any { it.second == LiveHold.FOCUS })
        f.say(redirect)
        advanceTimeBy(1000)
        assertTrue(f.actions.isEmpty())

        f.hold = null
        advanceTimeBy(3500)
        assertTrue(f.actions.isEmpty())
        assertEquals(redirect, f.inputs.last().goal)
        assertEquals(original, f.inputs.last().previousGoal)
        assertEquals(listOf("Done"), f.spoken)
        f.runner.stop()
    }

    @Test fun protectedOrDifferentWindowsStopAfterAHoldWithoutCapturingThem() = runTest {
        for (kind in listOf("different", "permission", "password")) {
            val f = Fixture(this)
            f.hold = LiveHold.COVERED
            f.plan = { LiveDecision.Tap(1) }
            f.runner.start("View the time in different places")
            advanceTimeBy(1300)
            assertTrue(f.actions.isEmpty())
            assertTrue(f.observedHolds.any { it.second == LiveHold.COVERED })
            f.current = when (kind) {
                "different" -> f.current.copy(packageName = "com.android.settings")
                "permission" -> f.current.copy(packageName = "com.android.permissioncontroller")
                else -> f.current.copy(elements = listOf(delete.copy(password = true)))
            }
            val priorCaptures = f.captureCount
            f.hold = null
            advanceTimeBy(2500)
            assertEquals(kind, Phase.FAILED, f.state.phase)
            assertTrue(f.actions.isEmpty())
            assertEquals(priorCaptures, f.captureCount)
            assertFalse(f.mic)
        }
    }

    @Test fun missingWindowWithoutAnInterruptionSignalStopsWithoutDispatch() = runTest {
        val f = Fixture(this)
        f.plan = { LiveDecision.Tap(1) }
        f.beforeDecision = { if (it == 1) { f.missing = true; f.transientWindow = false } }
        f.runner.start("View the time in different places")
        advanceTimeBy(2500)
        assertEquals(Phase.FAILED, f.state.phase)
        assertTrue(f.actions.isEmpty())
        assertFalse(f.mic)
    }

    @Test fun protectedWindowRevealedAfterATransientNullIsNeverCaptured() = runTest {
        val f = Fixture(this)
        f.plan = { LiveDecision.Tap(1) }
        f.beforeDecision = { if (it == 1) { f.missing = true; f.transientWindow = true } }
        f.runner.start("View the time in different places")
        advanceTimeBy(1300)
        assertNotEquals(Phase.FAILED, f.state.phase)
        assertTrue(f.actions.isEmpty())

        f.current = f.current.copy(packageName = "com.android.permissioncontroller")
        f.missing = false
        f.transientWindow = false
        val priorCaptures = f.captureCount
        advanceTimeBy(2500)
        assertEquals(Phase.FAILED, f.state.phase)
        assertEquals(priorCaptures, f.captureCount)
        assertTrue(f.actions.isEmpty())
        assertFalse(f.mic)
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
