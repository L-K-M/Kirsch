package ch.lkmc.kirsch.archival

import android.graphics.Bitmap
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

@Suppress("DEPRECATION")
class ArchivalScaleStoreTest : InstrumentationTestCase() {
    private lateinit var directory: File

    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "archival-scale-test-${UUID.randomUUID()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        directory.deleteRecursively()
        super.tearDown()
    }

    fun testRecordsAndClearsConfirmedPhysicalScale() {
        val manifest = createScan("review")
        val measurement = ArchivalMetadataStore.record(
            manifest, 254.0, 169.33333333333334, ScaleAuthority.CONFIRMED_DIMENSIONS, null,
        )
        assertEquals(60.0, measurement.ppiX, 1e-6)
        assertEquals(60.0, measurement.ppiY, 1e-4)
        val stored = JSONObject(manifest.readText()).getJSONObject("archival_scale")
        assertEquals("confirmed-dimensions", stored.getString("authority"))
        assertEquals(600, stored.getInt("pixel_width"))
        assertEquals(400, stored.getInt("pixel_height"))
        assertEquals(60.0, stored.getDouble("sampling_frequency_ppi_x"), 1e-6)
        assertFalse(stored.getBoolean("delivered_resolution_claimed"))

        ArchivalMetadataStore.clear(manifest)
        assertFalse(JSONObject(manifest.readText()).has("archival_scale"))
        assertEquals("review", JSONObject(manifest.readText()).getString("state"))
    }

    fun testTrimsTargetIdAndOmitsBlankIdentityForConfirmedDimensions() {
        val manifest = createScan("review")
        ArchivalMetadataStore.record(manifest, 100.0, 150.0, ScaleAuthority.CONFIRMED_DIMENSIONS, "   ")
        val stored = JSONObject(manifest.readText()).getJSONObject("archival_scale")
        assertFalse(stored.has("target_id"))
        assertTrue(runCatching {
            ArchivalMetadataStore.record(manifest, 100.0, 150.0, ScaleAuthority.COPLANAR_TARGET, "  ")
        }.isFailure)
        ArchivalMetadataStore.record(manifest, 100.0, 150.0, ScaleAuthority.COPLANAR_TARGET, " target-7 ")
        assertEquals("target-7", JSONObject(manifest.readText()).getJSONObject("archival_scale").getString("target_id"))
    }

    fun testRejectsInfiniteDimensionsAndMissingPreviewWithoutChangingTheManifest() {
        val manifest = createScan("review")
        val before = manifest.readBytes()
        assertTrue(runCatching {
            ArchivalMetadataStore.record(
                manifest, Double.POSITIVE_INFINITY, 100.0, ScaleAuthority.CONFIRMED_DIMENSIONS, null,
            )
        }.isFailure)
        assertTrue(before.contentEquals(manifest.readBytes()))

        File(directory, "derivatives/active.jpg").delete()
        val failure = runCatching {
            ArchivalMetadataStore.record(manifest, 100.0, 150.0, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
        }.exceptionOrNull()
        requireNotNull(failure)
        assertTrue(failure.message.orEmpty().contains("could not be measured"))
        assertTrue(before.contentEquals(manifest.readBytes()))
    }

    fun testAcceptedScanRejectsRecordingAndClearingPhysicalScale() {
        val manifest = createScan("accepted")
        val before = manifest.readBytes()
        assertTrue(runCatching {
            ArchivalMetadataStore.record(manifest, 100.0, 150.0, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
        }.isFailure)
        assertTrue(runCatching { ArchivalMetadataStore.clear(manifest) }.isFailure)
        assertTrue(before.contentEquals(manifest.readBytes()))
    }

    private fun createScan(state: String): File {
        val preview = File(directory, "derivatives/active.jpg")
        check(preview.parentFile?.mkdirs() == true)
        val bitmap = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF336699.toInt())
        preview.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        bitmap.recycle()
        val record = JSONObject()
            .put("scan_id", "test-scale-scan")
            .put("state", state)
            .put("created_utc", "2026-12-28T12:34:56Z")
            .put("working_image_path", "working/fused.png")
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
        if (state == "accepted") record.put("accepted_utc", "2026-12-28T12:35:00Z")
        return File(directory, "scan.json").apply { writeText(record.toString()) }
    }
}
