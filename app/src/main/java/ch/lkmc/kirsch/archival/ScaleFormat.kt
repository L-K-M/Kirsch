package ch.lkmc.kirsch.archival

import java.math.BigDecimal
import java.util.Locale

/** Display formatting for recorded physical print dimensions and sampling frequency. */
object ScaleFormat {
    fun editableMillimetres(value: Double): String = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

    fun millimetres(value: Double): String {
        if (!value.isFinite() || value <= 0) return ""
        val rounded = Math.round(value * 100.0) / 100.0
        return if (rounded == Math.floor(rounded)) rounded.toLong().toString()
        else BigDecimal.valueOf(rounded).stripTrailingZeros().toPlainString()
    }

    fun ppi(ppiX: Double, ppiY: Double): String {
        val x = format(ppiX)
        val y = format(ppiY)
        return if (x == y) x else "$x × $y"
    }

    private fun format(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
}
