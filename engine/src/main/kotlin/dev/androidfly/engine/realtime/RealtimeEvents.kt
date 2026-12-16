package dev.androidfly.engine.realtime

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import dev.androidfly.engine.model.strictJson

/** A different event dialect can reuse the same peer, signaling and phone-control engine. */
interface RealtimeEvents {
    fun configure(profile: RealtimeProfile): String
    fun clearAudio(): String
    fun commitAudio(): String
    fun request(id: String, instructions: String, input: RealtimeInput): String
    fun parse(payload: String): ServerEvent
}

sealed interface RealtimeInput {
    data class Text(val text: String, val requestProposal: Boolean = false) : RealtimeInput
    data class Speech(val itemId: String) : RealtimeInput
}

sealed interface ServerEvent {
    data object Created : ServerEvent
    data object Ready : ServerEvent
    data object Cleared : ServerEvent
    data class Committed(val itemId: String) : ServerEvent
    data class Response(val id: String, val text: String, val proposal: Boolean = false) : ServerEvent
    data class Failure(val message: String) : ServerEvent
    data object Other : ServerEvent
}

/** OpenAI GA Realtime data-channel events. Audio is carried on the media track. */
object OpenAiEvents : RealtimeEvents {
    private const val PROPOSE = "propose_action"
    private val proposalTool = JsonObject().apply {
        addProperty("type", "function")
        addProperty("name", PROPOSE)
        addProperty("description", "Propose exactly one next step for local validation. Omit fields that do not apply.")
        add("parameters", JsonObject().apply {
            addProperty("type", "object")
            addProperty("additionalProperties", false)
            add("required", JsonArray().apply { add("type") })
            add("properties", JsonObject().apply {
                add("type", JsonObject().apply {
                    addProperty("type", "string")
                    add("enum", JsonArray().apply {
                        for (kind in listOf("open", "tap", "type", "submit", "point", "scroll", "back", "home",
                                "ask", "done", "handoff")) add(kind)
                    })
                })
                for ((key, detail) in mapOf(
                    "target_id" to "Exact current element id for tap, type, submit, point or targeted scroll.",
                    "app_id" to "Exact app id for open only.",
                    "direction" to "For scroll only, one of up, down, left, right.",
                    "text" to "For type only, a literal substring of the requested text.",
                    "question" to "For ask only, one short clarification.",
                    "answer" to "For done only, report the confirmed result.",
                    "reason" to "For handoff only, explain why the user must take over.",
                )) add(key, JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", detail)
                })
            })
        })
    }

    override fun configure(profile: RealtimeProfile): String = JsonObject().apply {
        addProperty("type", "session.update")
        add("session", JsonObject().apply {
            addProperty("type", "realtime")
            // The model is bound at call creation, never changed by session.update.
            add("output_modalities", JsonArray().apply { add("text") })
            add("audio", JsonObject().apply {
                add("input", JsonObject().apply { add("turn_detection", JsonNull.INSTANCE) })
            })
        })
    }.toString()

    override fun clearAudio() = """{"type":"input_audio_buffer.clear"}"""
    override fun commitAudio() = """{"type":"input_audio_buffer.commit"}"""

    override fun request(id: String, instructions: String, input: RealtimeInput): String = JsonObject().apply {
        addProperty("type", "response.create")
        add("response", JsonObject().apply {
            // Each decision is grounded in a single fresh observation. Old app labels are not context.
            addProperty("conversation", "none")
            add("metadata", JsonObject().apply { addProperty("request_id", id) })
            add("output_modalities", JsonArray().apply { add("text") })
            if (input is RealtimeInput.Text && input.requestProposal) {
                addProperty("instructions", instructions +
                    "\nUse that JSON object as the arguments of propose_action. Call it once, without commentary.")
                add("tools", JsonArray().apply { add(proposalTool) })
                add("tool_choice", JsonObject().apply {
                    addProperty("type", "function")
                    addProperty("name", PROPOSE)
                })
            } else addProperty("instructions", instructions)
            add("input", JsonArray().apply {
                add(JsonObject().apply {
                    when (input) {
                        is RealtimeInput.Text -> {
                            addProperty("type", "message")
                            addProperty("role", "user")
                            add("content", JsonArray().apply {
                                add(JsonObject().apply {
                                    addProperty("type", "input_text")
                                    addProperty("text", input.text)
                                })
                            })
                        }
                        is RealtimeInput.Speech -> {
                            addProperty("type", "item_reference")
                            addProperty("id", input.itemId)
                        }
                    }
                })
            })
        })
    }.toString()

    override fun parse(payload: String): ServerEvent {
        val invalid = ServerEvent.Failure("The provider sent an invalid Realtime event.")
        val json = strictJson(payload) as? JsonObject ?: return invalid
        return when (json.string("type")) {
            "session.created" -> ServerEvent.Created
            "session.updated" -> ServerEvent.Ready
            "input_audio_buffer.cleared" -> ServerEvent.Cleared
            "input_audio_buffer.committed" -> json.string("item_id")?.takeIf { it.length in 1..256 }
                ?.let(ServerEvent::Committed) ?: invalid
            "error" -> providerFailure(json["error"] as? JsonObject)
            "response.done" -> {
                val response = json["response"] as? JsonObject ?: return invalid
                if (response.string("status") != "completed") {
                    val details = response["status_details"] as? JsonObject
                    (details?.get("error") as? JsonObject)?.let { return providerFailure(it) }
                    return ServerEvent.Failure("The provider didn’t complete the response.")
                }
                val id = (response["metadata"] as? JsonObject)?.string("request_id") ?: return invalid
                val output = (response["output"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return invalid
                if (output.string("type") == "function_call") {
                    if (output.string("name") != PROPOSE || output.string("status") != "completed") return invalid
                    val args = output.string("arguments")?.takeIf { it.length in 1..8192 } ?: return invalid
                    // This is a candidate only. ScreenPlanner owns JSON and target validation.
                    return ServerEvent.Response(id, args, proposal = true)
                }
                if (output.string("type") != "message" || output.string("role") != "assistant") return invalid
                val part = (output["content"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return invalid
                if (part.string("type") != "output_text") return invalid
                val text = part.string("text")?.trim()?.takeIf { it.length in 1..8192 } ?: return invalid
                ServerEvent.Response(id, text)
            }
            null -> invalid
            else -> ServerEvent.Other
        }
    }

    // Error messages, unknown codes and parameter names can echo credentials or user data.
    // Translate only known categories into instructions we control.
    private fun providerFailure(error: JsonObject?): ServerEvent.Failure = ServerEvent.Failure(
        when (error?.string("code")) {
            "input_audio_buffer_commit_empty", "input_audio_buffer_commit_too_small" ->
                "The provider received too little audio. Wait for Listening, speak and try Finish again."
            "invalid_api_key", "session_expired", "expired_token" ->
                "The Realtime session needs fresh credentials. Reconnect and try again."
            "insufficient_quota", "billing_hard_limit_reached" ->
                "The provider reported a usage limit. Check the API project’s credits and spending limit."
            "rate_limit_exceeded" -> "The provider is rate limiting requests. Wait and try again."
            "model_not_found" -> "The selected Realtime model is unavailable. Check the provider settings."
            "item_not_found", "conversation_item_not_found" -> "The provider couldn’t find the committed voice input."
            "invalid_value", "unknown_parameter", "unsupported_value", "missing_required_parameter" ->
                "The provider rejected a Realtime event parameter. Check the model and event format."
            else -> when (error?.string("type")) {
                "server_error" -> "The provider had a server error. Please try again."
                "invalid_request_error" -> "The provider rejected the Realtime event format."
                else -> "The provider rejected the Realtime request."
            }
        },
    )

    private fun JsonObject.string(key: String) =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
}
