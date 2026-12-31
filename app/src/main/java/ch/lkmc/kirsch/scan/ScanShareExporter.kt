package ch.lkmc.kirsch.scan

import android.content.Context
import android.net.Uri
import ch.lkmc.kirsch.sharing.ShareFileProvider
import ch.lkmc.kirsch.sharing.ShareStore
import java.io.File

/** Stages the selected scan JPEG in cache and returns a shareable content URI. */
internal class ScanShareExporter(context: Context) {
    private val context = context.applicationContext

    data class Staged(val uri: Uri, val file: File)

    fun stage(manifest: File, relativePath: String): Staged {
        val record = ScanManifestStore.read(manifest)
        require(record.optString("state") in setOf("review", "accepted")) {
            "Only a ready or saved scan can be shared"
        }
        require(relativePath.endsWith(".jpg", ignoreCase = true)) { "Only a scan JPEG can be shared" }
        val graph = record.optJSONArray("derivatives")
        if (graph != null) {
            for (index in 0 until graph.length()) {
                val entry = graph.optJSONObject(index) ?: continue
                if (entry.optString("path") != relativePath) continue
                val type = entry.optString("media_type")
                require(type.isEmpty() || type == "image/jpeg") { "Only a scan JPEG can be shared" }
                break
            }
        }
        val root = requireNotNull(manifest.parentFile)
        val source = ScanPaths.resolve(root, relativePath, "Shared scan")
        require(source.isFile) { "The scan image is missing from storage" }
        val takenMs = ScanExportMetadata.takenMs(record)
        val directory = File(context.cacheDir, ShareStore.DIRECTORY)
        val pending = ShareStore.prepare(directory, ScanExportMetadata.fileName(takenMs))
        return try {
            source.copyTo(pending.file, overwrite = true)
            ScanExportMetadata.stampJpeg(context, pending.file, record, relativePath, takenMs)
            val staged = ShareStore.commit(pending)
            Staged(ShareFileProvider.uri(context, staged), staged)
        } catch (error: Throwable) {
            ShareStore.discard(pending)
            if (error is IllegalArgumentException) throw error
            throw IllegalStateException("The scan could not be prepared for sharing", error)
        }
    }
}
