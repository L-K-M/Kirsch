package ch.lkmc.kirsch.scan

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureAdviceTest {
    @Test
    fun onlyActualBlurRejectionsWithFailedFusionGetAdvice() {
        assertEquals(emptyList<CaptureAdvice>(), CaptureAdvice.of(endedEarly = false, blurRejections = 0, usedFusion = false))
        assertEquals(emptyList<CaptureAdvice>(), CaptureAdvice.of(endedEarly = false, blurRejections = 2, usedFusion = true))
        assertEquals(
            listOf(CaptureAdvice.BLURRED),
            CaptureAdvice.of(endedEarly = false, blurRejections = 2, usedFusion = false),
        )
    }

    @Test
    fun anEarlyFinishAloneDoesNotImplyBlur() {
        assertEquals(
            listOf(CaptureAdvice.FINISH_SWEEP),
            CaptureAdvice.of(endedEarly = true, blurRejections = 0, usedFusion = false),
        )
    }

    @Test
    fun manifestValuesRoundTrip() {
        CaptureAdvice.entries.forEach { assertEquals(it, CaptureAdvice.fromManifest(it.manifestValue)) }
        assertEquals(CaptureAdvice.BLURRED, CaptureAdvice.fromManifest("move_slower"))
        assertEquals(null, CaptureAdvice.fromManifest("unknown"))
    }
}
