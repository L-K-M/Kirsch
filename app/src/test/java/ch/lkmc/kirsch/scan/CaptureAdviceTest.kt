package ch.lkmc.kirsch.scan

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureAdviceTest {
    @Test
    fun fastSweepThatLostViewsToBlurAdvisesMovingSlower() {
        assertEquals(
            listOf(CaptureAdvice.MOVE_SLOWER),
            CaptureAdvice.of(motionFrames = 120, framesTooFast = 50, endedEarly = false, blurRejections = 2, usedFusion = true),
        )
    }

    @Test
    fun fastSweepThatFellBackAdvisesMovingSlower() {
        assertEquals(
            listOf(CaptureAdvice.MOVE_SLOWER),
            CaptureAdvice.of(motionFrames = 120, framesTooFast = 40, endedEarly = false, blurRejections = 0, usedFusion = false),
        )
    }

    @Test
    fun fastSweepWithoutVisibleHarmStaysQuiet() {
        assertEquals(
            emptyList<CaptureAdvice>(),
            CaptureAdvice.of(motionFrames = 120, framesTooFast = 60, endedEarly = false, blurRejections = 0, usedFusion = true),
        )
    }

    @Test
    fun blurRejectionsWithoutFastMotionAreNotBlamedOnTheUser() {
        assertEquals(
            emptyList<CaptureAdvice>(),
            CaptureAdvice.of(motionFrames = 120, framesTooFast = 10, endedEarly = false, blurRejections = 3, usedFusion = false),
        )
    }

    @Test
    fun missingMotionMeasurementsGiveNoMotionAdvice() {
        assertEquals(
            listOf(CaptureAdvice.FINISH_SWEEP),
            CaptureAdvice.of(motionFrames = 0, framesTooFast = 0, endedEarly = true, blurRejections = 4, usedFusion = false),
        )
    }

    @Test
    fun manifestValuesRoundTrip() {
        CaptureAdvice.entries.forEach { assertEquals(it, CaptureAdvice.fromManifest(it.manifestValue)) }
        assertEquals(null, CaptureAdvice.fromManifest("unknown"))
    }
}
