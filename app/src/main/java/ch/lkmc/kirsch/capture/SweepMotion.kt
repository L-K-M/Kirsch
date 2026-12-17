package ch.lkmc.kirsch.capture

import kotlin.math.hypot

/**
 * Estimates motion blur during a sweep as camera speed times exposure time,
 * and decides when to ask the user to move more slowly.
 *
 * Cameras without manual sensor control keep their auto-exposure shutter,
 * often 25 to 30 ms indoors. Blur then depends only on how fast the phone
 * moves. Processing rejects views with more than about 4.5 px of extra blur,
 * so the prompt starts a little earlier, at 4 px.
 *
 * Phase correlation shifts are noisy from frame to frame, so the speed is
 * smoothed. The prompt clears only below a lower threshold and after a
 * minimum display time, so it does not flicker.
 */
class SweepMotion(private val settings: Settings = Settings()) {
    data class Settings(
        val blurLimitPixels: Double = 4.0,
        val clearBelowPixels: Double = 3.0,
        /** Weight of the newest speed in the running average. */
        val smoothing: Double = 0.35,
        val minimumPromptNs: Long = 1_000_000_000L,
    ) {
        init {
            require(clearBelowPixels in 0.0..blurLimitPixels)
            require(smoothing > 0.0 && smoothing <= 1.0)
            require(minimumPromptNs >= 0)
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
     * translation from the previous analyzed frame, in sensor pixels.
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
