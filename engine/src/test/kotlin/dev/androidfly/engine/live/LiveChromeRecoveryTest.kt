package dev.androidfly.engine.live

import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveChromeRecoveryTest {
    private val chrome = AppInfo("Chrome", "com.android.chrome")
    private val bounds = Box(0, 0, 1080, 2400)
    private val firstRequest = "Open google.com"
    private val repeatRequest = "Please take me to Google dot com"
    private val redirectRequest = "Go to example.org instead"
    private val questionRequest = "What is Google dot com?"

    private inner class Fixture(scope: CoroutineScope) : LiveDevice, LiveModel {
        var current = Screen(chrome.packageName, emptyList(), windowId = 7)
        var state = TaskState()
        var connected = 0
        var closed = 0
        var ended = 0
        var microphoneOn = false
        lateinit var speech: (SpeechSignal) -> Unit
        val transcripts = mutableMapOf<String, String>()
        val observations = mutableListOf<LiveObservation>()
        val acceptedHosts = mutableListOf<String>()
        val answers = mutableListOf<String>()
        val runner = LiveRunner(scope, chrome, this, this, Pace.FAST, { true },
            { state = it }, { ended++ })

        override fun observe(): Screen = current
        override suspend fun capture(screen: Screen) =
            LiveFrame(byteArrayOf(1), bounds, 540, 1200, ByteArray(512))

        override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
            acceptedHosts += (operation as LiveOperation.OpenWebsite).host
            return Execution.Applied
        }

        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) {
            connected++
            speech = onSpeech
        }

        override suspend fun transcribe(itemId: String) = transcripts.getValue(itemId)

        override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice = error("No app catalog")
        override suspend fun decide(input: LiveObservation): LiveDecision {
            observations += input
            if (input.goal == questionRequest) return LiveDecision.Ask("Would you like a description?")
            val host = when (input.goal) {
                firstRequest, repeatRequest -> "google.com"
                redirectRequest -> "example.org"
                else -> error("Unexpected test goal")
            }
            return if (input.screen.browserHost in setOf(host, "www.$host")) {
                LiveDecision.Done("Website opened")
            } else {
                LiveDecision.OpenWebsite
            }
        }

        override suspend fun speak(message: String) { answers += message }
        override fun interrupt() = Unit
        override fun listen(enabled: Boolean) { microphoneOn = enabled }
        override fun close() { microphoneOn = false; closed++ }

        fun say(itemId: String, text: String) {
            transcripts[itemId] = text
            speech(SpeechSignal.Started)
            speech(SpeechSignal.Committed(itemId))
        }
    }

    @Test fun repeatedSpokenRequestCreditsThePendingNavigationOnce() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        f.say("first", firstRequest)
        advanceTimeBy(2_000)
        assertEquals(listOf("google.com"), f.acceptedHosts)
        assertTrue(f.state.steps.isEmpty())

        f.say("repeat", repeatRequest)
        advanceTimeBy(4_000)
        assertEquals(listOf("google.com"), f.acceptedHosts)
        assertTrue(f.state.steps.isEmpty())

        f.current = f.current.copy(browserHost = "www.google.com")
        advanceTimeBy(15_000)
        assertEquals(listOf("google.com"), f.acceptedHosts)
        val completion = f.observations.last { it.goal == repeatRequest }
        assertEquals("www.google.com", completion.screen.browserHost)
        assertEquals(1, completion.history.size)
        assertTrue(completion.history.single().isNotBlank())
        assertEquals("repeat", completion.speechItemId)
        assertEquals(listOf("Website opened"), f.answers)
        assertEquals(Phase.RUNNING, f.state.phase)
        assertEquals(1, f.connected)
        assertEquals(0, f.closed)
        assertEquals(0, f.ended)
        assertTrue(f.microphoneOn)
        f.runner.stop()
    }

    @Test fun spokenRedirectCreditsOnlyTheNewHostAndNeverReopensTheOldOne() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        f.say("first", firstRequest)
        advanceTimeBy(2_000)
        assertEquals(listOf("google.com"), f.acceptedHosts)

        f.say("redirect", redirectRequest)
        advanceTimeBy(4_000)
        assertEquals(listOf("google.com", "example.org"), f.acceptedHosts)
        assertTrue(f.state.steps.isEmpty())

        // The old load can finish after the new request. It must not count as
        // the new navigation or cause the old one to be opened again.
        f.current = f.current.copy(browserHost = "www.google.com")
        advanceTimeBy(2_000)
        assertEquals(listOf("google.com", "example.org"), f.acceptedHosts)
        assertTrue(f.state.steps.isEmpty())
        assertTrue(f.answers.isEmpty())

        f.current = f.current.copy(browserHost = "www.example.org")
        advanceTimeBy(15_000)
        assertEquals(listOf("google.com", "example.org"), f.acceptedHosts)
        val completion = f.observations.last { it.goal == redirectRequest }
        assertEquals("www.example.org", completion.screen.browserHost)
        assertEquals(1, completion.history.size)
        assertTrue(completion.history.single().isNotBlank())
        assertEquals("redirect", completion.speechItemId)
        assertEquals(listOf("Website opened"), f.answers)
        assertEquals(Phase.RUNNING, f.state.phase)
        val decisionsAtCompletion = f.observations.size
        f.current = f.current.copy(browserHost = "google.com")
        advanceTimeBy(6_000)
        assertEquals(decisionsAtCompletion, f.observations.size)
        assertEquals(listOf("google.com", "example.org"), f.acceptedHosts)
        assertEquals(listOf("Website opened"), f.answers)
        assertEquals(1, f.connected)
        assertEquals(0, f.closed)
        assertEquals(0, f.ended)
        assertTrue(f.microphoneOn)
        f.runner.stop()
    }

    @Test fun aQuestionAboutTheSameHostCanBeAnsweredWhileTheOldLoadIsPending() = runTest {
        val f = Fixture(this)
        f.runner.start("")
        runCurrent()
        f.say("first", firstRequest)
        advanceTimeBy(2_000)
        assertEquals(listOf("google.com"), f.acceptedHosts)

        f.say("question", questionRequest)
        advanceTimeBy(4_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals("Would you like a description?", f.state.message)
        assertEquals(listOf("google.com"), f.acceptedHosts)
        assertEquals(listOf("Would you like a description?"), f.answers)
        assertTrue(f.state.steps.isEmpty())

        val decisionsAtQuestion = f.observations.size
        f.current = f.current.copy(browserHost = "www.google.com")
        advanceTimeBy(4_000)
        assertEquals(Phase.ASKING, f.state.phase)
        assertEquals(listOf("google.com"), f.acceptedHosts)
        assertEquals(decisionsAtQuestion, f.observations.size)
        assertEquals(listOf("Would you like a description?"), f.answers)
        assertEquals(1, f.connected)
        assertEquals(0, f.closed)
        assertEquals(0, f.ended)
        assertTrue(f.microphoneOn)
        f.runner.stop()
    }
}
