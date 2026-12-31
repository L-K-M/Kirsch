package ch.lkmc.kirsch.archival

import org.junit.Assert.assertEquals
import org.junit.Test

class ScaleFormatTest {
    @Test
    fun trimsWholeMillimetresAndTrailingFractionsForEditing() {
        assertEquals("100", ScaleFormat.millimetres(100.0))
        assertEquals("101.6", ScaleFormat.millimetres(101.6))
        assertEquals("169.33", ScaleFormat.millimetres(169.33333333333334))
        assertEquals("", ScaleFormat.millimetres(Double.NaN))
        assertEquals("", ScaleFormat.millimetres(0.0))
    }

    @Test
    fun showsOnePpiWhenAxesAgreeAndBothWhenTheyDiffer() {
        assertEquals("60.0", ScaleFormat.ppi(60.0, 60.0))
        assertEquals("60.0 × 59.9", ScaleFormat.ppi(60.0, 59.9))
        assertEquals("302.3 × 301.8", ScaleFormat.ppi(302.3, 301.8))
    }
}
