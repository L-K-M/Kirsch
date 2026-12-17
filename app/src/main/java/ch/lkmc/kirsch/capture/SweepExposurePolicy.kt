package ch.lkmc.kirsch.capture

import android.hardware.camera2.CaptureResult
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Keeps the locked brightness while shortening exposure for a moving sweep. */
object SweepExposurePolicy {
    const val TARGET_EXPOSURE_NS = 8_333_333L
    private const val TARGET_EXPOSURE_50HZ_NS = 10_000_000L

    data class Exposure(val timeNs: Long, val sensitivityIso: Int)

    // AE-off bypasses antibanding. Use the standard 50Hz anti-flicker period
    // only when the camera explicitly detects that lighting.
    internal fun motionExposureBudgetNs(sceneFlicker: Int?): Long =
        if (sceneFlicker == CaptureResult.STATISTICS_SCENE_FLICKER_50HZ) TARGET_EXPOSURE_50HZ_NS
        else TARGET_EXPOSURE_NS

    /**
     * Without manual sensor control, auto exposure can lengthen the shutter
     * to one frame at the lower bound of its target range, which
     * TEMPLATE_PREVIEW often lets fall to 14 or 15 fps. The range with the
     * highest lower bound that the session's streams can sustain caps the
     * shutter, at 33 ms for a lower bound of 30 fps, and leaves brightness to
     * the sensitivity. Among ranges with that bound, the highest upper bound
     * keeps the frame rate. [minFrameDurationNs] is the longest minimum frame
     * duration of the session's outputs. Returns null when no range fits.
     */
    fun shutterCappingFpsRange(ranges: List<IntRange>, minFrameDurationNs: Long): IntRange? {
        if (minFrameDurationNs <= 0) return null
        // Durations are rounded to whole nanoseconds: 33_333_333 ns is 30 fps.
        val sustainableFps = 1_000_000_000.0 / minFrameDurationNs + 1e-3
        return ranges.filter { it.first > 0 && it.first <= it.last && it.first <= sustainableFps }
            .maxWithOrNull(compareBy<IntRange>({ it.first }, { it.last }))
    }

    fun select(
        exposureNs: Long,
        sensitivityIso: Int,
        exposureRange: LongRange,
        sensitivityRange: IntRange,
        sceneFlicker: Int? = null,
    ): Exposure {
        require(exposureNs > 0 && sensitivityIso > 0)
        require(exposureRange.first > 0 && exposureRange.first <= exposureRange.last)
        require(sensitivityRange.first > 0 && sensitivityRange.first <= sensitivityRange.last)
        val brightness = exposureNs.toDouble() * sensitivityIso
        val target = minOf(exposureNs, motionExposureBudgetNs(sceneFlicker)).coerceIn(exposureRange)
        // Exhausting ISO should lengthen the shutter, not silently darken the
        // print. The actual result remains authoritative on camera rounding.
        val minimumForBrightness = ceil(brightness / sensitivityRange.last).toLong()
        val timeNs = maxOf(target, minimumForBrightness).coerceIn(exposureRange)
        val iso = (brightness / timeNs).roundToInt().coerceIn(sensitivityRange)
        return Exposure(timeNs, iso)
    }
}
