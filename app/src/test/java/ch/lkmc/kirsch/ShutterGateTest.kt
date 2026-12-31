package ch.lkmc.kirsch

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShutterGateTest {
    @Test
    fun secondTapDoesNotReserveWhileTheFirstIsPending() {
        val gate = ShutterGate()

        assertTrue(gate.begin())
        assertFalse(gate.begin())
        assertTrue(gate.pending)
    }

    @Test
    fun rejectionOrIdleClearsTheReservationForTheNextTap() {
        val gate = ShutterGate()
        assertTrue(gate.begin())

        gate.clear()

        assertFalse(gate.pending)
        assertTrue(gate.begin())
    }
}
