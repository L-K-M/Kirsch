package ch.lkmc.kirsch

import org.junit.Assert.assertEquals
import org.junit.Test

class CornerAdjustmentTest {
    private fun assertPair(expected: Pair<Double, Double>, actual: Pair<Double, Double>) {
        assertEquals(expected.first, actual.first, 0.000001)
        assertEquals(expected.second, actual.second, 0.000001)
    }

    @Test
    fun nudgesByTheStepAndClampsAtPhotoEdges() {
        assertPair(
            0.5 + CornerAdjustment.STEP to 0.5 - CornerAdjustment.STEP,
            CornerAdjustment.nudge(0.5, 0.5, CornerAdjustment.STEP, -CornerAdjustment.STEP),
        )
        assertPair(0.0 to 0.0, CornerAdjustment.nudge(0.0, 0.0, -CornerAdjustment.STEP, -CornerAdjustment.STEP))
        assertPair(1.0 to 1.0, CornerAdjustment.nudge(1.0, 1.0, CornerAdjustment.STEP, CornerAdjustment.STEP))
    }

    @Test
    fun mapsScreenDirectionsThroughAllFourRotations() {
        val expectedRight = listOf(
            0 to (1.0 to 0.0),
            1 to (0.0 to -1.0),
            2 to (-1.0 to 0.0),
            3 to (0.0 to 1.0),
        )
        val expectedDown = listOf(
            0 to (0.0 to 1.0),
            1 to (1.0 to 0.0),
            2 to (0.0 to -1.0),
            3 to (-1.0 to 0.0),
        )
        expectedRight.forEach { (turns, expected) ->
            assertPair(expected, CornerAdjustment.screenDeltaToImage(1.0, 0.0, turns))
        }
        expectedDown.forEach { (turns, expected) ->
            assertPair(expected, CornerAdjustment.screenDeltaToImage(0.0, 1.0, turns))
        }
    }

    @Test
    fun roundedMovementClampsInDisplayedAxesForEveryRotation() {
        val rightEdgeImagePoints = listOf(1.0 to 0.5, 0.5 to 0.0, 0.0 to 0.5, 0.5 to 1.0)
        val bottomEdgeImagePoints = listOf(0.5 to 1.0, 1.0 to 0.5, 0.5 to 0.0, 0.0 to 0.5)
        for (turns in 0..3) {
            val (rightX, rightY) = rightEdgeImagePoints[turns]
            val rightImage = CornerAdjustment.screenDeltaToImage(CornerAdjustment.STEP, 0.0, turns)
            assertPair(
                rightX to rightY,
                CornerAdjustment.nudge(rightX, rightY, rightImage.first, rightImage.second),
            )
            val (downX, downY) = bottomEdgeImagePoints[turns]
            val downImage = CornerAdjustment.screenDeltaToImage(0.0, CornerAdjustment.STEP, turns)
            assertPair(
                downX to downY,
                CornerAdjustment.nudge(downX, downY, downImage.first, downImage.second),
            )
            assertPair(1.0 to 0.5, CornerAdjustment.displayed(rightX, rightY, turns))
            assertPair(0.5 to 1.0, CornerAdjustment.displayed(downX, downY, turns))
        }
    }

    @Test
    fun displaysStoredPointsInTheRotatedOrientation() {
        val point = 0.25 to 0.4
        val expected = listOf(
            0 to (0.25 to 0.4),
            1 to (0.6 to 0.25),
            2 to (0.75 to 0.6),
            3 to (0.4 to 0.75),
        )
        expected.forEach { (turns, coordinates) ->
            assertPair(coordinates, CornerAdjustment.displayed(point.first, point.second, turns))
        }
    }

    @Test
    fun cyclesCornersInBothDirections() {
        assertEquals(1, CornerAdjustment.cycle(0, 4, forward = true))
        assertEquals(0, CornerAdjustment.cycle(3, 4, forward = true))
        assertEquals(3, CornerAdjustment.cycle(0, 4, forward = false))
        assertEquals(2, CornerAdjustment.cycle(3, 4, forward = false))
    }

    @Test
    fun percentKeepsHalfPointStepsDistinct() {
        assertEquals(0.0, CornerAdjustment.percent(-0.2), 0.0)
        assertEquals(50.0, CornerAdjustment.percent(0.5), 0.0)
        assertEquals(50.5, CornerAdjustment.percent(0.505), 0.0)
        assertEquals(51.0, CornerAdjustment.percent(0.510), 0.0)
        assertEquals(100.0, CornerAdjustment.percent(1.2), 0.0)
    }
}
