package dev.androidfly.driver

import dev.androidfly.engine.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveWindowPolicyTest {
    private val display = Box(0, 0, 1080, 2400)
    private val chrome = LiveWindowInfo(1, 0, 10, WindowKind.APP, false, false, false, Box(0, 100, 1080, 2300))
    private val status = LiveWindowInfo(2, 0, 20, WindowKind.SYSTEM, false, false, false, Box(0, 0, 1080, 100))
    private val navigation = LiveWindowInfo(3, 0, 21, WindowKind.SYSTEM, false, false, false, Box(0, 2300, 1080, 2400))
    private val toolbar = LiveWindowInfo(4, 0, 30, WindowKind.ACCESSIBILITY, false, false, false, Box(150, 100, 930, 250))
    private val foreign = LiveWindowInfo(5, 238, 2, WindowKind.APP, false, true, false, Box(0, 0, 1080, 2400))
    private val xiaomiChrome = chrome.copy(bounds = Box(0, 0, 1079, 2399))
    private val xiaomiStatus = status.copy(bounds = Box(0, 0, 1079, 101))
    private val xiaomiNavigation = navigation.copy(bounds = Box(0, 2276, 1079, 2399))
    private val xiaomiKeyboard = LiveWindowInfo(
        7, 0, 40, WindowKind.IME, false, false, false, Box(0, 1511, 1079, 2399),
    )

    private fun xiaomiWindows(keyboard: LiveWindowInfo = xiaomiKeyboard) =
        listOf(xiaomiChrome, xiaomiStatus, xiaomiNavigation, toolbar, foreign, keyboard)

    @Test fun foreignFocusedAppAllowsSingleFullscreenChromeWithOrdinaryBarsAndToolbar() {
        val windows = listOf(chrome, status, navigation, toolbar, foreign)
        assertEquals(LiveWindowChoice(chrome.id, true), selectLiveWindow(windows, display))
        // Edge-to-edge apps can extend underneath the system bars.
        assertEquals(LiveWindowChoice(chrome.id, true),
            selectLiveWindow(windows.map { if (it == chrome) it.copy(bounds = display) else it }, display))
        // Foreign bounds are not inspected.
        assertEquals(LiveWindowChoice(chrome.id, true),
            selectLiveWindow(windows.map { if (it == foreign) it.copy(bounds = Box(0, 0, 0, 0)) else it }, display))
    }

    @Test fun inactivePhoneWindowNeedsPositiveEvidenceOfForeignAppFocus() {
        assertNull(selectLiveWindow(listOf(chrome, status, navigation, toolbar), display))
        assertNull(selectLiveWindow(listOf(chrome, foreign.copy(focused = false, active = true)), display))
        assertNull(selectLiveWindow(listOf(chrome, foreign.copy(displayId = -1)), display))
        assertNull(selectLiveWindow(listOf(chrome, foreign.copy(kind = WindowKind.SYSTEM)), display))
    }

    @Test fun scaledXiaomiBarsCanEndOnePixelInsideTheDisplay() {
        val windows = listOf(
            chrome.copy(bounds = Box(0, 0, 1079, 2399)),
            status.copy(bounds = Box(0, 0, 1079, 101)),
            toolbar, foreign,
        )
        val bar = navigation.copy(bounds = Box(0, 2276, 1079, 2399))
        assertEquals(LiveWindowChoice(chrome.id, true), selectLiveWindow(windows + bar, display))
        assertNull(selectLiveWindow(windows + bar.copy(bounds = Box(0, 2276, 1079, 2398)), display))
    }

    @Test fun regularSelectionPrefersTheUniqueActiveOrFocusedApp() {
        val background = chrome.copy(id = 6, layer = 1)
        assertEquals(LiveWindowChoice(chrome.id, false),
            selectLiveWindow(listOf(background, chrome.copy(active = true), status, toolbar), display))
        assertEquals(LiveWindowChoice(chrome.id, false),
            selectLiveWindow(listOf(background, chrome.copy(focused = true), status, toolbar), display))
        assertEquals(LiveWindowChoice(chrome.id, false),
            selectLiveWindow(listOf(background, chrome.copy(active = true, focused = true), status, toolbar), display))
        // Report focus on the other display even when the phone app remains active.
        assertEquals(LiveWindowChoice(chrome.id, true),
            selectLiveWindow(listOf(chrome.copy(active = true), status, toolbar, foreign), display))
        assertEquals(LiveWindowChoice(chrome.id, false),
            selectLiveWindow(listOf(chrome.copy(active = true), foreign.copy(focused = false, active = true)), display))
    }

    @Test fun microphoneIndicatorMustFitInsideAnObservedSystemBar() {
        val app = chrome.copy(bounds = display)
        val bar = status.copy(bounds = Box(0, 0, 1080, 63))
        val indicator = status.copy(id = 7, layer = 40, bounds = Box(1027, 0, 1080, 63))
        assertEquals(LiveWindowChoice(app.id, false),
            selectLiveWindow(listOf(app.copy(active = true, focused = true), bar, indicator), display))
        val windows = listOf(app, foreign, bar)
        assertEquals(LiveWindowChoice(app.id, true), selectLiveWindow(windows + indicator, display))
        assertNull(selectLiveWindow(listOf(app, foreign, indicator), display))
        assertNull(selectLiveWindow(windows + indicator.copy(bounds = Box(1027, 0, 1080, 64)), display))
        assertNull(selectLiveWindow(windows + indicator.copy(active = true), display))
        assertNull(selectLiveWindow(windows + indicator.copy(kind = WindowKind.OTHER), display))
    }

    @Test fun conflictingFocusOrAnAmbiguousHigherAppIsRejected() {
        val other = chrome.copy(id = 6, layer = 9, focused = true)
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true), other), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true), other.copy(active = true, focused = false)), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(focused = true), other), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true), other.copy(layer = 11, focused = false)), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true), other.copy(layer = 10, focused = false)), display))
    }

    @Test fun fallbackRejectsSplitScreenPipAndNonFullscreenApps() {
        assertNull(selectLiveWindow(listOf(chrome.copy(pip = true), foreign), display))
        assertNull(selectLiveWindow(listOf(chrome, chrome.copy(id = 6, layer = 11, pip = true), foreign), display))
        assertNull(selectLiveWindow(listOf(
            chrome.copy(bounds = Box(0, 0, 540, 2400)),
            chrome.copy(id = 6, bounds = Box(540, 0, 1080, 2400)), foreign,
        ), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(bounds = Box(0, 100, 1080, 1800)), foreign), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true, pip = true), foreign), display))
    }

    @Test fun focusedSurfacesAndNotificationShadeBlockFallback() {
        val shade = status.copy(id = 6, bounds = Box(0, 0, 1080, 1400))
        val ime = LiveWindowInfo(7, 0, 40, WindowKind.IME, false, false, false, Box(0, 1400, 1080, 2400))
        assertNull(selectLiveWindow(listOf(chrome, foreign, shade), display))
        assertNull(selectLiveWindow(listOf(chrome, foreign, status.copy(active = true)), display))
        assertNull(selectLiveWindow(listOf(chrome, foreign, status.copy(focused = true)), display))
        assertNull(selectLiveWindow(listOf(chrome, foreign, toolbar.copy(focused = true)), display))
        assertEquals(LiveWindowChoice(chrome.id, true), selectLiveWindow(listOf(chrome, foreign, ime), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true), ime.copy(focused = true)), display))
        // A nonfocused app-owned accessibility overlay can remain visible.
        assertEquals(LiveWindowChoice(chrome.id, true),
            selectLiveWindow(listOf(chrome, foreign, toolbar.copy(active = true)), display))
    }

    @Test fun passiveDockedXiaomiKeyboardPreservesThePhoneTargetDuringForeignFocus() {
        assertEquals(LiveWindowChoice(xiaomiChrome.id, true), selectLiveWindow(xiaomiWindows(), display))
        assertEquals(LiveWindowChoice(xiaomiChrome.id, true),
            selectLiveWindow(xiaomiWindows().filterNot { it.id == toolbar.id }, display))
        // A one-pixel inset on every display edge is accepted.
        assertEquals(LiveWindowChoice(xiaomiChrome.id, true),
            selectLiveWindow(xiaomiWindows(xiaomiKeyboard.copy(bounds = Box(1, 1511, 1079, 2399))), display))
        // No app, no visible selected window, or no other-display focus cannot activate the fallback.
        assertNull(selectLiveWindow(xiaomiWindows().filterNot { it.id == chrome.id }, display))
        assertNull(selectLiveWindow(xiaomiWindows().filterNot { it.id == foreign.id }, display))
        assertNull(selectLiveWindow(xiaomiWindows().map {
            if (it.id == chrome.id) it.copy(bounds = Box(1080, 0, 1200, 100)) else it
        }, display))
    }

    @Test fun keyboardGapMustBeCoveredByAnObservedBottomNavigationBar() {
        fun keyboardEndingAt(bottom: Int) = xiaomiKeyboard.copy(bounds = Box(0, 1511, 1079, bottom))
        assertEquals(LiveWindowChoice(xiaomiChrome.id, true), selectLiveWindow(xiaomiWindows(keyboardEndingAt(2276)), display))
        assertEquals(LiveWindowChoice(xiaomiChrome.id, true), selectLiveWindow(xiaomiWindows(keyboardEndingAt(2275)), display))
        assertEquals(LiveWindowChoice(xiaomiChrome.id, true), selectLiveWindow(xiaomiWindows(keyboardEndingAt(2288)), display))
        assertNull(selectLiveWindow(xiaomiWindows(keyboardEndingAt(2274)), display))
        assertNull(selectLiveWindow(xiaomiWindows(keyboardEndingAt(2276)).filterNot { it.id == navigation.id }, display))
        assertNull(selectLiveWindow(xiaomiWindows(keyboardEndingAt(2276)).map {
            if (it.id == navigation.id) it.copy(bounds = Box(10, 2276, 1069, 2399)) else it
        }, display))
        assertNull(selectLiveWindow(xiaomiWindows(keyboardEndingAt(2276)).map {
            if (it.id == navigation.id) it.copy(kind = WindowKind.OTHER) else it
        }, display))
        assertNull(selectLiveWindow(xiaomiWindows(keyboardEndingAt(2276)).map {
            if (it.id == navigation.id) it.copy(bounds = Box(0, 0, 100, 2399)) else it
        }, display))
    }

    @Test fun floatingUndockedAndFullscreenKeyboardsCannotAuthorizeFallback() {
        val unsafe = listOf(
            Box(150, 1511, 930, 2399), // floating horizontally
            Box(0, 800, 1079, 1500), // floating above the navigation bar
            Box(0, 0, 1079, 2399), // full-screen
            Box(0, 100, 1079, 2399), // nearly full-screen
            Box(2, 1511, 1079, 2399), // more than one pixel from the left edge
            Box(0, 1511, 1078, 2399), // more than one pixel from the right edge
            Box(-2, 1511, 1079, 2399), // extends more than one pixel outside the display
            Box(0, -1, 1079, 2399), // extends above the display
            Box(0, 1511, 1079, 2402), // extends below the display
        )
        for (bounds in unsafe) {
            assertNull("Unsafe keyboard bounds $bounds", selectLiveWindow(xiaomiWindows(xiaomiKeyboard.copy(bounds = bounds)), display))
        }
        val noNavigation = xiaomiWindows(xiaomiKeyboard.copy(bounds = Box(0, 1511, 1079, 2398)))
            .filterNot { it.id == navigation.id }
        assertNull(selectLiveWindow(noNavigation, display))
    }

    @Test fun keyboardMustBeUniquePassiveAndAboveTheSelectedApp() {
        val unsafe = listOf(
            xiaomiKeyboard.copy(active = true),
            xiaomiKeyboard.copy(focused = true),
            xiaomiKeyboard.copy(pip = true),
            xiaomiKeyboard.copy(layer = xiaomiChrome.layer),
            xiaomiKeyboard.copy(layer = xiaomiChrome.layer - 1),
        )
        for (keyboard in unsafe) assertNull(selectLiveWindow(xiaomiWindows(keyboard), display))
        assertNull(selectLiveWindow(xiaomiWindows() + xiaomiKeyboard.copy(id = 8), display))
        assertNull(selectLiveWindow(xiaomiWindows() + chrome.copy(id = 8, layer = 11), display))
        assertNull(selectLiveWindow(xiaomiWindows().map { if (it.id == chrome.id) it.copy(pip = true) else it }, display))
        assertNull(selectLiveWindow(xiaomiWindows().map {
            if (it.id == chrome.id) it.copy(bounds = Box(0, 0, 500, 2399)) else it
        }, display))
        // A foreign display's keyboard does not authorize selection on the phone.
        assertNull(selectLiveWindow(xiaomiWindows(xiaomiKeyboard.copy(displayId = 238))
            .filterNot { it.id == foreign.id }, display))
    }

    @Test fun normalFocusedAppKeepsExistingKeyboardSelectionBehavior() {
        val app = xiaomiChrome.copy(active = true, focused = true)
        val floating = xiaomiKeyboard.copy(bounds = Box(150, 1200, 930, 2000))
        assertEquals(LiveWindowChoice(app.id, false), selectLiveWindow(listOf(app, floating), display))
        assertNull(selectLiveWindow(listOf(app, floating.copy(focused = true)), display))
    }

    @Test fun nonBarSystemWindowsAndUnknownOverlaysAreNotMistakenForBars() {
        val centralStrip = status.copy(id = 6, bounds = Box(0, 900, 1080, 1000))
        val bubble = toolbar.copy(id = 7, kind = WindowKind.OTHER)
        assertNull(selectLiveWindow(listOf(chrome, foreign, centralStrip), display))
        assertNull(selectLiveWindow(listOf(chrome, foreign, bubble), display))
        assertEquals(LiveWindowChoice(chrome.id, true),
            selectLiveWindow(listOf(chrome, foreign, bubble.copy(layer = 1)), display))
    }

    @Test fun invalidOrInvisiblePhysicalWindowsCannotBeSelected() {
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true)), Box(0, 0, 0, 2400)))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true, bounds = Box(0, 0, 0, 0))), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true), status.copy(bounds = Box(0, 0, 0, 0))), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true), status.copy(id = chrome.id)), display))
        assertNull(selectLiveWindow(listOf(chrome.copy(active = true, bounds = Box(1080, 0, 1200, 100))), display))
        assertEquals(LiveWindowChoice(chrome.id, true),
            selectLiveWindow(listOf(chrome, foreign, chrome.copy(id = 6, bounds = Box(1080, 0, 1200, 100))), display))
    }
}
