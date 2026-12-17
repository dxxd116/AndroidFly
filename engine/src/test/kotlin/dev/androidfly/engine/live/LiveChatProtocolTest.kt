package dev.androidfly.engine.live

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import org.junit.Assert.*
import org.junit.Test

class LiveChatProtocolTest {
    private val chat = AppInfo("WeChat", "com.tencent.mm")
    private val bounds = Box(0, 0, 1080, 2400)
    private val frame = LiveFrame(byteArrayOf(1, 2, 3), bounds, 540, 1200, ByteArray(512))
    private val title = Element(1, listOf("River"), Box(340, 80, 740, 150))
    private val field = Element(3, listOf("Message"), Box(110, 2050, 830, 2160),
        editable = true, focused = true, value = "")
    private val send = Element(4, listOf("Send"), Box(870, 2050, 1040, 2160), clickable = true)
    private val screen = Screen(chat.packageName, listOf(title, field, send), 7)
    private val task = "Send myself an afternoon greeting in WeChat"

    private fun observation(
        screen: Screen = this.screen,
        image: LiveFrame = frame,
        goal: String = task,
        history: List<String> = emptyList(),
        previousGoal: String? = null,
        question: String? = null,
        followUp: LiveFollowUp? = null,
        draftReady: Boolean = false,
    ) = LiveObservation(chat, goal, image, screen, history, previousGoal, question,
        followUp = followUp, draftReady = draftReady)

    private fun response(payload: String): JsonObject =
        JsonParser.parseString(payload).asJsonObject.getAsJsonObject("response")

    private fun context(payload: String): JsonObject {
        val input = response(payload).getAsJsonArray("input").map { it.asJsonObject }
            .single { it["type"].asString == "message" }
        return JsonParser.parseString(input.getAsJsonArray("content")[0].asJsonObject["text"].asString).asJsonObject
    }

    @Test fun draftProposalRequiresTextAndTheActualUnambiguousChatTitle() {
        val menu = VisualProtocol.request("draft", observation(), false)
        assertFalse(context(menu.payload).has("chat_title"))
        assertTrue(context(menu.payload).getAsJsonArray("controls").any { node ->
            node.asJsonObject.getAsJsonArray("labels").any { it.asString == "River" }
        })
        assertFalse(context(menu.payload).getAsJsonObject("choices").has("type_e3"))
        assertNull(menu.resolve("""{"choice":"type_e3","text":"Hello"}"""))
        assertEquals(LiveDecision.Draft(3, "下午好，祝你今天愉快！", "River"),
            menu.resolve("""{"choice":"draft_e3","text":"下午好，祝你今天愉快！","recipient":"River"}"""))
        assertNull(
            menu.resolve("""{"choice":"prepare_send_e3","text":"下午好！","recipient":"River"}"""))
        val invalid = listOf(
            """{"choice":"draft_e3","text":"Hello"}""",
            """{"choice":"draft_e3","recipient":"River"}""",
            """{"choice":"draft_e3","text":"","recipient":"River"}""",
            """{"choice":"draft_e3","text":"Hello","recipient":""}""",
            """{"choice":"draft_e3","text":"Hello","recipient":"Another Person"}""",
            """{"choice":"draft_e3","text":"Hello","recipient":"River","send":true}""",
            """{"choice":"draft_e3","text":"First","text":"Second","recipient":"River"}""",
            """{"choice":"draft_e3","text":17,"recipient":"River"}""",
            """{"choice":"draft_e3","text":"${"x".repeat(601)}","recipient":"River"}""",
            """{"choice":"draft_e4","text":"Hello","recipient":"River"}""",
        )
        invalid.forEach {
            assertNull(it.take(100), menu.resolve(it))
            assertNull(it.take(100), menu.resolve(it.replace("draft_e", "prepare_send_e")))
        }
        val properties = response(menu.payload).getAsJsonArray("tools")[0].asJsonObject
            .getAsJsonObject("parameters").getAsJsonObject("properties")
        assertTrue(properties.has("recipient"))
        assertTrue(properties.getAsJsonObject("choice").getAsJsonArray("enum").any { it.asString == "draft_e3" })
    }

