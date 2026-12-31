package ch.lkmc.kirsch

import android.Manifest
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.test.InstrumentationTestCase
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.TextView
import ch.lkmc.kirsch.capture.Camera2BurstController
import ch.lkmc.kirsch.capture.SweepPolicy
import ch.lkmc.kirsch.capture.SweepPolicy.Guidance
import ch.lkmc.kirsch.scan.ScanProcessor
import ch.lkmc.kirsch.scan.ScanQueue
import java.io.File
import java.util.Date
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Exercises capture callbacks and navigation on a real Activity without camera timing. */
@Suppress("DEPRECATION")
class MainActivityTest : InstrumentationTestCase() {
    private lateinit var activity: MainActivity
    private lateinit var controller: Camera2BurstController
    private lateinit var directory: File
    private lateinit var reviewMonitor: Instrumentation.ActivityMonitor
    private val scanDirectories = mutableListOf<File>()
    private var previousPendingReview: String? = null

    override fun setUp() {
        super.setUp()
        val context = instrumentation.targetContext
        previousPendingReview = MainActivity.preferences(context)
            .getString(MainActivity.PREF_PENDING_REVIEW, null)
        MainActivity.preferences(context).edit()
            .remove(MainActivity.PREF_PENDING_REVIEW)
            .commit()
        directory = File(context.cacheDir, "main-callback-test-${UUID.randomUUID()}")
        check(directory.mkdirs())
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        }
        activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        instrumentation.waitForIdleSync()

