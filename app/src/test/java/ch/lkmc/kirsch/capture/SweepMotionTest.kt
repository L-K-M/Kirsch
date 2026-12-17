package ch.lkmc.kirsch.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepMotionTest {
    private val frameNs = 33_333_333L
    private val exposureNs = 28_000_000L

    /** Feeds [count] frames moving [pixelsPerFrame] sensor pixels each, starting at [start]. */
    private fun SweepMotion.move(pixelsPerFrame: Double, count: Int, start: Long, exposure: Long? = exposureNs): Long {
        var timestamp = start
        repeat(count) {
            timestamp += frameNs
            observe(pixelsPerFrame, 0.0, timestamp, exposure, validMotion = true)
        }
        return timestamp
    }

    @Test
    fun slowSweepWithALongShutterIsNotPrompted() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
        // 3 px per 33 ms frame is 2.5 px of blur at 28 ms.
        motion.move(3.0, 30, 0)
        assertFalse(motion.tooFast)
        assertEquals(0, motion.summary().framesTooFast)
    }

    @Test
    fun fastSweepWithALongShutterAsksToSlowDown() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
        // 12 px per frame is 10 px of blur at 28 ms.
        motion.move(12.0, 10, 0)
        assertTrue(motion.tooFast)
        assertTrue(motion.summary().maximumBlurPixels > 8.0)
    }

    @Test
    fun theSameSpeedWithAShortShutterIsFine() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, 4_000_000L, validMotion = true)
        motion.move(12.0, 10, 0, exposure = 4_000_000L)
        assertFalse(motion.tooFast)
    }

    @Test
    fun promptClearsOnlyAfterSlowingDownAndAMinimumTime() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
        var timestamp = motion.move(12.0, 8, 0)
        assertTrue(motion.tooFast)
        // Stopping briefly does not clear it before the minimum display time.
        timestamp = motion.move(0.0, 6, timestamp)
        assertTrue(motion.tooFast)
        motion.move(0.0, 30, timestamp)
        assertFalse(motion.tooFast)
    }

    @Test
    fun aSingleNoisyShiftDoesNotPrompt() {
        val motion = SweepMotion()
        motion.observe(0.0, 0.0, 0, exposureNs, validMotion = true)
        var timestamp = motion.move(1.0, 10, 0)
        timestamp += frameNs
        motion.observe(9.0, 0.0, timestamp, exposureNs, validMotion = true)
        motion.move(1.0, 3, timestamp)
        assertFalse(motion.tooFast)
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
        assertFalse(motion.tooFast)
        assertEquals(0, motion.summary().frames)
    }
}
