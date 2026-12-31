package ch.lkmc.kirsch.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureLifecyclePolicyTest {
    @Test
    fun preservesCaptureOnlyWhenEveryRequestedFrameReachedTheWritePath() {
        assertTrue(CaptureLifecyclePolicy.canPreserveAcquiredFrames(finalFrameCount = 5, deliveredFrameCount = 5))
        assertTrue(CaptureLifecyclePolicy.canPreserveAcquiredFrames(finalFrameCount = 4, deliveredFrameCount = 5))
    }

    @Test
    fun rejectsInterruptedCapturesWithFramesStillOutsideTheWritePath() {
        assertFalse(CaptureLifecyclePolicy.canPreserveAcquiredFrames(finalFrameCount = 5, deliveredFrameCount = 4))
    }

    @Test
    fun rejectsSweepCountsThatAreNotFinalYet() {
        assertFalse(CaptureLifecyclePolicy.canPreserveAcquiredFrames(finalFrameCount = -1, deliveredFrameCount = 5))
    }

    @Test
    fun rejectsEmptyTargets() {
        assertFalse(CaptureLifecyclePolicy.canPreserveAcquiredFrames(finalFrameCount = 0, deliveredFrameCount = 0))
    }
}
