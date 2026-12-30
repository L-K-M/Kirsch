package ch.lkmc.kirsch.capture

/**
 * Routes CameraDevice.StateCallback events for one open attempt. Failures may
 * arrive before onOpened, duplicate, or after a newer session started; exactly
 * one current failure is handled and every ignored callback still closes its
 * own camera.
 */
internal class CameraOpenCallbackGate<C : Any>(
    private val isCurrent: () -> Boolean,
    private val open: (C) -> Unit,
    private val close: (C) -> Unit,
    private val fail: (String) -> Unit,
) {
    private var failed = false

    fun onOpened(camera: C) {
        if (!isCurrent() || failed) {
            close(camera)
            return
        }
        open(camera)
    }

    fun onFailure(camera: C, message: String) {
        if (!isCurrent() || failed) {
            close(camera)
            return
        }
        failed = true
        close(camera)
        fail(message)
    }
}
