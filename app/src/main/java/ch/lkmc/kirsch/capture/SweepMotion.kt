package ch.lkmc.kirsch.capture

import kotlin.math.hypot

/**
 * Estimates motion blur during a sweep as camera speed times exposure time,
 * and counts the frames that move fast enough to blur views, for capture
 * diagnostics. Travel between stops is expected and is not a shot.
 *
 * Cameras without manual sensor control keep their auto-exposure shutter,
 * often 25 to 30 ms indoors. Blur then depends only on how fast the phone
 * moves. Registration rejects views that keep less than 0.8 of the
 * reference's detail ([ch.lkmc.kirsch.imaging.MatchedDetail]), which
 * synthetic sweeps put at about 4.5 px of extra blur, so frames count as too
 * fast a little earlier, at 4 px. Pixels here are those of the capture
 * output, the grid that registration measures.
 *
 * Phase correlation shifts are noisy from frame to frame, so the speed is
 * smoothed.
 */
class SweepMotion(private val settings: Settings = Settings()) {
    companion object {
        const val BLUR_LIMIT_PIXELS = 4.0
    }

    data class Settings(
        val blurLimitPixels: Double = BLUR_LIMIT_PIXELS,
        /** Weight of the newest speed in the running average. */
        val smoothing: Double = 0.35,
    ) {
        init {
            require(blurLimitPixels > 0.0)
            require(smoothing > 0.0 && smoothing <= 1.0)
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
    private var frames = 0
    private var framesTooFast = 0
    private var maximumBlurPixels = 0.0
    private var lastExposureNs: Long? = null

    /**
     * Records one analyzed frame. [shiftX] and [shiftY] are the measured
     * translation from the previous analyzed frame, in capture pixels.
     * [exposureNs] is the frame's exposure time, or null when unknown.
     */
    fun observe(shiftX: Double, shiftY: Double, timestampNs: Long, exposureNs: Long?, validMotion: Boolean) {
        val previous = lastTimestampNs
        lastTimestampNs = timestampNs
        // Tracking loss breaks the speed estimate. Travel before the gap
        // must not make a stationary hold look blurred after reacquisition.
        if (previous == Long.MIN_VALUE || timestampNs - previous !in 1..SweepPolicy.MAX_SAMPLE_GAP_NS ||
            !validMotion || !shiftX.isFinite() || !shiftY.isFinite()
        ) {
            smoothedPixelsPerNs = 0.0
            return
        }
        val speed = hypot(shiftX, shiftY) / (timestampNs - previous)
        smoothedPixelsPerNs += settings.smoothing * (speed - smoothedPixelsPerNs)
        if (exposureNs == null || exposureNs <= 0) return
        lastExposureNs = exposureNs
        val blurPixels = smoothedPixelsPerNs * exposureNs
        frames += 1
        maximumBlurPixels = maxOf(maximumBlurPixels, blurPixels)
        if (blurPixels > settings.blurLimitPixels) framesTooFast += 1
    }

    fun summary() = Summary(frames, framesTooFast, maximumBlurPixels, settings.blurLimitPixels, lastExposureNs)
}
