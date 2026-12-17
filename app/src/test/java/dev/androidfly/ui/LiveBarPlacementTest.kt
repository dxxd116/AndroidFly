package dev.androidfly.ui

import dev.androidfly.engine.Box
import java.util.Random
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveBarPlacementTest {
    @Test fun clampsThePreferredPositionToTheAvailableScreen() {
        assertEquals(120, liveBarTop(Box(0, 120, 200, 170), 10, 300, 8, null))
        assertEquals(10, liveBarTop(Box(0, -30, 200, 20), 10, 300, 8, null))
        assertEquals(250, liveBarTop(Box(0, 280, 200, 330), 10, 300, 8, null))
    }

    @Test fun keepsThePositionWhenTheTargetIsHorizontallySeparate() {
        val bar = Box(100, 100, 300, 160)
        assertEquals(100, liveBarTop(bar, 0, 400, 12, Box(300, 110, 400, 150)))
        assertEquals(100, liveBarTop(bar, 0, 400, 12, Box(0, 110, 100, 150)))
        assertEquals(100, liveBarTop(bar, 0, 400, 12, Box(305, 110, 400, 150)))
    }

    @Test fun movesToTheNearestSideWithTheRequestedGap() {
        val target = Box(100, 200, 300, 260)
        assertEquals(130, liveBarTop(Box(120, 165, 280, 215), 0, 500, 20, target))
        assertEquals(280, liveBarTop(Box(120, 225, 280, 275), 0, 500, 20, target))
    }

    @Test fun choosesAboveOnATie() {
        val target = Box(100, 200, 300, 260)
        assertEquals(130, liveBarTop(Box(120, 205, 280, 255), 0, 500, 20, target))
    }

    @Test fun clearsTheRequestedGapEvenWhenTheRectanglesDoNotOverlap() {
        val target = Box(100, 200, 300, 260)
        assertEquals(130, liveBarTop(Box(120, 140, 280, 190), 0, 500, 20, target))
        assertEquals(130, liveBarTop(Box(120, 130, 280, 180), 0, 500, 20, target))
        assertEquals(280, liveBarTop(Box(120, 270, 280, 320), 0, 500, 20, target))
    }

    @Test fun usesOnePixelOfClearanceWhenTheFullGapDoesNotFit() {
        assertEquals(0, liveBarTop(Box(10, 30, 90, 80), 0, 151, 5, Box(0, 51, 100, 101)))
        assertEquals(1, liveBarTop(Box(10, 1, 90, 50), 0, 151, 8, Box(0, 52, 100, 101)))
    }

    @Test fun usesTouchingEdgesOnlyWhenOnePixelDoesNotFit() {
        assertEquals(0, liveBarTop(Box(10, 20, 90, 60), 0, 100, 8, Box(0, 40, 100, 70)))
        assertEquals(0, liveBarTop(Box(10, 20, 90, 60), 0, 100, 0, Box(0, 40, 100, 70)))
    }

    @Test fun holdsTheClampedPreferenceWhenNeitherSideCanClearTheTarget() {
        val target = Box(0, 50, 100, 70)
        assertEquals(20, liveBarTop(Box(10, 20, 90, 90), 0, 100, 12, target))
        assertEquals(30, liveBarTop(Box(10, 70, 90, 140), 0, 100, 12, target))
    }

    @Test fun pinsAnOversizedBarToTheTopLimit() {
        assertEquals(10, liveBarTop(Box(10, 50, 90, 250), 10, 100, 12, Box(0, 20, 100, 60)))
        assertEquals(10, liveBarTop(Box(10, 50, 90, 250), 10, 100, 12, null))
    }

    @Test fun ignoresEmptyRectangles() {
        val bar = Box(0, 100, 100, 150)
        assertEquals(100, liveBarTop(bar, 0, 300, 12, Box(50, 110, 50, 130)))
        assertEquals(100, liveBarTop(bar, 0, 300, 12, Box(50, 110, 80, 110)))
        assertEquals(100, liveBarTop(Box(0, 100, 0, 150), 0, 300, 12, Box(0, 110, 100, 140)))
        assertEquals(100, liveBarTop(Box(0, 100, 100, 100), 0, 300, 12, Box(0, 110, 100, 140)))
    }

    @Test fun usesWideArithmeticForLargeScreenCoordinates() {
        val bar = Box(10, Int.MAX_VALUE - 40, 90, Int.MAX_VALUE - 10)
        val target = Box(0, Int.MAX_VALUE - 35, 100, Int.MAX_VALUE - 5)
        assertEquals(Int.MAX_VALUE - 85, liveBarTop(bar, Int.MAX_VALUE - 100, Int.MAX_VALUE, 20, target))
        assertEquals(Int.MIN_VALUE, liveBarTop(Box(0, Int.MAX_VALUE - 1, 10, Int.MAX_VALUE),
            Int.MIN_VALUE, Int.MIN_VALUE + 1, 0, null))
    }

    @Test fun agreesWithExhaustivePlacementForVariedScreenGeometry() {
        val random = Random(7)
        repeat(5_000) {
            val limit = random.nextInt(21) - 10
            val screenHeight = random.nextInt(100) + 1
            val bottom = limit + screenHeight
            val height = random.nextInt(screenHeight + 40) + 1
            val preferred = limit + random.nextInt(screenHeight + 50) - 25
            val targetTop = limit + random.nextInt(screenHeight)
            val target = Box(0, targetTop, 100, targetTop + random.nextInt(40) + 1)
            val bar = Box(20, preferred, 80, preferred + height)
            val gap = random.nextInt(21)
            val lastTop = (bottom - height).coerceAtLeast(limit)
            val clamped = preferred.coerceIn(limit, lastTop)
            val expected = listOf(gap, 1, 0).distinct().firstNotNullOfOrNull { clearance ->
                (limit..lastTop).filter { top ->
                    top + height + clearance <= target.top || top >= target.bottom + clearance
                }.minWithOrNull(compareBy<Int> { abs(it - clamped) }.thenBy { it })
            } ?: clamped
            assertEquals("bar=$bar target=$target gap=$gap limits=$limit..$bottom",
                expected, liveBarTop(bar, limit, bottom, gap, target))
        }
    }
}
