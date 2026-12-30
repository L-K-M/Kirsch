package ch.lkmc.kirsch.sharing

import java.io.File

/** Bounded cache staging for JPEGs offered to share targets. */
internal object ShareStore {
    const val DIRECTORY = "shares"
    private const val PREFIX = "share-"
    private val SHARE_NAME = Regex("share-[A-Za-z0-9-]+\\.jpg")

    const val MAX_FILES = 6
    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    fun isShareName(name: String): Boolean = SHARE_NAME.matches(name)

    fun displayName(stagedName: String): String = stagedName.removePrefix(PREFIX)

    fun newStagedFile(directory: File, requestedName: String): File {
        require(requestedName.endsWith(".jpg", ignoreCase = true)) { "Only JPEG shares are staged" }
        val stem = requestedName.removeSuffix(".jpg").removeSuffix(".JPG")
        require(stem.isNotEmpty() && stem.all { it.isLetterOrDigit() || it == '-' }) { "Invalid share file name" }
        var counter = 1
        while (true) {
            val suffix = if (counter == 1) "" else "-$counter"
            val candidate = File(directory, "$PREFIX$stem$suffix.jpg")
            if (!candidate.exists()) return candidate
            counter++
        }
    }

    /** Deletes all but the newest [MAX_FILES] share copies, and any older than [MAX_AGE_MS]. */
    fun prune(directory: File, now: Long = System.currentTimeMillis()) {
        val files = directory.listFiles()
            ?.filter { it.isFile && isShareName(it.name) }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        files.forEachIndexed { index, file ->
            if (index >= MAX_FILES || now - file.lastModified() > MAX_AGE_MS) file.delete()
        }
    }
}
