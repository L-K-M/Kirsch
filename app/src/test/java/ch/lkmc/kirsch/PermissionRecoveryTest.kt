package ch.lkmc.kirsch

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionRecoveryTest {
    @Test
    fun firstLaunchWithoutGrantRequestsSystemPermission() {
        assertEquals(CameraPermissionStep.REQUEST, cameraPermissionStep(granted = false, requestedBefore = false))
    }

    @Test
    fun coldStartAfterDenialShowsRecoveryInsteadOfPromptingAgain() {
        assertEquals(
            CameraPermissionStep.SHOW_RECOVERY,
            cameraPermissionStep(granted = false, requestedBefore = true),
        )
    }

    @Test
    fun grantedAccessStartsTheCameraRegardlessOfRequestHistory() {
        assertEquals(CameraPermissionStep.START, cameraPermissionStep(granted = true, requestedBefore = false))
        assertEquals(CameraPermissionStep.START, cameraPermissionStep(granted = true, requestedBefore = true))
    }
}