    @Test fun aPurposeIsEnoughForComposingBeforeAndAfterTheFieldIsFocused() {
        val initial = screen.copy(elements = emptyList())
        val input = LiveObservation(chat, "你来写就好", frame, initial, emptyList(),
            question = "你想说什么？", speechItemId = "audio-2",
            followUp = LiveFollowUp(task, listOf("你来写就好")))
        val before = VisualProtocol.request("before", input, false, useOriginalSpeech = true)
        val focused = VisualProtocol.request("focused", observation(), false)
        for (proposal in listOf(before, focused)) {
            val instructions = response(proposal.payload)["instructions"].asString
            assertTrue(instructions.contains("delegates the wording to you"))
            assertTrue(instructions.contains("Do not ask what it should say"))
            assertFalse(instructions.contains("supply only literal text"))
            val args = response(proposal.payload).getAsJsonArray("tools")[0].asJsonObject
                .getAsJsonObject("parameters").getAsJsonObject("properties")
            assertEquals(proposal === focused, args.has("text"))
            assertEquals(proposal === focused, args.has("recipient"))
        }
        assertEquals(task, context(before.payload)["original_task"].asString)
        assertEquals("你来写就好", context(before.payload).getAsJsonArray("user_replies").single().asString)
        assertFalse(context(before.payload).getAsJsonObject("choices").has("draft_focused"))
        assertNull(before.resolve("""{"choice":"tap_at","x":322,"y":255,"text":"Hello"}"""))
        assertEquals(LiveDecision.Draft(3, "Have a good afternoon!", "River"),
            focused.resolve("""{"choice":"draft_e3","text":"Have a good afternoon!","recipient":"River"}"""))
    }

    @Test fun noDraftChoiceForAChangedOrAmbiguousTitleOrAnObscuredComposer() {
        val proposal = """{"choice":"draft_e3","text":"Hi","recipient":"River"}"""
        val changed = screen.copy(elements = listOf(title.copy(labels = listOf("Sky")), field, send))
        assertNull(VisualProtocol.request("changed", observation(screen = changed), false).resolve(proposal))
        val otherTitle = title.copy(id = 2, labels = listOf("Sky"), bounds = Box(350, 160, 730, 210))
        val ambiguous = screen.copy(elements = listOf(title, otherTitle, field, send))
        assertNull(VisualProtocol.request("ambiguous", observation(screen = ambiguous), false).resolve(proposal))
        val covered = LiveFrame(frame.jpeg, bounds, frame.width, frame.height, frame.signature,
            obscured = listOf(Box(0, 2000, 1080, 2200)))
        val menu = VisualProtocol.request("covered", observation(image = covered), false)
        assertFalse(context(menu.payload).getAsJsonObject("choices").has("draft_e3"))
        assertFalse(context(menu.payload).getAsJsonObject("choices").has("prepare_send_e3"))
        assertNull(menu.resolve(proposal))
        val coveredTitle = LiveFrame(frame.jpeg, bounds, frame.width, frame.height, frame.signature,
            obscured = listOf(Box(300, 70, 780, 170)))
        val maskedTitleMenu = VisualProtocol.request("covered-title", observation(image = coveredTitle), false)
        assertFalse(context(maskedTitleMenu.payload).has("chat_title"))
        assertFalse(context(maskedTitleMenu.payload).getAsJsonObject("choices").has("draft_e3"))
        assertNull(maskedTitleMenu.resolve("""{"choice":"type_e3","text":"Hello"}"""))
        assertNull(maskedTitleMenu.resolve(proposal))
        val secondField = field.copy(id = 8, bounds = Box(110, 1800, 830, 1900))
        assertNull(VisualProtocol.request("two-fields",
            observation(screen = screen.copy(elements = screen.elements + secondField)), false).resolve(proposal))
    }

