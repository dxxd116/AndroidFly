package dev.androidfly.voice

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.FlyApp
import dev.androidfly.MainActivity
import dev.androidfly.Preferences
import dev.androidfly.engine.LocalPlanner
import dev.androidfly.engine.Plan
import dev.androidfly.engine.Step
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Test-only audio fixtures reach the same capture, recognition and parser boundaries as speech. */
class LocalVoiceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as FlyApp
    private lateinit var previous: Preferences
    private var previousMode = false

    @Before fun prepare() {
        ui.runOnIdle {
            previous = app.preferences.value
            previousMode = app.useRealtime
        }
        assumeTrue(app.localTranscriber != null)
        ui.runOnIdle {
            app.preferences.value = Preferences()
            app.useRealtime = false
        }
    }

    @After fun restore() {
        ui.runOnIdle {
            app.configure(previous)
            app.useRealtime = previousMode
        }
    }

    @Test fun voiceChoiceChangesDisclosureAndKeepsRealtimeSeparate() {
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("On device").performScrollTo().assertIsSelected()
        ui.onNodeWithText("Android service").performClick()
        ui.onNodeWithText("English").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithContentDescription("Speak").performClick()
        ui.onNodeWithText("may process audio online", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle {
            assertTrue(app.getSharedPreferences("controls", Context.MODE_PRIVATE)
                .getBoolean("preferAndroidSpeech", false))
            assertEquals(Preferences(preferAndroidSpeech = true, language = "en-US"), app.preferences.value)
        }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("On device").performScrollTo().performClick()
        ui.onNodeWithText("English").performScrollTo().assertIsSelected()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithContentDescription("Speak").performClick()
        ui.onNodeWithText("audio on this phone", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertEquals(Preferences(language = "en-US"), app.preferences.value) }
    }

    @Test fun mutedCaptureFinishesWithoutInventingACommandAndCanBeCancelled() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        ui.onNodeWithContentDescription("Speak").performClick()
        ui.onNodeWithText("Continue").performClick()
        ui.onNodeWithText("Finish").assertIsDisplayed().performClick()
        ui.waitUntil(8_000) {
            ui.onAllNodesWithText("No speech was heard.", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val editor = ui.onNodeWithTag("instruction").fetchSemanticsNode().config
        assertEquals("", editor[SemanticsProperties.EditableText].text)
        ui.onNodeWithText("Run").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Speak").performClick()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithContentDescription("Speak").assertIsDisplayed()
    }

    @Test fun unmodifiedSpeechResultsBecomeTheExpectedLocalCommands() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("speech") == "true")
        val model = requireNotNull(app.localTranscriber)
        val samples = InstrumentationRegistry.getInstrumentation().context.assets
        val cases = listOf(
            Triple("chinese", "zh-CN", listOf(Step.Open("时钟"), Step.Tap("秒表"))),
            Triple("english", "en-US", listOf(Step.Open("CLOCK"), Step.Tap("STOP WATCH"))),
            Triple("settings", null, listOf(Step.Open("设置"))),
        )
        for ((name, tag, expected) in cases) {
            val data = samples.open("$name.pcm").use { it.readBytes() }
            val source = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val drained = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val recorder = object : PcmRecorder {
                override fun start() = true
                override fun read(buffer: ShortArray, length: Int): Int {
                    val size = minOf(length, source.remaining())
                    if (size == 0) {
                        drained.countDown()
                        closed.await(5, TimeUnit.SECONDS)
                        return -1
                    }
                    source.get(buffer, 0, size)
                    return size
                }
                override fun close() = closed.countDown()
            }
            val result = CompletableDeferred<String>()
            val input = VoiceInput(PcmVoiceBackend(model, { recorder }), AndroidVoiceDispatcher()) { state ->
                when (state) {
                    is VoiceState.Result -> result.complete(state.text)
                    is VoiceState.Error -> result.completeExceptionally(AssertionError(state.message))
                    else -> Unit
                }
            }
            try {
                input.start(tag)
                assertTrue(drained.await(8, TimeUnit.SECONDS))
                input.finish()
                val draft = runBlocking { withTimeout(20_000) { result.await() } }
                assertEquals(draft, Plan.Commands(expected), LocalPlanner.parse(draft))
                assertEquals(0L, closed.count)
            } finally {
                input.destroy()
            }
        }
    }
}
