package ch.lkmc.kirsch

internal enum class CameraPermissionStep { START, REQUEST, SHOW_RECOVERY }

internal fun cameraPermissionStep(granted: Boolean, requestedBefore: Boolean): CameraPermissionStep = when {
    granted -> CameraPermissionStep.START
    requestedBefore -> CameraPermissionStep.SHOW_RECOVERY
    else -> CameraPermissionStep.REQUEST
}
