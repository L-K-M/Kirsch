package ch.lkmc.kirsch.sharing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.test.InstrumentationTestCase
import ch.lkmc.kirsch.scan.ScanGalleryExporter
import ch.lkmc.kirsch.scan.ScanShareExporter
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

@Suppress("DEPRECATION")
class ScanExportTest : InstrumentationTestCase() {
    private lateinit var directory: File
    private val galleryUris = mutableListOf<Uri>()
    private val stagedFiles = mutableListOf<File>()

    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "export-test-${UUID.randomUUID()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        val context = instrumentation.targetContext
        galleryUris.forEach { context.contentResolver.delete(it, null, null) }
        stagedFiles.forEach(File::delete)
        directory.deleteRecursively()
        super.tearDown()
    }

    fun testGalleryExportStampsRecordedResolutionWithoutChangingSourceOrManifest() {
        val manifest = createScan(
            state = "review",
            width = 600,
            height = 400,
            scale = JSONObject()
                .put("recorded_utc", "2026-12-28T12:00:00Z")
                .put("authority", "confirmed-dimensions")
                .put("physical_width_mm", 254.0)
                .put("physical_height_mm", 169.33333333333334)
                .put("pixel_width", 600)
                .put("pixel_height", 400)
                .put("sampling_frequency_ppi_x", 60.0)
                .put("sampling_frequency_ppi_y", 60.0)
                .put("claim", "sampling-frequency-from-confirmed-physical-scale")
                .put("delivered_resolution_claimed", false),
        )
        val beforeManifest = manifest.manifest.readBytes()
        val beforeSource = manifest.preview.readBytes()
        val context = instrumentation.targetContext
        ScanGalleryExporter(context).save(manifest.manifest, "derivatives/active.jpg")
        val record = JSONObject(manifest.manifest.readText())
        val uri = Uri.parse(record.getJSONObject("extensions").getString("gallery_uri"))
        galleryUris += uri
        val exported = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
        val exif = ExifInterface(ByteArrayInputStream(exported))
        assertEquals("test-scan", exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION))
        assertTrue(exif.getAttribute(ExifInterface.TAG_SOFTWARE).orEmpty().startsWith("Kirsch"))
        assertNotNull(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals(60.0, exif.getAttributeDouble(ExifInterface.TAG_X_RESOLUTION, 0.0), 0.001)
        assertEquals(60.0, exif.getAttributeDouble(ExifInterface.TAG_Y_RESOLUTION, 0.0), 0.001)
        assertEquals("2", exif.getAttribute(ExifInterface.TAG_RESOLUTION_UNIT))
        assertTrue("Source derivative must stay byte-identical", beforeSource.contentEquals(manifest.preview.readBytes()))
        assertFalse("Manifest must change only by accepting the scan", beforeManifest.contentEquals(manifest.manifest.readBytes()))
        assertEquals("accepted", record.getString("state"))
    }

    fun testGalleryExportOmitsResolutionForAnInvalidScale() {
        val manifest = createScan(
            state = "review",
            width = 64,
            height = 48,
            scale = JSONObject()
                .put("recorded_utc", "2026-12-28T12:00:00Z")
                .put("authority", "confirmed-dimensions")
                .put("physical_width_mm", 0.0)
                .put("physical_height_mm", 100.0)
                .put("pixel_width", 64)
                .put("pixel_height", 48)
                .put("sampling_frequency_ppi_x", 10.0)
                .put("sampling_frequency_ppi_y", 10.0)
                .put("claim", "sampling-frequency-from-confirmed-physical-scale")
                .put("delivered_resolution_claimed", false),
        )
        val context = instrumentation.targetContext
        ScanGalleryExporter(context).save(manifest.manifest, "derivatives/active.jpg")
        val uri = Uri.parse(JSONObject(manifest.manifest.readText()).getJSONObject("extensions").getString("gallery_uri"))
        galleryUris += uri
        val exported = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
        val exif = ExifInterface(ByteArrayInputStream(exported))
        assertNull(exif.getAttribute(ExifInterface.TAG_X_RESOLUTION))
        assertNull(exif.getAttribute(ExifInterface.TAG_Y_RESOLUTION))
        assertNull(exif.getAttribute(ExifInterface.TAG_RESOLUTION_UNIT))
    }

    fun testGalleryExportRejectsMissingOutsideAndNonJpegSourcesBeforeAccepting() {
        val outside = File(directory.parentFile, "outside-${UUID.randomUUID()}.jpg")
        writeJpeg(outside, 32, 24)
        try {
            val traversal = createScan(
                state = "review",
                width = 32,
                height = 24,
                previewPath = "../${outside.name}",
            )
            val beforeTraversal = traversal.manifest.readBytes()
            assertTrue(runCatching {
                ScanGalleryExporter(instrumentation.targetContext).save(traversal.manifest, "../${outside.name}")
            }.isFailure)
            assertTrue(beforeTraversal.contentEquals(traversal.manifest.readBytes()))

            val missing = createScan(state = "review", width = 32, height = 24)
            missing.preview.delete()
            assertTrue(runCatching {
                ScanGalleryExporter(instrumentation.targetContext).save(missing.manifest, "derivatives/active.jpg")
            }.isFailure)
            assertEquals("review", JSONObject(missing.manifest.readText()).getString("state"))

            val nonJpeg = createScan(state = "review", width = 32, height = 24)
            File(nonJpeg.root, "derivatives/active.png").writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(runCatching {
                ScanGalleryExporter(instrumentation.targetContext).save(nonJpeg.manifest, "derivatives/active.png")
            }.isFailure)
            assertEquals("review", JSONObject(nonJpeg.manifest.readText()).getString("state"))
        } finally {
            outside.delete()
        }
    }

    fun testSharingOmitsResolutionWhenTheCoplanarTargetIsMissing() {
        val scan = createScan(
            state = "review", width = 600, height = 400,
            scale = JSONObject()
                .put("authority", "coplanar-target")
                .put("physical_width_mm", 254.0)
                .put("physical_height_mm", 169.33),
        )
        val staged = ScanShareExporter(instrumentation.targetContext)
            .stage(scan.manifest, "derivatives/active.jpg")
        stagedFiles += staged.file
        assertNull(ExifInterface(staged.file.absolutePath).getAttribute(ExifInterface.TAG_X_RESOLUTION))
    }

    fun testShareStagesAReadOnlyProviderCopyWithProvenanceAndResolution() {
        val manifest = createScan(
            state = "review",
            width = 600,
            height = 400,
            scale = JSONObject()
                .put("recorded_utc", "2026-12-28T12:00:00Z")
                .put("authority", "confirmed-dimensions")
                .put("physical_width_mm", 254.0)
                .put("physical_height_mm", 169.33333333333334)
                .put("pixel_width", 600)
                .put("pixel_height", 400)
                .put("sampling_frequency_ppi_x", 60.0)
                .put("sampling_frequency_ppi_y", 60.0)
                .put("claim", "sampling-frequency-from-confirmed-physical-scale")
                .put("delivered_resolution_claimed", false),
        )
        val beforeManifest = manifest.manifest.readBytes()
        val source = manifest.preview
        val beforeSource = source.readBytes()
        val context = instrumentation.targetContext
        val staged = ScanShareExporter(context).stage(manifest.manifest, "derivatives/active.jpg")
        stagedFiles += staged.file
        assertEquals(ShareFileProvider.authority(context), staged.uri.authority)
        assertTrue(ShareStore.isShareName(staged.file.name))
        assertTrue(beforeSource.contentEquals(source.readBytes()))
        assertTrue(beforeManifest.contentEquals(manifest.manifest.readBytes()))
        assertEquals("image/jpeg", context.contentResolver.getType(staged.uri))
        val shared = requireNotNull(context.contentResolver.openInputStream(staged.uri)).use { it.readBytes() }
        assertNotNull(BitmapFactory.decodeByteArray(shared, 0, shared.size))
        val exif = ExifInterface(ByteArrayInputStream(shared))
        assertEquals("test-scan", exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION))
        assertTrue(exif.getAttribute(ExifInterface.TAG_SOFTWARE).orEmpty().startsWith("Kirsch"))
        assertNotNull(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals(60.0, exif.getAttributeDouble(ExifInterface.TAG_X_RESOLUTION, 0.0), 0.001)
        assertEquals(60.0, exif.getAttributeDouble(ExifInterface.TAG_Y_RESOLUTION, 0.0), 0.001)
        assertEquals("2", exif.getAttribute(ExifInterface.TAG_RESOLUTION_UNIT))
        val cursor = requireNotNull(context.contentResolver.query(
            staged.uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
        ))
        cursor.use {
            it.moveToFirst()
            assertEquals(ShareStore.displayName(staged.file.name), it.getString(0))
            assertEquals(staged.file.length(), it.getLong(1))
        }
    }

    fun testShareStagingKeepsAFreshUriAfterCleanupWithTheSameCaptureTime() {
        val context = instrumentation.targetContext
        val manifest = createScan(state = "review", width = 64, height = 48, color = 0xFFCC2222.toInt())
        val first = ScanShareExporter(context).stage(manifest.manifest, "derivatives/active.jpg")
        stagedFiles += first.file
        val firstPixels = requireNotNull(context.contentResolver.openInputStream(first.uri)).use { it.readBytes() }
        val shares = requireNotNull(first.file.parentFile)
        first.file.setLastModified(1_000L)
        ShareStore.prune(shares, now = 1_000L + ShareStore.MAX_AGE_MS + 1L)
        assertFalse(first.file.exists())
        assertTrue("A cleaned-up share URI must not resolve again", runCatching {
            context.contentResolver.openInputStream(first.uri)?.use { it.readBytes() }
        }.isFailure)

        writeJpeg(manifest.preview, 64, 48, 0xFF2222CC.toInt())
        val second = ScanShareExporter(context).stage(manifest.manifest, "derivatives/active.jpg")
        stagedFiles += second.file
        assertFalse(first.uri == second.uri)
        assertFalse(first.file.name == second.file.name)
        assertEquals(ShareStore.displayName(first.file.name), ShareStore.displayName(second.file.name))
        val secondPixels = requireNotNull(context.contentResolver.openInputStream(second.uri)).use { it.readBytes() }
        val firstCenter = centerPixel(firstPixels)
        val secondCenter = centerPixel(secondPixels)
        assertTrue("First share should hold the red image", Color.red(firstCenter) > Color.blue(firstCenter))
        assertTrue("Second share should hold the blue image, not rebind the old URI", Color.blue(secondCenter) > Color.red(secondCenter))
    }

    fun testShareStagesAcceptedScansAndRejectsMissingOutsideOrNonJpegSources() {
        val accepted = createScan(state = "accepted", width = 64, height = 48)
        val context = instrumentation.targetContext
        val staged = ScanShareExporter(context).stage(accepted.manifest, "derivatives/active.jpg")
        stagedFiles += staged.file
        assertTrue(staged.file.isFile)

        val outside = File(directory.parentFile, "share-outside-${UUID.randomUUID()}.jpg")
        writeJpeg(outside, 32, 24)
        try {
            val traversal = createScan(
                state = "review",
                width = 32,
                height = 24,
                previewPath = "../${outside.name}",
            )
            assertTrue(runCatching {
                ScanShareExporter(context).stage(traversal.manifest, "../${outside.name}")
            }.isFailure)
            val missing = createScan(state = "review", width = 32, height = 24)
            missing.preview.delete()
            assertTrue(runCatching {
                ScanShareExporter(context).stage(missing.manifest, "derivatives/active.jpg")
            }.isFailure)
            val nonJpeg = createScan(state = "review", width = 32, height = 24)
            File(nonJpeg.root, "derivatives/active.png").writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(runCatching {
                ScanShareExporter(context).stage(nonJpeg.manifest, "derivatives/active.png")
            }.isFailure)
        } finally {
            outside.delete()
        }
    }

    fun testShareProviderDeniesUntrustedNamesNonShareFilesAndWriteModes() {
        val manifest = createScan(state = "review", width = 64, height = 48)
        val context = instrumentation.targetContext
        val staged = ScanShareExporter(context).stage(manifest.manifest, "derivatives/active.jpg")
        stagedFiles += staged.file
        val authority = ShareFileProvider.authority(context)
        val privateFile = File(context.cacheDir, "not-a-share-${UUID.randomUUID()}.jpg").apply {
            writeBytes(byteArrayOf(1))
        }
        val pending = ShareStore.prepare(File(context.cacheDir, ShareStore.DIRECTORY), "Kirsch-pending.jpg")
        try {
            for (uri in listOf(
                Uri.parse("content://$authority/${privateFile.name}"),
                Uri.parse("content://$authority/${pending.file.name}"),
                Uri.parse("content://$authority/share-..%2F${privateFile.name}"),
                Uri.parse("content://$authority/share-missing.jpg"),
                Uri.parse("content://$authority/"),
                Uri.parse("content://$authority/share-valid.jpg/extra"),
            )) {
                assertNull(context.contentResolver.getType(uri))
                assertTrue("Denied $uri", runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.isFailure)
            }
            assertTrue("Shared files are read-only", runCatching {
                context.contentResolver.openFileDescriptor(staged.uri, "w")?.close()
            }.isFailure)
        } finally {
            ShareStore.discard(pending)
            privateFile.delete()
        }
    }

    private class Fixture(val manifest: File, val root: File, val preview: File)

    private fun createScan(
        state: String,
        width: Int,
        height: Int,
        scale: JSONObject? = null,
        previewPath: String = "derivatives/active.jpg",
        color: Int = 0xFF336699.toInt(),
    ): Fixture {
        val root = File(directory, "scan-${UUID.randomUUID()}").apply { mkdirs() }
        val preview = File(root, previewPath)
        preview.parentFile?.mkdirs()
        writeJpeg(preview, width, height, color)
        val suffix = previewPath.substringAfterLast('.', "jpg")
        val record = JSONObject()
            .put("scan_id", "test-scan")
            .put("state", state)
            .put("created_utc", "2026-12-28T12:34:56Z")
            .put("working_image_path", "working/fused.png")
            .put("preview_path", previewPath)
            .put("selected_quad", JSONObject().put("normalized_points", JSONArray(listOf(
                JSONArray(listOf(0.05, 0.05)), JSONArray(listOf(0.95, 0.05)),
                JSONArray(listOf(0.95, 0.95)), JSONArray(listOf(0.05, 0.95)),
            ))))
            .put("derivatives", JSONArray(listOf(
                JSONObject()
                    .put("path", previewPath)
                    .put("kind", "acquisition-master")
                    .put("media_type", if (suffix == "png") "image/png" else "image/jpeg"),
            )))
        scale?.let { record.put("archival_scale", it) }
        if (state == "accepted") {
            record.put("extensions", JSONObject()
                .put("gallery_uri", "content://media/external/images/media/1")
                .put("gallery_source_path", previewPath))
        }
        return Fixture(File(root, "scan.json").apply { writeText(record.toString()) }, root, preview)
    }

    private fun centerPixel(bytes: ByteArray): Int {
        val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            return image.getPixel(image.width / 2, image.height / 2)
        } finally {
            image.recycle()
        }
    }

    private fun writeJpeg(file: File, width: Int, height: Int, color: Int = 0xFF336699.toInt()) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        bitmap.recycle()
    }
}
