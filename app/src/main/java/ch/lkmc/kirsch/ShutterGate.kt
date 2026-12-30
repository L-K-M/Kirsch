package ch.lkmc.kirsch

/**
 * Keeps one shutter reservation in flight until the camera accepts or rejects
 * it. Rejected requests can still report a status, so the gate is cleared by
 * an explicit callback or the next idle transition rather than a timeout.
 */
internal class ShutterGate {
    var pending: Boolean = false
        private set

    fun begin(): Boolean {
        if (pending) return false
        pending = true
        return true
    }

    fun clear() {
        pending = false
    }
}
