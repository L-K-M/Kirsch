package ch.lkmc.kirsch.capture

enum class CaptureProfile(
    val preferredMode: CaptureMode,
    val frameCount: Int,
    val frameIntervalNs: Long,
    val manifestValue: String,
    val displayName: String,
    val sweep: Boolean = false,
) {
    /** Guided center and four displaced views at native camera cadence. */
    SWEEP(
        CaptureMode.YUV,
        frameCount = SweepPolicy.SHOT_COUNT,
        frameIntervalNs = 0L,
        manifestValue = "product-sweep",
        displayName = "Guided glare removal",
        sweep = true,
    ),
    QUALITY_YUV(
        CaptureMode.YUV,
        frameCount = 9,
        frameIntervalNs = 125_000_000L,
        manifestValue = "quality-yuv-sweep",
        displayName = "Fixed 9-frame burst",
    ),
    QUALITY_RAW(
        CaptureMode.RAW,
        frameCount = 9,
        frameIntervalNs = 125_000_000L,
        manifestValue = "quality-raw-sweep",
        displayName = "RAW acquisition only",
    ),
    QUICK_SINGLE(
        CaptureMode.YUV,
        frameCount = 1,
        frameIntervalNs = 0L,
        manifestValue = "quick-single",
        displayName = "Quick single frame",
    ),
}
