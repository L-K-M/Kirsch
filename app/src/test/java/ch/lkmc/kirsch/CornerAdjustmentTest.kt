package ch.lkmc.kirsch

import org.junit.Assert.assertEquals
import org.junit.Test

class CornerAdjustmentTest {
    @Test
    fun nudgesByTheStepAndClampsAtPhotoEdges() {
        val moved = CornerAdjustment.nudge(0.5, 0.5, CornerAdjustment.STEP, -CornerAdjustment.STEP)
        assertEquals(0.5 + CornerAdjustment.STEP, moved.first, 0.000001)
        assertEquals(0.5 - CornerAdjustment.STEP, moved.second, 0.000001)

        val topLeft = CornerAdjustment.nudge(0.0, 0.0, -CornerAdjustment.STEP, -CornerAdjustment.STEP)
        assertEquals(0.0, topLeft.first, 0.0)
        assertEquals(0.0, topLeft.second, 0.0)

        val bottomRight = CornerAdjustment.nudge(1.0, 1.0, CornerAdjustment.STEP, CornerAdjustment.STEP)
        assertEquals(1.0, bottomRight.first, 0.0)
        assertEquals(1.0, bottomRight.second, 0.0)
    }

    @Test
    fun cyclesCornersInBothDirections() {
        assertEquals(1, CornerAdjustment.cycle(0, 4, forward = true))
        assertEquals(0, CornerAdjustment.cycle(3, 4, forward = true))
        assertEquals(3, CornerAdjustment.cycle(0, 4, forward = false))
        assertEquals(2, CornerAdjustment.cycle(3, 4, forward = false))
    }

    @Test
    fun roundsPercentagesWithinZeroToOneHundred() {
        assertEquals(0, CornerAdjustment.percent(-0.2))
        assertEquals(50, CornerAdjustment.percent(0.5))
        assertEquals(100, CornerAdjustment.percent(1.2))
    }
}
