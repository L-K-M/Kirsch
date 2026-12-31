package ch.lkmc.kirsch

import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID
import org.json.JSONObject

@Suppress("DEPRECATION")
class ScanLibraryTest : InstrumentationTestCase() {
    private lateinit var directory: File

    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "library-test-${UUID.randomUUID()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        directory.deleteRecursively()
        super.tearDown()
    }

    fun testProcessingAndWaitingCapturesAreVisibleWithoutDuplicates() {
        val scanRoot = File(directory, "product").apply { mkdirs() }
        val captureRoot = File(directory, "captures").apply { mkdirs() }
        writeScan(scanRoot, "scan-terminal", "review", "2026-12-30T10:00:00Z")
        writeScan(scanRoot, "scan-processing", "processing", "2026-12-30T11:00:00Z")
        writeCapture(captureRoot, "scan-processing", "accepted", "2026-12-30T11:00:00Z")
        writeCapture(captureRoot, "scan-waiting", "accepted", "2026-12-30T12:00:00Z")
        writeCapture(captureRoot, "scan-raw", "accepted", "2026-12-30T13:00:00Z", mode = "raw-sensor")
        writeCapture(captureRoot, "scan-incomplete", "failed", "2026-12-30T14:00:00Z")

        val scans = readLibrary(scanRoot, captureRoot)

        assertEquals(
            listOf("scan-waiting", "scan-processing", "scan-terminal"),
            scans.map { it.manifest.parentFile!!.name },
        )
        assertEquals(R.string.scan_state_waiting, scans[0].state)
        assertEquals(R.string.scan_state_processing, scans[1].state)
        assertEquals(R.string.scan_state_review, scans[2].state)
        assertFalse(scans[0].openable)
        assertFalse(scans[1].openable)
        assertTrue(scans[2].openable)
    }

    fun testFailedScanSuppressesItsCaptureQueueEntry() {
        val scanRoot = File(directory, "product").apply { mkdirs() }
        val captureRoot = File(directory, "captures").apply { mkdirs() }
        writeScan(scanRoot, "scan-failed", "failed", "2026-12-30T10:00:00Z")
        writeCapture(captureRoot, "scan-failed", "accepted", "2026-12-30T10:00:00Z")

        val scans = readLibrary(scanRoot, captureRoot)

        assertEquals(1, scans.size)
        assertEquals(R.string.scan_state_failed, scans.single().state)
        assertTrue(scans.single().openable)
    }

    private fun writeScan(root: File, id: String, state: String, created: String) {
        val scan = File(root, id).apply { mkdirs() }
        File(scan, "scan.json").writeText(
            JSONObject()
                .put("scan_id", id)
                .put("state", state)
                .put("created_utc", created)
                .toString(),
        )
    }

    private fun writeCapture(
        root: File,
        id: String,
        status: String,
        created: String,
        mode: String = "yuv-420-888",
    ) {
        val capture = File(root, id).apply { mkdirs() }
        File(capture, "capture.json").writeText(
            JSONObject()
                .put("capture_id", id)
                .put("status", status)
                .put("mode", mode)
                .put("created_utc", created)
                .toString(),
        )
    }
}
