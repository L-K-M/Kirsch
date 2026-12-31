package ch.lkmc.kirsch.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepMotionTest {
    private val frameNs = 33_333_333L
    private val exposureNs = 28_000_000L

    /** Feeds [count] frames moving [pixelsPerFrame] capture pixels each, starting at [start]. */
    private fun SweepMotion.move(pixelsPerFrame: Double, count: Int, start: Long, exposure: Long? = exposureNs): Long {
        var timestamp = start
        repeat(count) {
            timestamp += frameNs
            observe(pixelsPerFrame, 0.0, timestamp, exposure, validMotion = true)
        }
        return timestamp
    }

    @Test
    fun lostTrackingOrALongGapDoesNotCarryFastMotionIntoANewHold() {
        for (lostTracking in listOf(true, false)) {
            val motion = SweepMotion()
            motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
            val end = motion.move(20.0, 8, 0)
            val before = motion.summary()
            assertTrue(before.framesTooFast > 0)
            val restart = end + if (lostTracking) frameNs else 2_000_000_000L
            motion.observe(0.0, 0.0, restart, exposureNs, validMotion = !lostTracking)
            motion.move(0.0, 3, restart)
            assertEquals(before.framesTooFast, motion.summary().framesTooFast)
            assertEquals(before.frames + 3, motion.summary().frames)
        }
    }

    @Test
    fun slowSweepWithALongShutterIsNotCounted() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
        // 3 px per 33 ms frame is 2.5 px of blur at 28 ms.
        motion.move(3.0, 30, 0)
        assertEquals(30, motion.summary().frames)
        assertEquals(0, motion.summary().framesTooFast)
    }

    @Test
    fun fastSweepWithALongShutterIsCounted() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
        // 12 px per frame is 10 px of blur at 28 ms. The smoothed speed
        // passes the 4 px limit on the second frame.
        motion.move(12.0, 10, 0)
        assertEquals(9, motion.summary().framesTooFast)
        assertTrue(motion.summary().maximumBlurPixels > 8.0)
    }

    @Test
    fun theSameSpeedWithAShortShutterIsFine() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, 4_000_000L, validMotion = true)
        motion.move(12.0, 10, 0, exposure = 4_000_000L)
        assertEquals(0, motion.summary().framesTooFast)
    }

    @Test
    fun aSingleNoisyShiftIsNotCounted() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
        var timestamp = motion.move(1.0, 10, 0)
        timestamp += frameNs
        motion.observe(9.0, 0.0, timestamp, exposureNs, validMotion = true)
        motion.move(1.0, 3, timestamp)
        assertEquals(0, motion.summary().framesTooFast)
    }

    @Test
    fun unknownExposureOrUntrackedMotionIsNotCounted() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, null, validMotion = true)
        var timestamp = motion.move(20.0, 5, 0, exposure = null)
        repeat(5) {
            timestamp += frameNs
            motion.observe(20.0, 0.0, timestamp, exposureNs, validMotion = false)
        }
        assertEquals(0, motion.summary().framesTooFast)
        assertEquals(0, motion.summary().frames)
    }
}
