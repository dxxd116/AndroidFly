package dev.androidfly.engine.live

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import org.junit.Assert.*
import org.junit.Test

class LiveObservationTest {
    private val app = AppInfo("Any App", "dev.example.any")
    private val bounds = Box(0, 0, 1000, 2000)
    private val empty = Screen(app.packageName, emptyList(), 9)
    private val goal = "打开第三个对话"
    private val tap = """{"choice":"tap_at","x":510,"y":315}"""

    private fun menu(
        screen: Screen, proof: EditorProof? = null, ready: Boolean = false, size: Int = 3,
        obscured: List<Box> = emptyList(),
    ): VisualProtocol.Menu {
        val frame = LiveFrame(ByteArray(size) { 4 }, bounds, 500, 1000, ByteArray(8),
            obscured = obscured, editor = proof)
        return VisualProtocol.request("observe", LiveObservation(app, goal, frame, screen, emptyList(),
            canChooseApp = true, draftReady = ready), false)
    }

    private fun context(menu: VisualProtocol.Menu): JsonObject {
        val response = JsonParser.parseString(menu.payload).asJsonObject.getAsJsonObject("response")
        val content = response["input"].asJsonArray.single().asJsonObject["content"].asJsonArray
        assertEquals(listOf("input_text", "input_image"), content.map { it.asJsonObject["type"].asString })
        assertTrue(content[1].asJsonObject["image_url"].asString.startsWith("data:image/jpeg;base64,"))
        return JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
    }

    @Test fun realHierarchyKeepsRowsRelatedToTheirLabelsWithoutMakingPassiveLabelsActionable() {
        val screen = empty.copy(elements = listOf(
            Element(1, emptyList(), bounds, scrollable = true, widget = "ListView"),
            Element(2, emptyList(), Box(0, 90, 1000, 300), parentId = 1, widget = "LinearLayout"),
            Element(3, listOf("River"), Box(40, 110, 600, 180), parentId = 2, widget = "TextView"),
            Element(4, listOf("Details"), Box(690, 110, 990, 220), clickable = true, parentId = 2, widget = "Button"),
            Element(5, listOf("Private"), Box(40, 230, 440, 280), editable = true, parentId = 2,
                value = "do not expose this value", widget = "EditText"),
        ))
        val menu = menu(screen)
        val data = context(menu)
        val tree = data.getAsJsonObject("accessibility_tree")
        assertEquals("e1", tree.getAsJsonArray("roots").single().asString)
        val children = tree.getAsJsonObject("children")
        assertEquals("e2", children.getAsJsonArray("e1").single().asString)
        assertEquals(listOf("e3", "e4", "e5"), children.getAsJsonArray("e2").map { it.asString })
        val controls = data.getAsJsonArray("controls").associate { it.asJsonObject["id"].asString to it.asJsonObject }
        assertEquals("River", controls.getValue("e3")["labels"].asJsonArray.single().asString)
        assertEquals("ListView", controls.getValue("e1")["widget"].asString)
        assertTrue(controls.getValue("e1")["scrollable"].asBoolean)
        assertEquals(LiveDecision.Tap(4), menu.resolve("""{"choice":"tap_e4"}"""))
        assertNull(menu.resolve("""{"choice":"tap_e3"}"""))
        assertFalse(data.toString().contains("do not expose this value"))
        assertFalse(data.toString().contains("Private"))
    }

    @Test fun emptyTreeStillSendsCurrentImageAndAcceptsOnlyTheModelsChosenPoint() {
        val menu = menu(empty)
        val data = context(menu)
        assertEquals(goal, data["goal"].asString)
        assertEquals(0, data.getAsJsonArray("controls").size())
        val tree = data.getAsJsonObject("accessibility_tree")
        assertEquals(0, tree.getAsJsonArray("roots").size())
        assertEquals(0, tree.getAsJsonObject("children").size())
        assertEquals(LiveDecision.TapAt(ImagePoint(510, 315)), menu.resolve(tap))
        assertNull(menu.resolve("""{"choice":"tap_e3"}"""))
        assertNull(menu.resolve("""{"choice":"send_at","x":510,"y":315}"""))
        assertTrue(data["choices"].asJsonObject.has("choose_app"))
        listOf("WeChat", "Chrome", "conversation_list", "open_own_chat", "search_own_chat",
            "prepare_send_e", "own_profile_known", "chat_title").forEach { assertFalse(menu.payload.contains(it)) }
    }

