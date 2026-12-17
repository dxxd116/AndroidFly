package dev.androidfly.engine.live

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import dev.androidfly.engine.realtime.*
import kotlin.coroutines.CoroutineContext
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

    @Test fun appChoiceSendsNamesBeforeImagesAndSharesTheSameConnectionWithScreenDecisions() = runTest {
        val request = LiveAppRequest("Show my alarms", listOf(input.target), speechItemId = "alarm-audio")
        for (profile in listOf(RealtimeProfile(), RealtimeProfile(Provider.CUSTOM, "https://example.org/rtc", "custom"))) {
            val peer = Peer()
            val model = LiveRealtime(this, profile, signal, peer, false)
            model.connect {}
            model.listen(true)
            val result = async { model.chooseApp(request) }
            runCurrent()
            val menu = peer.request.toString()
            assertTrue(menu.contains("choose_app"))
            assertTrue(menu.contains(input.target.name))
            assertFalse(menu.contains(input.target.packageName))
            assertFalse(menu.contains("input_image"))
            assertEquals(profile.provider == Provider.OPENAI, menu.contains("alarm-audio"))
            val firstId = peer.id
            peer.complete(firstId, "bad", tap)
            runCurrent()
            assertNotEquals(firstId, peer.id)
            assertFalse(peer.request.toString().contains("input_image"))
            peer.complete(peer.id, "selected", tap.replace("tap_e9", "app_1"))
            assertEquals(LiveAppChoice.Open(input.target), result.await())
            val action = async { model.decide(input) }
            runCurrent()
            assertTrue(peer.request.toString().contains("input_image"))
            peer.complete(peer.id, "step", tap)
            assertEquals(LiveDecision.Tap(9), action.await())
            assertEquals(1, peer.sent.count { it["type"].asString == "session.update" })
            assertTrue(peer.mic)
            model.close()
        }
    }

    @Test fun lateAppChoiceCannotResolveAReplacementRequestWithTheSameChoiceId() = runTest {
        val peer = Peer()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false)
        model.connect { if (it == SpeechSignal.Started) model.interrupt() }
        model.listen(true)
        val old = async { model.chooseApp(LiveAppRequest("Show alarms", listOf(input.target))) }
        runCurrent()
        val stale = peer.id
        peer.event("""{"type":"input_audio_buffer.speech_started","item_id":"next"}""")
        runCurrent()
        assertTrue(old.isCancelled)
        val browser = AppInfo("Browser", "example.browser")
        val new = async { model.chooseApp(LiveAppRequest("Go online", listOf(browser))) }
        runCurrent()
        val valid = tap.replace("tap_e9", "app_1")
        peer.complete(stale, "old", valid)
        runCurrent()
        assertTrue(new.isActive)
        peer.complete(peer.id, "new", valid)
        assertEquals(LiveAppChoice.Open(browser), new.await())
        model.close()
    }

    @Test fun siteMentionAndCurrentTreeUseOneScreenDecisionForEitherProvider() = runTest {
        val chrome = AppInfo("Chrome", "com.android.chrome")
        val request = LiveObservation(chrome, "Don't open google.com. Tap Clock.", input.frame,
            input.screen.copy(packageName = chrome.packageName), emptyList(), speechItemId = "spoken-goal")
        for (profile in listOf(RealtimeProfile(), RealtimeProfile(Provider.CUSTOM, "https://example.org/rtc", "custom"))) {
            val peer = Peer()
            val model = LiveRealtime(this, profile, signal, peer, false)
            model.connect {}
            val result = async { model.decide(request) }
            runCurrent()
            assertTrue(peer.request.toString().contains("open_website"))
            val screen = peer.request.toString()
            assertTrue(screen.contains("tap_e9"))
            assertTrue(screen.contains("input_image"))
            assertTrue(screen.contains("accessibility_tree"))
            assertFalse(screen.contains("use_screen"))
            assertEquals(profile.provider == Provider.OPENAI, screen.contains("spoken-goal"))
            peer.complete(peer.id, "action", tap)
            assertEquals(LiveDecision.Tap(9), result.await())
            assertEquals(1, peer.sent.count { it["type"].asString == "response.create" })
            model.close()
        }
    }

    @Test fun spokenActionReferencesTheCurrentAudioOnlyForTheOpenAiAdapter() = runTest {
        val spoken = LiveObservation(input.target, "Tap the clock", input.frame, input.screen,
            listOf("Previous step"), speechItemId = "spoken-item")
        for (profile in listOf(RealtimeProfile(), RealtimeProfile(Provider.CUSTOM, "https://example.org/rtc", "custom"))) {
            val peer = Peer()
            val model = LiveRealtime(this, profile, signal, peer, false)
            model.connect {}
            val result = async { model.decide(spoken) }
            runCurrent()
            val items = peer.request.getAsJsonArray("input")
            if (profile.provider == Provider.OPENAI) {
                assertEquals(2, items.size())
                assertEquals("item_reference", items.first().asJsonObject["type"].asString)
                assertEquals("spoken-item", items.first().asJsonObject["id"].asString)
            } else {
                assertEquals(1, items.size())
                assertFalse(peer.request.toString().contains("spoken-item"))
            }
            assertEquals("message", items.last().asJsonObject["type"].asString)
            peer.complete(peer.id, "decision", tap)
            assertEquals(LiveDecision.Tap(9), result.await())
            model.close()
        }
    }

    @Test fun shortStopRechecksOnlyTheCurrentSpeechAndNeverAsksForAnAction() = runTest {
        val peer = Peer()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false)
        model.connect {}
        for ((item, verdict) in listOf("a" to "OTHER", "b" to "STOP")) {
            val result = async { model.confirmStop(item) }
            runCurrent()
            val ref = peer.request.getAsJsonArray("input").single().asJsonObject
            assertEquals(item, ref["id"].asString)
            assertEquals("item_reference", ref["type"].asString)
            assertFalse(peer.request.has("tools"))
            peer.complete(peer.id, "verdict-$item", transcript.replace("先去世界时钟，再点秒表。", verdict))
            assertEquals(verdict == "STOP", result.await())
        }
        val slow = async { model.confirmStop("uncertain") }
        runCurrent()
        peer.created(peer.id, "slow")
        advanceTimeBy(5_001)
        assertTrue(slow.await())
        assertEquals("response.cancel", peer.sent.last()["type"].asString)
        model.close()

        val custom = Peer()
        val other = LiveRealtime(this, RealtimeProfile(Provider.CUSTOM, "https://example.org/rtc", "custom"),
            signal, custom, false)
        other.connect {}
        assertTrue(other.confirmStop("speech"))
        assertFalse(custom.sent.any { it["type"].asString == "response.create" })
        other.close()
    }

    @Test fun approvalChecksOnlyOneFreshAudioItemAndTimesOutWithoutConsent() = runTest {
        val peer = Peer()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, true)
        val events = mutableListOf<SpeechSignal>()
        model.connect(events::add)
        model.listen(true)
        repeat(2) {
            peer.event("""{"type":"input_audio_buffer.speech_started","item_id":"new_reply"}""")
            peer.event("""{"type":"input_audio_buffer.committed","item_id":"new_reply"}""")
            runCurrent()
        }
        assertEquals(listOf(SpeechSignal.Started, SpeechSignal.Committed("new_reply")), events)
        val check = async { model.reviewReply("new_reply", "private transcript", true) }
        runCurrent()
        val request = peer.request
        assertEquals("none", request["conversation"].asString)
        val ref = request.getAsJsonArray("input").single().asJsonObject
        assertEquals("new_reply", ref["id"].asString)
        assertEquals("item_reference", ref["type"].asString)
        assertFalse(request.has("tools"))
        assertFalse(request.toString().contains("private transcript"))
        assertTrue(request["instructions"].asString.contains("send the exact message"))
        peer.complete(peer.id, "confirmation", transcript.replace("先去世界时钟，再点秒表。", "APPROVE"))
        assertEquals(LiveReviewReply.APPROVE, check.await())
        val ambiguous = async { model.reviewReply("partial", "maybe", false) }
        runCurrent()
        peer.complete(peer.id, "bad", transcript.replace("先去世界时钟，再点秒表。", "APPROVE or DECLINE"))
        assertEquals(LiveReviewReply.UNCLEAR, ambiguous.await())
        val pending = async { model.reviewReply("timeout", "send it", true) }
        runCurrent()
        peer.created(peer.id, "slow-check")
        advanceTimeBy(8_001)
        assertEquals(LiveReviewReply.UNCLEAR, pending.await())
        assertEquals("response.cancel", peer.sent.last()["type"].asString)
        assertTrue(peer.mic)
        model.close()
    }

    @Test fun aQueuedVideoRequestCannotBlockSpeechOrSendItsFrameAfterInterruption() = runTest {
        val queue = ArrayDeque<Runnable>()
        val video = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        }
        val peer = Peer()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false, videoContext = video)
        val seen = mutableListOf<SpeechSignal>()
        model.connect(seen::add)
        model.listen(true)
        val old = async { model.decide(input) }
        runCurrent()
        assertEquals(1, queue.size)
        peer.event("""{"type":"input_audio_buffer.speech_started","item_id":"new"}""")
        peer.event("""{"type":"input_audio_buffer.committed","item_id":"new"}""")
        runCurrent()
        assertEquals(listOf(SpeechSignal.Started, SpeechSignal.Committed("new")), seen)
        val words = async { model.transcribe("new") }
        runCurrent()
        peer.complete(peer.id, "reply", transcript)
        assertTrue(words.await().contains("秒表"))
        queue.removeFirst().run()
        runCurrent()
        assertTrue(old.isCancelled)
        assertEquals(1, peer.sent.count { it["type"].asString == "response.create" })
        assertFalse(peer.sent.any { it.toString().contains("input_image") })
        model.close()
    }

    @Test fun onlyOpenAiOptsIntoNearFieldFilteringAndStricterSpeechDetection() = runTest {
        for (profile in listOf(RealtimeProfile(), RealtimeProfile(Provider.CUSTOM, "https://example.org/rtc", "custom"))) {
            val peer = Peer()
            val model = LiveRealtime(this, profile, signal, peer, false, {})
            model.connect {}
            val config = peer.sent.single { it["type"].asString == "session.update" }
                .getAsJsonObject("session").getAsJsonObject("audio").getAsJsonObject("input")
            val vad = config.getAsJsonObject("turn_detection")
            if (profile.provider == Provider.OPENAI) {
                assertEquals("near_field", config.getAsJsonObject("noise_reduction")["type"].asString)
                assertEquals(0.55, vad["threshold"].asDouble, 0.001)
            } else {
                assertFalse(config.has("noise_reduction"))
                assertEquals(0.45, vad["threshold"].asDouble, 0.001)
            }
            model.close()
        }
    }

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
        assertTrue((action.await() as LiveFailure).turnOnly)
        assertEquals(2, peer.sent.count { it["type"].asString == "response.create" })
        model.close()
    }

    @Test fun aTimedOutResponseReleasesItsSlotAndDoesNotEndTheCall() = runTest {
        val peer = Peer()
        val model = LiveRealtime(this, RealtimeProfile(), signal, peer, false)
        model.connect {}
        model.listen(true)
        val first = async { runCatching { model.transcribe("a") }.exceptionOrNull() }
        advanceTimeBy(26_000)
        assertTrue((first.await() as LiveFailure).turnOnly)
        assertEquals(0, peer.closed)
        assertTrue(peer.mic)
        val next = async { model.transcribe("b") }
        runCurrent()
        peer.complete(peer.id, "next-id", transcript)
        assertTrue(next.await().contains("秒表"))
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
