package ch.lkmc.kirsch

/**
 * Places the corner-editor magnifier in view coordinates so it stays inside
 * the visible window and clear of the finger when there is room.
 *
 * The source point sampled by the magnifier is the corner handle; the
 * magnifier's own rectangle is positioned relative to the touch. On compact
 * views neither side may have full clearance, so the result is clamped to the
 * visible bounds rather than pushed over the window edge.
 */
internal object LoupePlacement {
    fun center(
        touchX: Float,
        touchY: Float,
        visibleLeft: Float,
        visibleTop: Float,
        visibleRight: Float,
        visibleBottom: Float,
        width: Float,
        height: Float,
        clearance: Float,
    ): Pair<Float, Float> {
        require(width > 0f && height > 0f) { "Magnifier size must be positive" }
        val left = minOf(visibleLeft, visibleRight)
        val right = maxOf(visibleLeft, visibleRight)
        val top = minOf(visibleTop, visibleBottom)
        val bottom = maxOf(visibleTop, visibleBottom)

        val minCenterX = left + width / 2f
        val maxCenterX = right - width / 2f
        val centerX = if (minCenterX <= maxCenterX) {
            touchX.coerceIn(minCenterX, maxCenterX)
        } else {
            (left + right) / 2f
        }

        val minCenterY = top + height / 2f
        val maxCenterY = bottom - height / 2f
        val centerY = if (minCenterY > maxCenterY) {
            (top + bottom) / 2f
        } else {
            val above = touchY - clearance - height / 2f
            val below = touchY + clearance + height / 2f
            val aboveFits = above >= minCenterY
            val belowFits = below <= maxCenterY
            val preferred = when {
                aboveFits -> above
                belowFits -> below
                touchY - top >= bottom - touchY -> above
                else -> below
            }
            preferred.coerceIn(minCenterY, maxCenterY)
        }
        return centerX to centerY
    }
}
