package ch.lkmc.kirsch.capture

import kotlin.math.PI
import kotlin.math.hypot

/**
 * Estimates motion blur during a sweep as camera speed times exposure time,
 * and decides when to ask the user to move more slowly.
 *
 * Cameras without manual sensor control keep their auto-exposure shutter,
 * often 25 to 30 ms indoors. Blur then depends only on how fast the phone
 * moves. Registration rejects views that keep less than 0.8 of the
 * reference's detail ([ch.lkmc.kirsch.imaging.MatchedDetail]), which
 * synthetic sweeps put at about 4.5 px of extra blur, so the prompt starts a
 * little earlier, at 4 px. Pixels here are those of the capture output, the
 * grid that registration measures.
 *
 * Phase correlation shifts are noisy from frame to frame, so the speed is
 * smoothed. The prompt clears only below a lower threshold and after a
 * minimum display time of 3 s, so it does not flicker and screen readers,
 * which speak each change, repeat it at most every few seconds.
 */
class SweepMotion(private val settings: Settings = Settings()) {
    data class Settings(
        val blurLimitPixels: Double = 4.0,
        val clearBelowPixels: Double = 3.0,
        /** Weight of the newest speed in the running average. */
        val smoothing: Double = 0.35,
        val minimumPromptNs: Long = 3_000_000_000L,
    ) {
        init {
            require(clearBelowPixels in 0.0..blurLimitPixels)
            require(smoothing > 0.0 && smoothing <= 1.0)
            require(minimumPromptNs >= 0)
        }
    }

    companion object {
        /** Longer sweeps than this tire the arm, so very long shutters still get the prompt. */
        private const val MAXIMUM_SWEEP_NS = 45_000_000_000L

        /** Room for a path that is not a perfect circle, and for the first held view. */
        private const val PATH_MARGIN = 1.5

        /**
         * Time a sweep may take before it ends early: a circle that reaches
         * [reachFraction] of [captureWidth] in every direction, traced at the
         * speed that blurs by [Settings.blurLimitPixels] at [exposureNs], plus
         * [PATH_MARGIN]. Never shorter than [SweepPolicy.Settings]'s default
         * and at most 45 s. A 33 ms shutter at 4000 px gives about 31 s; the
         * 8.33 ms sweep shutter of manual cameras keeps the default.
         */
        fun sweepDurationNs(
            exposureNs: Long?,
            captureWidth: Int,
            reachFraction: Double,
            settings: Settings = Settings(),
        ): Long {
            val defaultNs = SweepPolicy.Settings().maxDurationNs
            if (exposureNs == null || exposureNs <= 0 || captureWidth <= 0 || reachFraction <= 0.0) return defaultNs
            val circlePixels = 2.0 * PI * reachFraction * captureWidth
            val neededNs = circlePixels * exposureNs / settings.blurLimitPixels * PATH_MARGIN
            return neededNs.coerceIn(defaultNs.toDouble(), MAXIMUM_SWEEP_NS.toDouble()).toLong()
        }
    }

    data class Summary(
        val frames: Int,
        val framesTooFast: Int,
        val maximumBlurPixels: Double,
        val blurLimitPixels: Double,
        val lastExposureNs: Long?,
    )

    private var lastTimestampNs = Long.MIN_VALUE
    private var smoothedPixelsPerNs = 0.0
    private var promptSinceNs = 0L
    private var frames = 0
    private var framesTooFast = 0
    private var maximumBlurPixels = 0.0
    private var lastExposureNs: Long? = null

    /** True while the user should be asked to move more slowly. */
    var tooFast = false
        private set

    /**
     * Records one analyzed frame. [shiftX] and [shiftY] are the measured
     * translation from the previous analyzed frame, in capture pixels.
     * [exposureNs] is the frame's exposure time, or null when unknown.
     */
    fun observe(shiftX: Double, shiftY: Double, timestampNs: Long, exposureNs: Long?, validMotion: Boolean): Boolean {
        val previous = lastTimestampNs
        lastTimestampNs = timestampNs
        if (previous == Long.MIN_VALUE || timestampNs <= previous) return tooFast
        if (!validMotion || !shiftX.isFinite() || !shiftY.isFinite()) return tooFast
        val speed = hypot(shiftX, shiftY) / (timestampNs - previous)
        smoothedPixelsPerNs += settings.smoothing * (speed - smoothedPixelsPerNs)
        if (exposureNs == null || exposureNs <= 0) return tooFast
        lastExposureNs = exposureNs
        val blurPixels = smoothedPixelsPerNs * exposureNs
        frames += 1
        maximumBlurPixels = maxOf(maximumBlurPixels, blurPixels)
        if (blurPixels > settings.blurLimitPixels) framesTooFast += 1
        if (!tooFast && blurPixels > settings.blurLimitPixels) {
            tooFast = true
            promptSinceNs = timestampNs
        } else if (tooFast && blurPixels < settings.clearBelowPixels &&
            timestampNs - promptSinceNs >= settings.minimumPromptNs
        ) {
            tooFast = false
        }
        return tooFast
    }

    fun summary() = Summary(frames, framesTooFast, maximumBlurPixels, settings.blurLimitPixels, lastExposureNs)
}
