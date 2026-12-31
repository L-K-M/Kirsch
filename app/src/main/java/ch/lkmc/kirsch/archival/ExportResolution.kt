package ch.lkmc.kirsch.archival

import kotlin.math.roundToLong

/**
 * Resolution tags for an exported image, derived from the scan's recorded
 * physical scale and the selected derivative's own dimensions and orientation.
 * Nothing is returned when the scale is absent, invalid or not traceable.
 */
data class ExportResolution(val ppiX: Double, val ppiY: Double) {
    val xRational: String? get() = rational(ppiX)
    val yRational: String? get() = rational(ppiY)

    companion object {
        private const val MILLIMETRES_PER_INCH = 25.4
        private const val RATIONAL_DENOMINATOR = 100L

        fun derive(
            authority: ScaleAuthority?,
            physicalWidthMm: Double,
            physicalHeightMm: Double,
            sourcePixelWidth: Int,
            sourcePixelHeight: Int,
            manifestRotation: Int,
            sourceRotation: Int,
        ): ExportResolution? {
            if (authority == null) return null
            if (!physicalWidthMm.isFinite() || physicalWidthMm <= 0.0) return null
            if (!physicalHeightMm.isFinite() || physicalHeightMm <= 0.0) return null
            if (sourcePixelWidth <= 0 || sourcePixelHeight <= 0) return null
            if (manifestRotation !in 0..3 || sourceRotation !in 0..3) return null
            // A quarter turn swaps the print's physical axes, matching the
            // manifest bookkeeping when an older version is selected.
            val swapAxes = (manifestRotation % 2) != (sourceRotation % 2)
            val widthMm = if (swapAxes) physicalHeightMm else physicalWidthMm
            val heightMm = if (swapAxes) physicalWidthMm else physicalHeightMm
            val ppiX = sourcePixelWidth * MILLIMETRES_PER_INCH / widthMm
            val ppiY = sourcePixelHeight * MILLIMETRES_PER_INCH / heightMm
            if (!ppiX.isFinite() || ppiX <= 0.0 || !ppiY.isFinite() || ppiY <= 0.0) return null
            return ExportResolution(ppiX, ppiY)
        }

        private fun rational(ppi: Double): String? {
            if (!ppi.isFinite() || ppi <= 0.0) return null
            val numerator = (ppi * RATIONAL_DENOMINATOR).roundToLong()
            if (numerator <= 0 || numerator > Int.MAX_VALUE.toLong()) return null
            val divisor = gcd(numerator, RATIONAL_DENOMINATOR)
            return "${numerator / divisor}/${RATIONAL_DENOMINATOR / divisor}"
        }

        private fun gcd(first: Long, second: Long): Long {
            var a = first
            var b = second
            while (b != 0L) {
                val remainder = a % b
                a = b
                b = remainder
            }
            return a
        }
    }
}