    @Test fun titleUsesVisualLabelPrivacyFilters() {
        val privateTitle = title.copy(labels = listOf("River123456"))
        val privateScreen = screen.copy(elements = listOf(privateTitle, field, send))
        val menu = VisualProtocol.request("private-title", observation(screen = privateScreen), false)
        assertFalse(context(menu.payload).has("chat_title"))
        assertFalse(menu.payload.contains("River123456"))
        assertEquals(LiveDecision.Draft(3, "Hello", "River123456"),
            menu.resolve("""{"choice":"draft_e3","text":"Hello","recipient":"River123456"}"""))
    }

    @Test fun actualSendAndComposerRemainOfferedAheadOfALongConversation() {
        val bubbles = (10..90).map {
            Element(it, listOf("Bubble"), Box(20, 250 + it * 10, 500, 258 + it * 10), clickable = true)
        }
        val menu = VisualProtocol.request("long-chat",
            observation(screen = screen.copy(elements = bubbles + listOf(title, field, send))), false)
        val c = context(menu.payload)
        val controls = c.getAsJsonArray("controls").map { it.asJsonObject["id"].asString }
        assertEquals(listOf("e3", "e4"), controls.take(2))
        assertTrue(c.getAsJsonObject("choices").has("draft_e3"))
        assertTrue(c.getAsJsonObject("choices").has("tap_e4"))
        assertEquals(LiveDecision.Tap(4), menu.resolve("""{"choice":"tap_e4"}"""))
    }

    @Test fun followUpsRetainTaskAndAnswersDespiteACommonEditableFieldLabel() {
        val follow = LiveFollowUp(task, listOf("the current chat", "yes, continue"))
        val observed = observation(goal = "yes, continue", previousGoal = "message",
            question = "Which message?", followUp = follow)
        val visual = VisualProtocol.request("follow-screen", observed, false)
        val c = context(visual.payload)
        assertEquals(task, c["original_task"].asString)
        assertEquals(listOf("the current chat", "yes, continue"),
            c.getAsJsonArray("user_replies").map { it.asString })
        assertEquals("yes, continue", c["goal"].asString)
        assertFalse(c.has("previous_goal"))
        assertFalse(c.has("previous_question"))
        val appChoice = LiveAppProtocol.request("follow-app",
            LiveAppRequest("yes, continue", listOf(chat), chat, followUp = follow), false)
        val appContext = context(appChoice.payload)
        assertEquals(task, appContext["original_task"].asString)
        assertEquals(listOf("the current chat", "yes, continue"),
            appContext.getAsJsonArray("user_replies").map { it.asString })
        assertFalse(appChoice.payload.contains("input_image"))
        assertFalse(appChoice.payload.contains("River"))
        assertFalse(appChoice.payload.contains("Good afternoon"))
    }

    @Test fun aRewriteCanReferToTheSameProvidersPriorProposalButNeverReadsOtherFieldsIntoItsContext() {
        val proposed = "Good afternoon, have a wonderful day!"
        val binding = ChatBinding(chat.packageName, screen.windowId, bounds, "River", proposed)
        val change = "Please shorten the second part"
        val ready = screen.copy(elements = listOf(title, field.copy(value = proposed), send))
        fun ask(follow: LiveFollowUp?, prior: ChatBinding?) = VisualProtocol.request(
            "rewrite", LiveObservation(chat, change, frame, ready, listOf("Prepare draft"),
                followUp = follow, draftReady = true, previousProposal = prior), false,
        )
        val follow = LiveFollowUp(task, listOf(change))
        val c = context(ask(follow, binding).payload)
        assertEquals(proposed, c["previous_proposal"].asString)
        assertTrue(c.getAsJsonObject("choices").has("draft_e3"))
        assertFalse(ask(null, binding).payload.contains(proposed))
        assertFalse(ask(follow, null).payload.contains(proposed))
        assertFalse(LiveAppProtocol.request("another-app",
            LiveAppRequest(change, listOf(chat), chat, followUp = follow), false).payload.contains(proposed))
    }

