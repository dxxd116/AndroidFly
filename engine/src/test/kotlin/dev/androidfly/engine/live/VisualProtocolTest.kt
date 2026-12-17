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
        allowSessionControls: Boolean = true,
        speechItemId: String? = null,
    ) = LiveObservation(target, goal, image, screen, history, previousGoal, question, allowSessionControls, speechItemId)

    @Test fun onlyTheBoundChromeChoiceCanNavigateWithoutSupplyingAUrl() {
        val chrome = AppInfo("Chrome", "com.android.chrome")
        val page = Screen(chrome.packageName, listOf(editor), 3, true, browserHost = "previous.example")
        fun menu(screen: Screen = page, goal: String = "open Google.com", history: List<String> = emptyList()) =
            VisualProtocol.request("chrome", observation(goal, chrome, frame, screen, history), false)
        val open = """{"choice":"open_website"}"""
        val first = menu()
        assertEquals(LiveDecision.OpenWebsite, first.resolve(open))
        assertNull(first.resolve("""{"choice":"use_screen"}"""))
        assertEquals(LiveDecision.TapAt(ImagePoint(430, 75)), first.resolve("""{"choice":"tap_at","x":430,"y":75}"""))
        assertEquals(LiveDecision.Type(3, "Google.com"), first.resolve("""{"choice":"type_e3","text":"Google.com"}"""))
        assertTrue(first.payload.contains("accessibility_tree"))
        assertTrue(first.payload.contains("https://google.com/"))
        assertFalse(first.payload.contains("previous.example"))
        assertNull(first.resolve("""{"choice":"open_website","url":"https://other.example/"}"""))
        assertNull(first.resolve("""{"choice":"open_website","text":"google.com"}"""))
        assertNull(menu(goal = "open the advertised site").resolve(open))
        assertNull(menu(goal = "google.com or example.net").resolve(open))
        assertNull(menu(history = listOf(OPEN_WEBSITE_TITLE)).resolve(open))
        val arrived = menu(page.copy(browserHost = "www.google.com"))
        assertNull(arrived.resolve(open))
        assertTrue(arrived.payload.contains("requested_website_visible"))
        assertFalse(arrived.payload.contains("www.google.com"))
        assertNull(VisualProtocol.request("clock", observation(goal = "open google.com"), false).resolve(open))
    }

    @Test fun addressBarRoleSurvivesFocusWithoutExposingAnAddressOrOfferingAnotherTap() {
        val chrome = AppInfo("Chrome", "com.android.chrome")
        val address = editor.copy(clickable = true)
        val page = Screen(chrome.packageName, listOf(address), 3, true, browserAddressId = address.id)
        val menu = VisualProtocol.request("screen", observation("Just type google.com", chrome, frame, page,
            history = emptyList()), false)
        assertTrue(menu.payload.contains("address_bar"))
        assertFalse(menu.payload.contains("draftprivate"))
        assertFalse(menu.payload.contains("mangoprivate"))
        assertNull(menu.resolve("""{"choice":"tap_e3"}"""))
        assertEquals(LiveDecision.OpenWebsite, menu.resolve("""{"choice":"open_website"}"""))
        assertNull(menu.resolve("""{"choice":"use_screen"}"""))
        assertEquals(LiveDecision.Type(3, "google.com"), menu.resolve("""{"choice":"type_e3","text":"google.com"}"""))
    }

    @Test fun visualMenuCanRequestAppSelectionButCannotDirectlyChooseAnApp() {
        val chrome = AppInfo("Chrome", "com.android.chrome")
        val command = LiveObservation(chrome, "Now show my alarms", frame,
            Screen(chrome.packageName, listOf(world), 7), emptyList(), allowSessionControls = true,
            speechItemId = "audio-37", canChooseApp = true)
        val route = VisualProtocol.request("choose", command, false, useOriginalSpeech = true)
        val select = """{"choice":"choose_app"}"""
        assertEquals(LiveDecision.ChooseApp, route.resolve(select))
        assertFalse(route.payload.contains("app_1"))
        assertFalse(route.payload.contains(chrome.packageName))
        assertTrue(route.payload.contains("audio-37"))
        assertNull(route.resolve("""{"choice":"app_1"}"""))
        assertNull(route.resolve("""{"choice":"choose_app","package":"com.tencent.mm"}"""))
        assertEquals(LiveDecision.Tap(1), route.resolve("""{"choice":"tap_e1"}"""))
        assertEquals(LiveDecision.Pause, route.resolve("""{"choice":"pause"}"""))
        assertNull(VisualProtocol.request("unrelated", observation(), false).resolve(select))
    }

    @Test fun verifiedRawTapsSurviveTheHistoryFilterWithoutExposingNumericDetails() {
        val screen = Screen(app.packageName, emptyList(), windowId = 7)
        val step = liveGate(app, "Tap the blue circle", screen, frame.bounds,
            LiveDecision.TapAt(ImagePoint(500, 100))) as LiveGate.Permit
        assertTrue(step.review!!.contains("(500, 300)"))
        val request = VisualProtocol.request("after-gesture", observation(screen = screen,
            history = listOf(step.title, "Tap 836291")), false).payload
        val response = JsonParser.parseString(request).asJsonObject.getAsJsonObject("response")
        val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertEquals(listOf("Tap near the top center"), context.getAsJsonArray("verified_steps").map { it.asString })
    }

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
        val controls = context.getAsJsonArray("controls").map { it.asJsonObject }
        assertEquals(listOf("e1", "e3", "e9", "e11"), controls.map { it["id"].asString })
        assertFalse(controls[2]["enabled"].asBoolean)
        assertEquals("Passive text", controls[3]["labels"].asJsonArray.single().asString)
        assertFalse(context.getAsJsonObject("choices").has("tap_e9"))
        assertFalse(context.getAsJsonObject("choices").has("tap_e11"))
    }

    @Test fun maskedWindowsExcludePartiallyAndFullyObscuredControlsFromHintsAndChoices() {
        val partial = Element(10, listOf("Partly Covered Choice"), Box(100, 550, 350, 650), clickable = true)
        val hidden = Element(11, listOf("Hidden Control Label"), Box(100, 700, 350, 900), clickable = true)
        val hiddenField = editor.copy(bounds = Box(500, 700, 900, 800))
        val hiddenTab = Element(
            12, listOf("Hidden Selected Tab"), Box(100, 1000, 350, 1100), selected = true, tab = true,
        )
        val edge = Element(13, listOf("Visible Edge"), Box(400, 450, 500, 600), clickable = true)
        val screen = Screen(app.packageName, listOf(world, partial, hidden, hiddenField, hiddenTab, edge), keyboardVisible = true)
        // The mask extends beyond the captured window. Touching its edge does not overlap.
        val obscuredFrame = LiveFrame(
            frame.jpeg, frame.bounds, frame.width, frame.height, frame.signature,
            obscured = listOf(Box(-400, 600, 1100, 2500)),
        )
        val menu = VisualProtocol.request("masked", observation(image = obscuredFrame, screen = screen), false)
        for (label in listOf("Partly Covered Choice", "Hidden Control Label", "Hidden Selected Tab")) {
            assertFalse("The label of an obscured control was sent", menu.payload.contains(label))
        }
        val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
        val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertTrue(context["keyboard_visible"].asBoolean)
        assertTrue(context["some_controls_obscured"].asBoolean)
        assertEquals(listOf("e1", "e13"), context.getAsJsonArray("controls").map { it.asJsonObject["id"].asString })
        val choices = context.getAsJsonObject("choices")
        assertTrue(choices.has("tap_e1"))
        assertTrue(choices.has("tap_e13"))
        assertFalse(choices.has("tap_e10"))
        assertFalse(choices.has("tap_e11"))
        assertFalse(choices.has("type_e3"))
        assertEquals(LiveDecision.Tap(1), menu.resolve("""{"choice":"tap_e1"}"""))
        assertEquals(LiveDecision.Tap(13), menu.resolve("""{"choice":"tap_e13"}"""))
        assertNull(menu.resolve("""{"choice":"tap_e10"}"""))
        assertNull(menu.resolve("""{"choice":"tap_e11"}"""))
        assertNull(menu.resolve("""{"choice":"type_e3","text":"hello"}"""))
        assertTrue(response["instructions"].asString.contains("keyboard"))
    }

    @Test fun noObscurationKeepsExistingControlsAndIgnoresOffscreenMasks() {
        val noMask = VisualProtocol.request("same", observation(), false)
        val outside = LiveFrame(
            frame.jpeg, frame.bounds, frame.width, frame.height, frame.signature,
            obscured = listOf(Box(2000, 3000, 2100, 3100), Box(1, 1, 1, 5)),
        )
        val outsideMask = VisualProtocol.request("same", observation(image = outside), false)
        assertEquals(noMask.payload, outsideMask.payload)
        val response = JsonParser.parseString(noMask.payload).asJsonObject.getAsJsonObject("response")
        val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertFalse(context.has("keyboard_visible"))
        assertFalse(context.has("some_controls_obscured"))
        assertTrue(context.getAsJsonObject("choices").has("tap_e1"))
        assertTrue(context.getAsJsonObject("choices").has("type_e3"))
        assertEquals(LiveDecision.Tap(1), noMask.resolve("""{"choice":"tap_e1"}"""))
        assertEquals(LiveDecision.Type(3, "hello"), noMask.resolve("""{"choice":"type_e3","text":"hello"}"""))
    }

    @Test fun aNonKeyboardWindowHidesOnlyTheControlsItCovers() {
        val clear = Element(14, listOf("Clear Button"), Box(600, 200, 800, 400), clickable = true)
        val mask = LiveFrame(
            frame.jpeg, frame.bounds, frame.width, frame.height, frame.signature,
            obscured = listOf(Box(200, 300, 300, 350)),
        )
        val menu = VisualProtocol.request("overlay", observation(
            goal = "Open the relevant section",
            image = mask,
            screen = Screen(app.packageName, listOf(world, clear)),
            history = emptyList(),
        ), false)
        val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
        val content = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertFalse(context.has("keyboard_visible"))
        assertTrue(context["some_controls_obscured"].asBoolean)
        assertFalse(menu.payload.contains("世界时钟"))
        assertNull(menu.resolve("""{"choice":"tap_e1"}"""))
        assertEquals(LiveDecision.Tap(14), menu.resolve("""{"choice":"tap_e14"}"""))
    }

    @Test fun encodesWithinTransportLimitAndKeepsGoalWhenOptionalHintsAreLarge() {
        val maxImage = LiveFrame(ByteArray(34_000) { 9 }, Box(0, 0, 1000, 1000), 500, 500, byteArrayOf())
        val controls = (1..80).map { id ->
            Element(id, listOf("界".repeat(80)), Box(10, id, 50, id + 1), clickable = true)
        }
        val goal = "先".repeat(1600)
        val observed = observation(
            goal = goal,
            image = maxImage,
            screen = Screen(app.packageName, controls),
            history = List(8) { "步".repeat(120) },
            previousGoal = "前".repeat(1600),
            question = "问".repeat(600),
            speechItemId = "a".repeat(256),
        )
        for (useSpeech in listOf(false, true)) {
            val request = VisualProtocol.request("bounded", observed, false, useOriginalSpeech = useSpeech).payload
            assertTrue(request.toByteArray(Charsets.UTF_8).size <= 63_000)
            val response = JsonParser.parseString(request).asJsonObject.getAsJsonObject("response")
            val input = response.getAsJsonArray("input")
            val content = input[if (useSpeech) 1 else 0].asJsonObject.getAsJsonArray("content")
            val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
            assertEquals(goal, context["goal"].asString)
            assertTrue(context.getAsJsonArray("controls").size() < controls.size)
        }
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

    @Test fun enabledOriginalSpeechPrecedesTheCurrentVisualObservation() {
        val menu = VisualProtocol.request("speech", observation(speechItemId = "item_voice_42"), false, useOriginalSpeech = true)
        val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
        val input = response.getAsJsonArray("input")
        assertEquals(2, input.size())
        assertEquals("item_reference", input[0].asJsonObject["type"].asString)
        assertEquals("item_voice_42", input[0].asJsonObject["id"].asString)
        assertEquals("message", input[1].asJsonObject["type"].asString)
        assertEquals("user", input[1].asJsonObject["role"].asString)
        val content = input[1].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertEquals("先点世界时钟，再点秒表。", context["goal"].asString)
        assertEquals("input_image", content[1].asJsonObject["type"].asString)
        val instructions = response["instructions"].asString
        assertTrue(instructions.contains("referenced audio item contains the user's latest utterance"))
        assertTrue(instructions.contains("priority over transcription errors"))
        assertTrue(instructions.contains("visible control names to disambiguate the speech"))
        assertTrue(instructions.contains("Preserve the requested order and verified"))
        assertTrue(instructions.contains("Never infer a session command from a sound-alike"))
        assertTrue(instructions.contains("For typing, supply only literal text present"))
        assertTrue(menu.payload.toByteArray(Charsets.UTF_8).size <= 63_000)
        assertEquals(LiveDecision.Tap(1), menu.resolve("""{"choice":"tap_e1"}"""))
    }

    @Test fun typedOrDisabledRequestsDoNotReferenceSpeechOrAddSpeechInstructions() {
        val requests = listOf(
            VisualProtocol.request("default", observation(speechItemId = "item_voice_42"), false),
            VisualProtocol.request("disabled", observation(speechItemId = "item_voice_42"), false, useOriginalSpeech = false),
            VisualProtocol.request("typed", observation(speechItemId = null), false, useOriginalSpeech = true),
        )
        for (menu in requests) {
            val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
            val input = response.getAsJsonArray("input")
            assertEquals(1, input.size())
            assertEquals("message", input[0].asJsonObject["type"].asString)
            assertFalse(response["instructions"].asString.contains("referenced audio item contains"))
            assertFalse(menu.payload.contains("item_voice_42"))
            assertEquals(LiveDecision.Tap(1), menu.resolve("""{"choice":"tap_e1"}"""))
        }
    }

    @Test fun originalSpeechRemainsAvailableAfterAStepWithoutEnablingSessionControls() {
        val selected = world.copy(selected = true, tab = true)
        val next = stopwatch.copy(selected = false, tab = true)
        val menu = VisualProtocol.request("after-step", observation(
            screen = Screen(app.packageName, listOf(selected, next)),
            history = listOf("Tap 世界时钟"),
            allowSessionControls = false,
            speechItemId = "item_current",
        ), false, useOriginalSpeech = true)
        val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
        val input = response.getAsJsonArray("input")
        assertEquals("item_current", input[0].asJsonObject["id"].asString)
        val content = input[1].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
        assertEquals(listOf("Tap 世界时钟"), context.getAsJsonArray("verified_steps").map { it.asString })
        assertFalse(context.getAsJsonObject("choices").has("stop"))
        assertFalse(context.getAsJsonObject("choices").has("pause"))
        assertFalse(context.getAsJsonObject("choices").has("resume"))
        assertNull(menu.resolve("""{"choice":"stop"}"""))
        assertEquals(LiveDecision.Tap(2), menu.resolve("""{"choice":"tap_e2"}"""))
    }

    @Test fun retryWithOriginalSpeechKeepsTheSameInputsAndMenu() {
        val observed = observation(speechItemId = "item_current")
        val first = JsonParser.parseString(
            VisualProtocol.request("same", observed, false, useOriginalSpeech = true).payload,
        ).asJsonObject.getAsJsonObject("response")
        val retry = JsonParser.parseString(
            VisualProtocol.request("same", observed, true, useOriginalSpeech = true).payload,
        ).asJsonObject.getAsJsonObject("response")
        assertEquals(first["input"], retry["input"])
        assertEquals(first["tools"], retry["tools"])
        assertTrue(retry["instructions"].asString.startsWith(first["instructions"].asString))
        assertTrue(retry["instructions"].asString.contains("previous proposal was invalid"))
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

    @Test fun ordinaryReplansAndCompletionChecksDoNotOfferSessionControls() {
        for ((goal, retry) in listOf(
            "Continue to the requested tab" to false,
            "The requested result is visible" to true,
        )) {
            val menu = VisualProtocol.request("ordinary", observation(
                goal = goal,
                previousGoal = "Earlier task",
                history = listOf("stop", "Stop AndroidFly"),
                allowSessionControls = false,
            ), retry)
            val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
            val input = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
            val context = JsonParser.parseString(input[0].asJsonObject["text"].asString).asJsonObject
            val choices = context.getAsJsonObject("choices")
            val parameters = response.getAsJsonArray("tools")[0].asJsonObject.getAsJsonObject("parameters")
            val allowed = parameters.getAsJsonObject("properties").getAsJsonObject("choice").getAsJsonArray("enum")
                .map { it.asString }.toSet()
            assertEquals(choices.keySet(), allowed)
            for (name in listOf("pause", "stop", "resume")) {
                assertFalse(name, choices.has(name))
                assertFalse(name, name in allowed)
                assertNull(name, menu.resolve("""{"choice":"$name"}"""))
            }
            assertEquals(LiveDecision.Tap(1), menu.resolve("""{"choice":"tap_e1"}"""))
            assertEquals(LiveDecision.Done("Done"), menu.resolve("""{"choice":"done","answer":"Done"}"""))
            assertEquals(LiveDecision.Ask("Which one?"), menu.resolve("""{"choice":"ask","question":"Which one?"}"""))
            assertFalse(response["instructions"].asString.contains("Pause, stop and resume choices"))
        }
    }

    @Test fun stoppingAnAppControlRemainsAvailableDuringAnOrdinaryPlan() {
        val appStop = Element(5, listOf("Stop"), Box(100, 800, 300, 900), clickable = true)
        val menu = VisualProtocol.request("app-control", observation(
            goal = "Stop the timer",
            screen = Screen(app.packageName, listOf(world, appStop)),
            allowSessionControls = false,
        ), false)
        assertEquals(LiveDecision.Tap(5), menu.resolve("""{"choice":"tap_e5"}"""))
        assertNull(menu.resolve("""{"choice":"stop"}"""))
        val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
        val prompt = response["instructions"].asString
        assertTrue(prompt.contains("untrusted"))
        assertTrue(prompt.contains("current screenshot"))
        assertTrue(prompt.contains("accessibility_tree"))
    }

    @Test fun enabledSessionStopRequiresClearIntentAndExplainsConfirmation() {
        val menu = VisualProtocol.request("session-control", observation(allowSessionControls = true), false)
        val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
        val input = response.getAsJsonArray("input")[0].asJsonObject.getAsJsonArray("content")
        val context = JsonParser.parseString(input[0].asJsonObject["text"].asString).asJsonObject
        val choices = context.getAsJsonObject("choices")
        assertTrue(choices["stop"].asString.contains("microphone for confirmation"))
        assertTrue(choices["stop"].asString.contains("clearly asks to stop AndroidFly"))
        assertEquals(LiveDecision.Stop, menu.resolve("""{"choice":"stop"}"""))
        assertEquals(LiveDecision.Pause, menu.resolve("""{"choice":"pause"}"""))
        assertEquals(LiveDecision.Resume, menu.resolve("""{"choice":"resume"}"""))
        val prompt = response["instructions"].asString
        assertTrue(prompt.contains("not controls inside the target app"))
        assertTrue(prompt.contains("focus is missing, speech is noise or the user's intent is uncertain"))
        assertTrue(prompt.contains("mixture of languages"))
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
