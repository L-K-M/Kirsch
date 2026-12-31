package ch.lkmc.kirsch.scan

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import ch.lkmc.kirsch.derivative.DerivativeStore
import java.io.File
import java.util.UUID
import org.json.JSONObject

/** Exports a chosen immutable derivative without retaining a review Activity. */
internal class ScanGalleryExporter(context: Context) {
    private val context = context.applicationContext

    fun save(manifest: File, relativePath: String): File {
        val (record, source) = ScanManifestStore.locked {
            val record = JSONObject(manifest.readText())
            require(record.getString("state") == "review") { "Only a scan in review can be saved" }
            require(relativePath.endsWith(".jpg", ignoreCase = true)) { "Only a scan JPEG can be saved" }
            val source = ScanPaths.resolve(requireNotNull(manifest.parentFile), relativePath, "Export source")
            require(source.isFile) { "Export source is missing: $relativePath" }
            record to source
        }
        // Publish outside the manifest lock. A losing acceptance race removes
        // its gallery copy so a concurrent save cannot leave a duplicate.
        val galleryUri = exportToGallery(record, source, relativePath)
        try {
            DerivativeStore.accept(manifest, galleryUri.toString(), relativePath)
        } catch (error: Throwable) {
            context.contentResolver.delete(galleryUri, null, null)
            throw error
        }
        return manifest
    }

    private fun exportToGallery(record: JSONObject, source: File, relativePath: String): Uri {
        // The gallery copy gets a human-readable name and real timestamps;
        // the machine scan_id stays in EXIF ImageDescription for provenance.
        val takenMs = ScanExportMetadata.takenMs(record)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, ScanExportMetadata.fileName(takenMs))
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Kirsch")
            put(MediaStore.Images.Media.DATE_TAKEN, takenMs)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val staged = stageWithExif(source, record, relativePath, takenMs)
        try {
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = context.contentResolver.insert(collection, values)
                ?: error("The photo library rejected the scan")
            try {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    staged.inputStream().use { input -> input.copyTo(output) }
                } ?: error("Could not write to the photo library")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                check(context.contentResolver.update(uri, values, null, null) == 1) {
                    "The photo library could not publish the scan"
                }
            } catch (error: Throwable) {
                context.contentResolver.delete(uri, null, null)
                throw error
            }
            return uri
        } finally {
            staged.delete()
        }
    }

    /**
     * Copies the export source into cache and stamps provenance EXIF before
     * the bytes leave app storage. The on-disk derivative itself stays untouched
     * (its recorded hash must not change).
     */
    private fun stageWithExif(source: File, record: JSONObject, relativePath: String, takenMs: Long): File {
        val staged = File(context.cacheDir, "gallery-export-${UUID.randomUUID()}.jpg")
        try {
            source.copyTo(staged, overwrite = true)
            ScanExportMetadata.stampJpeg(context, staged, record, relativePath, takenMs)
            return staged
        } catch (error: Throwable) {
            staged.delete()
            throw error
        }
    }

}
