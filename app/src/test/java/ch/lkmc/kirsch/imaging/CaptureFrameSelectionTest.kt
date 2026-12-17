package ch.lkmc.kirsch.imaging

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureFrameSelectionTest {
    @Test
    fun aSinglePatchScoreOutlierCannotPreventFullResolutionRegistration() {
        val observations = listOf(250.0, 100.0, 95.0, 90.0, 85.0, 15.0).mapIndexed { index, score ->
            CaptureFrameSelection.Observation(index * 10.0, 0.0, score)
        }
        assertEquals(listOf(0, 1, 2, 3, 4), CaptureFrameSelection.positions(6, 5, observations))
    }

    @Test
    fun retainsSharpestViewWithinDirectionalCoverageBudget() {
        val observations = listOf(
            CaptureFrameSelection.Observation(0.0, 0.0, 25.0),
            CaptureFrameSelection.Observation(-3.0, 5.0, 36.0),
            CaptureFrameSelection.Observation(100.0, 0.0, 20.0),
            CaptureFrameSelection.Observation(-100.0, 0.0, 20.0),
            CaptureFrameSelection.Observation(0.0, 100.0, 20.0),
            CaptureFrameSelection.Observation(0.0, -100.0, 20.0),
        )

        assertEquals(listOf(1, 2, 3, 4, 5), CaptureFrameSelection.positions(6, 5, observations))
    }

    @Test
    fun equallySharpViewsKeepTheOriginAndAllFourDirectionalExtremes() {
        val positions = listOf(
            0.0 to 0.0, 100.0 to 0.0, 80.0 to 0.0,
            0.0 to 100.0, 0.0 to 80.0, -100.0 to 0.0,
            -80.0 to 0.0, 0.0 to -100.0, 0.0 to -80.0,
        ).map { (x, y) -> CaptureFrameSelection.Observation(x, y, 100.0) }
        assertEquals(listOf(0, 1, 3, 5, 7), CaptureFrameSelection.positions(9, 5, positions))
    }

    @Test
    fun fillsDuplicateExtremesWithTheMostDistantRemainingView() {
        val positions = listOf(0.0, 100.0, 50.0, 20.0, -100.0, -50.0, -20.0)
            .map { CaptureFrameSelection.Observation(it, 0.0, 100.0) }
        assertEquals(listOf(0, 1, 2, 4, 5), CaptureFrameSelection.positions(7, 5, positions))
    }

    @Test
    fun malformedOrMissingMeasurementsUseTheLegacySpacing() {
        assertEquals(listOf(0, 2, 4, 6, 8), CaptureFrameSelection.positions(9, 5))
        val malformed = List(9) { CaptureFrameSelection.Observation(Double.NaN, 0.0, 100.0) }
        assertEquals(listOf(0, 2, 4, 6, 8), CaptureFrameSelection.positions(9, 5, malformed))
    }

    @Test
    fun substitutesAddTheViewFarthestFromRegisteredViewsAmongSharpOnes() {
        val observations = listOf(
            CaptureFrameSelection.Observation(0.0, 0.0, 100.0),
            CaptureFrameSelection.Observation(10.0, 0.0, 100.0),
            CaptureFrameSelection.Observation(-60.0, 0.0, 100.0),
            CaptureFrameSelection.Observation(90.0, 0.0, 20.0),
            CaptureFrameSelection.Observation(40.0, 0.0, 100.0),
        )
        // View 3 is farthest but the sweep measured it as blurred; view 2 is
        // the farthest sharp view from the registered views 0 and 1.
        assertEquals(2, CaptureFrameSelection.nextSubstitute(5, setOf(0, 1), listOf(0, 1), observations))
        // A rejected view does not count as coverage: view 4 was tried but
        // never registered, so view 2 is still the most distant choice.
        assertEquals(2, CaptureFrameSelection.nextSubstitute(5, setOf(0, 1, 4), listOf(0, 1), observations))
        assertEquals(4, CaptureFrameSelection.nextSubstitute(5, setOf(0, 1, 2), listOf(0, 1, 2), observations))
    }

    @Test
    fun substitutesFallBackToViewsTheSweepScoredAsSoft() {
        val observations = listOf(
            CaptureFrameSelection.Observation(0.0, 0.0, 100.0),
            CaptureFrameSelection.Observation(30.0, 0.0, 20.0),
            CaptureFrameSelection.Observation(-50.0, 0.0, 10.0),
        )
        assertEquals(2, CaptureFrameSelection.nextSubstitute(3, setOf(0), listOf(0), observations))
        assertEquals(1, CaptureFrameSelection.nextSubstitute(3, setOf(0, 2), listOf(0), observations))
        assertEquals(null, CaptureFrameSelection.nextSubstitute(3, setOf(0, 1, 2), listOf(0), observations))
    }

    @Test
    fun substitutesWithoutMeasurementsSpreadAcrossCaptureOrder() {
        assertEquals(7, CaptureFrameSelection.nextSubstitute(9, setOf(0, 2, 4, 6, 8), listOf(0, 4)))
        assertEquals(1, CaptureFrameSelection.nextSubstitute(9, setOf(0, 2, 4, 6, 7, 8), listOf(0, 4, 7)))
        val malformed = List(9) { CaptureFrameSelection.Observation(0.0, Double.NaN, 100.0) }
        assertEquals(7, CaptureFrameSelection.nextSubstitute(9, setOf(0, 2, 4, 6, 8), listOf(0, 4), malformed))
    }

    @Test
    fun shorterStacksKeepEveryView() {
        assertEquals(listOf(0, 1, 2), CaptureFrameSelection.positions(3, 5))
    }
}
