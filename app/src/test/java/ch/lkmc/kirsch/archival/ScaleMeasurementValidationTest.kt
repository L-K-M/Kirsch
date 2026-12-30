package ch.lkmc.kirsch.archival

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScaleMeasurementValidationTest {
    @Test
    fun rejectsNonFiniteOrNonPositivePhysicalDimensions() {
        val invalid = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, -1.0)
        for (value in invalid) {
            assertTrue("width $value", runCatching {
                ScaleMeasurement(600, 400, value, 100.0, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
            }.isFailure)
            assertTrue("height $value", runCatching {
                ScaleMeasurement(600, 400, 150.0, value, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
            }.isFailure)
        }
    }

    @Test
    fun rejectsPhysicalDimensionsWhoseSamplingFrequencyOverflows() {
        assertTrue(runCatching {
            ScaleMeasurement(1, 1, 1e-320, 100.0, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
        }.isFailure)
    }

    @Test
    fun acceptsFiniteDimensionsAndDerivesPpi() {
        val measurement = ScaleMeasurement(
            600, 400, 254.0, 169.33333333333334, ScaleAuthority.CONFIRMED_DIMENSIONS, null,
        )
        assertEquals(60.0, measurement.ppiX, 1e-6)
        assertEquals(60.0, measurement.ppiY, 1e-4)
    }
}
