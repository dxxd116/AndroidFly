package dev.androidfly.engine.live

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.androidfly.engine.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAppProtocolTest {
    private val current = AppInfo("Chrome", "com.android.chrome")
    private val apps = listOf(
        AppInfo("微信", "com.tencent.mm"),
        AppInfo("GoOgLe Maps", "com.google.android.apps.maps"),
        AppInfo("Camera", "com.example.camera"),
        AppInfo("biliBili", "tv.danmaku.bili"),
        AppInfo("Calendar", "com.example.calendar"),
        AppInfo("Music & Radio", "com.example.music"),
        AppInfo("旅行助手", "com.example.travel"),
        AppInfo("写真", "com.example.photo"),
        AppInfo("카카오톡", "com.example.korean"),
        AppInfo("Погода", "com.example.weather"),
        AppInfo("Notas", "com.example.notes"),
        AppInfo("Podcasts", "com.example.podcast"),
        AppInfo("Health", "com.example.health"),
        AppInfo("Files", "com.example.files"),
        AppInfo("Maps & Transit", "com.example.transit"),
        AppInfo("Plot \"Tools\"", "com.example.plots"),
        AppInfo("Books", "com.example.books"),
    )

    private fun response(payload: String): JsonObject {
        val event = JsonParser.parseString(payload).asJsonObject
        assertEquals("response.create", event["type"].asString)
        return event.getAsJsonObject("response")
    }

    private fun context(payload: String): JsonObject {
        val input = response(payload).getAsJsonArray("input")
        assertTrue(input.all { it.asJsonObject["type"].asString in setOf("message", "item_reference") })
        val messages = input.map { it.asJsonObject }.filter { it["type"].asString == "message" }
        assertEquals(1, messages.size)
        val message = messages.single()
        assertEquals("user", message["role"].asString)
        val content = message.getAsJsonArray("content")
        assertEquals(1, content.size())
        assertEquals("input_text", content[0].asJsonObject["type"].asString)
        return JsonParser.parseString(content[0].asJsonObject["text"].asString).asJsonObject
    }

    @Test fun allInstalledChoicesAreTextOnlyAndUseExactLabels() {
        val goal = "请帮我找合适的应用"
        val request = LiveAppRequest(
            goal = goal,
            apps = apps,
            current = current,
            history = listOf("Opened calendar", "Found the meeting"),
            previousGoal = "Check the schedule",
            question = "Which application?",
        )
        val menu = LiveAppProtocol.request("select-app-1", request, retry = false)
        val response = response(menu.payload)
        val context = context(menu.payload)
        assertEquals("choose_app", context["mode"].asString)
        assertEquals(goal, context["goal"].asString)
        assertEquals(current.name, context["app"].asString)
        assertEquals(listOf("Opened calendar", "Found the meeting"),
            context.getAsJsonArray("verified_steps").map { it.asString })
        assertEquals("Check the schedule", context["previous_goal"].asString)
        assertEquals("Which application?", context["previous_question"].asString)
        assertEquals("select-app-1", response.getAsJsonObject("metadata")["request_id"].asString)
        assertEquals("none", response["conversation"].asString)
        assertEquals(listOf("text"), response.getAsJsonArray("output_modalities").map { it.asString })
        assertFalse(menu.payload.contains("data:image/"))
        for (app in apps + current) assertFalse(app.packageName, menu.payload.contains(app.packageName))

        val choices = context.getAsJsonObject("choices")
        assertEquals(apps.size + 2, choices.size())
        apps.forEachIndexed { index, app ->
            assertEquals(app.name, choices["app_${index + 1}"].asString)
            val selected = menu.resolve("""{"choice":"app_${index + 1}"}""")
            assertTrue(selected is LiveAppChoice.Open)
            assertEquals(app, (selected as LiveAppChoice.Open).app)
        }
        assertTrue(choices.has("ask"))
        assertTrue(choices.has("use_screen"))
        assertEquals(LiveAppChoice.Current, menu.resolve("""{"choice":"use_screen"}"""))

        val tools = response.getAsJsonArray("tools")
        assertEquals(1, tools.size())
        val tool = tools[0].asJsonObject
        assertEquals("function", tool["type"].asString)
        assertEquals("propose_action", tool["name"].asString)
        assertEquals("propose_action", response.getAsJsonObject("tool_choice")["name"].asString)
        val parameters = tool.getAsJsonObject("parameters")
        assertFalse(parameters["additionalProperties"].asBoolean)
        assertTrue(parameters.getAsJsonArray("required").any { it.asString == "choice" })
        val properties = parameters.getAsJsonObject("properties")
        assertEquals("string", properties.getAsJsonObject("question")["type"].asString)
        val allowed = properties.getAsJsonObject("choice").getAsJsonArray("enum").map { it.asString }.toSet()
        assertEquals(choices.keySet(), allowed)
    }

    @Test fun choiceIdsAndArgumentShapesAreStrictlyBoundToTheMenu() {
        val menu = LiveAppProtocol.request("strict", LiveAppRequest(goal = "Choose an app", apps = apps), false)
        val context = context(menu.payload)
        assertFalse(context.has("app"))
        assertFalse(context.getAsJsonObject("choices").has("use_screen"))
        assertNull(menu.resolve("""{"choice":"use_screen"}"""))
        val invalid = listOf(
            """{"choice":"app_0"}""",
            """{"choice":"app_${apps.size + 1}"}""",
            """{"choice":"app_-1"}""",
            """{"choice":"app_01"}""",
            """{"choice":"app_1;echo injected"}""",
            """{"choice":"app_1\nuse_screen"}""",
            """{"choice":"app_1","package":"com.example.other"}""",
            """{"choice":"app_1","command":"open another app"}""",
            """{"choice":"app_1","choice":"app_2"}""",
            """{"choice":"app_1"} {"choice":"app_2"}""",
            """{"choice":1}""",
            """{"choice":null}""",
            """{"choice":["app_1"]}""",
            """{"choice":"done","answer":"Done"}""",
            """[{"choice":"app_1"}]""",
        )
        invalid.forEach { assertNull(it, menu.resolve(it)) }
    }

    @Test fun askRequiresOneBoundedNonemptyQuestionAndNoExtraFields() {
        val menu = LiveAppProtocol.request("ask", LiveAppRequest(goal = "Choose an app", apps = apps), false)
        val selected = menu.resolve("""{"choice":"ask","question":"Which app would you like?"}""")
        assertTrue(selected is LiveAppChoice.Ask)
        assertEquals("Which app would you like?", (selected as LiveAppChoice.Ask).question)
        val invalid = listOf(
            """{"choice":"ask"}""",
            """{"choice":"ask","question":""}""",
            """{"choice":"ask","question":"   "}""",
            """{"choice":"ask","question":null}""",
            """{"choice":"ask","question":17}""",
            """{"choice":"ask","question":["Which app?"]}""",
            """{"choice":"ask","question":"Which app?","extra":true}""",
            """{"choice":"ask","question":"First?","question":"Second?"}""",
            """{"choice":"ask","question":"bad\u0000question"}""",
            """{"choice":"ask","question":"${"x".repeat(8193)}"}""",
        )
        invalid.forEach { assertNull(it.take(80), menu.resolve(it)) }
    }

    @Test fun originalSpeechIsIncludedOnlyWhenExplicitlyRequested() {
        val spoken = LiveAppRequest(goal = "Open the app", apps = apps, speechItemId = "item_voice_42")
        val enabled = LiveAppProtocol.request("with-audio", spoken, retry = false, useOriginalSpeech = true)
        val input = response(enabled.payload).getAsJsonArray("input").map { it.asJsonObject }
        val references = input.filter { it["type"].asString == "item_reference" }
        assertEquals(1, references.size)
        assertEquals("item_voice_42", references.single()["id"].asString)
        assertEquals("choose_app", context(enabled.payload)["mode"].asString)
        assertFalse(enabled.payload.contains("data:image/"))

        val disabled = listOf(
            LiveAppProtocol.request("default-audio", spoken, retry = false),
            LiveAppProtocol.request("without-audio", spoken, retry = false, useOriginalSpeech = false),
            LiveAppProtocol.request("typed", LiveAppRequest(goal = "Open the app", apps = apps),
                retry = false, useOriginalSpeech = true),
        )
        for (menu in disabled) {
            assertTrue(response(menu.payload).getAsJsonArray("input").none {
                it.asJsonObject["type"].asString == "item_reference"
            })
        }
    }

    @Test fun retriesKeepTheirMappingAndMenusDoNotAuthorizeAnotherCatalog() {
        val request = LiveAppRequest(goal = "Find an application", apps = apps, current = current)
        val first = LiveAppProtocol.request("first", request, retry = false)
        val retry = LiveAppProtocol.request("retry", request, retry = true)
        assertEquals(context(first.payload).getAsJsonObject("choices"),
            context(retry.payload).getAsJsonObject("choices"))
        apps.forEachIndexed { index, app ->
            val arguments = """{"choice":"app_${index + 1}"}"""
            assertEquals(app, (first.resolve(arguments) as LiveAppChoice.Open).app)
            assertEquals(app, (retry.resolve(arguments) as LiveAppChoice.Open).app)
        }
        val reversed = LiveAppProtocol.request("reversed",
            LiveAppRequest(goal = "Find an application", apps = apps.reversed()), retry = false)
        assertEquals(apps.last(), (reversed.resolve("""{"choice":"app_1"}""") as LiveAppChoice.Open).app)
        assertEquals(apps.first(), (first.resolve("""{"choice":"app_1"}""") as LiveAppChoice.Open).app)
    }

    @Test fun directoryDoesNotRankOrFilterAppsByWordsInTheInstruction() {
        val requests = listOf("打开第三个对话", "在当前页面查找微信", "打开 Chrome").mapIndexed { index, goal ->
            context(LiveAppProtocol.request("directory-$index",
                LiveAppRequest(goal = goal, apps = apps, current = current, continuation = true), false).payload)
        }
        val expected = requests.first().getAsJsonObject("choices")
        for (request in requests) {
            assertEquals(expected, request.getAsJsonObject("choices"))
            assertEquals(true, request["next_app_for_remaining_steps"].asBoolean)
            assertFalse(request.has("mentioned_choices"))
            assertFalse(request.has("check_destination"))
            assertEquals(apps.size + 2, request.getAsJsonObject("choices").size())
        }
    }

    @Test fun requestIdsCannotInjectInstructionsOrAdditionalEvents() {
        val request = LiveAppRequest(goal = "Find an application", apps = apps)
        for (id in listOf("", "x".repeat(129), "id\nother", "id;rm", """id"},"type":"response.create""")) {
            assertThrows(id.take(32), LiveFailure::class.java) {
                LiveAppProtocol.request(id, request, retry = false)
            }
        }
        val safe = LiveAppProtocol.request("safe-id_1.2:3", request, retry = false)
        assertEquals("safe-id_1.2:3", response(safe.payload).getAsJsonObject("metadata")["request_id"].asString)
    }

    @Test fun oversizedDirectoriesNeverSendATruncatedListAndAllowManualSelection() {
        val catalog = (1..500).map { AppInfo("应用".repeat(40) + it, "example.a$it") }
        val goal = "Show my alarms"
        val failure = assertThrows(LiveFailure::class.java) {
            LiveAppProtocol.request("too-many", LiveAppRequest(goal, catalog), false)
        }
        assertTrue(failure.turnOnly)
        assertTrue(failure.detail.contains("Apps"))
        val manual = LiveAppProtocol.request("manual", LiveAppRequest(goal, catalog, current), false)
        assertEquals(setOf("ask", "use_screen"), context(manual.payload).getAsJsonObject("choices").keySet())
        assertEquals(LiveAppChoice.Current, manual.resolve("""{"choice":"use_screen"}"""))
        assertNull(manual.resolve("""{"choice":"app_1"}"""))
        assertFalse(manual.payload.contains(catalog.first().name))
    }

    @Test fun normalLargeCatalogFitsTheRealtimeEventLimitAndKeepsEveryChoice() {
        val catalog = (1..320).map { index ->
            AppInfo("应用 ${index.toString().padStart(3, '0')} Travel & Media", "org.example.app$index")
        }
        val menu = LiveAppProtocol.request("catalog", LiveAppRequest(goal = "Open an application", apps = catalog),
            retry = false)
        assertTrue(menu.payload.toByteArray(Charsets.UTF_8).size <= 63_000)
        assertFalse(menu.payload.contains("data:image/"))
        val choices = context(menu.payload).getAsJsonObject("choices")
        assertEquals(catalog.size + 1, choices.size())
        catalog.forEachIndexed { index, app ->
            assertEquals(app.name, choices["app_${index + 1}"].asString)
            assertFalse(menu.payload.contains(app.packageName))
        }
        assertNotNull(menu.resolve("""{"choice":"app_320"}"""))
        assertNull(menu.resolve("""{"choice":"app_321"}"""))
    }
}
