package ch.lkmc.kirsch.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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
        // Stopping does not clear it before the 3 s minimum display time.
        timestamp = motion.move(0.0, 60, timestamp)
        assertTrue(motion.tooFast)
        motion.move(0.0, 40, timestamp)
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

    @Test
    fun aLongShutterGetsTheTimeToCoverTheRingWithoutBlur() {
        val shutter = 33_333_333L
        assertEquals(31.4, SweepMotion.sweepDurationNs(shutter, 4000, 0.10) / 1e9, 0.1)
        // Manual cameras sweep at 8.33 ms and keep the default.
        assertEquals(20_000_000_000L, SweepMotion.sweepDurationNs(8_333_333L, 4000, 0.10))
        assertEquals(20_000_000_000L, SweepMotion.sweepDurationNs(null, 4000, 0.10))
        assertEquals(45_000_000_000L, SweepMotion.sweepDurationNs(100_000_000L, 4000, 0.10))
    }

    @Test
    fun aSweepJustSlowEnoughForTheShutterFinishesWithoutThePrompt() {
        val shutter = 33_333_333L
        val compliant = sweepInACircle(SweepMotion.sweepDurationNs(shutter, 4000, 0.10), shutter)
        assertTrue(compliant.decision.complete)
        assertFalse(compliant.decision.endedEarly)
        assertFalse(compliant.prompted)
        assertTrue(compliant.motion.summary().maximumBlurPixels in 3.0..4.0)
        // The earlier fixed 20 s limit ended the same sweep early.
        assertTrue(sweepInACircle(20_000_000_000L, shutter).decision.endedEarly)
    }

    private class CircleSweep(val decision: SweepPolicy.Decision, val motion: SweepMotion, val prompted: Boolean)

    /**
     * Moves out from the first view and around it in a circle just beyond
     * the sweep's reach, 4000 capture pixels wide, at a speed that blurs by
     * 3.5 px at [shutter].
     */
    private fun sweepInACircle(durationNs: Long, shutter: Long): CircleSweep {
        val analysisWidth = 256
        val scale = 4000.0 / analysisWidth
        val policy = SweepPolicy(analysisWidth, SweepPolicy.Settings(maxDurationNs = durationNs))
        val motion = SweepMotion()
        val radius = 0.105 * analysisWidth
        val step = 3.5 / scale * frameNs / shutter
        fun position(distance: Double): Pair<Double, Double> = if (distance < radius) {
            distance to 0.0
        } else {
            val angle = (distance - radius) / radius
            radius * cos(angle) to radius * sin(angle)
        }
        var decision = policy.observe(0.0, 0.0, 100.0, 0L)
        motion.observe(0.0, 0.0, 0L, shutter, validMotion = true)
        var prompted = false
        var distance = 0.0
        var timestamp = 0L
        while (!decision.complete && distance < radius * (1 + 4 * PI)) {
            val (x0, y0) = position(distance)
            distance += step
            val (x1, y1) = position(distance)
            timestamp += frameNs
            decision = policy.observe(x1 - x0, y1 - y0, 100.0, timestamp)
            prompted = motion.observe((x1 - x0) * scale, (y1 - y0) * scale, timestamp, shutter, decision.validMotion) || prompted
        }
        return CircleSweep(decision, motion, prompted)
    }
}
