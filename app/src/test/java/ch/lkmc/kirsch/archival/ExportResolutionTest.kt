package ch.lkmc.kirsch.archival

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExportResolutionTest {
    @Test
    fun derivesPpiFromConfirmedDimensionsAndReducesRationals() {
        val resolution = ExportResolution.derive(
            authority = ScaleAuthority.CONFIRMED_DIMENSIONS,
            physicalWidthMm = 254.0,
            physicalHeightMm = 169.33333333333334,
            sourcePixelWidth = 1200,
            sourcePixelHeight = 800,
            manifestRotation = 0,
            sourceRotation = 0,
        )
        requireNotNull(resolution)
        assertEquals(120.0, resolution.ppiX, 1e-6)
        assertEquals(120.0, resolution.ppiY, 1e-4)
        assertEquals("120/1", resolution.xRational)
        assertEquals("120/1", resolution.yRational)
    }

    @Test
    fun keepsFractionalPpiAsAHundredthsRational() {
        val resolution = ExportResolution(302.3, 301.8)
        assertEquals("3023/10", resolution.xRational)
        assertEquals("1509/5", resolution.yRational)
    }

    @Test
    fun swapsPhysicalAxesForAQuarterTurnVersion() {
        val resolution = ExportResolution.derive(
            authority = ScaleAuthority.CONFIRMED_DIMENSIONS,
            physicalWidthMm = 150.0,
            physicalHeightMm = 100.0,
            sourcePixelWidth = 300,
            sourcePixelHeight = 400,
            manifestRotation = 1,
            sourceRotation = 0,
        )
        requireNotNull(resolution)
        // The source is unrotated, so width maps to the manifest's 150 mm
        // physical height (which became width after the current quarter turn).
        assertEquals(300 * 25.4 / 100.0, resolution.ppiX, 1e-6)
        assertEquals(400 * 25.4 / 150.0, resolution.ppiY, 1e-6)
    }

    @Test
    fun omitsResolutionForMissingInvalidOrUntraceableScale() {
        val base = ExportResolution.derive(
            ScaleAuthority.CONFIRMED_DIMENSIONS, 150.0, 100.0, 300, 200, 0, 0,
        )
        requireNotNull(base)
        assertNull(ExportResolution.derive(null, 150.0, 100.0, 300, 200, 0, 0))
        assertNull(ExportResolution.derive(ScaleAuthority.CONFIRMED_DIMENSIONS, Double.NaN, 100.0, 300, 200, 0, 0))
        assertNull(ExportResolution.derive(ScaleAuthority.CONFIRMED_DIMENSIONS, 150.0, Double.POSITIVE_INFINITY, 300, 200, 0, 0))
        assertNull(ExportResolution.derive(ScaleAuthority.CONFIRMED_DIMENSIONS, 0.0, 100.0, 300, 200, 0, 0))
        assertNull(ExportResolution.derive(ScaleAuthority.CONFIRMED_DIMENSIONS, 150.0, -1.0, 300, 200, 0, 0))
        assertNull(ExportResolution.derive(ScaleAuthority.CONFIRMED_DIMENSIONS, 150.0, 100.0, 0, 200, 0, 0))
        assertNull(ExportResolution.derive(ScaleAuthority.CONFIRMED_DIMENSIONS, 150.0, 100.0, 300, 200, 4, 0))
        assertNull(ExportResolution.derive(ScaleAuthority.CONFIRMED_DIMENSIONS, 150.0, 100.0, 300, 200, 0, -1))
    }

    @Test
    fun omitsRationalWhenPpiCannotBeRepresentedOrIsNotFinite() {
        assertNull(ExportResolution(Double.NaN, 300.0).xRational)
        assertNull(ExportResolution(0.0, 300.0).xRational)
        assertNull(ExportResolution(1e12, 300.0).xRational)
        assertEquals("1/2", ExportResolution(0.5, 1.0).xRational)
    }
}
