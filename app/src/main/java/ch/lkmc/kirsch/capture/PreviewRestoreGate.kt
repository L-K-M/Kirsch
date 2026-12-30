package ch.lkmc.kirsch.capture

/**
 * Serializes asynchronous preview restore attempts. A cancel request can
 * complete, fail, or time out after a new capture already took ownership of
 * the session, so at most one attempt may restart the repeating preview and
 * only while no newer capture is active.
 */
internal class PreviewRestoreGate {
    private var current = 0L
    private var applied = 0L

    fun begin(): Long {
        current += 1
        return current
    }

    /** Invalidates pending restores when a capture starts or the camera resets. */
    fun invalidate() {
        current += 1
    }

    /** Claims [request] once if it is still current and the camera is idle. */
    fun claim(request: Long, idle: Boolean, unchanged: Boolean): Boolean {
        if (request != current || applied == request) return false
        if (!idle || !unchanged) return false
        applied = request
        return true
    }
}
