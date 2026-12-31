package ch.lkmc.kirsch

import kotlin.math.roundToInt

/** Normalised corner movement shared by keyboard and accessibility input. */
internal object CornerAdjustment {
    const val STEP = 0.005

    fun nudge(x: Double, y: Double, dx: Double, dy: Double): Pair<Double, Double> {
        require(listOf(x, y, dx, dy).all { it.isFinite() }) { "Corner movement must be finite" }
        return (x + dx).coerceIn(0.0, 1.0) to (y + dy).coerceIn(0.0, 1.0)
    }

    /**
     * Converts a screen-space movement into the unrotated working-image axes
     * used by stored corners. Positive X is right and positive Y is down.
     */
    fun screenDeltaToImage(screenDx: Double, screenDy: Double, quarterTurns: Int): Pair<Double, Double> {
        require(screenDx.isFinite() && screenDy.isFinite()) { "Corner movement must be finite" }
        return when (quarterTurns.mod(4)) {
            0 -> screenDx to screenDy
            1 -> screenDy to -screenDx
            2 -> -screenDx to -screenDy
            else -> -screenDy to screenDx
        }
    }

    /** Maps a stored corner to its displayed orientation coordinates. */
    fun displayed(x: Double, y: Double, quarterTurns: Int): Pair<Double, Double> {
        require(x.isFinite() && y.isFinite()) { "Corner position must be finite" }
        val across = x.coerceIn(0.0, 1.0)
        val down = y.coerceIn(0.0, 1.0)
        return when (quarterTurns.mod(4)) {
            0 -> across to down
            1 -> (1.0 - down) to across
            2 -> (1.0 - across) to (1.0 - down)
            else -> down to (1.0 - across)
        }
    }

    fun cycle(index: Int, count: Int, forward: Boolean): Int {
        require(count > 0) { "Corner count must be positive" }
        return Math.floorMod(index + if (forward) 1 else -1, count)
    }

    /** One decimal keeps adjacent 0.5% steps distinguishable in announcements. */
    fun percent(value: Double): Double = (value.coerceIn(0.0, 1.0) * 1000).roundToInt() / 10.0
}
