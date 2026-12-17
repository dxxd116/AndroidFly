package dev.androidfly

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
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
import dev.androidfly.ui.LiveAppPicker
import dev.androidfly.ui.LiveAppSwitchButton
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
    private val weChat = AppInfo("微信", "com.tencent.mm")

    @Test fun liveAppSwitchButtonIsLabeledAndOnlyShownWhenAvailable() {
        val available = mutableStateOf(true)
        var opened = false
        ui.setContent {
            FlyTheme { LiveAppSwitchButton(available.value) { opened = true } }
        }

        ui.onNodeWithText("Apps").assertIsDisplayed()
        ui.onNodeWithContentDescription("Switch app").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertTrue(opened)
            available.value = false
        }
        ui.onNodeWithContentDescription("Switch app").assertDoesNotExist()
    }

    @Test fun startsWithoutChoosingAnAppAndExplainsTheActiveConnection() {
        var providerClicks = 0
        var started: Pair<String, Boolean>? = null
        ui.setContent {
            FlyTheme {
                LiveSetup(emptyList(), "OpenAI · gpt-realtime-2.1", "api.openai.com", "", null,
                    false, {}, { providerClicks++ }, onStart = { text, speak -> started = text to speak })
            }
        }

        ui.onNodeWithText("OpenAI · gpt-realtime-2.1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("api.openai.com").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Change").performScrollTo().performClick()
        ui.onNodeWithTag("choose-live-app").assertDoesNotExist()
        ui.onNodeWithTag("check-app-access").assertDoesNotExist()
        ui.onNodeWithText("Your Realtime model chooses the app. You can also name one or tap Apps during Live.")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("The microphone still listens for your instructions when this is off.")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Live keeps streaming microphone audio to the provider between requests. " +
            "Tap Pause to mute or Stop to end Live.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Available app names are sent to the provider so it can choose apps. " +
            "The provider sees the selected app’s screenshots and filtered accessibility tree. Usage charges may apply.")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Navigation is automatic. Review the chat and draft before saying “Send it”. You can pause or redirect by voice.")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("start-live").performScrollTo().assertIsEnabled().performClick()
        ui.runOnIdle {
            assertEquals(1, providerClicks)
            assertEquals("" to true, started)
        }
    }

    @Test fun localCheckSearchDoesNotSelectAnAppForTheSession() {
        val checked = mutableListOf<AppInfo>()
        var result: Pair<String, Boolean>? = null
        ui.setContent {
            FlyTheme {
                LiveSetup(listOf(calculator, clock), "Custom · voice-model", "example.test", "", null,
                    false, {}, {}, onCheckAccess = { checked += it }, onStart = { text, speak -> result = text to speak })
            }
        }

        ui.onNodeWithTag("check-app-access").performScrollTo().performClick()
        ui.onNodeWithText("Microphone is muted.", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Cancel").assertDoesNotExist()
        ui.onNodeWithTag("live-app-search").performScrollTo().performTextReplacement("com.android.deskclock")
        ui.onNodeWithTag("live-app-list").performScrollTo()
        ui.onNodeWithTag("live-app-com.android.deskclock").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf(clock), checked)
            assertEquals(null, result)
        }
        ui.onNodeWithTag("live-instruction").performScrollTo().performTextReplacement("  先点世界时钟，再点秒表  ")
        ui.onNodeWithTag("live-spoken-feedback").performScrollTo().performClick()
        ui.onNodeWithTag("start-live").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("先点世界时钟，再点秒表" to false, result) }
    }

    @Test fun cancellingTheLocalCheckLeavesLiveReadyToStart() {
        val checked = mutableListOf<AppInfo>()
        var result: Pair<String, Boolean>? = null
        ui.setContent {
            FlyTheme {
                LiveSetup(listOf(clock), "OpenAI · model", "api.openai.com", "", null,
                    false, {}, {}, onCheckAccess = { checked += it }, onStart = { text, speak -> result = text to speak })
            }
        }

        ui.onNodeWithTag("check-app-access").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Close app picker").performClick()
        ui.runOnIdle {
            assertTrue(checked.isEmpty())
            assertEquals(null, result)
        }
        ui.onNodeWithTag("start-live").performScrollTo().assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals("" to true, result) }
    }

    @Test fun switchingPickerFindsWeChatAliasesAndSelectsTheRequestedApp() {
        var selected: AppInfo? = null
        var dismissed = false
        ui.setContent {
            FlyTheme {
                LiveAppPicker(listOf(clock, weChat, calculator), clock.packageName, { dismissed = true },
                    switching = true) { selected = it }
            }
        }

        ui.onNodeWithText("Switch app").assertIsDisplayed()
        ui.onNodeWithText("Microphone is muted. Choosing an app resumes Live and shares its screen while working. " +
            "Cancel leaves Live paused.").assertIsDisplayed()
        ui.onNodeWithTag("live-app-search").performScrollTo().performTextReplacement("unknown application")
        ui.onNodeWithText("No apps found").performScrollTo().assertIsDisplayed()
        for (query in listOf("WeChat", "We Chat", "微信", "com.tencent.mm")) {
            ui.onNodeWithTag("live-app-search").performScrollTo().performTextReplacement(query)
            ui.onNodeWithTag("live-app-list").performScrollTo()
            ui.onNodeWithTag("live-app-com.tencent.mm").assertIsDisplayed()
            ui.onNodeWithTag("live-app-com.android.deskclock").assertDoesNotExist()
        }
        ui.onNodeWithTag("live-app-com.tencent.mm").performClick()
        ui.runOnIdle {
            assertEquals(weChat, selected)
            assertFalse(dismissed)
        }
    }

    @Test fun cancellingTheSwitchPickerClosesItWithoutSelectingAnApp() {
        val visible = mutableStateOf(true)
        var dismissed = false
        var selected: AppInfo? = null
        ui.setContent {
            FlyTheme {
                if (visible.value) LiveAppPicker(listOf(clock, weChat), clock.packageName,
                    { dismissed = true; visible.value = false }, switching = true) { selected = it }
            }
        }

        ui.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithText("Switch app").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(dismissed)
            assertEquals(null, selected)
        }
    }

    @Test fun switchPickerWithLargeTextKeepsSearchChoicesAndCancelReachable() {
        var dismissed = false
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.8f)) {
                FlyTheme {
                    LiveAppPicker(listOf(clock, weChat), clock.packageName, { dismissed = true },
                        switching = true) { error("No app should be selected") }
                }
            }
        }

        ui.onNodeWithText("Switch app").assertIsDisplayed()
        ui.onNodeWithTag("live-app-search").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("live-app-list").performScrollTo()
        ui.onNodeWithTag("live-app-com.tencent.mm").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().performClick()
        ui.runOnIdle { assertTrue(dismissed) }
    }

    @Test fun checkingAppAccessRunsOnlyTheLocalCheck() {
        val installed = mutableStateOf(listOf(clock, calculator))
        val busy = mutableStateOf(false)
        val checked = mutableListOf<AppInfo>()
        var starts = 0
        ui.setContent {
            FlyTheme {
                LiveSetup(installed.value, "OpenAI · model", "api.openai.com", "", null,
                    busy.value, {}, {}, onCheckAccess = { checked += it }) { _, _ -> starts++ }
            }
        }

        ui.onNodeWithText("Optional 20-second local check. No microphone or screen sharing.")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("check-app-access").performScrollTo().performClick()
        ui.onNodeWithTag("live-app-com.android.deskclock").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf(clock), checked)
            assertEquals(0, starts)
        }

        ui.onNodeWithTag("check-app-access").performScrollTo().performClick()
        ui.onNodeWithTag("live-app-com.android.calculator2").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf(clock, calculator), checked)
            assertEquals(0, starts)
            busy.value = true
        }
        ui.onNodeWithTag("check-app-access").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("start-live").performScrollTo().assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf(clock, calculator), checked)
            assertEquals(0, starts)
            busy.value = false
            installed.value = emptyList()
        }
        ui.onNodeWithTag("check-app-access").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("start-live").performScrollTo().assertIsEnabled()
    }

    @Test fun instructionLimitAndAppRemovalDoNotBlockLive() {
        val installed = mutableStateOf(listOf(clock))
        val longInstruction = "a".repeat(MAX_INSTRUCTION_LENGTH)
        var started: Pair<String, Boolean>? = null
        ui.setContent {
            FlyTheme {
                LiveSetup(installed.value, "OpenAI · model", "api.openai.com", "$longInstruction!", "Connection unavailable",
                    false, {}, {}, onStart = { text, speak -> started = text to speak })
            }
        }

        ui.onNodeWithTag("live-instruction").performScrollTo().assert(hasText(longInstruction))
        ui.onNodeWithTag("live-instruction").performTextReplacement("b".repeat(MAX_INSTRUCTION_LENGTH + 1))
        ui.onNodeWithTag("live-instruction").assert(hasText(longInstruction))
        ui.onNodeWithText("Connection unavailable").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { installed.value = emptyList() }
        ui.onNodeWithTag("start-live").performScrollTo().assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(longInstruction to true, started) }
    }

    @Test fun narrowLargeTextScreenKeepsItsControlsReachable() {
        var back = false
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.8f)) {
                FlyTheme {
                    Box(Modifier.width(280.dp)) {
                        LiveSetup(listOf(clock), "OpenAI · a-long-model-name", "api.openai.com", "", null,
                            true, { back = true }, {}, onStart = { _, _ -> error("Starting is disabled") })
                    }
                }
            }
        }

        ui.onNodeWithText("api.openai.com").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Live keeps streaming microphone audio", substring = true)
            .performScrollTo().assertIsDisplayed()
            .assert(hasText("Tap Pause to mute or Stop to end Live", substring = true))
        ui.onNodeWithText("Available app names are sent to the provider", substring = true)
            .performScrollTo().assertIsDisplayed()
            .assert(hasText("screenshots and filtered accessibility tree", substring = true))
            .assert(hasText("Usage charges may apply", substring = true))
        ui.onNodeWithTag("start-live").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Starting…").assertIsDisplayed()
        ui.onNodeWithText("Live control").assertIsDisplayed()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.runOnIdle { assertTrue(back) }
    }
}
