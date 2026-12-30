package ch.lkmc.kirsch.scan

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Writes scan storage through a hidden sibling and publishes it with an atomic
 * move. A failed or interrupted write leaves the previous file intact and
 * removes its own temporary bytes.
 */
internal object ScanFileWriter {
    fun writeBytes(destination: File, bytes: ByteArray) {
        write(destination, "Unable to write ${destination.name}") { temporary ->
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            true
        }
    }

    /**
     * [write] must finish [temporary] and return true only when the content is
     * complete. Existing partial files for the same destination come from an
     * earlier interrupted write and are removed before trying again.
     */
    fun write(destination: File, failureMessage: String, write: (File) -> Boolean) {
        val parent = requireNotNull(destination.parentFile) { "File has no parent directory: ${destination.path}" }
        check(parent.mkdirs() || parent.isDirectory) { "Unable to create directory: $parent" }
        removeStalePartials(destination)
        val temporary = File(parent, ".${destination.name}.${UUID.randomUUID()}.partial")
        try {
            val written = try {
                write(temporary)
            } catch (error: Throwable) {
                throw IOException(failureMessage, error)
            }
            if (!written) throw IOException(failureMessage)
            move(temporary, destination)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun removeStalePartials(destination: File) {
        val parent = destination.parentFile ?: return
        val prefix = ".${destination.name}."
        parent.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(prefix) && file.name.endsWith(".partial")) {
                file.delete()
            }
        }
    }

    private fun move(source: File, destination: File) {
        try {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
