package ch.lkmc.kirsch.imaging

import kotlin.math.abs

/** Bounds native image memory while preserving the sweep's measured viewpoints. */
internal object CaptureFrameSelection {
    data class Observation(val x: Double, val y: Double, val sharpness: Double)

    /** Views the sweep measured at least this sharp, relative to its best, are preferred. */
    private const val SHARP_CANDIDATE_RATIO = 0.5

    fun positions(count: Int, maximum: Int, observations: List<Observation>? = null): List<Int> {
        require(count >= 0 && maximum >= 2)
        if (count <= maximum) return (0 until count).toList()
        val observations = measured(count, observations) ?: return evenlySpaced(count, maximum)
        val bestSharpness = observations.maxOf { it.sharpness }
        val candidates = observations.indices.filter { observations[it].sharpness >= bestSharpness * SHARP_CANDIDATE_RATIO }
        val selected = linkedSetOf<Int>()
        val origin = observations[0]
        // Reserve a sharp view for registration and single-frame fallback
        // before the directional extremes spend the remaining memory budget.
        selected += candidates.minWith(compareByDescending<Int> { observations[it].sharpness }
            .thenBy { distance(observations[it], origin) }.thenBy { it })
        val extremes = listOf(
            candidates.maxBy { observations[it].x }, candidates.minBy { observations[it].x },
            candidates.maxBy { observations[it].y }, candidates.minBy { observations[it].y },
        )
        extremes.forEach { if (selected.size < maximum) selected += it }
        while (selected.size < minOf(maximum, candidates.size)) {
            val remaining = candidates.filter { it !in selected }
            selected += remaining.maxWith(compareBy<Int> { candidate ->
                selected.minOf { distance(observations[candidate], observations[it]) }
            }.thenBy { observations[it].sharpness }.thenBy { -it })
        }
        // A single textured patch can inflate the capture score and push
        // every other view below half its value. Use the remaining slots for
        // the next sharpest frames and let registration measure the print.
        if (selected.size < maximum) {
            val remaining = observations.indices.filter { it !in selected }
            selected += remaining.sortedByDescending { observations[it].sharpness }.take(maximum - selected.size)
        }
        return selected.sorted()
    }

    /**
     * Chooses the next captured view to register after earlier views failed,
     * or null once every view has been [tried].
     *
     * The view farthest from every view that already registered ([accepted])
     * adds the most new perspective on moving glare, as in [positions].
     * Views the sweep measured as sharp come first; the rest follow because
     * the decimated sweep score can miss frames that register well at full
     * resolution. Registration still applies its own sharpness and geometry
     * gates to every substitute.
     */
    fun nextSubstitute(
        count: Int,
        tried: Set<Int>,
        accepted: Collection<Int>,
        observations: List<Observation>? = null,
    ): Int? {
        require(count >= 0)
        val remaining = (0 until count).filter { it !in tried }
        if (remaining.isEmpty()) return null
        // Without measured positions, capture order is the only viewpoint proxy.
        val observations = measured(count, observations) ?: return remaining.maxWith(compareBy<Int> { candidate ->
            accepted.minOfOrNull { abs(candidate - it) } ?: 0
        }.thenBy { -it })
        val bestSharpness = observations.maxOf { it.sharpness }
        val pool = remaining.filter { observations[it].sharpness >= bestSharpness * SHARP_CANDIDATE_RATIO }
            .ifEmpty { remaining }
        return pool.maxWith(compareBy<Int> { candidate ->
            accepted.filter { it in observations.indices }
                .minOfOrNull { distance(observations[candidate], observations[it]) } ?: 0.0
        }.thenBy { observations[it].sharpness }.thenBy { -it })
    }

    /** Returns [observations] only when every view has a usable measurement. */
    private fun measured(count: Int, observations: List<Observation>?): List<Observation>? =
        observations?.takeIf { list ->
            list.size == count && list.isNotEmpty() && list.none {
                !it.x.isFinite() || !it.y.isFinite() || !it.sharpness.isFinite() || it.sharpness < 0
            }
        }

    private fun evenlySpaced(count: Int, maximum: Int): List<Int> =
        (0 until maximum).map { index -> index * (count - 1) / (maximum - 1) }.distinct()

    private fun distance(first: Observation, second: Observation): Double {
        val x = first.x - second.x
        val y = first.y - second.y
        return x * x + y * y
    }
}
