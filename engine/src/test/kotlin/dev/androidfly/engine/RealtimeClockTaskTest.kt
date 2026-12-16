package dev.androidfly.engine

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.androidfly.engine.model.ScreenPlanner
import dev.androidfly.engine.realtime.TextExchange
import dev.androidfly.engine.realtime.TextReply
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RealtimeClockTaskTest {
    private val clock = AppInfo("时钟", "com.android.deskclock")
    private val world = Element(1, listOf("世界时钟"), Box(0, 200, 100, 250), clickable = true)
    private val stopwatch = Element(2, listOf("秒表"), Box(100, 200, 200, 250), clickable = true)
    private val start = Element(3, listOf("开始"), Box(50, 80, 150, 130), clickable = true)

    private fun clockScreen(selected: Element) = Screen(
        clock.packageName,
        listOf(world.copy(selected = selected == world), stopwatch.copy(selected = selected == stopwatch)) +
            if (selected == stopwatch) listOf(start) else emptyList(),
        windowId = 1,
    )

    private inner class Phone : Driver {
        var screen = clockScreen(stopwatch)
        val actions = mutableListOf<Action>()
        val selectedTabs = mutableListOf("秒表")
        var timerStarted = false

        override fun installedApps() = listOf(clock)
        override fun isHomePackage(packageName: String) = false
        override fun observe() = screen
        override suspend fun perform(expected: Screen, action: Action): Execution {
            if (expected != screen) return Execution.Stale
            actions += action
            val target = (action as? Action.Tap)?.target ?: error("Unexpected action: $action")
            when (target.id) {
                world.id -> {
                    screen = clockScreen(world)
                    selectedTabs += "世界时钟"
                }
                stopwatch.id -> {
                    screen = clockScreen(stopwatch)
                    selectedTabs += "秒表"
                }
                start.id -> timerStarted = true
                else -> error("Unexpected target: ${target.id}")
            }
            return Execution.Applied
        }
    }

    @Test fun mandarinClockTaskSharesOnceAndReviewsEachStep() = runTest {
        val goal = "在时钟里，先点世界时钟，再点秒表，不要开始计时。"
        val phone = Phone()
        val observations = mutableListOf<JsonObject>()
        val exchange = TextExchange { _, input ->
            val observation = JsonParser.parseString(input).asJsonObject
            observations += observation
            val reply = when (observations.size) {
                1 -> """{"type":"tap","target_id":"e1"}"""
                2 -> """{"type":"tap","target_id":"e2"}"""
                3 -> """{"type":"done","answer":"已返回秒表，未开始计时。"}"""
                else -> error("Unexpected extra planning request")
            }
            TextReply.Content(reply)
        }
        var closed = 0
        val runner = TaskRunner(this, phone, "dev.androidfly")
        runner.start(Task.Assisted(goal, ScreenPlanner(exchange), "api.openai.com") { closed++ })

        advanceUntilIdle()
        assertEquals(Phase.REVIEW, runner.state.value.phase)
        assertTrue(runner.state.value.asksToShare)
        assertTrue(runner.state.value.review!!.contains("时钟"))
        assertTrue(observations.isEmpty())
        assertTrue(phone.actions.isEmpty())

        runner.approve()
        advanceUntilIdle()
        assertEquals(Phase.REVIEW, runner.state.value.phase)
        assertFalse(runner.state.value.asksToShare)
        assertTrue(runner.state.value.review!!.contains("世界时钟"))
        assertEquals(1, observations.size)
        assertTrue(phone.actions.isEmpty())

        runner.approve()
        advanceUntilIdle()
        assertEquals(Phase.REVIEW, runner.state.value.phase)
        assertFalse(runner.state.value.asksToShare)
        assertTrue(runner.state.value.review!!.contains("秒表"))
        assertEquals(2, observations.size)
        assertEquals(listOf(Action.Tap(world)), phone.actions)

        runner.approve()
        advanceUntilIdle()
        assertEquals(Phase.DONE, runner.state.value.phase)
        assertEquals(3, observations.size)
        assertEquals(listOf(Action.Tap(world), Action.Tap(stopwatch)), phone.actions)
        assertEquals(listOf("秒表", "世界时钟", "秒表"), phone.selectedTabs)
        assertFalse(phone.timerStarted)
        assertEquals(1, closed)

        val selected = observations.map { observation ->
            val element = observation.getAsJsonArray("elements").map { it.asJsonObject }
                .single { it.has("selected") && it.get("selected").asBoolean }
            element.getAsJsonArray("labels").single().asString
        }
        assertEquals(listOf("秒表", "世界时钟", "秒表"), selected)
        assertEquals(listOf(emptyList<String>(), listOf("tap"), listOf("tap", "tap")), observations.map {
            it.getAsJsonArray("previous_actions").map { action -> action.asString }
        })
        assertFalse(observations.first().has("completed_taps"))
        assertEquals(listOf(listOf("世界时钟"), listOf("世界时钟", "秒表")), observations.drop(1).map {
            it.getAsJsonArray("completed_taps").map { label -> label.asString }
        })
        val choices = observations.first().getAsJsonArray("elements").map { it.asJsonObject }
        assertEquals("""{"type":"tap","target_id":"e1"}""", choices.first().get("tap_option").toString())
        assertFalse(choices.single { it.get("id").asString == "e3" }.has("tap_option"))
        assertTrue(observations.all { it.get("goal").asString == goal })
    }
}
