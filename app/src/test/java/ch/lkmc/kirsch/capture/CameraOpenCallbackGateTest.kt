package ch.lkmc.kirsch.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraOpenCallbackGateTest {
    private class FakeCamera(val name: String) {
        var closed = 0
    }

    private class Harness {
        var current = true
        var newSessionOpened = 0
        var readerOpen = 1
        val opened = mutableListOf<FakeCamera>()
        val closed = mutableListOf<FakeCamera>()
        val failures = mutableListOf<String>()
        lateinit var gate: CameraOpenCallbackGate<FakeCamera>

        init {
            gate = CameraOpenCallbackGate(
                isCurrent = { current },
                open = { camera ->
                    opened += camera
                    newSessionOpened++
                },
                close = { camera ->
                    camera.closed++
                    closed += camera
                },
                fail = { message ->
                    failures += message
                    if (readerOpen > 0) readerOpen--
                },
            )
        }
    }

    @Test
    fun failureBeforeOnOpenedClosesTheCallbackCameraReleasesTheReaderAndNotifiesOnce() {
        val harness = Harness()
        val camera = FakeCamera("opening")

        harness.gate.onFailure(camera, "Camera open error: 1")

        assertEquals(listOf("Camera open error: 1"), harness.failures)
        assertEquals(0, harness.readerOpen)
        assertTrue(harness.opened.isEmpty())
        assertEquals(1, camera.closed)
        assertTrue(harness.closed.contains(camera))
    }

    @Test
    fun failureAfterSuccessfulOpenClosesCameraReleasesReaderAndNotifiesOnce() {
        val harness = Harness()
        val camera = FakeCamera("opened")

        harness.gate.onOpened(camera)
        harness.gate.onFailure(camera, "Camera disconnected")

        assertEquals(listOf(camera), harness.opened)
        assertEquals(listOf("Camera disconnected"), harness.failures)
        assertEquals(0, harness.readerOpen)
        assertTrue(camera.closed >= 1)
    }

    @Test
    fun duplicateFailuresOnTheSameAttemptNotifyOnlyOnce() {
        val harness = Harness()
        val camera = FakeCamera("opened")

        harness.gate.onOpened(camera)
        harness.gate.onFailure(camera, "Camera disconnected")
        harness.gate.onFailure(camera, "Camera open error: 2")
        harness.gate.onOpened(camera)

        assertEquals(listOf("Camera disconnected"), harness.failures)
        assertEquals(0, harness.readerOpen)
        assertEquals(1, harness.opened.size)
        // Both failure callbacks and the late onOpened still release their camera.
        assertEquals(3, camera.closed)
    }

    @Test
    fun failureBeforeOnOpenedThenLateOnOpenedStillDoesNotOpenOrNotifyAgain() {
        val harness = Harness()
        val camera = FakeCamera("opening")

        harness.gate.onFailure(camera, "Camera open error: 1")
        harness.gate.onOpened(camera)

        assertEquals(listOf("Camera open error: 1"), harness.failures)
        assertEquals(0, harness.readerOpen)
        assertTrue(harness.opened.isEmpty())
        assertEquals(2, camera.closed)
    }

    @Test
    fun staleCallbacksAfterStopOrRetryNeverAffectTheNewerSession() {
        val harness = Harness()
        val oldCamera = FakeCamera("old")
        val newCamera = FakeCamera("new")

        harness.gate.onOpened(oldCamera)
        // Stop/retry makes the old attempt stale and a new attempt current.
        harness.current = false
        harness.gate.onFailure(oldCamera, "Camera disconnected")
        harness.gate.onOpened(oldCamera)
        harness.gate.onFailure(oldCamera, "Camera open error: 2")

        assertEquals(1, harness.opened.size)
        assertEquals(oldCamera, harness.opened.single())
        assertTrue(harness.failures.isEmpty())
        assertEquals(1, harness.readerOpen)
        // Each stale callback closes only its own camera.
        assertEquals(3, oldCamera.closed)
        assertEquals(0, newCamera.closed)
        assertFalse(harness.opened.contains(newCamera))
    }
}
