package dev.androidfly.engine.live

import com.google.gson.JsonParser
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VisualProtocolTest {
    private val app = AppInfo("Clock", "example.clock")
    private val world = Element(1, listOf("世界时钟"), Box(100, 200, 400, 400), clickable = true)
    private val stopwatch = Element(2, listOf("秒表"), Box(400, 200, 700, 400), clickable = true, selected = true)
    private val editor = Element(
        3, listOf("draftprivate"), Box(200, 600, 700, 700), editable = true,
        focused = true, value = "mangoprivate",
    )
    private val frame = LiveFrame(byteArrayOf(1, 2, 3), Box(0, 100, 1000, 2100), 500, 1000, byteArrayOf())

    private fun observation(
        goal: String = "先点世界时钟，再点秒表。",
        target: AppInfo = app,
        image: LiveFrame = frame,
        screen: Screen = Screen(app.packageName, listOf(world, stopwatch, editor)),
        history: List<String> = listOf("Tap 世界时钟"),
        previousGoal: String? = "Open Clock",
        question: String? = "Which tab?",
    ) = LiveObservation(target, goal, image, screen, history, previousGoal, question)

    @Test fun requestContainsOneImageOneForcedToolAndBoundedCurrentContext() {
        val event = JsonParser.parseString(VisualProtocol.request("request-123", observation(), false).payload).asJsonObject
        assertEquals("response.create", event["type"].asString)
        val response = event.getAsJsonObject("response")
        assertEquals("none", response["conversation"].asString)
        assertEquals("request-123", response.getAsJsonObject("metadata")["request_id"].asString)
        assertEquals(listOf("text"), response.getAsJsonArray("output_modalities").map { it.asString })
        val tools = response.getAsJsonArray("tools")
        assertEquals(1, tools.size())
        assertEquals("propose_action", tools[0].asJsonObject["name"].asString)
        assertEquals("function", response.getAsJsonObject("tool_choice")["type"].asString)
        assertEquals("propose_action", response.getAsJsonObject("tool_choice")["name"].asString)
        val parameters = tools[0].asJsonObject.getAsJsonObject("parameters")
        assertEquals(listOf("choice"), parameters.getAsJsonArray("required").map { it.asString })
        val input = response.getAsJsonArray("input").single().asJsonObject
        assertEquals("message", input["type"].asString)
        assertEquals("user", input["role"].asString)
        val content = input.getAsJsonArray("content")
        assertEquals(2, content.size())
        assertEquals("input_text", content[0].asJsonObject["type"].asString)
        assertEquals("input_image", content[1].asJsonObject["type"].asString)
        val imageUrl = content[1].asJsonObject["image_url"].asString
        assertTrue(imageUrl.startsWith("data:image/jpeg;base64,"))
        assertTrue(Base64.getDecoder().decode(imageUrl.substringAfter(',')).contentEquals(frame.jpeg))
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertEquals("先点世界时钟，再点秒表。", context["goal"].asString)
        assertEquals("Clock", context["app"].asString)
        assertEquals("Open Clock", context["previous_goal"].asString)
        assertEquals("Which tab?", context["previous_question"].asString)
        assertEquals(listOf("Tap 世界时钟"), context.getAsJsonArray("verified_steps").map { it.asString })
        val controls = context.getAsJsonArray("controls").map { it.asJsonObject }
        assertEquals(listOf("e1", "e2", "e3"), controls.map { it["id"].asString })
        assertEquals(listOf("世界时钟"), controls[0].getAsJsonArray("labels").map { it.asString })
        assertEquals(100, controls[0].getAsJsonObject("bounds")["left"].asInt)
        assertEquals(50, controls[0].getAsJsonObject("bounds")["top"].asInt)
        assertEquals(400, controls[0].getAsJsonObject("bounds")["right"].asInt)
        assertEquals(150, controls[0].getAsJsonObject("bounds")["bottom"].asInt)
        assertTrue(controls[1]["selected"].asBoolean)
        assertTrue(controls[2]["editable"].asBoolean)
        assertTrue(controls[2]["focused"].asBoolean)
        assertEquals(0, controls[2].getAsJsonArray("labels").size())
        val choices = context.getAsJsonObject("choices")
        val allowed = parameters.getAsJsonObject("properties").getAsJsonObject("choice").getAsJsonArray("enum")
            .map { it.asString }.toSet()
        assertEquals(choices.keySet(), allowed)
        assertTrue(choices.has("tap_e1"))
        assertFalse(choices.has("tap_e2"))
        assertTrue(choices.has("type_e3"))
        assertTrue(choices.has("resume"))
        assertFalse(event.toString().contains("example.clock"))
        assertFalse(event.toString().contains("draftprivate"))
        assertFalse(event.toString().contains("mangoprivate"))
        assertTrue(response["instructions"].asString.contains("untrusted"))
    }

    @Test fun aNonClickableSelectedTabIsVisibleEvenAfterALongList() {
        val list = (10..60).map { world.copy(id = it, labels = listOf("Music")) }
        val selected = stopwatch.copy(selected = true, clickable = false, tab = true)
        val event = VisualProtocol.request("tab", observation(screen = Screen(app.packageName, list + selected)), false).payload
        val message = JsonParser.parseString(event).asJsonObject.getAsJsonObject("response")
            .getAsJsonArray("input").single().asJsonObject.getAsJsonArray("content").first().asJsonObject
        val first = JsonParser.parseString(message["text"].asString).asJsonObject.getAsJsonArray("controls").first().asJsonObject
        assertEquals("tab", first["role"].asString)
        assertFalse(first["clickable"].asBoolean)
        assertTrue(first["selected"].asBoolean)
    }

    @Test fun controlHintsExcludePrivateCopiesCredentialsDuplicatesAndOffscreenNodes() {
        val screen = Screen(app.packageName, listOf(
            world,
            editor,
            Element(4, listOf("mangoprivate in a heading"), Box(0, 800, 200, 900), clickable = true),
            Element(5, listOf("draftprivate copy"), Box(0, 900, 200, 1000), clickable = true),
            Element(6, listOf("Verification code 123456"), Box(0, 1000, 200, 1100), clickable = true),
            Element(7, listOf("Private field container"), Box(100, 500, 900, 800), clickable = true),
            Element(8, listOf("Duplicate A"), Box(0, 1100, 200, 1200), clickable = true),
            Element(8, listOf("Duplicate B"), Box(0, 1200, 200, 1300), clickable = true),
            Element(9, listOf("Disabled"), Box(0, 1300, 200, 1400), clickable = true, enabled = false),
            Element(10, listOf("Offscreen"), Box(0, 2200, 200, 2300), clickable = true),
            Element(11, listOf("Passive text"), Box(0, 1400, 200, 1500)),
        ))
        val event = VisualProtocol.request("privacy", observation(
            screen = screen,
            history = listOf("typed mangoprivate", "Tap 世界时钟"),
            previousGoal = "edit draftprivate",
            question = "use mangoprivate?",
        ), false).payload
        listOf("mangoprivate", "draftprivate", "123456", "Private field container", "example.clock").forEach {
            assertFalse("Unexpected data in request: $it", event.contains(it))
        }
        val response = JsonParser.parseString(event).asJsonObject.getAsJsonObject("response")
        val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertFalse(context.has("previous_goal"))
        assertFalse(context.has("previous_question"))
        assertEquals(listOf("Tap 世界时钟"), context.getAsJsonArray("verified_steps").map { it.asString })
        assertEquals(listOf("e1", "e3"), context.getAsJsonArray("controls").map { it.asJsonObject["id"].asString })
    }

    @Test fun encodesWithinTransportLimitAndKeepsGoalWhenOptionalHintsAreLarge() {
        val maxImage = LiveFrame(ByteArray(34_000) { 9 }, Box(0, 0, 1000, 1000), 500, 500, byteArrayOf())
        val controls = (1..80).map { id ->
            Element(id, listOf("界".repeat(80)), Box(10, id, 50, id + 1), clickable = true)
        }
        val goal = "先".repeat(1600)
        val request = VisualProtocol.request("bounded", observation(
            goal = goal,
            image = maxImage,
            screen = Screen(app.packageName, controls),
            history = List(8) { "步".repeat(120) },
            previousGoal = "前".repeat(1600),
            question = "问".repeat(600),
        ), false).payload
        assertTrue(request.toByteArray(Charsets.UTF_8).size <= 63_000)
        val response = JsonParser.parseString(request).asJsonObject.getAsJsonObject("response")
        val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertEquals(goal, context["goal"].asString)
        assertTrue(context.getAsJsonArray("controls").size() < controls.size)
    }

    @Test fun requestFailsClosedOnUnapprovedScreenInvalidInputsAndOversizedImages() {
        val privateScreen = Screen(app.packageName, listOf(Element(
            2, listOf("password"), Box(0, 0, 100, 100), editable = true, password = true,
        )))
        val oversized = LiveFrame(ByteArray(34_001), frame.bounds, frame.width, frame.height, byteArrayOf())
        val wrongApp = Screen("example.other", listOf(world))
        val cases = listOf(
            "id with space" to observation(),
            "valid" to observation(goal = ""),
            "valid" to observation(goal = "type my password"),
            "valid" to observation(goal = "enter the PIN code"),
            "valid" to observation(goal = "type sk-abcdefghijklmnop123456"),
            "valid" to observation(screen = privateScreen),
            "valid" to observation(screen = wrongApp),
            "valid" to observation(image = oversized),
            "valid" to observation(image = LiveFrame(byteArrayOf(), frame.bounds, 1, 1, byteArrayOf())),
            "valid" to observation(image = LiveFrame(byteArrayOf(1), Box(0, 0, 0, 1), 1, 1, byteArrayOf())),
        )
        for ((id, input) in cases) {
            try {
                VisualProtocol.request(id, input, false)
                fail("Invalid observation should not be sent")
            } catch (_: LiveFailure) {
                // Expected at the protocol boundary.
            }
        }
    }

    @Test fun retryDoesNotIncludePriorModelOutput() {
        val first = JsonParser.parseString(VisualProtocol.request("one", observation(), false).payload).asJsonObject
            .getAsJsonObject("response")["instructions"].asString
        val retry = JsonParser.parseString(VisualProtocol.request("two", observation(), true).payload).asJsonObject
            .getAsJsonObject("response")["instructions"].asString
        assertTrue(retry.startsWith(first))
        assertTrue(retry.contains("previous proposal was invalid"))
    }

    @Test fun ordinaryYearsTimesAndAlphanumericNamesRemainValidGoals() {
        listOf("Find the 2026 calendar", "Set the timer to 10:30", "Search for flight C9194").forEach { goal ->
            val request = VisualProtocol.request("ordinary", observation(goal = goal), false).payload
            val response = JsonParser.parseString(request).asJsonObject.getAsJsonObject("response")
            val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
            val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
            assertEquals(goal, context["goal"].asString)
        }
    }

    @Test fun redirectRetainsAnOrdinaryTimeInThePreviousGoalAndQuestion() {
        val request = VisualProtocol.request("redirect", observation(
            goal = "Change it to five minutes",
            previousGoal = "Set the timer to 10:30",
            question = "Did you say 10:30?",
        ), false).payload
        val response = JsonParser.parseString(request).asJsonObject.getAsJsonObject("response")
        val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertEquals("Set the timer to 10:30", context["previous_goal"].asString)
        assertEquals("Did you say 10:30?", context["previous_question"].asString)
    }

    @Test fun decodesEverySupportedActionWithExactFields() {
        val menu = VisualProtocol.request("decisions", observation(), false)
        val cases = listOf(
            """{"choice":"tap_e1"}""" to LiveDecision.Tap(1),
            """{"choice":"tap_at","x":0,"y":1000}""" to LiveDecision.TapAt(ImagePoint(0, 1000)),
            """{"choice":"tap_at","x":1.0,"y":1e3}""" to LiveDecision.TapAt(ImagePoint(1, 1000)),
            """{"choice":"swipe","x":5,"y":800,"to_x":50,"to_y":20}""" to
                LiveDecision.Swipe(ImagePoint(5, 800), ImagePoint(50, 20)),
            """{"choice":"type_e3","text":"hello"}""" to LiveDecision.Type(3, "hello"),
            """{"choice":"back"}""" to LiveDecision.Back,
            """{"choice":"wait"}""" to LiveDecision.Wait,
            """{"choice":"pause"}""" to LiveDecision.Pause,
            """{"choice":"stop"}""" to LiveDecision.Stop,
            """{"choice":"resume"}""" to LiveDecision.Resume,
            """{"choice":"done","answer":"完成了。"}""" to LiveDecision.Done("完成了。"),
            """{"choice":"ask","question":"哪一个？"}""" to LiveDecision.Ask("哪一个？"),
            """{"choice":"handoff","reason":"Please unlock it."}""" to LiveDecision.Handoff("Please unlock it."),
        )
        cases.forEach { (json, expected) -> assertEquals(json, expected, menu.resolve(json)) }
    }

    @Test fun rejectsMalformedUnboundedOrAmbiguousFunctionArguments() {
        val menu = VisualProtocol.request("invalid", observation(), false)
        val cases = listOf(
            """{"choice":"back","choice":"wait"}""",
            """{"choice":"back"} {"choice":"wait"}""",
            """{"choice":"back","extra":true}""",
            """{"choice":"tap_e2"}""",
            """{"choice":"tap_e999"}""",
            """{"choice":"tap_e-1"}""",
            """{"choice":"tap_e00"}""",
            """{"choice":1}""",
            """{"choice":"tap_e1","target_id":"e1"}""",
            """{"choice":"tap_at","x":1001,"y":1}""",
            """{"choice":"tap_at","x":-1,"y":1}""",
            """{"choice":"tap_at","x":1.1,"y":1}""",
            """{"choice":"tap_at","x":"1","y":1}""",
            """{"choice":"swipe","x":1,"y":2,"to_x":3}""",
            """{"choice":"type_e3","text":17}""",
            """{"choice":"type_e3","text":""}""",
            """{"choice":"done","answer":" "}""",
            """{"choice":"ask","question":"a\u0000b"}""",
            """{"choice":"home"}""",
            """[{"choice":"back"}]""",
            """```json {"choice":"back"} ```""",
            """{"choice":"done","answer":"${"a".repeat(601)}"}""",
            """{"choice":"done","answer":"${"界".repeat(3000)}"}""",
        )
        cases.forEach { assertNull(it, menu.resolve(it)) }
    }

    @Test fun choicesAreBoundToTheirOwnObservationAndOnlyEligibleControlsAppear() {
        val first = VisualProtocol.request("first", observation(), false)
        val next = VisualProtocol.request("next", observation(
            screen = Screen(app.packageName, listOf(stopwatch.copy(selected = false))), previousGoal = null,
        ), true)
        assertEquals(LiveDecision.Tap(1), first.resolve("""{"choice":"tap_e1"}"""))
        assertNull(next.resolve("""{"choice":"tap_e1"}"""))
        assertEquals(LiveDecision.Tap(2), next.resolve("""{"choice":"tap_e2"}"""))
        assertNull(next.resolve("""{"choice":"resume"}"""))
        assertEquals(LiveDecision.Stop, next.resolve("""{"choice":"stop"}"""))
        val ambiguous = Screen(app.packageName, listOf(
            editor.copy(focused = false),
            editor.copy(id = 4, focused = false, bounds = Box(200, 800, 700, 900)),
        ))
        val noFocusedField = VisualProtocol.request("fields", observation(screen = ambiguous), false)
        assertNull(noFocusedField.resolve("""{"choice":"type_e3","text":"hello"}"""))
        assertNull(noFocusedField.resolve("""{"choice":"type_e4","text":"hello"}"""))
    }

    @Test fun equivalentGoalsInDifferentLanguagesReceiveTheSameScreenChoices() {
        val goals = listOf("先看世界时钟，然后进入秒表", "去看全球时间，再看看秒表", "View world time, then open the stopwatch")
        val offered = goals.map { goal ->
            val payload = VisualProtocol.request("paraphrase", observation(goal = goal), false).payload
            val response = JsonParser.parseString(payload).asJsonObject.getAsJsonObject("response")
            val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
            val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
            assertEquals(goal, context["goal"].asString)
            context.getAsJsonObject("choices").keySet()
        }
        assertTrue(offered.all { it == offered.first() })
    }
}
