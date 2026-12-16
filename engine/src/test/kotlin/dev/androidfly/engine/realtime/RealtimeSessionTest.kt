package dev.androidfly.engine.realtime

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Decision
import dev.androidfly.engine.Element
import dev.androidfly.engine.ModelRequest
import dev.androidfly.engine.Screen
import dev.androidfly.engine.model.ScreenPlanner
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RealtimeSessionTest {
    private class Peer : RealtimePeer {
        override val events = Channel<String>(32)
        val offers = mutableListOf<Boolean>()
        val sent = mutableListOf<JsonObject>()
        val audio = mutableListOf<Boolean>()
        var closeCount = 0
        var acknowledge = true
        var commitError: String? = null
        var functionOutput: Boolean? = null
        var respond: (JsonObject) -> String = { """{"type":"tap","target_id":"e3"}""" }
        override suspend fun offer(withMicrophone: Boolean): String {
            offers += withMicrophone
            return "offer"
        }
        override suspend fun connect(answerSdp: String) {
            assertEquals("answer", answerSdp)
            events.send("""{"type":"session.created"}""")
        }
        override fun send(message: String): Boolean {
            val event = JsonParser.parseString(message).asJsonObject
            sent += event
            if (!acknowledge) return true
            val reply = when (event["type"].asString) {
                "session.update" -> """{"type":"session.updated"}"""
                "input_audio_buffer.clear" -> """{"type":"input_audio_buffer.cleared"}"""
                "input_audio_buffer.commit" -> commitError ?: """{"type":"input_audio_buffer.committed","item_id":"speech-1"}"""
                "response.create" -> {
                    val request = event["response"].asJsonObject
                    val content = respond(request)
                    val output = if (functionOutput ?: request.has("tools")) JsonObject().apply {
                        addProperty("type", "function_call")
                        addProperty("status", "completed")
                        addProperty("name", "propose_action")
                        addProperty("arguments", content)
                    } else JsonObject().apply {
                        addProperty("type", "message")
                        addProperty("role", "assistant")
                        add("content", com.google.gson.JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("type", "output_text")
                                addProperty("text", content)
                            })
                        })
                    }
                    val id = request["metadata"].asJsonObject["request_id"].asString
                    fun result(key: String) = """{"type":"response.done","response":{"metadata":{"request_id":"$key"},"status":"completed","output":[$output]}}"""
                    events.trySend("""{"type":"response.output_text.delta","delta":"not a decision"}""")
                    events.trySend(result("different-response"))
                    result(id)
                }
                else -> error("Unexpected client event")
            }
            return events.trySend(reply).isSuccess
        }

        override fun microphone(enabled: Boolean) { audio += enabled }
        override fun close() {
            closeCount++
            events.close()
        }
    }

    private val profile = RealtimeProfile(useApiKey = true)
    private val signaling = Signaling { active, offer ->
        if (active.provider == Provider.OPENAI) {
            assertTrue(active.useApiKey)
            assertFalse(active.useUsb)
            assertTrue(active.token.isEmpty())
        }
        assertEquals("offer", offer)
        SignalResult.Answer("answer")
    }

    @Test fun textActionUsesCurrentScreenAndNeverEnablesAudio() = runTest {
        val peer = Peer()
        val session = RealtimeSession(profile, signaling, { peer })
        val app = AppInfo("Clock", "clock")
        val button = Element(3, listOf("Stopwatch"), Box(0, 0, 60, 45), clickable = true)
        val request = ModelRequest("Find the stopwatch", Screen("clock", listOf(button)), listOf(app), emptyList())
        val planner = ScreenPlanner(session::propose)
        assertEquals(Decision.Act(Action.Tap(button)), planner.next(request))
        val configure = peer.sent.first()["session"].asJsonObject
        assertEquals("text", configure["output_modalities"].asJsonArray.single().asString)
        assertFalse(configure.has("model"))
        assertTrue(configure["audio"].asJsonObject["input"].asJsonObject["turn_detection"].isJsonNull)
        val decision = peer.sent.last()["response"].asJsonObject
        val tool = decision["tools"].asJsonArray.single().asJsonObject
        assertEquals("propose_action", tool["name"].asString)
        assertFalse(tool["parameters"].asJsonObject["additionalProperties"].asBoolean)
        assertEquals("propose_action", decision["tool_choice"].asJsonObject["name"].asString)
        assertEquals("none", decision["conversation"].asString)
        assertTrue(decision["input"].toString().contains("Stopwatch"))
        assertTrue(profile.token.isEmpty())
        assertFalse(decision.toString().contains("sk-"))
        assertTrue(peer.audio.isEmpty())
        assertEquals(listOf(false), peer.offers)
        session.close()
        session.close()
        assertEquals(1, peer.closeCount)
    }

    @Test fun microphoneIsOffBeforeCommitAndTranscriptIsNotAnAction() = runTest {
        val peer = Peer()
        peer.respond = { request ->
            assertEquals(listOf(true, false), peer.audio)
            assertFalse(request.has("tools"))
            val item = request["input"].asJsonArray.single().asJsonObject
            assertEquals("item_reference", item["type"].asString)
            assertEquals("speech-1", item["id"].asString)
            "打开时钟"
        }
        val session = RealtimeSession(profile, signaling, { peer })
        assertNull(session.startVoice())
        assertEquals(listOf(true), peer.audio)
        assertEquals(TextReply.Content("打开时钟"), session.finishVoice())
        assertEquals(listOf("session.update", "input_audio_buffer.clear", "input_audio_buffer.commit", "response.create"),
            peer.sent.map { it["type"].asString })
        peer.respond = { "second request" }
        assertEquals(TextReply.Content("second request"), session.complete("Choose", "{}"))
        assertEquals(listOf(true), peer.offers)
        assertEquals(listOf(true, false), peer.audio)
        session.close()
    }

    @Test fun rejectsWrongResponseKindAndUnrequestedOrIncompleteFunctions() = runTest {
        val spoken = Peer().apply { functionOutput = true }
        val voice = RealtimeSession(profile, signaling, { spoken })
        assertNull(voice.startVoice())
        assertTrue(voice.finishVoice() is TextReply.Failure)
        assertEquals(1, spoken.closeCount)
        val prose = Peer().apply { functionOutput = false }
        val plan = RealtimeSession(profile, signaling, { prose })
        assertTrue(plan.propose("Choose", "{}") is TextReply.Failure)
        assertEquals(1, prose.closeCount)
        val item = """{"type":"function_call","name":"propose_action","status":"completed","arguments":"{}"}"""
        for (output in listOf(item.replace("propose_action", "execute"), item.replace("completed", "in_progress"), "$item,$item")) {
            val event = """{"type":"response.done","response":{"metadata":{"request_id":"id"},"status":"completed","output":[$output]}}"""
            assertTrue(OpenAiEvents.parse(event) is ServerEvent.Failure)
        }
    }

    @Test fun customProviderPlanningRemainsTextOnly() = runTest {
        val peer = Peer()
        val custom = RealtimeProfile(Provider.CUSTOM, "https://example.org/rtc", "custom")
        val session = RealtimeSession(custom, signaling, { peer })
        assertTrue(session.propose("Choose", "{}") is TextReply.Content)
        val request = peer.sent.last().getAsJsonObject("response")
        assertFalse(request.has("tools"))
        assertFalse(request.has("tool_choice"))
        session.close()
    }

    @Test fun audioRejectionExplainsTheStageAndDiscardsRawProviderDetails() = runTest {
        val peer = Peer().apply {
            commitError = """{"type":"error","error":{"code":"input_audio_buffer_commit_empty","message":"private details"}}"""
        }
        val session = RealtimeSession(profile, signaling, { peer })
        assertNull(session.startVoice())
        val failure = session.finishVoice() as TextReply.Failure
        assertTrue(failure.message.contains("Finishing audio"))
        assertTrue(failure.message.contains("too little audio"))
        assertFalse(failure.message.contains("private details"))
        assertEquals(listOf(true, false), peer.audio)
        assertEquals(1, peer.closeCount)
        assertFalse(peer.sent.any { it["type"].asString == "response.create" })
    }

    @Test fun failedResponsesAndUnknownErrorsNeverEchoProviderSuppliedText() {
        val failed = OpenAiEvents.parse(
            """{"type":"response.done","response":{"status":"failed","status_details":{"error":{"code":"insufficient_quota","message":"private details"}}}}""",
        ) as ServerEvent.Failure
        assertTrue(failed.message.contains("credits"))
        assertFalse(failed.message.contains("private"))
        val unknown = OpenAiEvents.parse(
            """{"type":"error","error":{"code":"private_code","message":"private details","param":"private details"}}""",
        ) as ServerEvent.Failure
        assertFalse(unknown.message.contains("private"))
    }

    @Test fun customSignalingAndConnectionTestSendNoInstruction() = runTest {
        val peer = Peer()
        val custom = RealtimeProfile(Provider.CUSTOM, "https://example.org/my-rtc", "my-model", token = "scoped-token")
        val session = RealtimeSession(custom, { active, _ ->
            assertEquals(custom, active)
            SignalResult.Answer("answer")
        }, { peer })
        assertNull(session.checkConnection())
        assertTrue(peer.audio.isEmpty())
        assertEquals("session.update", peer.sent.single()["type"].asString)
        assertFalse(peer.sent.toString().contains("scoped-token"))
        session.close()
    }

    @Test fun cancelDuringNegotiationCleansUpWithoutEnablingMicrophone() = runTest {
        val peer = Peer().apply { acknowledge = false }
        val session = RealtimeSession(profile, signaling, { peer })
        val operation = launch { session.startVoice() }
        runCurrent()
        operation.cancelAndJoin()
        assertEquals(1, peer.closeCount)
        assertTrue(peer.audio.isEmpty())
    }

    @Test fun disconnectedAndSilentServersFailClosed() = runTest {
        val peer = Peer().apply { acknowledge = false }
        val session = RealtimeSession(profile, signaling, { peer })
        assertTrue(session.complete("instruction", "test") is TextReply.Failure)
        assertEquals(1, peer.closeCount)
        val failed = Peer()
        val refused = RealtimeSession(profile, { _, _ -> SignalResult.Failure("Unauthorized") }, { failed })
        assertEquals("Unauthorized", refused.startVoice())
        assertEquals(1, failed.closeCount)
        assertTrue(failed.audio.isEmpty())
    }

    @Test fun malformedOrInterruptedModelOutputIsNeverAccepted() {
        listOf(
            "not json", "{}", """{"type":"response.done","response":{"status":"cancelled"}}""",
            """{"type":"response.done","type":"session.created"}""",
            """{"type":"response.done","response":{"status":"completed","output":[]}}""",
            """{"type":"response.done","response":{"status":"completed","metadata":{"request_id":"id"},"output":[{"type":"function_call"}]}}""",
            """{"type":"error","error":{"message":"secret provider details"}}""",
        ).forEach {
            val result = OpenAiEvents.parse(it)
            assertTrue(result is ServerEvent.Failure)
            assertFalse(result.toString().contains("secret provider details"))
        }
    }
}
