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
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveAutomaticAppTest {
    private val clock = AppInfo("时钟", "com.android.deskclock")
    private val wechat = AppInfo("微信", "com.tencent.mm")
    private val reader = AppInfo("阅读器", "example.reader")
    private val bounds = Box(0, 0, 1000, 2000)

    private inner class Fixture(scope: CoroutineScope) : LiveDevice, LiveModel {
        var catalog = (1..130).map { AppInfo("Other $it", "example.other.app$it") } + listOf(wechat, reader, clock)
        var selected: AppInfo? = null
        var current: Screen? = null
        var pending: AppInfo? = null
        var delayedLaunch = false
        var missing = false
        var transientWindow = false
        var mic = false
        var connects = 0
        var closes = 0
        var ends = 0
        var state = TaskState()
        var beforeChoice: suspend (Int) -> Unit = {}
        val choices = ArrayDeque<LiveAppChoice>()
        val decisions = ArrayDeque<LiveDecision>()
        val requests = mutableListOf<LiveAppRequest>()
        val observations = mutableListOf<LiveObservation>()
        val launches = mutableListOf<AppInfo>()
        val captures = mutableListOf<String>()
        val actions = mutableListOf<Pair<String, Int>>()
        val unboundWindowCalls = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        val transcripts = mutableMapOf<String, String>()
        var afterAction: ((Screen, Action.Tap) -> Screen)? = null
        lateinit var speech: (SpeechSignal) -> Unit
        val runner = LiveRunner(scope, null, this, this, Pace.FAST, { true }, { state = it }, { ends++ })

        override val apps: List<AppInfo> get() = catalog
        override val windowInterrupted: Boolean get() = transientWindow
        override fun observe(): Screen? {
            if (selected == null) unboundWindowCalls += "observe"
            return if (missing) null else current
        }
        override suspend fun capture(screen: Screen): LiveFrame {
            if (selected == null) unboundWindowCalls += "capture"
            captures += screen.packageName
            return LiveFrame(byteArrayOf(screen.windowId.toByte()), bounds, 500, 1000,
                ByteArray(512) { screen.windowId.toByte() })
        }
        override fun holdFor(screen: Screen, operation: LiveOperation): LiveHold? {
            if (selected == null) unboundWindowCalls += "hold"
            return null
        }
        override fun switchApp(app: AppInfo): Execution {
            launches += app
            selected = app
            if (delayedLaunch) {
                pending = app
                missing = true
                transientWindow = true
            } else current = page(app)
            return Execution.Applied
        }
        fun finishLaunch() {
            current = page(requireNotNull(pending))
            pending = null
            missing = false
            transientWindow = false
        }
        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            if (selected == null) unboundWindowCalls += "execute"
            val tap = (operation as? LiveOperation.Semantic)?.action as? Action.Tap
                ?: return Execution.Failed("Unexpected action")
            actions += screen.packageName to tap.target.id
            current = afterAction?.invoke(screen, tap) ?: screen.copy(elements = screen.elements.map {
                if (it.tab) it.copy(selected = it.id == tap.target.id, clickable = it.id != tap.target.id) else it
            })
            return Execution.Applied
        }
        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { connects++; speech = onSpeech }
        override suspend fun transcribe(itemId: String): String = transcripts[itemId] ?: itemId
        override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice {
            requests += input
            val choice = choices.removeFirst()
            beforeChoice(requests.size)
            return choice
        }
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

    private fun page(app: AppInfo): Screen {
        val labels = when (app) {
            clock -> listOf("闹钟", "世界时钟")
            wechat -> listOf("通讯录", "聊天")
            else -> listOf("首页", "文章")
        }
        val window = when (app) { clock -> 10; wechat -> 20; else -> 30 }
        return Screen(app.packageName, listOf(
            Element(1, listOf(labels[0]), Box(100, 1500, 300, 1700), selected = true, tab = true),
            Element(2, listOf(labels[1]), Box(300, 1500, 500, 1700), clickable = true, tab = true),
        ), windowId = window)
    }

    @Test fun typedGoalUsesTheFullCatalogBeforeAnyWindowAndLaunchesWithoutAnExtraStep() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        val goal = "看看不同地区当前的时间"
        assertFalse(goal.contains(clock.name))
        f.delayedLaunch = true
        f.choices += LiveAppChoice.Open(clock)
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.beforeChoice = { release.await() }
        f.runner.start(goal)
        advanceTimeBy(600)
        assertNull(f.runner.currentApp)
        assertEquals(1, f.requests.size)
        val request = f.requests.single()
        assertEquals(goal, request.goal)
        assertNull(request.current)
        assertNull(request.speechItemId)
        assertTrue(request.history.isEmpty())
        assertTrue(request.apps.containsAll(f.catalog))
        assertEquals(f.catalog.size, request.apps.size)
        assertTrue(f.catalog.indexOf(clock) > 100)
        assertTrue(f.unboundWindowCalls.isEmpty())
        assertTrue(f.launches.isEmpty())
        assertTrue(f.captures.isEmpty())

        release.complete(Unit)
        advanceTimeBy(1500)
        assertEquals(listOf(clock), f.launches)
        assertFalse(f.mic)
        assertTrue(f.captures.isEmpty())
        assertTrue(f.actions.isEmpty())
        f.finishLaunch()
        advanceTimeBy(4500)
        assertEquals(clock, f.runner.currentApp)
        assertEquals(listOf(clock.packageName to 2), f.actions)
        assertEquals(listOf(clock, clock), f.observations.map { it.target })
        assertEquals(listOf(clock.packageName, clock.packageName), f.observations.map { it.screen.packageName })
        assertEquals(listOf(0, 1), f.observations.map { it.history.size })
        assertTrue(f.observations.all { it.goal == goal && it.speechItemId == null })
        assertEquals(listOf("Done"), f.spoken)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun spokenGoalWithoutAnAppNameUsesTheSameAudioAfterAutomaticLaunch() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        val goal = "看看我的新消息"
        assertFalse(goal.contains(wechat.name))
        f.choices += LiveAppChoice.Open(wechat)
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.beforeChoice = { release.await() }
        f.runner.start("")
        runCurrent()
        assertNull(f.runner.currentApp)
        assertTrue(f.unboundWindowCalls.isEmpty())
        f.say("voice-first", goal)
        advanceTimeBy(600)
        assertEquals(1, f.requests.size)
        assertTrue(f.unboundWindowCalls.isEmpty())
        assertTrue(f.launches.isEmpty())
        release.complete(Unit)
        advanceTimeBy(4000)
        assertEquals(goal, f.requests.single().goal)
        assertNull(f.requests.single().current)
        assertEquals("voice-first", f.requests.single().speechItemId)
        assertEquals(listOf(wechat), f.launches)
        assertEquals(listOf(wechat.packageName to 2), f.actions)
        assertEquals(listOf(0, 1), f.observations.map { it.history.size })
        assertTrue(f.observations.all { it.goal == goal && it.speechItemId == "voice-first" })
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun clarificationAndItsAnswerDoNotCaptureUntilAnAppIsChosen() = runTest {
        val f = Fixture(this)
        val question = "Which app should I use?"
        val first = "我想看看内容"
        val answer = "打开阅读内容的那个"
        f.choices.addAll(listOf(LiveAppChoice.Ask(question), LiveAppChoice.Open(reader)))
        f.decisions += LiveDecision.Done("Done")
        f.runner.start("")
        runCurrent()
        f.say("voice-question", first)
        advanceTimeBy(1500)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(listOf(question), f.spoken)
        assertNull(f.runner.currentApp)
        assertTrue(f.launches.isEmpty())
        assertTrue(f.captures.isEmpty())
        assertTrue(f.unboundWindowCalls.isEmpty())
        assertTrue(f.mic)

        f.say("voice-answer", answer)
        advanceTimeBy(3500)
        assertEquals(2, f.requests.size)
        assertEquals(answer, f.requests[1].goal)
        assertEquals(first, f.requests[1].previousGoal)
        assertEquals(question, f.requests[1].question)
        assertEquals("voice-answer", f.requests[1].speechItemId)
        assertNull(f.requests[1].current)
        assertEquals(listOf(reader), f.launches)
        assertEquals(reader, f.observations.single().target)
        assertTrue(f.observations.single().history.isEmpty())
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun selectedScreenHandlesAFollowUpBeforeTheModelRequestsAnotherApp() = runTest {
        val f = Fixture(this)
        val first = "看看我的新消息"
        val second = "看看当前页面"
        val third = "看看不同地区当前的时间"
        f.choices.addAll(listOf(LiveAppChoice.Open(wechat), LiveAppChoice.Open(clock)))
        f.decisions.addAll(listOf(
            LiveDecision.Done("First"), LiveDecision.Done("Second"),
            LiveDecision.ChooseApp, LiveDecision.Done("Third"),
        ))
        f.runner.start("")
        runCurrent()
        f.say("voice-first", first)
        advanceTimeBy(2500)
        assertEquals(wechat, f.runner.currentApp)
        assertEquals(listOf(wechat), f.launches)
        assertTrue(f.observations.single().history.isEmpty())

        f.say("voice-second", second)
        advanceTimeBy(2500)
        assertEquals(1, f.requests.size)
        assertEquals(wechat, f.observations[1].target)
        assertEquals(wechat.packageName, f.observations[1].screen.packageName)
        assertTrue(f.observations[1].history.isEmpty())
        assertEquals(listOf(wechat), f.launches)

        f.say("voice-third", third)
        advanceTimeBy(3000)
        assertEquals(wechat, f.requests[1].current)
        assertTrue(f.requests[1].continuation)
        assertEquals(clock, f.runner.currentApp)
        assertEquals(listOf(wechat, clock), f.launches)
        assertEquals(wechat, f.observations[2].target)
        assertEquals(wechat.packageName, f.observations[2].screen.packageName)
        assertEquals(clock, f.observations[3].target)
        assertEquals(1, f.observations[3].history.size)
        assertEquals(listOf("voice-first", "voice-second", "voice-third", "voice-third"),
            f.observations.map { it.speechItemId })
        assertEquals(listOf("First", "Second", "Third"), f.spoken)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun anySelectedAppSeesFreshConversationRequestsBeforeAnExplicitModelRedirect() = runTest {
        for (selected in listOf(wechat, reader)) {
            for (afterCompletion in listOf(false, true)) {
                val f = Fixture(this)
                f.runner.start("")
                runCurrent()
                f.runner.pause()
                f.runner.switchApp(selected)
                advanceTimeBy(2_000)
                assertEquals(selected, f.runner.currentApp)
                assertTrue(f.requests.isEmpty())

                if (afterCompletion) {
                    f.decisions += LiveDecision.Done("Ready")
                    f.say("earlier", "看看当前页面")
                    advanceTimeBy(2_000)
                    assertTrue(f.requests.isEmpty())
                }

                val third = Element(3, listOf("第三个对话"), Box(100, 400, 500, 500), clickable = true)
                val initialWindow = checkNotNull(f.current).windowId
                f.current = checkNotNull(f.current).copy(elements = listOf(third))
                f.afterAction = { screen, tap ->
                    assertEquals(3, tap.target.id)
                    screen.copy(windowId = initialWindow + 100, elements = emptyList())
                }
                val firstObservation = f.observations.size
                val firstCapture = f.captures.size
                f.decisions.addAll(listOf(LiveDecision.Tap(3), LiveDecision.Done("已打开")))
                f.say("conversation", "打开第三个对话")
                advanceTimeBy(3_500)
                assertEquals(selected, f.runner.currentApp)
                assertTrue(f.requests.isEmpty())
                assertEquals(listOf(selected.packageName to 3), f.actions)
                assertTrue(f.captures.size > firstCapture)
                val conversation = f.observations[firstObservation]
                assertEquals(selected, conversation.target)
                assertEquals(selected.packageName, conversation.screen.packageName)
                assertEquals("打开第三个对话", conversation.goal)
                assertEquals("conversation", conversation.speechItemId)
                assertEquals(listOf(third), conversation.screen.elements)
                assertArrayEquals(byteArrayOf(initialWindow.toByte()), conversation.frame.jpeg)

                // Mentioning another app can be part of the current task. The
                // screen model decides whether a directory is needed.
                val mention = if (selected == wechat) "在当前页面查找 Chrome 的说明" else "在当前页面查找微信的说明"
                f.decisions += LiveDecision.Done("仍在当前应用")
                val mentionIndex = f.observations.size
                f.say("mention", mention)
                advanceTimeBy(2_000)
                assertEquals(selected, f.observations[mentionIndex].target)
                assertEquals(mention, f.observations[mentionIndex].goal)
                assertEquals(selected, f.runner.currentApp)
                assertTrue(f.requests.isEmpty())

                val redirectIndex = f.observations.size
                f.choices += LiveAppChoice.Open(clock)
                f.decisions.addAll(listOf(LiveDecision.ChooseApp, LiveDecision.Done("Clock ready")))
                f.say("redirect", "再看看不同地区的时间")
                advanceTimeBy(4_000)
                assertEquals(selected, f.observations[redirectIndex].target)
                assertEquals(selected.packageName, f.observations[redirectIndex].screen.packageName)
                assertEquals("redirect", f.observations[redirectIndex].speechItemId)
                assertEquals(selected, f.requests.single().current)
                assertTrue(f.requests.single().continuation)
                assertEquals(f.catalog, f.requests.single().apps)
                assertEquals(listOf(selected, clock), f.launches)
                assertEquals(clock, f.observations.last().target)
                assertEquals(listOf(selected.packageName to 3), f.actions)
                assertEquals(1, f.connects)
                assertTrue(f.mic)
                f.runner.stop()
            }
        }
    }

    @Test fun theModelCanRequestAnotherAppInsideTheSameMultiStepGoal() = runTest {
        val f = Fixture(this)
        val goal = "先看看新消息，再查看不同地区当前的时间"
        f.choices.addAll(listOf(LiveAppChoice.Open(wechat), LiveAppChoice.Open(clock)))
        f.decisions.addAll(listOf(
            LiveDecision.Tap(2), LiveDecision.ChooseApp, LiveDecision.Tap(2), LiveDecision.Done("Done"),
        ))
        f.runner.start(goal)
        advanceTimeBy(6000)
        assertEquals(listOf(wechat, clock), f.launches)
        assertEquals(listOf(wechat.packageName to 2, clock.packageName to 2), f.actions)
        assertEquals(listOf(null, wechat), f.requests.map { it.current })
        assertEquals(listOf(false, true), f.requests.map { it.continuation })
        assertEquals(1, f.requests[1].history.size)
        assertEquals(goal, f.requests[1].goal)
        assertEquals(listOf(0, 1, 2, 3), f.observations.map { it.history.size })
        assertTrue(f.observations[1].canChooseApp)
        assertTrue(f.observations.all { it.goal == goal && it.speechItemId == null })
        assertEquals(listOf("Done"), f.spoken)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun currentWithoutAnActiveAppCannotCaptureOrLaunch() = runTest {
        val f = Fixture(this)
        f.choices += LiveAppChoice.Current
        f.runner.start("看看当前页面")
        advanceTimeBy(1800)
        assertNull(f.requests.single().current)
        assertNull(f.runner.currentApp)
        assertTrue(f.launches.isEmpty())
        assertTrue(f.captures.isEmpty())
        assertTrue(f.unboundWindowCalls.isEmpty())
        assertTrue(f.state.phase.active)
        assertEquals(0, f.closes)
        f.runner.stop()
    }

    @Test fun forgedAppChoiceCannotLaunchOrReadAnyWindow() = runTest {
        val f = Fixture(this)
        f.choices += LiveAppChoice.Open(AppInfo(wechat.name, "example.forged"))
        f.runner.start("看看我的新消息")
        advanceTimeBy(2500)
        assertEquals(1, f.requests.size)
        assertTrue(f.launches.isEmpty())
        assertTrue(f.captures.isEmpty())
        assertTrue(f.actions.isEmpty())
        assertTrue(f.unboundWindowCalls.isEmpty())
        assertNull(f.runner.currentApp)
        assertTrue(f.state.phase.active)
        assertEquals(0, f.closes)
        f.runner.stop()
    }

    @Test fun interruptedSlowAppChoiceCannotLaunchItsStaleResult() = runTest {
        val f = Fixture(this)
        f.choices.addAll(listOf(LiveAppChoice.Open(clock), LiveAppChoice.Open(wechat)))
        f.decisions += LiveDecision.Done("Done")
        f.beforeChoice = { if (it == 1) withContext(NonCancellable) { delay(2200) } }
        f.runner.start("看看不同地区的时间")
        advanceTimeBy(350)
        assertEquals(1, f.requests.size)
        assertTrue(f.unboundWindowCalls.isEmpty())
        f.say("voice-new", "看看我的新消息")
        advanceTimeBy(5000)
        assertEquals(listOf(wechat), f.launches)
        assertEquals(wechat, f.runner.currentApp)
        assertEquals("voice-new", f.requests.last().speechItemId)
        assertEquals(wechat, f.observations.single().target)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun stopDuringASlowChoiceNeverLaunchesItsLateResult() = runTest {
        val f = Fixture(this)
        f.choices += LiveAppChoice.Open(clock)
        f.beforeChoice = { withContext(NonCancellable) { delay(2200) } }
        f.runner.start("看看不同地区的时间")
        advanceTimeBy(350)
        assertEquals(1, f.requests.size)
        f.runner.stop()
        advanceTimeBy(3500)
        assertTrue(f.launches.isEmpty())
        assertTrue(f.unboundWindowCalls.isEmpty())
        assertTrue(f.captures.isEmpty())
        assertEquals(Phase.STOPPED, f.state.phase)
        assertFalse(f.mic)
        assertEquals(1, f.closes)
        assertEquals(1, f.ends)
    }

    @Test fun pauseAndResumeBeforeSelectionUsesTheSamePeerAndDiscardsTheOldChoice() = runTest {
        val f = Fixture(this)
        f.choices.addAll(listOf(LiveAppChoice.Open(clock), LiveAppChoice.Open(clock)))
        f.decisions += LiveDecision.Done("Done")
        f.beforeChoice = { if (it == 1) withContext(NonCancellable) { delay(2200) } }
        val goal = "看看不同地区的时间"
        f.runner.start(goal)
        advanceTimeBy(350)
        f.runner.pause()
        assertFalse(f.mic)
        assertNull(f.runner.currentApp)
        assertTrue(f.launches.isEmpty())
        assertTrue(f.unboundWindowCalls.isEmpty())
        f.runner.resume()
        advanceTimeBy(4500)
        assertEquals(listOf(clock), f.launches)
        assertEquals(clock, f.runner.currentApp)
        assertTrue(f.requests.all { it.goal == goal && it.current == null && it.speechItemId == null })
        assertEquals(clock, f.observations.single().target)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun manualSelectionBeforeTheModelAnswersRetiresTheOldGoal() = runTest {
        val f = Fixture(this)
        f.choices += LiveAppChoice.Open(clock)
        f.decisions += LiveDecision.Done("Done")
        f.beforeChoice = { if (it == 1) withContext(NonCancellable) { delay(2200) } }
        f.runner.start("看看不同地区的时间")
        advanceTimeBy(350)
        f.runner.pause()
        f.runner.switchApp(wechat)
        advanceTimeBy(3500)
        assertEquals(listOf(wechat), f.launches)
        assertEquals(wechat, f.runner.currentApp)
        assertTrue(f.observations.isEmpty())
        assertTrue(f.actions.isEmpty())
        assertEquals(1, f.connects)

        f.say("voice-new", "看看当前页面")
        advanceTimeBy(3000)
        assertEquals(wechat, f.observations.single().target)
        assertEquals("看看当前页面", f.observations.single().goal)
        assertEquals("voice-new", f.observations.single().speechItemId)
        assertNull(f.observations.single().previousGoal)
        assertTrue(f.observations.single().history.isEmpty())
        assertEquals(1, f.requests.size)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun pickerSelectionClearsPreviouslyVerifiedStepsBeforeTheNextGoal() = runTest {
        val f = Fixture(this)
        f.choices += LiveAppChoice.Open(wechat)
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Done("First"), LiveDecision.Done("Second")))
        f.runner.start("看看我的新消息")
        advanceTimeBy(3500)
        assertEquals(listOf(wechat.packageName to 2), f.actions)
        assertEquals(1, f.state.steps.size)
        assertEquals(2, f.observations.size)
        f.runner.pause()
        f.runner.switchApp(clock)
        advanceTimeBy(2000)
        assertEquals(listOf(wechat, clock), f.launches)
        assertEquals(clock, f.runner.currentApp)
        assertTrue(f.state.steps.isEmpty())
        assertEquals(2, f.observations.size)
        assertTrue(f.mic)

        f.say("voice-next", "看看当前页面")
        advanceTimeBy(2500)
        assertEquals(clock, f.observations.last().target)
        assertTrue(f.observations.last().history.isEmpty())
        assertNull(f.observations.last().previousGoal)
        assertEquals("voice-next", f.observations.last().speechItemId)
        assertEquals(1, f.requests.size)
        assertEquals(listOf("First", "Second"), f.spoken)
        assertEquals(1, f.connects)
        f.runner.stop()
    }
}