    @Test fun updatedGoalRetainsContextAndDraftReadyHasNoDraftValue() {
        val observed = observation(goal = "Make it a little more cheerful", history = listOf("Prepared a message", "Sent message"),
            followUp = LiveFollowUp(task, listOf("Make it a little more cheerful")), draftReady = true,
            screen = screen.copy(elements = listOf(title, field.copy(value = "Hidden draft"), send)))
        val menu = VisualProtocol.request("ready", observed, false)
        val c = context(menu.payload)
        assertEquals(task, c["original_task"].asString)
        assertEquals("Make it a little more cheerful", c["goal"].asString)
        assertTrue(c["draft_ready"].asBoolean)
        assertTrue(c["message_sent"].asBoolean)
        assertEquals(listOf("Sent message"), c.getAsJsonArray("verified_steps").map { it.asString })
        assertFalse(menu.payload.contains("Hidden draft"))
        val instructions = response(menu.payload)["instructions"].asString
        assertTrue(instructions.contains("clear redirect"))
        assertTrue(instructions.contains("For a requested change"))
        assertTrue(instructions.contains("Sent message"))
        assertTrue(instructions.contains("never send it again"))
    }

    @Test fun followUpFiltersSecretsAndKeepsRecentRepliesWithinTheEventLimit() {
        val hugeFrame = LiveFrame(ByteArray(34_000) { 7 }, bounds, 540, 1200, ByteArray(512))
        val longTask = "发".repeat(1600)
        val replies = (1..8).map { "答".repeat(798) + it.toString() }
        val menu = VisualProtocol.request("long-follow",
            observation(image = hugeFrame, goal = "继续", followUp = LiveFollowUp(longTask, replies)), false)
        assertTrue(menu.payload.toByteArray(Charsets.UTF_8).size <= LiveTool.MAX_EVENT_BYTES)
        val c = context(menu.payload)
        assertEquals(longTask, c["original_task"].asString)
        val kept = c.getAsJsonArray("user_replies").map { it.asString }
        assertTrue(kept.isNotEmpty())
        assertEquals(replies.last(), kept.last())
        assertEquals(replies.takeLast(kept.size), kept)
        assertTrue(c.getAsJsonObject("choices").has("draft_e3"))
        assertTrue(c.getAsJsonObject("choices").has("tap_e4"))

        val longest = LiveFollowUp(longTask, List(8) { "答".repeat(1600) })
        val longestMenu = VisualProtocol.request("longest-follow",
            observation(image = hugeFrame, goal = "继续", followUp = longest), false)
        assertTrue(longestMenu.payload.toByteArray(Charsets.UTF_8).size <= LiveTool.MAX_EVENT_BYTES)
        assertEquals(longTask, context(longestMenu.payload)["original_task"].asString)
        assertTrue(context(longestMenu.payload).getAsJsonObject("choices").has("draft_e3"))

        val filtered = VisualProtocol.request("filtered",
            observation(goal = "Continue", followUp = LiveFollowUp(task,
                listOf("yes", "my password is secret", "the visible chat"))), false)
        assertEquals(listOf("yes", "the visible chat"),
            context(filtered.payload).getAsJsonArray("user_replies").map { it.asString })
        assertFalse(filtered.payload.contains("my password is secret"))
        val badTask = VisualProtocol.request("bad-task",
            observation(goal = "Continue", followUp = LiveFollowUp("enter my password", listOf("yes"))), false)
        assertFalse(context(badTask.payload).has("original_task"))
        assertFalse(context(badTask.payload).has("user_replies"))
    }

    @Test fun oversizedAppCatalogFallbackStillKeepsTheFollowUpWithoutScreenData() {
        val apps = (1..500).map { AppInfo("应用".repeat(40) + it, "example.a$it") }
        val menu = LiveAppProtocol.request("oversized",
            LiveAppRequest("Yes", apps, chat, followUp = LiveFollowUp(task, listOf("Yes"))), false)
        val c = context(menu.payload)
        assertEquals(task, c["original_task"].asString)
        assertEquals(listOf("Yes"), c.getAsJsonArray("user_replies").map { it.asString })
        assertEquals(setOf("ask", "use_screen"), c.getAsJsonObject("choices").keySet())
        assertFalse(menu.payload.contains("input_image"))
        assertFalse(menu.payload.contains("River"))
    }
}