    @Test fun missedPointsAndRedactionsDescribeTheFrameWithoutCreatingControlsOrVerifiedSteps() {
        val frame = LiveFrame(ByteArray(34_000), Box(50, 100, 1050, 2100), 500, 1000, ByteArray(8),
            obscured = listOf(Box(40, 1700, 1100, 2600)),
            redactedAreas = listOf(Box(150, 1500, 750, 1600), Box(100, 0, 300, 60)))
        val obs = LiveObservation(app, goal, frame, empty, emptyList(), tapFeedback = listOf(
            TapFeedback(ImagePoint(900, 850), TapOutcome.COVERED),
            TapFeedback(ImagePoint(570, 255), TapOutcome.NO_VISIBLE_CHANGE)))
        val menu = VisualProtocol.request("retry", obs, false)
        val input = context(menu)
        val feedback = input.getAsJsonArray("tap_feedback")
        assertEquals(2, feedback.size())
        assertEquals("covered", feedback[0].asJsonObject["outcome"].asString)
        assertEquals("no_visible_change", feedback[1].asJsonObject["outcome"].asString)
        assertEquals(570, feedback[1].asJsonObject["x"].asInt)
        assertEquals(255, feedback[1].asJsonObject["y"].asInt)
        assertEquals(0, input["verified_steps"].asJsonArray.size())
        assertEquals(0, input["controls"].asJsonArray.size())
        assertEquals("[[0,800,1000,1000]]", input.getAsJsonObject("frame")["unavailable_regions"].toString())
        assertEquals("[[100,700,700,750]]", input.getAsJsonObject("frame")["masked_regions"].toString())
        assertTrue(menu.payload.toByteArray().size <= LiveTool.MAX_EVENT_BYTES)
        val initial = menu(empty)
        assertFalse(initial.payload.contains("tap_feedback"))
        assertFalse(context(initial).getAsJsonObject("frame").has("masked_regions"))
    }

    @Test fun truncatedTreeNeverContainsDanglingIdsOrInvisibleActions() {
        val elements = (0 until 90).flatMap { i ->
            val y = 20 * i
            listOf(
                Element(i * 2, emptyList(), Box(0, y, 1000, y + 20), widget = "FrameLayout"),
                Element(i * 2 + 1, listOf("Go"), Box(2, y, 800, y + 20), clickable = true, parentId = i * 2),
            )
        }
        val menu = menu(empty.copy(elements = elements), size = 34_000)
        val data = context(menu)
        val tree = data.getAsJsonObject("accessibility_tree")
        assertTrue(tree["truncated"].asBoolean)
        val keys = data["controls"].asJsonArray.map { it.asJsonObject["id"].asString }.toSet()
        val branches = tree.getAsJsonObject("children")
        assertTrue(keys.containsAll(branches.keySet()))
        val references = tree["roots"].asJsonArray.map { it.asString } +
            branches.entrySet().flatMap { (_, children) -> children.asJsonArray.map { it.asString } }
        assertEquals(keys.size, references.size)
        assertEquals(keys, references.toSet())
        assertTrue(menu.payload.toByteArray().size <= LiveTool.MAX_EVENT_BYTES)
        assertNull(menu.resolve("""{"choice":"tap_e179"}"""))
    }

    private val titleBox = Box(350, 95, 650, 148)
    private val fieldBox = Box(100, 1110, 785, 1220)
    private val sendBox = Box(840, 1110, 966, 1220)
    private val draftText = "Good afternoon to you"

    private fun proof(
        screen: Screen, value: String = draftText, field: Box = fieldBox,
        labels: List<Pair<String, Box>> = listOf("River" to titleBox, "Send" to sendBox),
    ) = EditorProof(screen, field, value, labels)

    private fun assertNoReview(menu: VisualProtocol.Menu) {
        assertFalse(context(menu).getAsJsonObject("choices").has("review_send"))
        assertNull(menu.resolve("""{"choice":"review_send"}"""))
        assertNull(menu.resolve("""{"choice":"send_at","x":903,"y":583}"""))
    }

