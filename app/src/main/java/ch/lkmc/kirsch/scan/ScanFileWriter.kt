package ch.lkmc.kirsch.scan

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Writes scan storage through a hidden sibling and publishes it with an atomic
 * move. A failed or interrupted write leaves the previous file intact and
 * removes its own temporary bytes. Temporary names keep the final extension
 * because image encoders choose their format from the last extension.
 */
internal object ScanFileWriter {
    private const val STALE_TEMPORARY_AGE_MS = 10 * 60 * 1000L
    private const val UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val activeTemporaries = ConcurrentHashMap.newKeySet<String>()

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
     * complete. Old writer-owned partial files for the same destination come
     * from an interrupted write and are removed before trying again; recent or
     * active temporaries are left alone.
     */
    fun write(destination: File, failureMessage: String, write: (File) -> Boolean) {
        val parent = requireNotNull(destination.parentFile) { "File has no parent directory: ${destination.path}" }
        check(parent.mkdirs() || parent.isDirectory) { "Unable to create directory: $parent" }
        removeStalePartials(destination, parent)
        val temporary = temporaryFor(destination, parent)
        activeTemporaries.add(temporary.absolutePath)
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
            activeTemporaries.remove(temporary.absolutePath)
        }
    }

    private fun temporaryFor(destination: File, parent: File): File {
        val suffix = destination.extension.takeIf(String::isNotEmpty)?.let { ".$it" }.orEmpty()
        return File(parent, ".${destination.nameWithoutExtension}.${UUID.randomUUID()}.partial$suffix")
    }

    private fun removeStalePartials(destination: File, parent: File) {
        val owned = ownedTemporaryPattern(destination)
        val cutoff = System.currentTimeMillis() - STALE_TEMPORARY_AGE_MS
        parent.listFiles()?.forEach { file ->
            if (file.isFile &&
                owned.matches(file.name) &&
                file.absolutePath !in activeTemporaries &&
                file.lastModified() < cutoff
            ) {
                file.delete()
            }
        }
    }

    private fun ownedTemporaryPattern(destination: File): Regex {
        val suffix = destination.extension.takeIf(String::isNotEmpty)?.let { ".partial.$it" } ?: ".partial"
        val prefix = Regex.escape(".${destination.nameWithoutExtension}.")
        return Regex("^$prefix$UUID_PATTERN${Regex.escape(suffix)}$")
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
