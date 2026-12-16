package dev.androidfly

import android.content.Context
import android.os.Build
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.androidfly.engine.realtime.OPENAI_CALLS
import dev.androidfly.engine.realtime.Provider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Writes synthetic credentials only on an emulator where no personal key was previously stored. */
@RunWith(AndroidJUnit4::class)
class SavedKeySettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as FlyApp
    private var original: Preferences? = null
    private var oldMode = false
    private val first = "sk-proj-emulator_test_0123456789"
    private val second = "sk-proj-emulator_test_9876543210"

    @Before fun setup() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        assumeTrue(!app.hasSavedKey && !OpenAiKeyStore(app).hasKey())
        ui.runOnIdle {
            original = app.preferences.value
            oldMode = app.useRealtime
            app.useRealtime = false
            app.configure(Preferences())
        }
    }

    @After fun restore() {
        val previous = original ?: return
        ui.runOnIdle {
            if (app.hasSavedKey) runBlocking { assertTrue(app.updateOpenAiKey(null)) }
            app.configure(previous)
            app.useRealtime = oldMode
        }
    }

    private fun press(label: String) {
        ui.settleInputViewport()
        val action = ui.onNodeWithText(label)
        ui.waitUntil(5_000) { action.performScrollTo().isDisplayed() }
        action.assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun openKeyEntry() {
        ui.onNodeWithText("Local").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("OpenAI Realtime").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("API key").assertIsSelected()
        ui.onNodeWithTag("OpenAI API key").assertExists()
        ui.runOnIdle { assertFalse(app.preferences.value.openAi.useApiKey) }
    }

    private fun enter(value: String) {
        ui.onNodeWithTag("OpenAI API key").performScrollTo()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            .performTextReplacement(value)
        ui.waitForIdle()
        val node = ui.onNodeWithTag("OpenAI API key").fetchSemanticsNode().config
        assertEquals("•".repeat(value.length), node[SemanticsProperties.InputText].text)
        assertEquals("•".repeat(value.length), node[SemanticsProperties.EditableText].text)
    }

    private fun save(value: String) {
        enter(value)
        press("Save key & use OpenAI")
        ui.waitUntil(10_000) { ui.onAllNodesWithText("OpenAI").fetchSemanticsNodes().isNotEmpty() }
        assertArrayEquals(value.toByteArray(), OpenAiKeyStore(app).read()?.bytes())
        ui.runOnIdle {
            val profile = app.preferences.value.active
            assertEquals(Provider.OPENAI, profile.provider)
            assertTrue(profile.useApiKey)
            assertTrue(app.hasSavedKey && app.useRealtime)
            assertFalse(profile.useUsb)
            assertEquals(OPENAI_CALLS, profile.endpoint)
            assertTrue(profile.token.isEmpty())
            val saved = app.getSharedPreferences("controls", Context.MODE_PRIVATE)
            assertTrue(saved.getBoolean("openAiApiKey", false) && saved.getBoolean("resumeOpenAi", false))
            assertFalse(saved.all.toString().contains(value))
            assertFalse(app.preferences.value.toString().contains(value))
            assertEquals(0, ui.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun reopen() {
        ui.onNodeWithText("OpenAI").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Provider settings").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Saved on this phone").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("OpenAI API key").assertDoesNotExist()
    }

    @Test fun draftIsSecureAndCannotCrossConnectionTypes() {
        openKeyEntry()
        ui.runOnIdle { assertTrue(ui.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) }
        enter(first)
        press("Custom WebRTC")
        ui.runOnIdle { assertEquals(0, ui.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) }
        ui.onNodeWithTag("OpenAI API key").assertDoesNotExist()
        press("OpenAI Realtime")
        press("Save key & use OpenAI")
        ui.onNodeWithText("Enter an OpenAI project API key beginning with sk-.").performScrollTo().assertIsDisplayed()
        enter("ek_temporary_client_secret")
        press("Test connection")
        ui.onNodeWithText("Enter an OpenAI project API key beginning with sk-.").performScrollTo().assertIsDisplayed()
        press("USB Mac")
        ui.onNodeWithText("Waiting for Mac…").performScrollTo().assertIsDisplayed()
        press("API key")
        enter(first)
        ui.activityRule.scenario.recreate()
        openKeyEntry()
        press("Save key & use OpenAI")
        ui.onNodeWithText("Enter an OpenAI project API key beginning with sk-.").performScrollTo().assertIsDisplayed()
        assertFalse(app.hasSavedKey)
        assertFalse(OpenAiKeyStore(app).hasKey())
    }

    @Test fun saveReplaceAndRemoveOnlyAfterConfirmation() {
        openKeyEntry()
        save(first)
        reopen()
        press("Replace")
        enter("sk-short")
        press("Save key & use OpenAI")
        ui.onNodeWithText("Enter an OpenAI project API key beginning with sk-.").performScrollTo().assertIsDisplayed()
        assertArrayEquals(first.toByteArray(), OpenAiKeyStore(app).read()?.bytes())
        press("Cancel replacement")
        press("Replace")
        save(second)
        reopen()
        press("Remove")
        ui.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
        assertArrayEquals(second.toByteArray(), OpenAiKeyStore(app).read()?.bytes())
        press("Remove")
        ui.onNodeWithText("Remove key").performSemanticsAction(SemanticsActions.OnClick)
        ui.waitUntil(10_000) { !app.hasSavedKey }
        ui.onNodeWithTag("OpenAI API key").performScrollTo().assertIsDisplayed()
        assertFalse(OpenAiKeyStore(app).hasKey())
        ui.runOnIdle {
            assertFalse(app.useRealtime)
            assertFalse(app.preferences.value.openAi.useApiKey)
            val saved = app.getSharedPreferences("controls", Context.MODE_PRIVATE)
            assertFalse(saved.getBoolean("openAiApiKey", true))
            assertFalse(saved.getBoolean("resumeOpenAi", true))
        }
    }

    @Test fun temporaryCredentialCleanupDoesNotEraseOrActivateTheSavedKey() {
        openKeyEntry()
        save(first)
        ui.onNodeWithText("OpenAI").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Custom WebRTC").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("WebRTC endpoint").performTextReplacement("https://example.invalid/call")
        ui.onNodeWithTag("Model").performTextReplacement("test-model")
        ui.onNodeWithTag("Bearer token (optional)").performTextReplacement("volatile")
        press("Use Custom WebRTC")
        ui.runOnIdle {
            assertEquals(Provider.CUSTOM, app.preferences.value.selected)
            assertFalse(app.preferences.value.active.useApiKey)
            assertFalse(app.getSharedPreferences("controls", Context.MODE_PRIVATE).getBoolean("resumeOpenAi", true))
        }
        ui.onNodeWithText("Custom").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("Provider settings").performSemanticsAction(SemanticsActions.OnClick)
        press("Clear temporary credentials")
        ui.onNodeWithText("Local").assertIsDisplayed()
        assertArrayEquals(first.toByteArray(), OpenAiKeyStore(app).read()?.bytes())
        ui.runOnIdle {
            val custom = app.preferences.value.custom
            assertTrue(custom.token.isEmpty())
            assertEquals("https://example.invalid/call", custom.endpoint)
            assertEquals("test-model", custom.model)
        }
        ui.onNodeWithText("Local").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("OpenAI Realtime").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("OpenAI").assertIsDisplayed()
        reopen()
    }
}
