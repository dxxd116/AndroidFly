package dev.androidfly

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.ui.FlyTheme
import dev.androidfly.ui.Header
import dev.androidfly.ui.HeaderBrand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HeaderVersionTest {
    @get:Rule val ui = createComposeRule()

    private fun installedVersion(): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        return requireNotNull(context.packageManager.getPackageInfo(context.packageName, 0).versionName)
    }

    @Test fun showsInstalledVersionBesideNameAndKeepsControlsAvailable() {
        var accessCalls = 0
        var settingsCalls = 0
        ui.setContent {
            FlyTheme {
                Box(Modifier.width(340.dp)) {
                    Header(true, { accessCalls++ }, { settingsCalls++ })
                }
            }
        }

        val name = ui.onNodeWithText("AndroidFly").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val version = ui.onNodeWithText("v${installedVersion()}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val ready = ui.onNodeWithText("Ready").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(name.right <= version.left)
        assertTrue(version.right <= ready.left)
        ui.onNodeWithText("Ready").performClick()
        ui.onNodeWithContentDescription("Settings").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(1, accessCalls)
            assertEquals(1, settingsCalls)
        }
    }

    @Test fun compactComposerAlsoShowsInstalledVersion() {
        ui.setContent { FlyTheme { HeaderBrand(Modifier.width(210.dp), compact = true) } }
        val name = ui.onNodeWithText("AndroidFly").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val version = ui.onNodeWithText("v${installedVersion()}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(name.right <= version.left)
    }

    @Test fun narrowHeaderWithLargeTextKeepsVersionAndActionsAccessible() {
        var accessCalls = 0
        var settingsCalls = 0
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.8f)) {
                FlyTheme {
                    Box(Modifier.width(280.dp)) {
                        Header(false, { accessCalls++ }, { settingsCalls++ })
                    }
                }
            }
        }

        val name = ui.onNodeWithText("AndroidFly").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val version = ui.onNodeWithText("v${installedVersion()}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val setup = ui.onNodeWithText("Set up").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(name.right <= version.left)
        assertTrue(version.bottom <= setup.top)
        ui.onNodeWithText("Set up").performClick()
        ui.onNodeWithContentDescription("Settings").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(1, accessCalls)
            assertEquals(1, settingsCalls)
        }
    }
}
