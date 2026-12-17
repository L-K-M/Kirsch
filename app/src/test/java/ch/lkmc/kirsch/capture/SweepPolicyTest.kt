package ch.lkmc.kirsch.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepPolicyTest {
    @Test
    fun retainsOneMuchSharperViewWhenThePhoneSettlesAfterTheShutterTap() {
        val policy = policy()
        policy.observe(0.0, 0.0, 20.0, 0L)
        assertFalse(policy.observe(0.1, 0.0, 21.0, 1L).keep)
        val settled = policy.observe(0.0, 0.0, 80.0, 2L)
        assertTrue(settled.keep)
        assertEquals(2, settled.keptCount)
        assertFalse(policy.observe(0.0, 0.0, 160.0, 3L).keep)
        assertFalse(settled.complete)
    }

    @Test
    fun keepsTheSharpFrameThatActuallyCrossesTheLastTarget() {
        val policy = policy()
        val almost = sweep(policy, listOf(27.0 to 0.0, -54.0 to 0.0, 27.0 to 27.0, 0.0 to -52.0))
        assertFalse(almost.complete)
        assertFalse(policy.observe(0.0, -1.0, 1.0, 200_000_000L).keep)
        val sharp = policy.observe(0.0, 0.0, 100.0, 240_000_000L)
        assertTrue(sharp.keep)
        assertTrue(sharp.complete)
        assertFalse(sharp.endedEarly)
    }

    @Test
    fun unreliableTrackingCannotInventDirectionalCoverage() {
        val policy = policy()
        policy.observe(0.0, 0.0, 100.0, 0L)
        val lost = policy.observe(100.0, 100.0, 100.0, 1L, trackingResponse = 0.0)
        assertFalse(lost.keep)
        assertEquals(0f, lost.progress)
        assertEquals(0.0, lost.positionX, 0.0)
        assertEquals(0.0, lost.positionY, 0.0)
        assertFalse(policy.observe(100.0, 100.0, 100.0, 2L, trackingResponse = Double.NaN).keep)
        val recovered = policy.observe(8.0, 0.0, 100.0, 2L, trackingResponse = 0.8)
        assertTrue(recovered.keep)
    }

    @Test
    fun sustainedBlurCannotBecomeTheNewSharpnessReference() {
        val policy = policy()
        policy.observe(0.0, 0.0, 100.0, 0L)
        repeat(20) { index ->
            val blurry = policy.observe(8.0, 0.0, 1.0, (index + 1) * 40_000_000L)
            assertFalse("blurry frame ${index + 1} was kept", blurry.keep)
        }
        val sharpAgain = policy.observe(0.0, 8.0, 100.0, 900_000_000L)
        assertTrue(sharpAgain.keep)
    }

    @Test
    fun invalidMotionCannotPoisonLaterCoverage() {
        val policy = policy()
        policy.observe(0.0, 0.0, 100.0, 0L)
        val invalid = policy.observe(Double.NaN, Double.POSITIVE_INFINITY, 100.0, 1L)
        assertFalse(invalid.keep)
        assertEquals(0f, invalid.progress)
        val valid = policy.observe(8.0, 0.0, 100.0, 2L)
        assertTrue(valid.keep)
        assertTrue(valid.progress > 0f)
    }

    @Test
    fun invalidSharpnessCannotPoisonTheStabilityReference() {
        val policy = policy()
        policy.observe(0.0, 0.0, 100.0, 0L)
        assertFalse(policy.observe(8.0, 0.0, Double.NaN, 1L).keep)
        assertTrue(policy.observe(8.0, 0.0, 100.0, 2L).keep)
    }

    private fun policy(
        minFrames: Int = 5,
        maxFrames: Int = 22,
        maxDurationNs: Long = 20_000_000_000L,
    ) = SweepPolicy(
        frameWidth = 256,
        settings = SweepPolicy.Settings(
            directionReachFraction = 0.10,
            minKeepSpacingFraction = 0.025,
            minFrames = minFrames,
            maxFrames = maxFrames,
            maxDurationNs = maxDurationNs,
        ),
    )

    /** Drives the policy along per-frame shifts; returns the last decision. */
    private fun sweep(policy: SweepPolicy, moves: List<Pair<Double, Double>>): SweepPolicy.Decision {
        var decision = policy.observe(0.0, 0.0, 100.0, 0L)
        moves.forEachIndexed { index, (dx, dy) ->
            decision = policy.observe(dx, dy, 100.0, (index + 1) * 40_000_000L)
        }
        return decision
    }

    /** n frames of (dx, dy) each. */
    private fun leg(n: Int, dx: Double, dy: Double) = List(n) { dx to dy }

    @Test
    fun stationaryCameraMakesNoProgressAndDoesNotComplete() {
        val decision = sweep(policy(), leg(30, 0.1, -0.1))
        assertFalse(decision.complete)
        assertEquals(1, decision.keptCount)
        assertTrue(decision.progress < 0.25f)
    }

    @Test
    fun oneDirectionalWiggleDoesNotComplete() {
        // Field finding: a wide horizontal-only sweep must not finish the
        // ring — it leaves the vertical directions without changed views.
        val decision = sweep(
            policy(),
            leg(30, 3.0, 0.0) + leg(60, -3.0, 0.0) + leg(30, 3.0, 0.0),
        )
        assertFalse(decision.complete)
        val directions = decision.directionProgress
        assertEquals(1f, directions[0])
        assertEquals(1f, directions[2])
        assertTrue(directions[1] < 1f && directions[3] < 1f)
    }

    @Test
    fun fourDirectionCoverageCompletes() {
        // Right, back through center to left, down, back up: a loose cross.
        val decision = sweep(
            policy(),
            leg(10, 3.0, 0.0) + leg(20, -3.0, 0.0) + leg(10, 3.0, 0.0) +
                leg(10, 0.0, 3.0) + leg(20, 0.0, -3.0),
        )
        assertTrue(decision.complete)
        assertFalse(decision.endedEarly)
        assertEquals(1f, decision.progress)
        assertTrue("kept ${decision.keptCount}", decision.keptCount >= 5)
        assertTrue("kept ${decision.keptCount}", decision.keptCount <= 22)
    }

    @Test
    fun redundantFramesInsideCoveredTerritoryAreNotKept() {
        // minFrames low enough that the redundancy gate, not the
        // minimum-frame grant, decides the outcome.
        val policy = policy(minFrames = 2)
        sweep(policy, leg(10, 3.0, 0.0))
        // Step back into covered ground: spacing passes (9 > 6.4) but no
        // direction is extended, so the frame must not be kept.
        val back = policy.observe(-12.0, 0.0, 100.0, 999_000_000L)
        assertFalse(back.keep)
    }

    @Test
    fun subSpacingCreepCannotBurnTheFrameBudget() {
        val policy = policy(minFrames = 2)
        sweep(policy, leg(4, 7.0, 0.0))
        // A sideways move passes spacing and extends +y meaningfully: kept.
        val sideways = policy.observe(0.5, 7.0, 100.0, 500_000_000L)
        assertTrue(sideways.keep)
        // Moving back: spacing passes again via the wiggle, but +x has crept
        // only half a pixel and +y returns to covered ground. Nothing
        // extends by at least the spacing, so the frame must not be kept —
        // otherwise wiggling would burn the budget without real coverage.
        val creep = policy.observe(0.5, -7.0, 100.0, 540_000_000L)
        assertFalse(creep.keep)
    }

    @Test
    fun wastedStartingWiggleStillLeavesBudgetForFullCoverage() {
        // Worst case for the frame budget: the minFrames free keeps are
        // spent on a diagonal jitter that adds almost no coverage, then the
        // user sweeps a full cross. The budget must still allow completion.
        val policy = policy()
        val jitter = listOf(4.6 to -4.6, -4.6 to 4.6, 4.6 to -4.6, -4.6 to 4.6)
        val cross = leg(10, 3.0, 0.0) + leg(20, -3.0, 0.0) + leg(10, 3.0, 0.0) +
            leg(10, 0.0, 3.0) + leg(20, 0.0, -3.0)
        val decision = sweep(policy, jitter + cross)
        assertTrue(decision.complete)
        assertFalse("ended early with kept=${decision.keptCount}", decision.endedEarly)
        assertTrue(decision.keptCount <= 22)
    }

    @Test
    fun frameCapReportsHonestProgressInsteadOfFullRing() {
        val policy = policy(minFrames = 1, maxFrames = 4)
        sweep(policy, leg(10, 7.0, 0.0))
        val decision = policy.observe(7.0, 0.0, 100.0, 999_000_000L)
        assertTrue(decision.complete)
        assertTrue(decision.endedEarly)
        assertTrue("progress ${decision.progress}", decision.progress < 1f)
    }

    @Test
    fun blurryFramesAreSkippedButProgressRecovers() {
        val policy = policy()
        policy.observe(0.0, 0.0, 100.0, 0L)
        val blurry = policy.observe(8.0, 0.0, 1.0, 40_000_000L)
        assertFalse(blurry.keep)
        val sharp = policy.observe(8.0, 0.0, 90.0, 80_000_000L)
        assertTrue(sharp.keep)
        assertEquals(2, sharp.keptCount)
    }

    @Test
    fun timeoutCompletesWithWhateverWasGathered() {
        val policy = policy(maxDurationNs = 1_000_000_000L)
        policy.observe(0.0, 0.0, 100.0, 0L)
        val decision = policy.observe(0.0, 0.0, 100.0, 1_000_000_001L)
        assertTrue(decision.complete)
        assertTrue(decision.endedEarly)
        assertTrue(decision.progress < 1f)
    }

    @Test
    fun frameCapCompletesAndNothingIsKeptAfterCompletion() {
        val policy = policy(minFrames = 1, maxFrames = 3)
        policy.observe(0.0, 0.0, 100.0, 0L)
        policy.observe(7.0, 0.0, 100.0, 1L)
        val capped = policy.observe(7.0, 0.0, 100.0, 2L)
        assertTrue(capped.complete)
        assertEquals(3, capped.keptCount)
        val after = policy.observe(7.0, 0.0, 100.0, 3L)
        assertFalse(after.keep)
        assertEquals(3, after.keptCount)
    }

    @Test
    fun progressIsMonotonic() {
        val policy = policy()
        var previous = 0f
        var decision = policy.observe(0.0, 0.0, 100.0, 0L)
        val moves = leg(15, 3.0, 0.0) + leg(30, -3.0, 1.0) + leg(30, 3.0, -2.0)
        moves.forEachIndexed { index, (dx, dy) ->
            decision = policy.observe(dx, dy, 100.0, (index + 1) * 40_000_000L)
            assertTrue(decision.progress >= previous)
            previous = decision.progress
        }
    }
}
