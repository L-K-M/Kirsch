package ch.lkmc.kirsch.capture

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Keep one settled view at the origin and one on each side of it. Travel can
 * take as long as necessary. Positions stored with the views are sensor-native,
 * while instructions and the ring are in the user's display coordinates.
 */
class SweepPolicy(private val frameWidth: Int, private val outputQuarterTurns: Int? = null) {
    companion object {
        const val SHOT_COUNT = 5
        private const val MIN_TRACKING_RESPONSE = 0.1
        private const val HOLD_NS = 250_000_000L
        internal const val MAX_SAMPLE_GAP_NS = 500_000_000L
        private const val MIN_SHARPNESS_RATIO = 0.4
    }

    enum class Guidance { RIGHT, DOWN, LEFT, UP, HOLD, TRACKING_LOST, DONE }

    class Decision(
        val keep: Boolean,
        val keptCount: Int,
        val guidance: Guidance,
        val positionX: Double,
        val positionY: Double,
        val validMotion: Boolean,
    ) {
        val complete get() = keptCount == SHOT_COUNT
    }

    // Allow hand tremor, but reject a slow pan that crosses the entire
    // tolerance during the hold, even when every individual shift is small.
    private val maxStep = frameWidth * 0.0025
    private val maxDrift = frameWidth * 0.006
    private val reach = frameWidth * 0.10
    private var positionX = 0.0
    private var positionY = 0.0
    private var holdingSince: Long? = null
    private var previousTime: Long? = null
    private var holdSamples = 0
    private var holdX = 0.0
    private var holdY = 0.0
    private var bestSharpness = 0.0
    private var lostSince: Long? = null
    var keptCount = 0
        private set

    init {
        require(frameWidth > 0)
    }

    fun observe(
        shiftX: Double,
        shiftY: Double,
        sharpness: Double,
        timestampNs: Long,
        trackingResponse: Double = 1.0,
        exposureNs: Long? = null,
        capturePixelsPerAnalysisPixel: Double = 1.0,
    ): Decision {
        fun decision(guidance: Guidance, keep: Boolean = false, tracked: Boolean = true) =
            Decision(keep, keptCount, guidance, positionX, positionY, tracked)

        if (keptCount == SHOT_COUNT) return decision(Guidance.DONE)
        val previous = previousTime
        previousTime = timestampNs
        if (!shiftX.isFinite() || !shiftY.isFinite() ||
            !trackingResponse.isFinite() || trackingResponse < MIN_TRACKING_RESPONSE
        ) {
            holdingSince = null
            val lost = lostSince ?: timestampNs.also { lostSince = it }
            // Avoid flashing a warning on an isolated missed correlation.
            return decision(if (timestampNs - lost >= HOLD_NS) Guidance.TRACKING_LOST else guidance(), tracked = false)
        }
        lostSince = null
        positionX += shiftX
        positionY += shiftY
        val prompt = guidance()
        if (prompt != Guidance.HOLD || !sharpness.isFinite() || sharpness <= 0.0 ||
            hypot(shiftX, shiftY) > maxStep
        ) {
            holdingSince = null
            return decision(prompt)
        }

        val since = holdingSince
        if (since == null || previous == null || timestampNs - previous !in 1..MAX_SAMPLE_GAP_NS ||
            hypot(positionX - holdX, positionY - holdY) > maxDrift
        ) {
            holdingSince = timestampNs
            holdSamples = 1
            holdX = positionX
            holdY = positionY
            bestSharpness = sharpness
            return decision(Guidance.HOLD)
        }
        // The sampled patches see different parts of the print at each stop.
        // Compare only against other frames from this hold.
        bestSharpness = maxOf(bestSharpness, sharpness)
        holdSamples++
        // Use the current interval for the shot. A smoothed speed would
        // still include the intentional movement that led up to this stop.
        val estimatedBlur = hypot(shiftX, shiftY) * capturePixelsPerAnalysisPixel *
            (exposureNs ?: 0L) / (timestampNs - previous)
        if (timestampNs - since < HOLD_NS || holdSamples < 3 ||
            sharpness < bestSharpness * MIN_SHARPNESS_RATIO || estimatedBlur > SweepMotion.BLUR_LIMIT_PIXELS
        ) {
            return decision(Guidance.HOLD)
        }

        if (keptCount == 0) {
            positionX = 0.0
            positionY = 0.0
        }
        keptCount++
        holdingSince = null
        return decision(guidance(), keep = true)
    }

    private fun guidance(): Guidance {
        if (keptCount == 0) return Guidance.HOLD
        if (keptCount == SHOT_COUNT) return Guidance.DONE
        val target = keptCount - 1
        // Turn image displacement into phone displacement and work in the
        // target's axes. Return across the center before moving to the next
        // side so a diagonal stop cannot stand in for two views.
        val sensor = (target + 2 - (outputQuarterTurns ?: 0)).mod(4)
        val offsets = doubleArrayOf(positionX, positionY, -positionX, -positionY)
        val forward = offsets[sensor]
        val sideways = offsets[(sensor + 1) % 4]
        val margin = if (holdingSince == null) 0.0 else maxDrift
        val direction = when {
            abs(sideways) > reach * 0.5 + margin -> target + if (sideways > 0) 3 else 1
            forward < reach - margin -> target
            forward > reach * 1.6 + margin -> target + 2
            else -> return Guidance.HOLD
        }
        return Guidance.entries[direction % 4]
    }
}
