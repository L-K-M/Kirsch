package ch.lkmc.kirsch.scan

/** Travel between stops is expected. Only rejected shots are evidence of blur. */
enum class CaptureAdvice(val manifestValue: String) {
    BLURRED("blurred"),
    FINISH_SWEEP("finish_sweep");

    companion object {
        fun fromManifest(value: String): CaptureAdvice? =
            if (value == "move_slower") BLURRED else entries.firstOrNull { it.manifestValue == value }

        fun of(endedEarly: Boolean, blurRejections: Int, usedFusion: Boolean): List<CaptureAdvice> = buildList {
            if (!usedFusion && blurRejections > 0) add(BLURRED)
            if (endedEarly) add(FINISH_SWEEP)
        }
    }
}