        val original = field("controller").get(activity) as Camera2BurstController
        original.shutdown()
        check(cameraThread(original).let { thread -> thread.join(5000); !thread.isAlive })
        instrumentation.waitForIdleSync()
        onMain {
            // An unattached preview keeps the real controller idle. Tests hold
            // its handler to reproduce reservation/callback order precisely.
            controller = Camera2BurstController(context, TextureView(context), activity)
            field("controller").set(activity, controller)
        }
        reviewMonitor = instrumentation.addMonitor(ReviewActivity::class.java.name, null, true)
    }

    override fun tearDown() {
        if (::reviewMonitor.isInitialized) instrumentation.removeMonitor(reviewMonitor)
        if (::activity.isInitialized) onMain { activity.finish() }
        instrumentation.waitForIdleSync()
        if (::controller.isInitialized) {
            controller.shutdown()
            cameraThread(controller).join(5000)
        }
        awaitQueueIdle()
        scanDirectories.forEach(File::deleteRecursively)
        if (::directory.isInitialized) directory.deleteRecursively()
        MainActivity.preferences(instrumentation.targetContext).edit()
            .also { editor ->
                if (previousPendingReview == null) {
                    editor.remove(MainActivity.PREF_PENDING_REVIEW)
                } else {
                    editor.putString(MainActivity.PREF_PENDING_REVIEW, previousPendingReview)
                }
            }
            .commit()
        super.tearDown()
    }

    fun testStartingScanReservesIdentityBeforeCameraHandlerRuns() {
        val release = blockCameraHandler()
        var reserved: String? = null
        var nextReservation: Any? = null
        try {
            onMain {
                field("pendingReviewScanId").set(activity, "older-request")
                val start = MainActivity::class.java.getDeclaredMethod("startScan").apply { isAccessible = true }
                start.invoke(activity)
                reserved = field("pendingReviewScanId").get(activity) as String?
                nextReservation = controller.capture("reservation-test", Surface.ROTATION_0)
            }
            assertNotNull("The shutter must reserve its review identity before the camera handler runs", reserved)
            assertTrue("The latest request must replace the old identity", reserved != "older-request")
            assertTrue("capture must return its reservation synchronously", nextReservation is String)
            assertTrue("Each request must reserve a distinct capture", nextReservation != reserved)
            onMain { assertFalse(field("capturing").getBoolean(activity)) }
        } finally {
            release.countDown()
            awaitCameraIdle()
        }
        // A reservation is a request identity, not a successful capture. An
        // unstarted camera must still report its ordinary failure and stay idle.
        onMain {
            assertEquals("Camera is not ready", (field("statusChip").get(activity) as TextView).text.toString())
            assertFalse(field("capturing").getBoolean(activity))
            assertEquals(reserved, field("pendingReviewScanId").get(activity))
        }
        assertEquals(0, reviewMonitor.hits)
    }

    fun testCameraUnavailableDisablesShutterAndOffersRetry() {
        onMain {
            activity.onCameraUnavailable("Camera disconnected")
            assertFalse((field("shutterButton").get(activity) as View).isEnabled)
            assertEquals(View.VISIBLE, (field("retryButton").get(activity) as View).visibility)
            assertEquals("Camera disconnected", (field("statusChip").get(activity) as TextView).text.toString())
        }
    }

    fun testRapidSecondShutterTapKeepsTheFirstReservation() {
        val release = blockCameraHandler()
        var reserved: Any? = null
        try {
            onMain { startScan() }
            reserved = field("pendingReviewScanId").get(activity)
            assertNotNull("The first tap must reserve a capture", reserved)
            assertFalse((field("shutterButton").get(activity) as View).isEnabled)
            onMain { startScan() }
            assertEquals("A second tap must not replace the first reservation", reserved, field("pendingReviewScanId").get(activity))
        } finally {
            release.countDown()
            awaitCameraIdle()
        }
        onMain {
            assertEquals("Camera is not ready", (field("statusChip").get(activity) as TextView).text.toString())
            assertEquals(reserved, field("pendingReviewScanId").get(activity))
            assertFalse(field("capturing").getBoolean(activity))
        }
    }

    private fun startScan() {
        MainActivity::class.java.getDeclaredMethod("startScan").apply { isAccessible = true }.invoke(activity)
    }

    fun testDeniedPermissionPersistsMarkerAndShowsRecovery() {
        val context = instrumentation.targetContext
        val preferences = MainActivity.preferences(context)
        val previous = preferences.getBoolean(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED, false)
        try {
            preferences.edit().remove(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED).commit()
            onMain {
                activity.onRequestPermissionsResult(
                    100,
                    arrayOf(Manifest.permission.CAMERA),
                    intArrayOf(PackageManager.PERMISSION_DENIED),
                )
            }
            instrumentation.waitForIdleSync()
            onMain {
                val permission = field("permissionView").get(activity) as View
                assertTrue("A denied camera permission should show the recovery panel", permission.isShown)
                val persisted = preferences.getBoolean(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED, false)
                assertTrue("The denial should be remembered for later launches", persisted)
                assertEquals(
                    "A cold start with missing permission uses the recovery panel",
                    CameraPermissionStep.SHOW_RECOVERY,
                    cameraPermissionStep(granted = false, requestedBefore = persisted),
                )
                assertEquals(
                    "A first request still uses the system prompt",
                    CameraPermissionStep.REQUEST,
                    cameraPermissionStep(granted = false, requestedBefore = false),
                )
            }
        } finally {
            preferences.edit()
                .putBoolean(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED, previous)
                .commit()
        }
    }

    fun testGrantingPermissionClearsPersistedMarker() {
        val context = instrumentation.targetContext
        val preferences = MainActivity.preferences(context)
        val previous = preferences.getBoolean(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED, false)
        try {
            preferences.edit().remove(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED).commit()
            onMain {
                activity.onRequestPermissionsResult(
                    100,
                    arrayOf(Manifest.permission.CAMERA),
                    intArrayOf(PackageManager.PERMISSION_DENIED),
                )
            }
            instrumentation.waitForIdleSync()
            onMain {
                assertTrue(preferences.getBoolean(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED, false))
                activity.onRequestPermissionsResult(
                    100,
                    arrayOf(Manifest.permission.CAMERA),
                    intArrayOf(PackageManager.PERMISSION_GRANTED),
                )
            }
            instrumentation.waitForIdleSync()
            onMain {
                assertFalse(preferences.getBoolean(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED, false))
                val permission = field("permissionView").get(activity) as View
                assertFalse(permission.isShown)
            }
        } finally {
            preferences.edit()
                .putBoolean(MainActivity.PREF_CAMERA_PERMISSION_REQUESTED, previous)
                .commit()
        }
    }

    fun testFailureBeforeTheFirstShotNeverClaimsAPhotoWasKept() {
        val capture = File(directory, "capture.json")
        capture.writeText(JSONObject().put("status", "failed").put("persisted_frame_count", 0).toString())
        activity.onCaptureFinished(capture.absolutePath)
        instrumentation.waitForIdleSync()
        onMain {
            val status = field("statusChip").get(activity) as TextView
            assertEquals(activity.getString(R.string.no_shots), status.text.toString())
        }
    }

    fun testBackgroundScanEventsStaySilentWhileShutterIsPending() {
        onMain {
            val gate = field("shutterGate").get(activity) as ShutterGate
            assertTrue(gate.begin())
            val status = field("statusChip").get(activity) as TextView
            status.text = "pending"
            activity.onScanQueued("earlier")
            activity.onScanFailed("earlier", IllegalStateException("old failure"))
            assertEquals("pending", status.text.toString())
            activity.onCameraUnavailable("Camera disconnected")
            assertFalse(gate.pending)
        }
    }

    fun testBackgroundScanEventsDoNotReplaceCaptureGuidance() {
        onMain {
            activity.onBusyChanged(true)
            activity.onSweepProgress(1, Guidance.RIGHT)
            activity.onScanQueued("older-capture")
            activity.onScanFailed("older-capture", IllegalStateException("insufficient-registration"))
        }
        instrumentation.waitForIdleSync()
        onMain {
            val status = field("statusChip").get(activity) as TextView
            assertEquals(activity.getString(R.string.sweep_right), status.text.toString())
            assertEquals(View.VISIBLE, status.visibility)
        }
    }

    fun testFailedScanReportsFailureAndClearsPendingReview() {
        onMain {
            field("pendingReviewScanId").set(activity, "failed-capture")
            activity.onScanFailed("failed-capture", IllegalStateException("verification failed"))
        }
        instrumentation.waitForIdleSync()
        onMain {
            val status = field("statusChip").get(activity) as TextView
            assertEquals(activity.getString(R.string.scan_failed, "verification failed"), status.text.toString())
            assertNull(field("pendingReviewScanId").get(activity))
        }
    }

    fun testFailedCaptureClearsItsPendingReview() {
        val capture = File(directory, "capture.json")
        capture.writeText(
            JSONObject().put("capture_id", "capture-bad").put("status", "failed")
                .put("persisted_frame_count", 0).toString(),
        )
        onMain {
            field("pendingReviewScanId").set(activity, "capture-bad")
            activity.onCaptureFinished(capture.absolutePath)
            assertNull(field("pendingReviewScanId").get(activity))
        }
    }

    fun testOverlappingCancelledCapturesAreBothIgnored() {
        val first = File(File(directory, "capture-first").apply { mkdirs() }, "capture.json")
        val second = File(File(directory, "capture-second").apply { mkdirs() }, "capture.json")
        listOf("capture-first" to first, "capture-second" to second).forEach { (id, file) ->
            file.writeText(
                JSONObject().put("capture_id", id).put("status", "failed")
                    .put("persisted_frame_count", 2).toString(),
            )
        }
        onMain {
            field("pendingReviewScanId").set(activity, "capture-first")
            (field("finishButton").get(activity) as TextView).performClick()
        }
        awaitCameraIdle()
        onMain {
            field("pendingReviewScanId").set(activity, "capture-second")
            (field("finishButton").get(activity) as TextView).performClick()
        }
        awaitCameraIdle()
        onMain { activity.onStatus("later marker") }
        instrumentation.waitForIdleSync()
        onMain {
            activity.onCaptureFinished(first.absolutePath)
            val status = field("statusChip").get(activity) as TextView
            assertEquals(
                "An earlier cancelled capture must not overwrite later status",
                "later marker",
                status.text.toString(),
            )
        }
        instrumentation.waitForIdleSync()
        onMain {
            activity.onCaptureFinished(second.absolutePath)
            val status = field("statusChip").get(activity) as TextView
            assertEquals("Cancelled captures stay silent", "later marker", status.text.toString())
        }
    }

    fun testSweepOverlayDescribesCountAndDirectionChanges() {
        onMain {
            activity.onBusyChanged(true)
            activity.onSweepProgress(1, Guidance.RIGHT)
            val overlay = field("overlay").get(activity) as SweepOverlayView
            val right = overlay.contentDescription.toString()
            assertEquals(
                activity.getString(
                    R.string.sweep_progress_description,
                    1,
                    SweepPolicy.SHOT_COUNT,
                    activity.getString(R.string.sweep_right),
                ),
                right,
            )
            activity.onSweepProgress(1, Guidance.LEFT)
            val left = overlay.contentDescription.toString()
            assertEquals(
                activity.getString(
                    R.string.sweep_progress_description,
                    1,
                    SweepPolicy.SHOT_COUNT,
                    activity.getString(R.string.sweep_left),
                ),
                left,
            )
            assertTrue("Changing direction must change the spoken description", left != right)
        }
    }

    fun testMotionPromptWaitsForTheFirstKeptFrame() {
        onMain {
            activity.onBusyChanged(true)
            activity.onSweepProgress(0, Guidance.HOLD)
            val status = field("statusChip").get(activity) as TextView
            assertEquals(activity.getString(R.string.sweep_hold_still), status.text.toString())
            assertEquals(View.VISIBLE, status.visibility)
            val finish = field("finishButton").get(activity) as TextView
            assertEquals(activity.getString(android.R.string.cancel), finish.text.toString())
            assertEquals(View.VISIBLE, finish.visibility)
            activity.onSweepProgress(1, Guidance.RIGHT)
            assertEquals(activity.getString(R.string.finish_scan), finish.text.toString())
            assertEquals(activity.getString(R.string.sweep_right), status.text.toString())
            assertEquals(View.VISIBLE, finish.visibility)
            activity.onSweepProgress(1, Guidance.HOLD)
            assertEquals(activity.getString(R.string.sweep_hold), status.text.toString())
            activity.onSweepProgress(2, Guidance.LEFT)
            assertEquals(activity.getString(R.string.sweep_left), status.text.toString())
            activity.onSweepProgress(5, Guidance.DONE)
            assertEquals(View.GONE, finish.visibility)
            assertEquals(activity.getString(R.string.saving_shots), status.text.toString())
        }
    }

    fun testOlderCompletionCannotReplaceLatestPendingReview() {
        val result = readyScan()
        val capture = File(File(directory, result.manifest.parentFile!!.name).apply { mkdirs() }, "capture.json")
        capture.writeText(JSONObject().put("capture_id", result.manifest.parentFile!!.name)
            .put("status", "accepted").put("mode", "yuv-420-888").toString())
        val release = blockQueue()
        try {
            onMain { field("pendingReviewScanId").set(activity, "latest-request") }
            // The older camera callback arrives after the newer request. Use
            // the actual JSON reader and queue, not a synthetic pending update.
            activity.onCaptureFinished(capture.absolutePath)
            instrumentation.waitForIdleSync()
            onMain {
                assertEquals("latest-request", field("pendingReviewScanId").get(activity))
            }
        } finally {
            release.countDown()
            awaitQueueIdle()
        }
        assertEquals("The older scan must remain in the library without interrupting the new request", 0, reviewMonitor.hits)
        assertTrue(result.manifest.isFile)
    }

    fun testReadyScanDoesNotInterruptActiveCapture() {
        val result = readyScan()
        onMain {
            field("pendingReviewScanId").set(activity, result.manifest.parentFile!!.name)
            activity.onBusyChanged(true)
            activity.onScanReady(result)
            assertFalse((field("shutterButton").get(activity) as View).isEnabled)
            assertEquals(result.manifest.parentFile!!.name, field("pendingReviewScanId").get(activity))
        }
        assertEquals("Review must not pause the camera during an active capture", 0, reviewMonitor.hits)
    }

    fun testIdleMatchingScanOpensReview() {
        val result = readyScan()
        onMain {
            field("pendingReviewScanId").set(activity, result.manifest.parentFile!!.name)
            activity.onBusyChanged(false)
            activity.onScanReady(result)
            assertNull(field("pendingReviewScanId").get(activity))
        }
        assertEquals("The latest scan must still open automatically while idle", 1, reviewMonitor.hits)
    }

    fun testPersistedReadyScanOpensOnceAfterColdStart() {
        val result = readyScan()
        val scanId = result.manifest.parentFile!!.name
        val preferences = MainActivity.preferences(instrumentation.targetContext)
        preferences.edit().putString(MainActivity.PREF_PENDING_REVIEW, scanId).commit()

        onMain { activity.finish() }
        instrumentation.waitForIdleSync()
        activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        instrumentation.waitForIdleSync()

        assertEquals("A recovered ready scan should open its review once", 1, reviewMonitor.hits)
        onMain {
            assertNull(field("pendingReviewScanId").get(activity))
            assertNull(preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
        }
    }

    fun testCompletionBehindAnotherReviewWaitsThenOpensAfterReturning() {
        val newer = readyScan()
        val older = readyScan()
        val newerId = newer.manifest.parentFile!!.name
        instrumentation.removeMonitor(reviewMonitor)
        reviewMonitor = instrumentation.addMonitor(ReviewActivity::class.java.name, null, false)
        var otherReview: android.app.Activity? = null
        try {
            onMain {
                field("pendingReviewScanId").set(activity, newerId)
                activity.startActivity(ReviewActivity.intent(activity, older.manifest))
            }
            otherReview = requireNotNull(instrumentation.waitForMonitorWithTimeout(reviewMonitor, 5000))
            instrumentation.waitForIdleSync()

            activity.onScanReady(newer)
            instrumentation.waitForIdleSync()
            assertEquals("Completion must not interrupt the scan already open", 1, reviewMonitor.hits)
            onMain {
                assertEquals(newerId, field("pendingReviewScanId").get(activity))
            }

            instrumentation.removeMonitor(reviewMonitor)
            reviewMonitor = instrumentation.addMonitor(ReviewActivity::class.java.name, null, true)
            val closing = requireNotNull(otherReview)
            onMain { closing.finish() }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (reviewMonitor.hits < 1 && System.nanoTime() < deadline) {
                instrumentation.waitForIdleSync()
                Thread.sleep(50)
            }
            assertEquals("Returning to the camera should continue the pending scan handoff", 1, reviewMonitor.hits)
            onMain {
                assertNull(field("pendingReviewScanId").get(activity))
            }
        } finally {
            otherReview?.let { review -> onMain { review.finish() } }
        }
    }

    fun testOpeningPendingScanFromLibraryConsumesItsHandoff() {
        val result = readyScan()
        val scanId = result.manifest.parentFile!!.name
        val preferences = MainActivity.preferences(instrumentation.targetContext)
        preferences.edit().putString(MainActivity.PREF_PENDING_REVIEW, scanId).commit()
        val scan = LibraryScan(result.manifest, Date(), R.string.scan_state_review, result.preview, "")

        onMain {
            field("pendingReviewScanId").set(activity, scanId)
            openLibraryScan(scan)
            assertNull(field("pendingReviewScanId").get(activity))
            assertNull(preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
        }
        assertEquals("The manual open should be the one review handoff", 1, reviewMonitor.hits)
    }

    fun testOpeningDifferentScanKeepsPendingHandoff() {
        val pending = readyScan()
        val other = readyScan()
        val pendingId = pending.manifest.parentFile!!.name
        val preferences = MainActivity.preferences(instrumentation.targetContext)
        preferences.edit().putString(MainActivity.PREF_PENDING_REVIEW, pendingId).commit()
        val scan = LibraryScan(other.manifest, Date(), R.string.scan_state_review, other.preview, "")

        onMain {
            field("pendingReviewScanId").set(activity, pendingId)
            openLibraryScan(scan)
            assertEquals(pendingId, field("pendingReviewScanId").get(activity))
            assertEquals(pendingId, preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
        }
        assertEquals("The different scan should still open", 1, reviewMonitor.hits)
    }

    fun testScanFailureClearsPersistedHandoff() {
        val preferences = MainActivity.preferences(instrumentation.targetContext)
        preferences.edit().putString(MainActivity.PREF_PENDING_REVIEW, "failed-capture").commit()
        onMain {
            field("pendingReviewScanId").set(activity, "failed-capture")
            activity.onScanFailed("failed-capture", IllegalStateException("verification failed"))
        }
        instrumentation.waitForIdleSync()
        onMain {
            assertNull(field("pendingReviewScanId").get(activity))
            assertNull(preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
        }
    }

    fun testOlderScanFailureClearsOnlyItsPersistedHandoff() {
        val preferences = MainActivity.preferences(instrumentation.targetContext)
        preferences.edit().putString(MainActivity.PREF_PENDING_REVIEW, "failed-capture").commit()
        onMain {
            field("pendingReviewScanId").set(activity, "newer-capture")
            activity.onScanFailed("failed-capture", IllegalStateException("verification failed"))
        }
        instrumentation.waitForIdleSync()
        onMain {
            assertEquals("newer-capture", field("pendingReviewScanId").get(activity))
            assertNull(preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
        }
    }

    fun testOpeningStoredScanConsumesItBehindANewerReservation() {
        val result = readyScan()
        val scanId = result.manifest.parentFile!!.name
        val preferences = MainActivity.preferences(instrumentation.targetContext)
        preferences.edit().putString(MainActivity.PREF_PENDING_REVIEW, scanId).commit()
        val scan = LibraryScan(result.manifest, Date(), R.string.scan_state_review, result.preview, "")

        onMain {
            field("pendingReviewScanId").set(activity, "newer-capture")
            openLibraryScan(scan)
            assertEquals("newer-capture", field("pendingReviewScanId").get(activity))
            assertNull(preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
        }
        assertEquals("The stored scan should still open manually", 1, reviewMonitor.hits)
    }

    fun testAcceptedCapturePersistsOnlyTheLatestPendingHandoff() {
        val latest = File(File(directory, "capture-latest").apply { mkdirs() }, "capture.json")
        val older = File(File(directory, "capture-older").apply { mkdirs() }, "capture.json")
        listOf(latest to "capture-latest", older to "capture-older").forEach { (file, id) ->
            file.writeText(JSONObject().put("capture_id", id)
                .put("status", "accepted").put("mode", "yuv-420-888").toString())
        }
        val preferences = MainActivity.preferences(instrumentation.targetContext)
        val release = blockQueue()
        try {
            onMain {
                field("pendingReviewScanId").set(activity, "capture-latest")
                activity.onCaptureFinished(older.absolutePath)
                assertNull(preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
                activity.onCaptureFinished(latest.absolutePath)
                assertEquals("capture-latest", preferences.getString(MainActivity.PREF_PENDING_REVIEW, null))
            }
        } finally {
            release.countDown()
            awaitQueueIdle()
        }
    }

    private fun openLibraryScan(scan: LibraryScan) {
        MainActivity::class.java.getDeclaredMethod("openLibraryScan", LibraryScan::class.java)
            .apply { isAccessible = true }
            .invoke(activity, scan)
    }

    private fun readyScan(): ScanProcessor.Result {
        val scan = File(ScanProcessor(instrumentation.targetContext).scanRoot(), "callback-test-${UUID.randomUUID()}")
        check(scan.mkdirs())
        scanDirectories += scan
        val preview = File(scan, "preview.png")
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            preview.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        val manifest = File(scan, "scan.json")
        manifest.writeText(JSONObject().put("scan_id", scan.name).put("state", "review")
            .put("preview_path", preview.name).put("used_fusion", false).toString())
        return ScanProcessor.Result(manifest, preview, false)
    }

    private fun blockCameraHandler(): CountDownLatch = block { task -> cameraHandler().post(task) }

    private fun blockQueue(): CountDownLatch = block { task -> queueExecutor().execute(task) }

    private fun block(schedule: (Runnable) -> Unit): CountDownLatch {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        schedule(Runnable {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        })
        check(started.await(5, TimeUnit.SECONDS))
        return release
    }

    private fun awaitCameraIdle() {
        val complete = CountDownLatch(1)
        cameraHandler().post { complete.countDown() }
        check(complete.await(5, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
    }

    private fun awaitQueueIdle() {
        val complete = CountDownLatch(1)
        queueExecutor().execute { complete.countDown() }
        check(complete.await(10, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
    }

    private fun cameraHandler(): Handler = Camera2BurstController::class.java.getDeclaredField("cameraHandler")
        .apply { isAccessible = true }.get(controller) as Handler

    private fun cameraThread(value: Camera2BurstController): HandlerThread =
        Camera2BurstController::class.java.getDeclaredField("cameraThread").apply { isAccessible = true }.get(value) as HandlerThread

    private fun queueExecutor(): ExecutorService = ScanQueue::class.java.getDeclaredField("executor")
        .apply { isAccessible = true }.get(null) as ExecutorService

    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                action()
            } catch (error: Throwable) {
                failure = error
            }
        }
        failure?.let { throw it }
    }

    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
}
