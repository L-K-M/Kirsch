package ch.lkmc.kirsch.sharing

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves only staged share JPEGs from the app cache. The provider is not
 * exported; a receiving app gets a temporary read grant for one URI.
 */
class ShareFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = if (fileFor(uri) != null) "image/jpeg" else null

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val file = fileFor(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(
                columns.map { column ->
                    when (column) {
                        OpenableColumns.DISPLAY_NAME -> ShareStore.displayName(file.name)
                        OpenableColumns.SIZE -> file.length()
                        else -> null
                    }
                },
            )
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Shared scans are read-only")
        val file = fileFor(uri) ?: throw FileNotFoundException("No shared scan at $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Shared scans are read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Shared scans are read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("Shared scans are read-only")

    private fun fileFor(uri: Uri): File? {
        val context = context ?: return null
        if (uri.authority != authority(context)) return null
        if (uri.pathSegments.size != 1) return null
        val name = uri.pathSegments.single()
        if (!ShareStore.isShareName(name)) return null
        val directory = File(context.cacheDir, ShareStore.DIRECTORY).canonicalFile
        val file = File(directory, name).canonicalFile
        if (file.parentFile != directory || !file.isFile) return null
        return file
    }

    companion object {
        fun authority(context: Context): String = "${context.packageName}.shares"

        fun uri(context: Context, file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(authority(context))
            .appendPath(file.name)
            .build()
    }
}
