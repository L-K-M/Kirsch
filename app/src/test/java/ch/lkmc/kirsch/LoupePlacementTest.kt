package ch.lkmc.kirsch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoupePlacementTest {
    private val width = 132f
    private val height = 80f
    private val clearance = 96f

    @Test
    fun placesTheMagnifierAboveTheFingerWhenItFits() {
        val (x, y) = LoupePlacement.center(
            touchX = 150f,
            touchY = 300f,
            visibleLeft = 0f,
            visibleTop = 0f,
            visibleRight = 300f,
            visibleBottom = 400f,
            width = width,
            height = height,
            clearance = clearance,
        )

        assertEquals(150f, x, 0.01f)
        assertEquals(300f - clearance - height / 2f, y, 0.01f)
    }

    @Test
    fun movesBelowWhenTheTopEdgeIsCrowded() {
        val (_, y) = LoupePlacement.center(
            touchX = 150f,
            touchY = 80f,
            visibleLeft = 0f,
            visibleTop = 0f,
            visibleRight = 300f,
            visibleBottom = 700f,
            width = width,
            height = height,
            clearance = clearance,
        )

        assertEquals(80f + clearance + height / 2f, y, 0.01f)
    }

    @Test
    fun clampsInsideAShortVisibleWindowInsteadOfOverTheEdge() {
        val (_, y) = LoupePlacement.center(
            touchX = 150f,
            touchY = 100f,
            visibleLeft = 0f,
            visibleTop = 0f,
            visibleRight = 300f,
            visibleBottom = 200f,
            width = width,
            height = height,
            clearance = clearance,
        )

        assertEquals(height / 2f, y, 0.01f)
        assertTrue(y - height / 2f >= 0f)
        assertTrue(y + height / 2f <= 200f)
    }

    @Test
    fun clampsHorizontallyNearBothEdges() {
        val left = LoupePlacement.center(
            touchX = 4f,
            touchY = 300f,
            visibleLeft = 0f,
            visibleTop = 0f,
            visibleRight = 320f,
            visibleBottom = 640f,
            width = width,
            height = height,
            clearance = clearance,
        )
        assertEquals(width / 2f, left.first, 0.01f)

        val right = LoupePlacement.center(
            touchX = 318f,
            touchY = 300f,
            visibleLeft = 0f,
            visibleTop = 0f,
            visibleRight = 320f,
            visibleBottom = 640f,
            width = width,
            height = height,
            clearance = clearance,
        )
        assertEquals(320f - width / 2f, right.first, 0.01f)
    }

    @Test
    fun centersWhenTheVisibleWindowIsNarrowerThanTheMagnifier() {
        val (x, y) = LoupePlacement.center(
            touchX = 5f,
            touchY = 5f,
            visibleLeft = 0f,
            visibleTop = 0f,
            visibleRight = 100f,
            visibleBottom = 60f,
            width = width,
            height = height,
            clearance = clearance,
        )

        assertEquals(50f, x, 0.01f)
        assertEquals(30f, y, 0.01f)
    }

    @Test
    fun staysInsideTheVisibleWindowEverywhereOnASmallPhone() {
        val left = 12f
        val top = 40f
        val right = 332f
        val bottom = 680f
        for (touchX in 0..320 step 10) {
            for (touchY in 0..640 step 20) {
                val (x, y) = LoupePlacement.center(
                    touchX.toFloat(),
                    touchY.toFloat(),
                    left,
                    top,
                    right,
                    bottom,
                    width,
                    height,
                    clearance,
                )
                assertTrue("x=$x for touchX=$touchX", x - width / 2f >= left - 0.01f && x + width / 2f <= right + 0.01f)
                assertTrue("y=$y for touchY=$touchY", y - height / 2f >= top - 0.01f && y + height / 2f <= bottom + 0.01f)
            }
        }
    }
}
