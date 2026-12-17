package ch.lkmc.kirsch.capture

import kotlin.math.hypot
import kotlin.math.min

/**
 * Frame selection and completion policy for the freehand glare-removal sweep.
 *
 * The 2026-07-14 GRL-AL10 product sweep audit showed that a fixed-count burst
 * does not enforce the geometry fusion needs, and the first field sweeps
 * showed that a single displacement span does not either: a one-directional
 * wiggle satisfies a span target while leaving most of the print without a
 * genuinely different perspective. Completion therefore requires directional
 * coverage — the kept views must reach a displacement target in all four
 * directions (right, down, left, up) around the sweep's starting point.
 *
 * Design constraint carried over from PLAN.md: progress and completion are
 * functions of camera motion only. Frames are gated on spacing and a
 * relative sharpness (stability) check — never on glare or highlight
 * content. The user guidance is fixed text, apart from a speed prompt driven
 * only by camera motion and exposure time ([SweepMotion]), and no visual
 * target is placed at print corners or any other predetermined image
 * position.
 *
 * All coordinates are in the units of the caller's shift measurements
 * (analysis pixels); [frameWidth] must be in the same units.
 */
class SweepPolicy(
    private val frameWidth: Int,
    private val settings: Settings = Settings(),
) {
    private companion object {
        // Phase-correlation response is normalized matching signal power.
        // Nearly featureless frames otherwise report arbitrary large shifts.
        const val MIN_TRACKING_RESPONSE = 0.1
        const val SETTLED_SHARPNESS_GAIN = 1.5
    }

    data class Settings(
        /**
         * Kept views must displace at least this fraction of the frame width
         * in each of the four directions before the sweep can complete.
         */
        val directionReachFraction: Double = 0.10,
        /** Normal spacing between retained views, as a fraction of frame width. */
        val minKeepSpacingFraction: Double = 0.025,
        /** Fusion needs at least this many views before completion. */
        val minFrames: Int = 5,
        /**
         * Hard cap on persisted frames per sweep. Worst case for coverage is
         * minFrames free keeps that extend nothing plus
         * 4 * ceil(directionReachFraction / minKeepSpacingFraction) = 16
         * extension keeps — 21 total; 22 leaves margin so a compliant sweep
         * can always reach coverage before the cap.
         */
        val maxFrames: Int = 22,
        /** The sweep ends with whatever was gathered after this long. */
        val maxDurationNs: Long = 20_000_000_000L,
        /** Frames sharper than this fraction of the sweep's best pass the stability gate. */
        val minSharpnessRatio: Double = 0.4,
    ) {
        init {
            require(directionReachFraction > 0 && minKeepSpacingFraction > 0)
            require(minFrames in 1..maxFrames)
            require(maxDurationNs > 0)
            require(minSharpnessRatio in 0.0..1.0)
        }
    }

    class Decision(
        val keep: Boolean,
        val complete: Boolean,
        /** Monotonic 0..1, driven by directional coverage and kept-frame count only. */
        val progress: Float,
        /** Monotonic 0..1 per direction, ordered right (+x), down (+y), left (-x), up (-y). */
        val directionProgress: FloatArray,
        val keptCount: Int,
        /**
         * True when the sweep ended (time limit or frame cap) before
         * reaching directional coverage — the ring shows honest progress
         * instead of snapping to 100%, and the capture records a warning.
         */
        val endedEarly: Boolean,
        /** Position of this observation relative to the sweep origin, in analysis pixels. */
        val positionX: Double,
        val positionY: Double,
        /** False when this frame's shift was not trusted, so the position did not move. */
        val validMotion: Boolean = true,
    )

    private val directionTarget = settings.directionReachFraction * frameWidth
    private val minSpacing = settings.minKeepSpacingFraction * frameWidth
    private var bestSharpness = 0.0
    private var firstSharpness = 0.0

    // Reach of kept views along +x, +y, -x, -y relative to the first kept frame.
    private val reach = DoubleArray(4)
    private var positionX = 0.0
    private var positionY = 0.0
    private var lastKeptX = 0.0
    private var lastKeptY = 0.0
    private var keptCount = 0
    private var firstTimestampNs = Long.MIN_VALUE
    private var completed = false
    private var endedEarly = false
    private var bestProgress = 0f

    init {
        require(frameWidth > 0)
    }

    /**
     * Records one observed frame. [shiftX]/[shiftY] are the measured
     * translation relative to the previous observed frame (pass zero for the
     * first frame); [sharpness] is any consistent per-frame focus metric.
     */
    fun observe(
        shiftX: Double,
        shiftY: Double,
        sharpness: Double,
        timestampNs: Long,
        trackingResponse: Double = 1.0,
    ): Decision {
        if (firstTimestampNs == Long.MIN_VALUE) firstTimestampNs = timestampNs
        val validMotion = shiftX.isFinite() && shiftY.isFinite() &&
            trackingResponse.isFinite() && trackingResponse >= MIN_TRACKING_RESPONSE
        val validSharpness = sharpness.isFinite() && sharpness >= 0.0
        if (validMotion) {
            positionX += shiftX
            positionY += shiftY
        }
        val sharpEnough = validSharpness &&
            sharpness >= settings.minSharpnessRatio * bestSharpness
        if (validSharpness) {
            // A moving window forgets a sharp starting view after a handful
            // of blurred frames and starts admitting blur as the new normal.
            bestSharpness = maxOf(bestSharpness, sharpness)
        }

        var keep = false
        if (!completed && keptCount < settings.maxFrames) {
            val spaced = keptCount == 0 ||
                hypot(positionX - lastKeptX, positionY - lastKeptY) >= minSpacing
            // The shutter tap can shake the first view. Spend at most one
            // of the initial keeps on a much sharper view as the phone settles.
            val settled = keptCount == 1 && sharpness > firstSharpness * SETTLED_SHARPNESS_GAIN
            // A stop just beyond a target can be the sharpest view on that
            // leg. Allow the final fraction of a spacing exactly once per
            // direction. Each other extension must earn a full spacing.
            val displacement = doubleArrayOf(positionX, positionY, -positionX, -positionY)
            val extendsCoverage = reach.indices.any { index ->
                reach[index] < directionTarget &&
                    displacement[index] >= minOf(directionTarget, reach[index] + minSpacing)
            }
            val useful = settled || extendsCoverage || (spaced && keptCount < settings.minFrames)
            if (validMotion && validSharpness && useful && (sharpEnough || keptCount == 0)) {
                keep = true
                if (keptCount == 0) firstSharpness = sharpness
                keptCount += 1
                lastKeptX = positionX
                lastKeptY = positionY
                for (index in reach.indices) reach[index] = maxOf(reach[index], displacement[index])
            }
        }

        val directions = FloatArray(4) { index ->
            min(1.0, reach[index] / directionTarget).toFloat()
        }
        val coverage = directions.map(Float::toDouble).average()
        val frameFraction = min(1.0, keptCount.toDouble() / settings.minFrames)
        bestProgress = maxOf(bestProgress, min(coverage, frameFraction).toFloat())

        if (!completed) {
            val covered = directions.all { it >= 1f }
            val enough = keptCount >= settings.minFrames && covered
            val capped = keptCount >= settings.maxFrames
            val expired = keptCount >= 1 &&
                timestampNs - firstTimestampNs >= settings.maxDurationNs
            if (enough || capped || expired) {
                completed = true
                // The frame cap and the time limit are safety exits, not
                // success: the ring must not claim coverage that was never
                // achieved.
                endedEarly = !enough
            }
        }
        return Decision(
            keep = keep,
            complete = completed,
            progress = if (completed && !endedEarly) 1f else bestProgress,
            directionProgress = directions,
            keptCount = keptCount,
            endedEarly = endedEarly,
            positionX = positionX,
            positionY = positionY,
            validMotion = validMotion,
        )
    }
}
