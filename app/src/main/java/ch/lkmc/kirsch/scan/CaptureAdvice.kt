package ch.lkmc.kirsch.scan

/**
 * Advice for the next capture, shown in review only when the capture shows
 * a cause and the result shows an effect. A quick but successful sweep stays
 * quiet.
 */
enum class CaptureAdvice(val manifestValue: String) {
    /** The phone moved too fast for the shutter, and views were lost to blur. */
    MOVE_SLOWER("move_slower"),

    /** The sweep stopped at its time or frame limit before covering every direction. */
    FINISH_SWEEP("finish_sweep");

    companion object {
        /** At least this share of analyzed frames must have been too fast. */
        private const val TOO_FAST_SHARE = 0.25

        fun fromManifest(value: String): CaptureAdvice? = entries.firstOrNull { it.manifestValue == value }

        fun of(
            motionFrames: Int,
            framesTooFast: Int,
            endedEarly: Boolean,
            blurRejections: Int,
            usedFusion: Boolean,
        ): List<CaptureAdvice> = buildList {
            val oftenTooFast = motionFrames > 0 && framesTooFast >= motionFrames * TOO_FAST_SHARE
            if (oftenTooFast && (blurRejections > 0 || !usedFusion)) add(MOVE_SLOWER)
            if (endedEarly) add(FINISH_SWEEP)
        }
    }
}
