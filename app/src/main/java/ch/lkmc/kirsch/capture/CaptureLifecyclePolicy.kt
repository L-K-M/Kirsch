package ch.lkmc.kirsch.capture

/**
 * Decides whether camera shutdown may preserve an interrupted capture. Frames
 * count as safe only after pairing has handed them to the write path; images
 * still owned by the camera or pairer cannot survive session teardown. A
 * negative final count means the capture has not fixed its deliverable yet.
 */
internal object CaptureLifecyclePolicy {
    fun canPreserveAcquiredFrames(finalFrameCount: Int, deliveredFrameCount: Int): Boolean =
        finalFrameCount > 0 && deliveredFrameCount >= finalFrameCount
}
