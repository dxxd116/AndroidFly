package dev.androidfly.engine.live

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.androidfly.engine.MAX_INSTRUCTION_LENGTH
import dev.androidfly.engine.model.strictJson

/** Shared Realtime tool envelope and argument boundary for app and screen choices. */
internal object LiveTool {
    const val MAX_EVENT_BYTES = 63_000
    const val MAX_MESSAGE_LENGTH = 600
    private const val MAX_ARGUMENT_BYTES = 8_192
    private const val TOOL = "propose_action"
    private const val RETRY = "\nThe previous proposal was invalid. Pick exactly one currently offered choice and provide only its required fields."
    private val REQUEST_ID = Regex("[A-Za-z0-9_.:-]{1,128}")

    enum class Form { APP, SCREEN, TEXT, DRAFT }

    interface Menu<out T> {
        val payload: String
        fun resolve(arguments: String): T?
    }

    fun validate(id: String, goal: String) {
        if (!REQUEST_ID.matches(id)) throw LiveFailure("Could not identify the Realtime request.")
        if (goal.isBlank() || goal.length > MAX_INSTRUCTION_LENGTH || goal.hasInvalidControls()) {
            throw LiveFailure("The request is empty or too long.")
        }
        if (SECRET_GOAL.containsMatchIn(goal)) throw LiveFailure("Please handle private details manually.")
    }

    fun arguments(text: String): JsonObject? {
        if (text.length > MAX_ARGUMENT_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_ARGUMENT_BYTES) return null
        return strictJson(text) as? JsonObject
    }

    /**
     * The task and replies came from the person, not the current screen. In particular,
     * a generic editable label such as "message" must not erase the original task.
     * Keep the initial task ahead of optional questions and retain the latest replies.
     */
    fun appendFollowUp(context: JsonObject, followUp: LiveFollowUp?, screenReserveBytes: Int = 0, size: () -> Int) {
        if (followUp == null || size() > MAX_EVENT_BYTES) return
        val optionalLimit = MAX_EVENT_BYTES - screenReserveBytes
        fun userText(text: String) = text.trim().takeIf {
            it.isNotEmpty() && it.length <= MAX_INSTRUCTION_LENGTH &&
                !it.hasInvalidControls() && !SECRET_GOAL.containsMatchIn(it)
        }
        val task = userText(followUp.task) ?: return
        context.addProperty("original_task", task)
        if (size() > optionalLimit) context.remove("previous_goal")
        if (size() > optionalLimit) context.remove("previous_question")
        if (size() > MAX_EVENT_BYTES) throw LiveFailure("The current task is too large to send with this request.", turnOnly = true)
        val replies = mutableListOf<String>()
        for (reply in followUp.replies.takeLast(8).asReversed().mapNotNull(::userText)) {
            replies.add(0, reply)
            context.add("user_replies", JsonArray().apply { replies.forEach { add(it) } })
            if (size() > optionalLimit) {
                replies.removeAt(0)
                context.add("user_replies", JsonArray().apply { replies.forEach { add(it) } })
            }
        }
        if (replies.isEmpty()) context.remove("user_replies")
    }

    fun event(
        id: String, instructions: String, choices: JsonArray, form: Form,
        content: JsonArray, speechItemId: String?, retry: Boolean,
    ): JsonObject = JsonObject().apply {
        addProperty("type", "response.create")
        add("response", JsonObject().apply {
            addProperty("conversation", "none")
            add("metadata", JsonObject().apply { addProperty("request_id", id) })
            add("output_modalities", JsonArray().apply { add("text") })
            addProperty("instructions", instructions + if (retry) RETRY else "")
            add("tools", JsonArray().apply { add(tool(choices, form)) })
            add("tool_choice", JsonObject().apply {
                addProperty("type", "function")
                addProperty("name", TOOL)
            })
            add("input", JsonArray().apply {
                speechItemId?.let { itemId ->
                    add(JsonObject().apply {
                        addProperty("type", "item_reference")
                        addProperty("id", itemId)
                    })
                }
                add(JsonObject().apply {
                    addProperty("type", "message")
                    addProperty("role", "user")
                    add("content", content)
                })
            })
        })
    }

    private fun tool(choices: JsonArray, form: Form) = JsonObject().apply {
        addProperty("type", "function")
        addProperty("name", TOOL)
        addProperty("description", "Propose one next action for local validation and execution.")
        add("parameters", JsonObject().apply {
            addProperty("type", "object")
            addProperty("additionalProperties", false)
            add("required", JsonArray().apply { add("choice") })
            add("properties", JsonObject().apply properties@{
                add("choice", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "Exactly one id from the current choices object.")
                    add("enum", choices)
                })
                add("question", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "Only for ask. Request a necessary missing fact.")
                    addProperty("maxLength", MAX_MESSAGE_LENGTH)
                })
                if (form == Form.APP) return@properties
                for (coordinate in listOf("x", "y", "to_x", "to_y")) add(coordinate, JsonObject().apply {
                    addProperty("type", "integer")
                    addProperty("minimum", 0)
                    addProperty("maximum", 1000)
                })
                for (name in listOf("answer", "reason")) add(name, JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("maxLength", MAX_MESSAGE_LENGTH)
                })
                if (form == Form.TEXT || form == Form.DRAFT) add("text", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("maxLength", MAX_MESSAGE_LENGTH)
                    addProperty("description", if (form == Form.DRAFT)
                        "Only for a draft choice. Compose the full wording from the requested purpose."
                    else "Only for a type_e choice. Exactly the requested text.")
                })
                if (form == Form.DRAFT) add("recipient", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("maxLength", MAX_MESSAGE_LENGTH)
                    addProperty("description", "Only for a draft choice. The exact visible chat title.")
                })
            })
        })
    }
}

internal fun String.hasInvalidControls() = any { it.isISOControl() && it != '\n' && it != '\t' }

internal fun JsonObject.text(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

internal fun JsonObject.message(name: String): String? = text(name)?.takeIf {
    it.isNotBlank() && it.length <= LiveTool.MAX_MESSAGE_LENGTH && !it.hasInvalidControls()
}

internal val SECRET_GOAL = Regex(
    "(?i)\\b(password|passcode|passphrase|passkey|otp|one[ -]?time (code|password)|verification code|security code|cvv|cvc|credential|secret key|api key|credit card|debit card|(?:my|your|the|device|account|security)\\s+pin|pin\\s+(?:code|number))\\b|\\b(?:sk-[a-z0-9_-]{16,}|ek_[a-z0-9_-]{16,})\\b|密码|口令|验证码|动态码|校验码|银行卡|身份证|安全码|令牌|密钥",
)
