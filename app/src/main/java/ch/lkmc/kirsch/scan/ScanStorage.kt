package ch.lkmc.kirsch.scan

import android.content.Context
import java.io.File
import java.nio.file.Files

/** Reports what retained captures and scan products occupy on disk. */
object ScanStorage {
    data class Usage(val captureBytes: Long, val scanBytes: Long) {
        val totalBytes: Long get() = captureBytes + scanBytes
    }

    fun usage(context: Context): Usage {
        val applicationContext = context.applicationContext
        val captures = applicationContext.getExternalFilesDir("captures")
            ?: File(applicationContext.filesDir, "captures")
        return Usage(
            captureBytes = directoryBytes(captures),
            scanBytes = directoryBytes(ScanProcessor(applicationContext).scanRoot()),
        )
    }

    /** Regular-file bytes below [directory], without following symlinks. */
    fun directoryBytes(directory: File): Long {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) return 0L
        var total = 0L
        val pending = ArrayDeque<File>()
        pending.add(directory)
        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                when {
                    child.isDirectory -> pending.add(child)
                    child.isFile -> total += child.length()
                }
            }
        }
        return total
    }
}
