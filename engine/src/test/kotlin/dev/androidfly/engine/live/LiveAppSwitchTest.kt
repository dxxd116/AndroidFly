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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveAppSwitchTest {
    private val chrome = AppInfo("Chrome", "com.android.chrome")
    private val wechat = AppInfo("微信", "com.tencent.mm")
    private val clock = AppInfo("时钟", "com.android.deskclock")
    private val bounds = Box(0, 0, 1000, 2000)

    private inner class Fixture(scope: CoroutineScope) : LiveDevice, LiveModel {
        var availableApps = listOf(chrome, wechat, clock)
        var current = page(chrome)
        var pending: AppInfo? = null
        var delaySwitch = false
        var missing = false
        var transientWindow = false
        var launchResult: Execution = Execution.Applied
        var mic = false
        var connects = 0
        var closes = 0
        var ends = 0
        var state = TaskState()
        val launches = mutableListOf<AppInfo>()
        val actions = mutableListOf<Pair<String, Int>>()
        val captures = mutableListOf<String>()
        val inputs = mutableListOf<LiveObservation>()
        val appRequests = mutableListOf<LiveAppRequest>()
        val choices = ArrayDeque<LiveAppChoice>()
        val spoken = mutableListOf<String>()
        val decisions = ArrayDeque<LiveDecision>()
        val transcripts = mutableMapOf<String, String>()
        lateinit var speech: (SpeechSignal) -> Unit
        var beforeDecision: suspend (Int) -> Unit = {}
        var afterAction: ((Screen, Action.Tap) -> Unit)? = null
        val runner = LiveRunner(scope, chrome, this, this, Pace.FAST, { true }, { state = it }, { ends++ })

        override val apps: List<AppInfo> get() = availableApps
        override val windowInterrupted: Boolean get() = transientWindow
        override fun observe(): Screen? = if (missing) null else current
        override suspend fun capture(screen: Screen): LiveFrame {
            captures += screen.packageName
            return LiveFrame(byteArrayOf(screen.windowId.toByte()), bounds, 500, 1000,
                ByteArray(512) { screen.windowId.toByte() })
        }
        override fun switchApp(app: AppInfo): Execution {
            launches += app
            if (launchResult != Execution.Applied) return launchResult
            if (delaySwitch) {
                pending = app
                missing = true
                transientWindow = true
            } else current = page(app)
            return Execution.Applied
        }
        fun finishSwitch(restored: Screen? = null) {
            val destination = requireNotNull(pending)
            current = restored ?: page(destination)
            pending = null
            missing = false
            transientWindow = false
        }
        fun hideChrome() {
            current = page(wechat)
            missing = true
            transientWindow = true
            runner.windowObscured(true)
        }
        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            val tap = (operation as? LiveOperation.Semantic)?.action as? Action.Tap
                ?: return Execution.Failed("Unexpected action")
            actions += screen.packageName to tap.target.id
            current = screen.copy(elements = screen.elements.map {
                if (it.tab) it.copy(selected = it.id == tap.target.id, clickable = it.id != tap.target.id) else it
            })
            afterAction?.invoke(current, tap)
            return Execution.Applied
        }
        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { connects++; speech = onSpeech }
        override suspend fun transcribe(itemId: String): String = transcripts[itemId] ?: itemId
        override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice {
            appRequests += input
            return choices.removeFirstOrNull() ?: LiveAppChoice.Current
        }
        override suspend fun decide(input: LiveObservation): LiveDecision {
            inputs += input
            val decision = decisions.removeFirst()
            beforeDecision(inputs.size)
            return decision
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
            chrome -> listOf("首页", "标签页")
            wechat -> listOf("聊天", "通讯录")
            else -> listOf("世界时钟", "秒表")
        }
        val window = when (app) { chrome -> 10; wechat -> 20; else -> 30 }
        return Screen(app.packageName, listOf(
            Element(1, listOf(labels[0]), Box(100, 1500, 300, 1700), selected = true, tab = true),
            Element(2, listOf(labels[1]), Box(300, 1500, 500, 1700), clickable = true, tab = true),
        ), windowId = window)
    }

    @Test fun spokenSwitchWaitsForTheSelectedAppThenContinuesTheSameGoal() = runTest {
        val f = Fixture(this)
        val goal = "切换到微信，查看通讯录"
        f.delaySwitch = true
        f.choices += LiveAppChoice.Open(wechat)
        f.decisions.addAll(listOf(LiveDecision.ChooseApp, LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.runner.start("")
        runCurrent()
        f.say("voice-wechat", goal)
        advanceTimeBy(1500)
        assertEquals(listOf(wechat), f.launches)
        assertEquals(f.availableApps, f.appRequests.single().apps)
        assertTrue(f.appRequests.single().continuation)
        assertTrue(f.actions.isEmpty())
        assertFalse(f.mic)
        assertTrue(f.state.steps.isEmpty())
        val capturedBefore = f.captures.toList()
        advanceTimeBy(1500)
        assertEquals(capturedBefore, f.captures)
        assertEquals(listOf(chrome), f.inputs.map { it.target })
        assertEquals(chrome.packageName, f.inputs.single().screen.packageName)
        assertTrue(f.captures.contains(chrome.packageName))

        f.finishSwitch()
        advanceTimeBy(5000)
        assertEquals(listOf(wechat.packageName to 2), f.actions)
        assertEquals(listOf(chrome, wechat, wechat), f.inputs.map { it.target })
        assertEquals(listOf(chrome.packageName, wechat.packageName, wechat.packageName),
            f.inputs.map { it.screen.packageName })
        assertEquals(listOf(10, 20, 20), f.inputs.map { it.screen.windowId })
        assertTrue(f.inputs.all { it.goal == goal && it.speechItemId == "voice-wechat" })
        assertEquals(listOf(0, 1, 2), f.inputs.map { it.history.size })
        assertEquals(wechat.packageName, f.captures.last())
        assertEquals(listOf("Done"), f.spoken)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun manualSelectionCancelsAStaleDecisionAndWaitsForFreshSpeech() = runTest {
        val f = Fixture(this)
        f.delaySwitch = true
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.beforeDecision = { if (it == 1) withContext(NonCancellable) { delay(2200) } }
        f.runner.start("查看 Chrome 标签页")
        advanceTimeBy(350)
        assertEquals(1, f.inputs.size)
        f.runner.pause()
        assertFalse(f.mic)
        f.runner.switchApp(wechat)
        advanceTimeBy(1000)
        assertEquals(listOf(wechat), f.launches)
        assertTrue(f.actions.isEmpty())
        assertEquals(1, f.inputs.size)
        assertFalse(f.mic)

        f.finishSwitch()
        advanceTimeBy(3000)
        assertTrue(f.mic)
        assertEquals(1, f.inputs.size)
        assertTrue(f.actions.isEmpty())
        assertEquals(1, f.connects)
        f.say("voice-fresh", "查看通讯录")
        advanceTimeBy(4000)
        assertEquals(listOf(wechat.packageName to 2), f.actions)
        assertEquals(wechat, f.inputs[1].target)
        assertEquals(wechat.packageName, f.inputs[1].screen.packageName)
        assertNull(f.inputs[1].previousGoal)
        assertEquals("查看通讯录", f.inputs[1].goal)
        assertEquals("voice-fresh", f.inputs[1].speechItemId)
        assertTrue(f.appRequests.isEmpty())
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun resumeUsesAnAlreadyVisibleTargetEvenWithAStaleObscuredMarker() = runTest {
        val f = Fixture(this)
        val goal = "查看 Chrome 标签页"
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.runner.start(goal)
        advanceTimeBy(350)
        f.runner.pause()
        f.runner.windowObscured(true)
        assertEquals(chrome.packageName, f.observe()?.packageName)
        assertFalse(f.mic)

        f.runner.resume()
        advanceTimeBy(4000)
        assertTrue(f.launches.isEmpty())
        assertEquals(listOf(chrome.packageName to 2), f.actions)
        assertTrue(f.inputs.all { it.goal == goal && it.target == chrome })
        assertEquals(listOf("Done"), f.spoken)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun resumeRelaunchesTheHiddenTargetOnceAndWaitsMutedForItsWindow() = runTest {
        val f = Fixture(this)
        val goal = "查看 Chrome 标签页"
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.runner.start(goal)
        advanceTimeBy(350)
        f.runner.pause()
        f.hideChrome()
        f.delaySwitch = true
        f.runner.resume()
        runCurrent()
        f.runner.resume()
        advanceTimeBy(1500)
        assertEquals(listOf(chrome), f.launches)
        assertEquals(1, f.inputs.size)
        assertTrue(f.actions.isEmpty())
        assertFalse(f.mic)
        assertEquals(0, f.closes)

        f.finishSwitch()
        advanceTimeBy(4500)
        assertEquals(listOf(chrome), f.launches)
        assertEquals(listOf(chrome.packageName to 2), f.actions)
        assertTrue(f.inputs.all { it.goal == goal && it.target == chrome })
        assertEquals(1, f.inputs.last().history.size)
        assertEquals(listOf("Done"), f.spoken)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun resumingAHiddenAppVerifiesAnAlreadyAppliedStepWithoutRepeatingIt() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.afterAction = { _, _ -> f.missing = true; f.transientWindow = true }
        f.runner.start("查看 Chrome 标签页")
        advanceTimeBy(650)
        assertEquals(listOf(chrome.packageName to 2), f.actions)
        assertTrue(f.state.steps.isEmpty())
        val appliedPage = f.current
        f.runner.pause()
        f.hideChrome()
        f.delaySwitch = true
        f.runner.resume()
        advanceTimeBy(1000)
        assertEquals(listOf(chrome), f.launches)
        assertFalse(f.mic)
        assertEquals(1, f.inputs.size)

        f.finishSwitch(appliedPage)
        advanceTimeBy(4500)
        assertEquals(listOf(chrome.packageName to 2), f.actions)
        assertEquals(2, f.inputs.size)
        assertEquals(1, f.inputs.last().history.size)
        assertEquals(listOf("Done"), f.spoken)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun resumeReopensTheHiddenTargetEvenBeforeTheObscuredMarkerArrives() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.runner.start("查看 Chrome 标签页")
        advanceTimeBy(350)
        f.runner.pause()
        f.current = page(wechat)
        f.missing = true
        f.transientWindow = true
        f.delaySwitch = true
        f.runner.resume()
        advanceTimeBy(1000)
        assertEquals(listOf(chrome), f.launches)
        assertFalse(f.mic)
        assertTrue(f.actions.isEmpty())
        f.finishSwitch()
        advanceTimeBy(4500)
        assertEquals(listOf(chrome.packageName to 2), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun rejectedResumeLaunchStaysPausedAndCanBeRetried() = runTest {
        for (failure in listOf(Execution.Stale, Execution.Failed("Unavailable"))) {
            val f = Fixture(this)
            f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Tap(2), LiveDecision.Done("Done")))
            f.runner.start("查看 Chrome 标签页")
            advanceTimeBy(350)
            f.runner.pause()
            f.hideChrome()
            f.launchResult = failure
            f.runner.resume()
            advanceTimeBy(1500)
            assertEquals(listOf(chrome), f.launches)
            assertEquals(Phase.PAUSED, f.state.phase)
            assertFalse(f.mic)
            assertTrue(f.actions.isEmpty())
            assertEquals(0, f.closes)
            assertEquals(0, f.ends)

            f.launchResult = Execution.Applied
            f.delaySwitch = true
            f.runner.resume()
            advanceTimeBy(600)
            assertEquals(listOf(chrome, chrome), f.launches)
            assertFalse(f.mic)
            f.finishSwitch()
            advanceTimeBy(4500)
            assertEquals(listOf(chrome.packageName to 2), f.actions)
            assertEquals(listOf("Done"), f.spoken)
            assertTrue(f.mic)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
    }

    @Test fun resumeLaunchTimeoutStaysPausedAndCanBeRetried() = runTest {
        val f = Fixture(this)
        f.decisions.addAll(listOf(LiveDecision.Tap(2), LiveDecision.Tap(2), LiveDecision.Done("Done")))
        f.runner.start("查看 Chrome 标签页")
        advanceTimeBy(350)
        f.runner.pause()
        f.hideChrome()
        f.delaySwitch = true
        f.runner.resume()
        advanceTimeBy(65_000)
        assertEquals(listOf(chrome), f.launches)
        assertEquals(Phase.PAUSED, f.state.phase)
        assertFalse(f.mic)
        assertTrue(f.actions.isEmpty())
        assertEquals(0, f.closes)
        assertEquals(0, f.ends)

        f.runner.resume()
        advanceTimeBy(600)
        assertEquals(listOf(chrome, chrome), f.launches)
        assertFalse(f.mic)
        f.finishSwitch()
        advanceTimeBy(4500)
        assertEquals(listOf(chrome.packageName to 2), f.actions)
        assertEquals(listOf("Done"), f.spoken)
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }

    @Test fun stopDuringResumeWaitCannotRestartWhenTheTargetArrivesLate() = runTest {
        val f = Fixture(this)
        f.decisions += LiveDecision.Tap(2)
        f.runner.start("查看 Chrome 标签页")
        advanceTimeBy(350)
        f.runner.pause()
        f.hideChrome()
        f.delaySwitch = true
        f.runner.resume()
        runCurrent()
        assertEquals(listOf(chrome), f.launches)
        assertFalse(f.mic)
        f.runner.stop()
        f.finishSwitch()
        f.runner.windowObscured(false)
        advanceTimeBy(4000)
        assertEquals(Phase.STOPPED, f.state.phase)
        assertFalse(f.mic)
        assertTrue(f.actions.isEmpty())
        assertEquals(1, f.inputs.size)
        assertEquals(1, f.closes)
        assertEquals(1, f.ends)
    }

    @Test fun providerCannotSwitchToAnAmbiguousOrForgedApp() = runTest {
        for (unwanted in listOf(wechat, AppInfo("微信", "other.app"))) {
            val f = Fixture(this)
            if (unwanted == wechat) f.availableApps += AppInfo("微信", "example.second")
            f.choices += LiveAppChoice.Open(unwanted)
            f.decisions += LiveDecision.ChooseApp
            f.runner.start("")
            runCurrent()
            f.say("voice-wechat", "打开微信")
            advanceTimeBy(2500)
            assertEquals(f.availableApps, f.appRequests.single().apps)
            assertTrue(f.appRequests.single().continuation)
            assertEquals(chrome, f.inputs.single().target)
            assertTrue(f.launches.isEmpty())
            assertTrue(f.actions.isEmpty())
            assertEquals(chrome.packageName, f.current.packageName)
            assertTrue(f.state.phase.active)
            assertEquals(0, f.closes)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
    }

    @Test fun aFailedLaunchRetainsTheLiveSessionWithoutActingOnTheOldApp() = runTest {
        for (failure in listOf(Execution.Stale, Execution.Failed("Unavailable"))) {
            val f = Fixture(this)
            f.launchResult = failure
            f.choices += LiveAppChoice.Open(wechat)
            f.decisions += LiveDecision.ChooseApp
            f.runner.start("")
            runCurrent()
            f.say("voice-wechat", "打开微信")
            advanceTimeBy(2500)
            assertEquals(listOf(wechat), f.launches)
            assertEquals(chrome, f.inputs.single().target)
            assertTrue(f.appRequests.single().continuation)
            assertTrue(f.actions.isEmpty())
            assertEquals(chrome.packageName, f.current.packageName)
            assertTrue(f.state.phase == Phase.ASKING || f.state.phase == Phase.PAUSED)
            assertEquals(0, f.closes)
            assertEquals(0, f.ends)
            assertEquals(1, f.connects)
            f.runner.stop()
        }
    }

    @Test fun noInstalledDestinationsMeansNoVoiceSwitchIsOfferedOrLaunched() = runTest {
        for (hallucinated in listOf(false, true)) {
            val f = Fixture(this)
            f.availableApps = emptyList()
            f.decisions += if (hallucinated) LiveDecision.ChooseApp else LiveDecision.Ask("Which app is available?")
            f.runner.start("")
            runCurrent()
            f.say("voice-wechat", "打开微信")
            advanceTimeBy(2000)
            assertFalse(f.inputs.single().canChooseApp)
            assertTrue(f.launches.isEmpty())
            assertTrue(f.actions.isEmpty())
            assertTrue(f.state.phase.active)
            assertEquals(0, f.closes)
            f.runner.stop()
        }
    }

    @Test fun aFreshVoiceRequestCanSwitchAgainWithoutReconnecting() = runTest {
        val f = Fixture(this)
        f.choices.addAll(listOf(LiveAppChoice.Open(wechat), LiveAppChoice.Open(clock)))
        f.decisions.addAll(listOf(
            LiveDecision.ChooseApp, LiveDecision.Done("Opened WeChat"),
            LiveDecision.ChooseApp, LiveDecision.Done("Opened Clock"),
        ))
        f.runner.start("")
        runCurrent()
        f.say("voice-wechat", "切换到微信")
        advanceTimeBy(2500)
        assertEquals(listOf(wechat), f.launches)
        assertEquals(wechat, f.inputs.last().target)
        f.say("voice-clock", "切换到时钟")
        advanceTimeBy(3500)
        assertEquals(listOf(wechat, clock), f.launches)
        assertEquals(listOf(chrome, wechat, wechat, clock), f.inputs.map { it.target })
        assertEquals(listOf(chrome.packageName, wechat.packageName, wechat.packageName, clock.packageName),
            f.inputs.map { it.screen.packageName })
        assertEquals(listOf(0, 1, 0, 1), f.inputs.map { it.history.size })
        assertEquals(listOf(chrome, wechat), f.appRequests.map { it.current })
        assertTrue(f.appRequests.all { it.apps == f.availableApps })
        assertTrue(f.appRequests.all { it.continuation })
        assertEquals(listOf("voice-wechat", "voice-wechat", "voice-clock", "voice-clock"),
            f.inputs.map { it.speechItemId })
        assertEquals(listOf("Opened WeChat", "Opened Clock"), f.spoken)
        assertTrue(f.actions.isEmpty())
        assertTrue(f.mic)
        assertEquals(1, f.connects)
        f.runner.stop()
    }
}