    @Test fun visualDraftReviewUsesOneLocallyVerifiedSendLabelWithoutExposingIt() {
        val screen = empty.copy(keyboardVisible = true)
        for (label in listOf("Send", "发送")) {
            val readback = proof(screen, labels = listOf("River" to titleBox, label to sendBox))
            val menu = menu(screen, readback, ready = true)
            val data = context(menu)
            assertEquals(0, data["controls"].asJsonArray.size())
            assertEquals(0, data.getAsJsonObject("accessibility_tree").getAsJsonArray("roots").size())
            assertFalse(menu.payload.contains("River"))
            assertFalse(menu.payload.contains(draftText))
            assertTrue(data["choices"].asJsonObject.has("draft_focused"))
            assertTrue(data["choices"].asJsonObject.has("review_send"))
            assertFalse(data["choices"].asJsonObject.has("send_at"))
            assertNull(menu.resolve("""{"choice":"draft_focused","recipient":"Not River","text":"Hello"}"""))
            assertEquals(LiveDecision.ReviewSend, menu.resolve("""{"choice":"review_send"}"""))

            val binding = ChatBinding(screen.packageName, screen.windowId, bounds, "River", draftText)
            val permit = liveGate(app, goal, screen, bounds, LiveDecision.ReviewSend, binding, readback)
                as LiveGate.Permit
            assertTrue(permit.voiceReview)
            assertTrue(permit.review!!.contains(draftText))
            assertTrue(permit.review!!.contains("River"))
            val action = permit.operation as LiveOperation.Semantic
            assertEquals(LiveOperation.Gesture(903, 1165), action.point)
            assertSame(binding, action.chat)
        }
    }

    @Test fun reviewIsAvailableOnlyAfterDraftReadbackAndAcceptsNoCoordinatesOrApproval() {
        val screen = empty.copy(keyboardVisible = true)
        assertNoReview(menu(screen, proof(screen), ready = false))
        assertNoReview(menu(screen, proof = null, ready = true))
        assertNoReview(menu(screen, proof(screen, value = ""), ready = true))

        val menu = menu(screen, proof(screen), ready = true)
        assertEquals(LiveDecision.ReviewSend, menu.resolve("""{"choice":"review_send"}"""))
        val rejected = listOf(
            """{"choice":"send_at"}""",
            """{"choice":"send_at","x":903,"y":583}""",
            """{"choice":"review_send","x":903,"y":583}""",
            """{"choice":"review_send","approved":true}""",
            """{"choice":"review_send","confirm":true}""",
            """{"choice":"review_send","recipient":"River"}""",
            """{"choice":"review_send","text":"Good afternoon to you"}""",
            """{"choice":"review_send","choice":"review_send"}""",
            """{"choice":"tap_at","x":903,"y":583}""",
            """{"choice":"tap_e-2"}""",
        )
        rejected.forEach { assertNull(it, menu.resolve(it)) }
    }

    @Test fun missingDuplicateOrObscuredVisualEvidenceNeverOffersReview() {
        val screen = empty.copy(keyboardVisible = true)
        val invalid = listOf(
            proof(screen, labels = listOf("River" to titleBox)),
            proof(screen, labels = listOf("Send" to sendBox)),
            proof(screen, labels = listOf("River" to titleBox, "Send" to sendBox, "发送" to sendBox)),
            proof(screen, labels = listOf("River" to titleBox, "Lake" to titleBox, "Send" to sendBox)),
            proof(screen, field = Box(-1, 1110, 785, 1220)),
        )
        invalid.forEach { assertNoReview(menu(screen, it, ready = true)) }
        val valid = proof(screen)
        for (covered in listOf(
            Box(350, 95, 355, 100),
            Box(700, 1150, 800, 1200),
            Box(900, 1110, 905, 1120),
        )) {
            assertNoReview(menu(screen, valid, ready = true, obscured = listOf(covered)))
        }
        val changedWindow = screen.copy(windowId = screen.windowId + 1)
        assertNoReview(menu(changedWindow, valid, ready = true))
    }

    @Test fun unboundChangedOrStaleDraftCannotAuthorizeLocalSendReview() {
        val screen = empty.copy(keyboardVisible = true)
        val valid = proof(screen)
        val binding = ChatBinding(screen.packageName, screen.windowId, bounds, "River", draftText)
        fun gate(current: Screen = screen, draft: ChatBinding? = binding, readback: EditorProof? = valid) =
            liveGate(app, goal, current, bounds, LiveDecision.ReviewSend, draft, readback)

        assertFalse(gate(draft = null) is LiveGate.Permit)
        assertFalse(gate(readback = null) is LiveGate.Permit)
        assertFalse(gate(readback = proof(screen, value = "A different draft")) is LiveGate.Permit)
        assertFalse(gate(readback = proof(screen, labels = listOf("Lake" to titleBox, "Send" to sendBox)))
            is LiveGate.Permit)
        assertFalse(gate(current = screen.copy(windowId = screen.windowId + 1)) is LiveGate.Permit)
        assertFalse(gate(draft = ChatBinding(screen.packageName, screen.windowId, bounds, "Lake", draftText))
            is LiveGate.Permit)
        assertFalse(liveGate(app, goal, screen, bounds, LiveDecision.TapAt(ImagePoint(903, 583)), binding, valid)
            is LiveGate.Permit)
    }
}
