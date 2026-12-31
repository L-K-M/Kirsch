package ch.lkmc.kirsch.capture

import ch.lkmc.kirsch.capture.SweepPolicy.Guidance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepPolicyTest {
    @Test
    fun nonFiniteMotionAndSharpnessCannotPoisonARecoveredStop() {
        val scan = Scan()
        scan.settle()
        for (bad in listOf(Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)) {
            val rejected = scan.frame(-28.0, bad)
            assertFalse(rejected.validMotion)
            assertEquals(0.0, rejected.positionX, 0.0)
            assertEquals(0.0, rejected.positionY, 0.0)
        }
        scan.frame(-28.0)
        repeat(4) { assertFalse(scan.frame().keep) }
        assertFalse(scan.frame(sharpness = Double.POSITIVE_INFINITY).keep)
        val recovered = scan.settle()
        assertEquals(2, recovered.keptCount)
        assertEquals(Guidance.LEFT, recovered.guidance)
        assertEquals(Guidance.DOWN, scan.frame(28.0).guidance)
    }

    @Test
    fun waitsForThePhoneToSettleBeforeTheFirstShot() {
        val policy = SweepPolicy(256)
        assertFalse(policy.observe(0.0, 0.0, 100.0, 0L).keep)
        repeat(10) {
            assertFalse(policy.observe(2.0, 0.0, 100.0, (it + 1) * 40_000_000L).keep)
        }
    }

    @Test
    fun movingSlowlyDoesNotEndAnUnfinishedScan() {
        val policy = SweepPolicy(256)
        for (i in 0..1500) {
            assertFalse(policy.observe(if (i < 12) 0.0 else 0.01, 0.0, 100.0, i * 40_000_000L).complete)
        }
    }

    private class Scan(turns: Int = 0) {
        private val policy = SweepPolicy(256, turns)
        private var time = 0L

        fun frame(
            x: Double = 0.0,
            y: Double = 0.0,
            sharpness: Double = 100.0,
            response: Double = 1.0,
            interval: Long = 50_000_000L,
        ): SweepPolicy.Decision {
            time += interval
            return policy.observe(x, y, sharpness, time, response)
        }

        fun settle(): SweepPolicy.Decision {
            repeat(5) {
                val waiting = frame()
                assertEquals(Guidance.HOLD, waiting.guidance)
                assertFalse(waiting.keep)
            }
            return frame().also { assertTrue(it.keep) }
        }
    }

    @Test
    fun eachViewNeedsAFreshHoldAndOnlyTheFifthCompletes() {
        val scan = Scan()
        val shifts = listOf(-28.0 to 0.0, 28.0 to -28.0, 28.0 to 28.0, -28.0 to 28.0)
        val center = scan.settle()
        assertEquals(1, center.keptCount)
        assertEquals(Guidance.RIGHT, center.guidance)
        shifts.forEachIndexed { index, (x, y) ->
            repeat(10) { assertFalse(scan.frame().keep) }
            val arrival = scan.frame(x, y)
            assertEquals(Guidance.HOLD, arrival.guidance)
            assertFalse(arrival.keep)
            val shot = scan.settle()
            assertEquals(index + 2, shot.keptCount)
            assertEquals(index == 3, shot.complete)
        }
        val after = scan.frame()
        assertEquals(Guidance.DONE, after.guidance)
        assertFalse(after.keep)
    }

    @Test
    fun sensorRotationAndImageMotionAreReversedForTheUser() {
        val shifts = listOf(-28.0 to 0.0, 0.0 to 28.0, 28.0 to 0.0, 0.0 to -28.0)
        shifts.forEachIndexed { turns, (x, y) ->
            val scan = Scan(turns)
            assertEquals(Guidance.RIGHT, scan.settle().guidance)
            assertEquals(Guidance.HOLD, scan.frame(x, y).guidance)
            assertEquals(Guidance.LEFT, scan.settle().guidance)
            assertEquals(Guidance.DOWN, scan.frame(-x, -y).guidance)
        }
    }

    @Test
    fun overshootingOrWigglingOnOneAxisCannotCompleteTheScan() {
        val scan = Scan()
        scan.settle()
        assertEquals(Guidance.LEFT, scan.frame(-50.0).guidance)
        scan.frame(22.0)
        scan.settle()
        repeat(100) {
            val decision = scan.frame(if (it % 2 == 0) 55.0 else -55.0)
            assertEquals(2, decision.keptCount)
            assertFalse(decision.complete)
        }
    }

    @Test
    fun rejectedTrackingAndGapsInterruptAStopWithoutInventingCoverage() {
        val scan = Scan()
        scan.settle()
        repeat(8) {
            val lost = scan.frame(-100.0, response = 0.0)
            assertFalse(lost.validMotion)
            assertEquals(0.0, lost.positionX, 0.0)
        }
        assertEquals(Guidance.TRACKING_LOST, scan.frame(Double.NaN).guidance)
        scan.frame(-27.0)
        repeat(4) { scan.frame() }
        assertFalse(scan.frame(response = Double.NaN).keep)
        repeat(4) { assertFalse(scan.frame().keep) }
        assertFalse(scan.frame(interval = 3_000_000_000L).keep)
        assertFalse(scan.frame(sharpness = Double.NaN).keep)
        assertEquals(2, scan.settle().keptCount)
    }

    @Test
    fun slightMotionDuringALongExposureDelaysOnlyThatShot() {
        val policy = SweepPolicy(256)
        fun observe(frame: Long, dx: Double) =
            policy.observe(dx, 0.0, 100.0, frame * 50_000_000L, exposureNs = 32_000_000L,
                capturePixelsPerAnalysisPixel = 16.0)
        repeat(5) { assertFalse(observe(it.toLong(), 0.0).keep) }
        // Below the step tolerance, but over five pixels during the exposure.
        assertFalse(observe(5, 0.5).keep)
        assertTrue(observe(6, 0.0).keep)
    }

    @Test
    fun lowFrameRateStillRequiresThreeConsecutiveSamples() {
        val scan = Scan()
        assertFalse(scan.frame().keep)
        assertFalse(scan.frame(interval = 300_000_000L).keep)
        assertTrue(scan.frame(interval = 300_000_000L).keep)
    }

    @Test
    fun sustainedBlurCannotBecomeTheNewSharpnessReference() {
        val scan = Scan()
        scan.settle()
        scan.frame(-27.0)
        scan.frame()
        repeat(20) { assertFalse(scan.frame(sharpness = 1.0).keep) }
        assertTrue(scan.frame().keep)
    }

    @Test
    fun slowDriftIsNotAHoldAndFirstShotResetsTheOrigin() {
        val scan = Scan()
        repeat(30) { assertFalse(scan.frame(0.45).keep) }
        val settled = (1..6).map { scan.frame() }.single { it.keep }
        assertEquals(0.0, settled.positionX, 0.0)
        assertEquals(Guidance.RIGHT, settled.guidance)
    }
}
