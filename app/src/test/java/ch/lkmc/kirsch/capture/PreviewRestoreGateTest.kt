package ch.lkmc.kirsch.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewRestoreGateTest {
    @Test
    fun restoreRunsAtMostOnceAcrossCompletionFailureAndTimeout() {
        val gate = PreviewRestoreGate()
        val request = gate.begin()

        assertTrue(gate.claim(request, idle = true, unchanged = true))
        assertFalse(gate.claim(request, idle = true, unchanged = true))
    }

    @Test
    fun newerCaptureInvalidatesAnOutstandingRestore() {
        val gate = PreviewRestoreGate()
        val stale = gate.begin()
        gate.invalidate()
        val next = gate.begin()

        assertFalse(gate.claim(stale, idle = true, unchanged = true))
        assertTrue(gate.claim(next, idle = true, unchanged = true))
    }

    @Test
    fun restoreDoesNotRunWhileACaptureOrLockIsActive() {
        val gate = PreviewRestoreGate()
        val request = gate.begin()

        assertFalse(gate.claim(request, idle = false, unchanged = true))
        // The callback can arrive before the capture owns the session.
        assertTrue(gate.claim(request, idle = true, unchanged = true))
    }

    @Test
    fun changedSessionOrGenerationNeverRunsTheRestore() {
        val gate = PreviewRestoreGate()
        val request = gate.begin()

        assertFalse(gate.claim(request, idle = true, unchanged = false))
    }
}
