package ch.lkmc.kirsch

import kotlin.math.roundToInt

/** Normalised corner movement shared by keyboard and accessibility input. */
internal object CornerAdjustment {
    const val STEP = 0.005

    fun nudge(x: Double, y: Double, dx: Double, dy: Double): Pair<Double, Double> {
        require(listOf(x, y, dx, dy).all { it.isFinite() }) { "Corner movement must be finite" }
        return (x + dx).coerceIn(0.0, 1.0) to (y + dy).coerceIn(0.0, 1.0)
    }

    fun cycle(index: Int, count: Int, forward: Boolean): Int {
        require(count > 0) { "Corner count must be positive" }
        return Math.floorMod(index + if (forward) 1 else -1, count)
    }

    fun percent(value: Double): Int = (value.coerceIn(0.0, 1.0) * 100).roundToInt()
}
