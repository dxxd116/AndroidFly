package dev.androidfly.driver

import dev.androidfly.engine.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRootEvidenceTest {
    private val display = Box(0, 0, 1080, 2400)
    private val targetPackage = "com.tencent.mm"
    private val phone = LiveWindowInfo(
        id = 1,
        displayId = 0,
        layer = 10,
        kind = WindowKind.APP,
        active = true,
        focused = true,
        pip = false,
        bounds = Box(0, 0, 1079, 2399),
    )
    private val status = LiveWindowInfo(
        2, 0, 20, WindowKind.SYSTEM, false, false, false, Box(0, 0, 1079, 101),
    )
    private val navigation = LiveWindowInfo(
        3, 0, 21, WindowKind.SYSTEM, false, false, false, Box(0, 2276, 1079, 2399),
    )
    private val keyboard = LiveWindowInfo(
        4, 0, 40, WindowKind.IME, false, false, false, Box(0, 1511, 1079, 2399),
    )
    private val virtual = LiveWindowInfo(
        5, 238, 2, WindowKind.APP, false, true, false, Box(0, 0, 1080, 2400),
    )

    private fun selected(candidate: LiveWindowInfo, external: Boolean): LiveWindowChoice? =
        selectLiveWindow(listOf(candidate, status, navigation, keyboard) + if (external) listOf(virtual) else emptyList(), display)

    @Test fun activeFocusedPhoneAcceptsInvisibleRootDuringVirtualFocus() {
        val choice = selected(phone, external = true)
        assertEquals(LiveWindowChoice(phone.id, externalFocus = true), choice)
        assertTrue(phone.acceptsRoot(targetPackage, phone.id, targetPackage, rootVisible = false,
            externalFocus = requireNotNull(choice).externalFocus))
        assertTrue(phone.acceptsRoot(targetPackage, phone.id, targetPackage, rootVisible = true,
            externalFocus = choice.externalFocus))
    }

    @Test fun externalFocusRequiresVisibleRootWhenPhoneLacksEitherFocusFlag() {
        for (active in listOf(false, true)) {
            for (focused in listOf(false, true)) {
                val candidate = phone.copy(active = active, focused = focused)
                val choice = selected(candidate, external = true)
                val case = "active=$active, focused=$focused"
                assertEquals(case, LiveWindowChoice(candidate.id, externalFocus = true), choice)
                assertTrue(case, candidate.acceptsRoot(targetPackage, candidate.id, targetPackage,
                    rootVisible = true, externalFocus = requireNotNull(choice).externalFocus))
                assertEquals(case, active && focused, candidate.acceptsRoot(targetPackage, candidate.id,
                    targetPackage, rootVisible = false, externalFocus = choice.externalFocus))
            }
        }
    }

    @Test fun locallyActiveOrFocusedPhoneDoesNotNeedVisibleRootWrapper() {
        for ((active, focused) in listOf(true to false, false to true, true to true)) {
            val candidate = phone.copy(active = active, focused = focused)
            val choice = selected(candidate, external = false)
            val case = "active=$active, focused=$focused"
            assertEquals(case, LiveWindowChoice(candidate.id, externalFocus = false), choice)
            assertTrue(case, candidate.acceptsRoot(targetPackage, candidate.id, targetPackage,
                rootVisible = false, externalFocus = requireNotNull(choice).externalFocus))
            assertTrue(case, candidate.acceptsRoot(targetPackage, candidate.id, targetPackage,
                rootVisible = true, externalFocus = choice.externalFocus))
        }
        assertNull(selected(phone.copy(active = false, focused = false), external = false))
    }

    @Test fun mismatchedOrMissingRootIdentityIsNeverAccepted() {
        for (external in listOf(false, true)) {
            for (visible in listOf(false, true)) {
                val case = "external=$external, visible=$visible"
                assertFalse(case, phone.acceptsRoot(targetPackage, phone.id + 1, targetPackage, visible, external))
                assertFalse(case, phone.acceptsRoot(targetPackage, phone.id, null, visible, external))
                assertFalse(case, phone.acceptsRoot(targetPackage, phone.id, "", visible, external))
                assertFalse(case, phone.acceptsRoot(targetPackage, phone.id, "com.android.chrome", visible, external))
                assertFalse(case, phone.acceptsRoot(targetPackage, phone.id, "com.tencent.mm.foreign", visible, external))
            }
        }
    }

    @Test fun onlyPhysicalApplicationWindowCanProvideRootEvidence() {
        for (external in listOf(false, true)) {
            for (visible in listOf(false, true)) {
                for (displayId in listOf(-1, 1, 238)) {
                    val candidate = phone.copy(displayId = displayId)
                    assertFalse("display=$displayId, external=$external, visible=$visible",
                        candidate.acceptsRoot(targetPackage, candidate.id, targetPackage, visible, external))
                }
                for (kind in WindowKind.entries.filter { it != WindowKind.APP }) {
                    val candidate = phone.copy(kind = kind)
                    assertFalse("kind=$kind, external=$external, visible=$visible",
                        candidate.acceptsRoot(targetPackage, candidate.id, targetPackage, visible, external))
                }
            }
        }
    }

    @Test fun invalidSelectionCannotBeRescuedByRootVisibility() {
        val popup = phone.copy(id = 6, layer = 11, active = false, focused = false)
        assertNull(selectLiveWindow(listOf(phone, popup, virtual, status, navigation), display))
        assertNull(selected(phone.copy(pip = true), external = true))
        val choice = selected(phone, external = true)
        assertNotNull(choice)
        assertFalse(phone.acceptsRoot(targetPackage, requireNotNull(choice).id + 1, targetPackage,
            rootVisible = true, externalFocus = choice.externalFocus))
    }
}
