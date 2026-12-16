package dev.androidfly

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.MAX_INSTRUCTION_LENGTH
import dev.androidfly.ui.FlyTheme
import dev.androidfly.ui.LiveSetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveSetupTest {
    @get:Rule val ui = createComposeRule()

    private val clock = AppInfo("时钟", "com.android.deskclock")
    private val calculator = AppInfo("Calculator", "com.android.calculator2")

    @Test fun requiresAppSelectionAndExplainsTheActiveConnection() {
        var providerClicks = 0
        var started = false
        ui.setContent {
            FlyTheme {
                LiveSetup(listOf(clock, calculator), "OpenAI · gpt-realtime-2.1", "api.openai.com", "", null,
                    false, {}, { providerClicks++ }, { _, _, _ -> started = true })
            }
        }

        ui.onNodeWithText("OpenAI · gpt-realtime-2.1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("api.openai.com").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Change").performScrollTo().performClick()
        ui.onNodeWithText("Your microphone streams audio to the provider while Live runs. Images of the chosen app are sent as AndroidFly works. Usage charges may apply.")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Routine navigation is automatic. Sensitive actions need your review. Speak to pause or redirect, or tap Stop in the floating controls.")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("start-live").performScrollTo().assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(1, providerClicks)
            assertFalse(started)
        }
    }

    @Test fun searchUsesPackageNameAndOnlyStartBeginsTheChosenSession() {
        var result: Triple<AppInfo, String, Boolean>? = null
        ui.setContent {
            FlyTheme {
                LiveSetup(listOf(calculator, clock), "Custom · voice-model", "example.test", "", null,
                    false, {}, {}, { app, text, speak -> result = Triple(app, text, speak) })
            }
        }

        ui.onNodeWithTag("choose-live-app").performScrollTo().performClick()
        ui.onNodeWithTag("live-app-search").performTextReplacement("com.android.deskclock")
        ui.onNodeWithTag("live-app-com.android.deskclock").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(null, result) }
        ui.onNodeWithTag("live-instruction").performScrollTo().performTextReplacement("先点世界时钟，再点秒表")
        ui.onNodeWithTag("live-spoken-feedback").performScrollTo().performClick()
        ui.onNodeWithTag("start-live").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Triple(clock, "先点世界时钟，再点秒表", false), result) }
    }

    @Test fun emptyInstructionStartsAListeningSessionAndClockIsEasyToFind() {
        var result: Triple<AppInfo, String, Boolean>? = null
        val manyApps = (0..45).map { AppInfo("Application $it", "test.app$it") } + clock
        ui.setContent {
            FlyTheme {
                LiveSetup(manyApps, "OpenAI · model", "api.openai.com", "", null,
                    false, {}, {}, { app, text, speak -> result = Triple(app, text, speak) })
            }
        }

        ui.onNodeWithTag("choose-live-app").performScrollTo().performClick()
        ui.onNodeWithTag("live-app-com.android.deskclock").assertIsDisplayed().performClick()
        ui.onNodeWithTag("start-live").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Triple(clock, "", true), result) }
    }

    @Test fun instructionLimitAndAppRemovalKeepTheActionSafe() {
        val installed = mutableStateOf(listOf(clock))
        val longInstruction = "a".repeat(MAX_INSTRUCTION_LENGTH)
        ui.setContent {
            FlyTheme {
                LiveSetup(installed.value, "OpenAI · model", "api.openai.com", "$longInstruction!", "Connection unavailable",
                    false, {}, {}, { _, _, _ -> error("The removed app cannot start") })
            }
        }

        ui.onNodeWithTag("choose-live-app").performScrollTo().performClick()
        ui.onNodeWithTag("live-app-com.android.deskclock").performClick()
        ui.onNodeWithTag("live-instruction").performScrollTo().assert(hasText(longInstruction))
        ui.onNodeWithTag("live-instruction").performTextReplacement("b".repeat(MAX_INSTRUCTION_LENGTH + 1))
        ui.onNodeWithTag("live-instruction").assert(hasText(longInstruction))
        ui.onNodeWithText("Connection unavailable").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { installed.value = emptyList() }
        ui.onNodeWithTag("start-live").performScrollTo().assertIsNotEnabled()
    }

    @Test fun narrowLargeTextScreenKeepsItsControlsReachable() {
        var back = false
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.8f)) {
                FlyTheme {
                    Box(Modifier.width(280.dp)) {
                        LiveSetup(listOf(clock), "OpenAI · a-long-model-name", "api.openai.com", "", null,
                            true, { back = true }, {}, { _, _, _ -> error("Starting is disabled") })
                    }
                }
            }
        }

        ui.onNodeWithText("api.openai.com").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("start-live").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Starting…").assertIsDisplayed()
        ui.onNodeWithText("Live control").assertIsDisplayed()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.runOnIdle { assertTrue(back) }
    }
}
