package dev.androidfly.engine.live

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import dev.androidfly.engine.realtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveRealtimeTest {
    private class Peer : RealtimePeer {
        override val events = Channel<String>(64)
        val sent = mutableListOf<JsonObject>()
        var mic = false
        var closed = 0
        var badVad = false
        override suspend fun offer(withMicrophone: Boolean): String {
            assertTrue(withMicrophone)
            assertFalse(mic)
            return "offer"
        }
        override suspend fun connect(answerSdp: String) {
            assertEquals("answer", answerSdp)
            event("""{"type":"session.created"}""")
        }
        fun event(payload: String) = check(events.trySend(payload).isSuccess)
        override fun send(message: String): Boolean {
            val event = JsonParser.parseString(message).asJsonObject
            sent += event
            when (event["type"].asString) {
                "session.update" -> {
                    val session = event.getAsJsonObject("session").deepCopy()
                    val vad = session["audio"].asJsonObject["input"].asJsonObject["turn_detection"].asJsonObject
                    assertEquals("server_vad", vad["type"].asString)
                    assertTrue(vad["silence_duration_ms"].asInt >= 1200)
                    assertFalse(vad["create_response"].asBoolean)
                    assertFalse(vad["interrupt_response"].asBoolean)
                    if (badVad) vad.addProperty("create_response", true)
                    event("""{"type":"session.updated","session":$session}""")
                }
                "input_audio_buffer.clear" -> event("""{"type":"input_audio_buffer.cleared"}""")
            }
            return true
        }
        val request: JsonObject get() = sent.last { it["type"].asString == "response.create" }.getAsJsonObject("response")
        val id: String get() = request["metadata"].asJsonObject["request_id"].asString
        fun created(correlation: String, providerId: String) =
            event("""{"type":"response.created","response":{"id":"$providerId","metadata":{"request_id":"$correlation"}}}""")
        fun complete(correlation: String, providerId: String, output: String) =
            event("""{"type":"response.done","response":{"id":"$providerId","status":"completed","metadata":{"request_id":"$correlation"},"output":[$output]}}""")
        override fun microphone(enabled: Boolean) { mic = enabled }
        override fun close() { closed++; mic = false; events.close() }
    }

    private val input = LiveObservation(AppInfo("Clock", "test.clock"), "Tap Clock",
        LiveFrame(byteArrayOf(1, 2, 3), Box(0, 0, 600, 900), 200, 300, ByteArray(512)),
        Screen("test.clock", listOf(Element(9, listOf("Clock"), Box(50, 720, 200, 890), clickable = true)), 4), emptyList())
    private val tap = """{"type":"function_call","name":"propose_action","status":"completed","arguments":"{\"choice\":\"tap_e9\"}"}"""
    private val transcript = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"先去世界时钟，再点秒表。"}]}"""
    private val voice = """{"type":"message","role":"assistant","content":[{"type":"output_audio","transcript":"Done"}]}"""
    private val signal = Signaling { _, _ -> SignalResult.Answer("answer") }

    @Test fun oneCallReceivesSpeechImageAndAudioWithOnlySelectedProfile() = runTest {
        val peer = Peer()
        val profile = RealtimeProfile(Provider.CUSTOM, "https://example.org/rtc", "custom")
        val seen = mutableListOf<SpeechSignal>()
        val audio = mutableListOf<Boolean>()
        val model = LiveRealtime(this, profile, Signaling { p, offer ->
            assertSame(profile, p)
            assertEquals("offer", offer)
            SignalResult.Answer("answer")
        }, peer, true, audio::add)
        model.connect(seen::add)
        assertFalse(peer.mic)
        model.listen(true)
        peer.event("""{"type":"input_audio_buffer.speech_started","item_id":"turn1"}""")
        peer.event("""{"type":"input_audio_buffer.committed","item_id":"old"}""")
        peer.event("""{"type":"input_audio_buffer.committed","item_id":"turn1"}""")
        peer.event("""{"type":"input_audio_buffer.committed","item_id":"turn1"}""")
        runCurrent()
        assertEquals(listOf(SpeechSignal.Started, SpeechSignal.Committed("turn1")), seen)
        val text = async { model.transcribe("turn1") }
        runCurrent()
        assertEquals("turn1", peer.request.getAsJsonArray("input")[0].asJsonObject["id"].asString)
        assertFalse(peer.request.has("tools"))
        peer.complete(peer.id, "resp-A", transcript)
        assertEquals("先去世界时钟，再点秒表。", text.await())
        val action = async { model.decide(input) }
        runCurrent()
        assertTrue(peer.request.toString().contains("data:image/jpeg;base64,"))
        peer.complete(peer.id, "resp-B", tap)
        assertEquals(LiveDecision.Tap(9), action.await())
        val spoken = launch { model.speak("Done") }
        runCurrent()
        assertEquals("audio", peer.request.getAsJsonArray("output_modalities").single().asString)
        assertEquals(listOf(true), audio)
        peer.created(peer.id, "resp-C")
        peer.complete(peer.id, "resp-C", voice)
        runCurrent()
        assertTrue(spoken.isActive)
        peer.event("""{"type":"output_audio_buffer.stopped","response_id":"resp-C"}""")
        spoken.join()
        assertEquals(listOf(true, false), audio)
        assertTrue(peer.mic)
        model.close()
        model.close()
        assertEquals(1, peer.closed)
        assertFalse(peer.mic)
    }

    @Test fun supersededCallCannotRespondToANewTurnEvenBeforeResponseCreated() = runTest {
        val peer = Peer()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false)
        model.connect { if (it == SpeechSignal.Started) model.interrupt() }
        model.listen(true)
        val old = async { model.decide(input) }
        runCurrent()
        val first = peer.id
        peer.event("""{"type":"input_audio_buffer.speech_started","item_id":"new"}""")
        runCurrent()
        assertTrue(old.isCancelled)
        val next = async { model.transcribe("new") }
        runCurrent()
        val second = peer.id
        assertNotEquals(first, second)
        peer.created(first, "stale-id")
        peer.complete(first, "stale-id", tap)
        runCurrent()
        assertTrue(next.isActive)
        assertEquals("response.cancel", peer.sent.last()["type"].asString)
        assertEquals("stale-id", peer.sent.last()["response_id"].asString)
        peer.complete(second, "next-id", transcript)
        assertTrue(next.await().contains("秒表"))
        model.close()
    }

    @Test fun cancelsSpokenOutputWithoutCancellingNextSpeech() = runTest {
        val peer = Peer()
        val audio = mutableListOf<Boolean>()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, true, audio::add)
        model.connect {}
        val speaking = launch { model.speak("Here") }
        runCurrent()
        peer.created(peer.id, "speaking")
        runCurrent()
        model.interrupt()
        runCurrent()
        assertTrue(speaking.isCancelled)
        assertEquals(listOf(true, false), audio)
        assertEquals(listOf("response.cancel", "output_audio_buffer.clear"), peer.sent.takeLast(2).map { it["type"].asString })
        assertEquals("speaking", peer.sent[peer.sent.lastIndex - 1]["response_id"].asString)
        model.close()
    }

    @Test fun malformedOrMultipleToolCallsHaveOneBoundedRetry() = runTest {
        val peer = Peer()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false)
        model.connect {}
        val action = async { runCatching { model.decide(input) }.exceptionOrNull() }
        runCurrent()
        peer.complete(peer.id, "bad", "$tap,$tap")
        runCurrent()
        peer.complete(peer.id, "bad2", tap.replace("propose_action", "run_shell"))
        assertTrue(action.await() is LiveFailure)
        assertEquals(2, peer.sent.count { it["type"].asString == "response.create" })
        model.close()
    }

    @Test fun failingToDisableAutomaticResponsesPreventsMicrophoneActivation() = runTest {
        val peer = Peer().apply { badVad = true }
        val seen = mutableListOf<SpeechSignal>()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false)
        assertTrue(runCatching { model.connect(seen::add) }.exceptionOrNull() is LiveFailure)
        assertFalse(peer.mic)
        assertTrue(seen.single() is SpeechSignal.Failed)
        model.close()
    }

    @Test fun pauseDiscardsLateCommitAndProviderErrorsNeverEchoPrivateText() = runTest {
        val peer = Peer()
        val seen = mutableListOf<SpeechSignal>()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false)
        model.connect(seen::add)
        model.listen(true)
        peer.event("""{"type":"input_audio_buffer.speech_started","item_id":"turn"}""")
        runCurrent()
        model.listen(false)
        model.listen(true)
        peer.event("""{"type":"input_audio_buffer.committed","item_id":"turn"}""")
        peer.event("""{"type":"error","error":{"code":"invalid_api_key","message":"PrivateText"}}""")
        runCurrent()
        assertEquals(2, seen.size)
        assertTrue(seen.first() is SpeechSignal.Started)
        val error = seen.last() as SpeechSignal.Failed
        assertFalse(error.message.contains("PrivateText"))
        model.close()
    }
}
