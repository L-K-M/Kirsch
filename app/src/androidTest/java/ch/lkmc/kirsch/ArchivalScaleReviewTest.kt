package ch.lkmc.kirsch

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.test.InstrumentationTestCase
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import ch.lkmc.kirsch.archival.ArchivalMetadataStore
import ch.lkmc.kirsch.archival.ScaleAuthority
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

@Suppress("DEPRECATION")
class ArchivalScaleReviewTest : InstrumentationTestCase() {
    private var activity: Activity? = null
    private lateinit var directory: File

    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "archival-review-test-${UUID.randomUUID()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
        instrumentation.waitForIdleSync()
        directory.deleteRecursively()
        super.tearDown()
    }

    fun testReviewShowsTheRecordedPrintSizeAndPpiSummary() {
        val manifest = createScan()
        ArchivalMetadataStore.record(manifest, 254.0, 169.33333333333334, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
        openScan(manifest)
        // The 64 × 48 fixture spans 10 × 6⅔ inches. The two axes have different PPI.
        val expected = instrumentation.targetContext.getString(
            R.string.review_scale_summary, "254", "169.33", "6.4 × 7.2",
        )
        lateinit var texts: List<String>
        instrumentation.runOnMainSync {
            texts = descendants(requireNotNull(activity).window.decorView)
                .filterIsInstance<TextView>().map { it.text.toString() }
        }
        assertTrue("Recorded scale should be visible: $texts", expected in texts)
    }

    fun testReviewHidesMalformedOrMissingScaleWithoutFailingToLoad() {
        val manifest = createScan()
        val record = JSONObject(manifest.readText())
        record.put("archival_scale", JSONObject()
            .put("recorded_utc", "2026-12-28T12:00:00Z")
            .put("authority", "confirmed-dimensions")
            .put("physical_width_mm", 0.0)
            .put("physical_height_mm", 150.0)
            .put("pixel_width", 64)
            .put("pixel_height", 48)
            .put("sampling_frequency_ppi_x", 10.0)
            .put("sampling_frequency_ppi_y", 10.0)
            .put("claim", "sampling-frequency-from-confirmed-physical-scale")
            .put("delivered_resolution_claimed", false))
        manifest.writeText(record.toString())
        openScan(manifest)
        instrumentation.runOnMainSync {
            val texts = descendants(requireNotNull(activity).window.decorView)
                .filterIsInstance<TextView>().map { it.text.toString() }
            assertFalse(texts.any { it.contains("Print ") && it.contains(" PPI") })
        }
    }

    fun testScaleDialogAcceptsDecimalCommaAndPointWithoutChangingMagnitude() {
        val manifest = createScan()
        openScan(manifest)
        instrumentation.runOnMainSync {
            val dialog = (requireNotNull(activity) as ReviewActivity).createArchivalScaleDialog()
            try {
                val fields = descendants(requireNotNull(dialog.window).decorView).filterIsInstance<EditText>()
                fields[0].text.append("101,625")
                fields[1].text.append("152.4")
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
                assertFalse(dialog.isShowing)
            } finally {
                dialog.dismiss()
            }
        }
        val scale = JSONObject(manifest.readText()).getJSONObject("archival_scale")
        assertEquals(101.625, scale.getDouble("physical_width_mm"), 0.0)
        assertEquals(152.4, scale.getDouble("physical_height_mm"), 0.0)
    }

    fun testScaleDialogPrefillsAnExistingRecordAndOffersUpdateAndRemove() {
        val manifest = createScan()
        ArchivalMetadataStore.record(manifest, 101.625, 152.4, ScaleAuthority.COPLANAR_TARGET, "target-7")
        openScan(manifest)
        lateinit var dialogTexts: List<EditText>
        lateinit var authority: CheckBox
        var positiveText = ""
        var neutralVisible = false
        var targetText = ""
        instrumentation.runOnMainSync {
            val dialog = (requireNotNull(activity) as ReviewActivity).createArchivalScaleDialog()
            try {
                val root = requireNotNull(dialog.window).decorView
                dialogTexts = descendants(root).filterIsInstance<EditText>()
                authority = descendants(root).filterIsInstance<CheckBox>().single()
                positiveText = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).text.toString()
                neutralVisible = dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).isShown
                targetText = dialogTexts.getOrNull(2)?.text?.toString().orEmpty()
            } finally {
                dialog.dismiss()
            }
        }
        assertEquals("101.625", dialogTexts[0].text.toString())
        assertEquals("152.4", dialogTexts[1].text.toString())
        assertTrue(authority.isChecked)
        assertEquals(instrumentation.targetContext.getString(R.string.update_scale), positiveText)
        assertTrue("Existing record should offer removal", neutralVisible)
        assertEquals("target-7", targetText)
    }

    fun testScaleDialogStartsBlankWithoutAnExistingRecord() {
        val manifest = createScan()
        openScan(manifest)
        var positiveText = ""
        var neutralVisible = true
        var fieldCount = 0
        instrumentation.runOnMainSync {
            val dialog = (requireNotNull(activity) as ReviewActivity).createArchivalScaleDialog()
            try {
                val root = requireNotNull(dialog.window).decorView
                fieldCount = descendants(root).filterIsInstance<EditText>().size
                positiveText = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).text.toString()
                neutralVisible = dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).isShown
            } finally {
                dialog.dismiss()
            }
        }
        assertEquals(3, fieldCount)
        assertEquals(instrumentation.targetContext.getString(R.string.record_scale), positiveText)
        assertFalse("No record means no removal action", neutralVisible)
    }

    private fun createScan(): File {
        writeImage(File(directory, "working.jpg"))
        writeImage(File(directory, "derivatives/active.jpg").also { check(it.parentFile?.mkdirs() == true) })
        val record = JSONObject()
            .put("scan_id", "test-archival-scan")
            .put("state", "review")
            .put("created_utc", "2026-12-28T12:34:56Z")
            .put("working_image_path", "working.jpg")
            .put("preview_path", "derivatives/active.jpg")
            .put("selected_quad", JSONObject().put("normalized_points", JSONArray(listOf(
                JSONArray(listOf(0.05, 0.05)), JSONArray(listOf(0.95, 0.05)),
                JSONArray(listOf(0.95, 0.95)), JSONArray(listOf(0.05, 0.95)),
            ))))
            .put("derivatives", JSONArray(listOf(
                JSONObject().put("path", "derivatives/active.jpg")
                    .put("kind", "acquisition-master")
                    .put("media_type", "image/jpeg"),
            )))
        return File(directory, "scan.json").apply { writeText(record.toString()) }
    }

    private fun writeImage(file: File) {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF336699.toInt())
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        bitmap.recycle()
    }

    private fun openScan(manifest: File) {
        activity = instrumentation.startActivitySync(
            ReviewActivity.intent(instrumentation.targetContext, manifest).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val deadline = System.nanoTime() + 10_000_000_000L
        var loaded = false
        while (!loaded && System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val root = requireNotNull(activity).window.decorView
                loaded = descendants(root).filterIsInstance<TextView>().any {
                    it.text == instrumentation.targetContext.getString(R.string.review_preview_dimensions, 64, 48)
                }
            }
            if (!loaded) Thread.sleep(25)
        }
        assertTrue("Finished scan should load", loaded)
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
