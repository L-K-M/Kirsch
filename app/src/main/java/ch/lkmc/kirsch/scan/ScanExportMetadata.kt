package ch.lkmc.kirsch.scan

import android.content.Context
import android.graphics.BitmapFactory
import android.media.ExifInterface
import ch.lkmc.kirsch.archival.ExportResolution
import ch.lkmc.kirsch.archival.ScaleAuthority
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * Stamps a staged copy of a scan JPEG with creation time, software, scan ID
 * and, when a traceable physical scale exists, the print resolution. The
 * derivative in scan storage is never modified.
 */
internal object ScanExportMetadata {
    fun takenMs(record: JSONObject): Long =
        runCatching { Instant.parse(record.getString("created_utc")).toEpochMilli() }
            .getOrDefault(System.currentTimeMillis())

    fun fileName(takenMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(takenMs))
        return "Kirsch-$stamp.jpg"
    }

    fun stampJpeg(
        context: Context,
        staged: File,
        record: JSONObject,
        relativePath: String,
        takenMs: Long,
    ) {
        val exif = ExifInterface(staged.absolutePath)
        exif.setAttribute(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.ROOT).format(Date(takenMs)),
        )
        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Kirsch ${versionName.orEmpty()}".trim())
        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, record.getString("scan_id"))
        resolution(staged, record, relativePath)?.let { resolution ->
            val x = resolution.xRational
            val y = resolution.yRational
            if (x != null && y != null) {
                exif.setAttribute(ExifInterface.TAG_X_RESOLUTION, x)
                exif.setAttribute(ExifInterface.TAG_Y_RESOLUTION, y)
                exif.setAttribute(ExifInterface.TAG_RESOLUTION_UNIT, "2")
            }
        }
        exif.saveAttributes()
    }

    private fun resolution(staged: File, record: JSONObject, relativePath: String): ExportResolution? {
        val scale = record.optJSONObject("archival_scale") ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(staged.absolutePath, bounds)
        val manifestRotation = record.optInt("output_rotation_quarter_turns", 0)
        var sourceRotation = manifestRotation
        val derivatives = record.optJSONArray("derivatives")
        if (derivatives != null) {
            for (index in derivatives.length() - 1 downTo 0) {
                val entry = derivatives.optJSONObject(index) ?: continue
                if (entry.optString("path") != relativePath) continue
                if (entry.has("output_rotation_quarter_turns")) {
                    sourceRotation = entry.optInt("output_rotation_quarter_turns")
                }
                break
            }
        }
        return ExportResolution.derive(
            authority = ScaleAuthority.fromManifestValue(scale.optString("authority")),
            physicalWidthMm = scale.optDouble("physical_width_mm", Double.NaN),
            physicalHeightMm = scale.optDouble("physical_height_mm", Double.NaN),
            sourcePixelWidth = bounds.outWidth,
            sourcePixelHeight = bounds.outHeight,
            manifestRotation = manifestRotation,
            sourceRotation = sourceRotation,
        )
    }
}
