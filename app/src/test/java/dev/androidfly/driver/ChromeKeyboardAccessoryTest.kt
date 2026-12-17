package dev.androidfly.driver

import dev.androidfly.engine.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChromeKeyboardAccessoryTest {
    private val display = Box(0, 0, 1080, 2400)
    private val app = LiveWindowInfo(1, 0, 10, WindowKind.APP, false, false, false, Box(0, 0, 1079, 2399))
    private val ime = LiveWindowInfo(7, 0, 40, WindowKind.IME, false, false, false, Box(0, 1511, 1079, 2399))
    private val bar = Box(0, 1322, 1080, 1511)
    private val expanded = ime.copy(bounds = Box(0, 1322, 1080, 2399))

    @Test fun measuredAccessoryExpandsTheKeyboardAcrossTheExtraRenderedPixel() {
        assertEquals(expanded, chromeKeyboardAccessory(ime, app, bar, display))
        assertEquals(expanded, chromeKeyboardAccessory(ime, app.copy(active = true, focused = true), bar, display))
        assertEquals(expanded, chromeKeyboardAccessory(ime, app.copy(active = true), bar, display))
        // A resized app ending at the keyboard edge can still contain the bar.
        assertEquals(expanded, chromeKeyboardAccessory(ime, app.copy(bounds = Box(0, 0, 1079, 1511)), bar, display))
    }

    @Test fun allowsOnePixelRoundingAroundEdgesAndTheKeyboardBoundary() {
        val rounded = ime.copy(bounds = Box(1, 1512, 1079, 2399))
        assertEquals(rounded.copy(bounds = Box(0, 1322, 1080, 2399)),
            chromeKeyboardAccessory(rounded, app.copy(bounds = Box(1, 0, 1079, 1511)), bar, display))
        val overlapping = ime.copy(bounds = Box(0, 1510, 1079, 2399))
        assertEquals(overlapping.copy(bounds = Box(0, 1322, 1080, 2399)),
            chromeKeyboardAccessory(overlapping, app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(bounds = Box(0, 1513, 1079, 2399)), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(bounds = Box(0, 1509, 1079, 2399)), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(bounds = Box(0, 1511, 1079, 2398)), app, bar, display))
    }

    @Test fun requiresAValidPhysicalAppAndPassiveKeyboardAboveIt() {
        assertNull(chromeKeyboardAccessory(ime.copy(kind = WindowKind.APP), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime, app.copy(kind = WindowKind.SYSTEM), bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(displayId = 238), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime, app.copy(displayId = 238), bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(id = -1), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime, app.copy(id = -1), bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(id = app.id), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(layer = app.layer), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(layer = app.layer - 1), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(pip = true), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime, app.copy(pip = true), bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(active = true), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(focused = true), app, bar, display))
    }

    @Test fun rejectsFloatingOrSeparatedKeyboardAndAccessory() {
        assertNull(chromeKeyboardAccessory(ime.copy(bounds = Box(100, 1511, 980, 2399)), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime.copy(bounds = Box(0, 1511, 1079, 2276)), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime, app, Box(50, 1322, 1030, 1511), display))
        assertNull(chromeKeyboardAccessory(ime, app, Box(0, 1322, 1078, 1511), display))
        assertNull(chromeKeyboardAccessory(ime, app, Box(2, 1322, 1080, 1511), display))
        assertNull(chromeKeyboardAccessory(ime, app, Box(0, 1322, 1080, 1509), display))
        assertNull(chromeKeyboardAccessory(ime, app, Box(0, 1322, 1080, 1513), display))
        assertNull(chromeKeyboardAccessory(ime, app.copy(bounds = Box(0, 0, 1078, 2399)), bar, display))
        assertNull(chromeKeyboardAccessory(ime, app.copy(bounds = Box(0, 0, 1079, 1509)), bar, display))
    }

    @Test fun rejectsFullScreenKeyboardsAndOversizedAccessoryPanels() {
        val nearlyFull = ime.copy(bounds = Box(0, 100, 1079, 2399))
        assertNull(chromeKeyboardAccessory(nearlyFull, app, Box(0, 10, 1080, 100), display))
        assertNull(chromeKeyboardAccessory(ime, app, Box(0, 1000, 1080, 1511), display))
        val shortKeyboard = ime.copy(bounds = Box(0, 2099, 1079, 2399))
        assertNull(chromeKeyboardAccessory(shortKeyboard, app, Box(0, 1798, 1080, 2099), display))
        val sliver = ime.copy(bounds = Box(0, 2390, 1079, 2399))
        assertNull(chromeKeyboardAccessory(sliver, app, Box(0, 2380, 1080, 2390), display))
    }

    @Test fun rejectsMalformedBounds() {
        assertNull(chromeKeyboardAccessory(ime, app, Box(0, 1322, 1080, 1322), display))
        assertNull(chromeKeyboardAccessory(ime, app, Box(0, 1512, 1080, 1511), display))
        assertNull(chromeKeyboardAccessory(ime.copy(bounds = Box(0, 1511, 0, 2399)), app, bar, display))
        assertNull(chromeKeyboardAccessory(ime, app.copy(bounds = Box(0, 0, 1079, 0)), bar, display))
        assertNull(chromeKeyboardAccessory(ime, app, bar, Box(0, 0, 0, 2400)))
        assertNull(chromeKeyboardAccessory(ime, app, bar, Box(0, 2400, 1080, 0)))
    }

    @Test fun usesDisplayGeometryInsteadOfDeviceSpecificCoordinates() {
        val landscape = Box(0, 0, 2400, 1080)
        val wideApp = app.copy(bounds = Box(0, 0, 2399, 1079))
        val wideIme = ime.copy(bounds = Box(0, 600, 2399, 1079))
        assertEquals(wideIme.copy(bounds = Box(0, 500, 2400, 1079)),
            chromeKeyboardAccessory(wideIme, wideApp, Box(0, 500, 2400, 600), landscape))

        val shifted = Box(100, 200, 1180, 2600)
        val shiftedApp = app.copy(bounds = Box(100, 200, 1179, 2599))
        val shiftedIme = ime.copy(bounds = Box(100, 1711, 1179, 2599))
        assertEquals(shiftedIme.copy(bounds = Box(100, 1522, 1180, 2599)),
            chromeKeyboardAccessory(shiftedIme, shiftedApp, Box(100, 1522, 1180, 1711), shifted))
    }
}
