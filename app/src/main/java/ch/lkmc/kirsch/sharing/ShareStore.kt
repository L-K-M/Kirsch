package ch.lkmc.kirsch.sharing

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Bounded cache staging for JPEGs offered to share targets. Every export gets
 * a random token in its completed file name, so a URI that survives cleanup
 * never points at a different image. Pending writes use separate names and
 * are ignored by pruning until committed.
 */
internal object ShareStore {
    const val DIRECTORY = "shares"
    private const val COMPLETED_PREFIX = "share-"
    private const val PENDING_PREFIX = ".pending-"
    private const val TOKEN_LENGTH = 32
    private val TOKEN = Regex("[0-9a-f]{32}")
    private val COMPLETED_NAME = Regex("share-[0-9a-f]{32}-[A-Za-z0-9-]+\\.jpg")
    private val PENDING_NAME = Regex("\\.pending-[0-9a-f]{32}\\.jpg")

    const val MAX_FILES = 6
    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    data class Pending(val token: String, val file: File, val displayName: String)

    fun isShareName(name: String): Boolean = COMPLETED_NAME.matches(name)

    fun isPendingName(name: String): Boolean = PENDING_NAME.matches(name)

    fun displayName(stagedName: String): String {
        val rest = stagedName.removePrefix(COMPLETED_PREFIX)
        val separator = rest.indexOf('-')
        return if (separator == TOKEN_LENGTH) rest.substring(separator + 1) else rest
    }

    @Synchronized
    fun prepare(directory: File, requestedName: String, token: String = newToken()): Pending {
        require(requestedName.endsWith(".jpg", ignoreCase = true)) { "Only JPEG shares are staged" }
        val normalized = if (requestedName.endsWith(".JPG")) {
            requestedName.dropLast(4) + ".jpg"
        } else {
            requestedName
        }
        val stem = normalized.removeSuffix(".jpg")
        require(stem.isNotEmpty() && stem.all { it.isLetterOrDigit() || it == '-' }) {
            "Invalid share file name"
        }
        require(TOKEN.matches(token)) { "Invalid share token" }
        check(directory.mkdirs() || directory.isDirectory) { "Share staging directory is unavailable" }
        // A killed process cannot discard its own unfinished copy.
        pruneStalePending(directory, System.currentTimeMillis())
        val pending = File(directory, "$PENDING_PREFIX$token.jpg")
        check(pending.createNewFile()) { "Share staging slot is already in use" }
        return Pending(token, pending, normalized)
    }

    @Synchronized
    fun commit(pending: Pending, now: Long = System.currentTimeMillis()): File {
        val directory = pending.file.parentFile ?: error("Share staging directory is missing")
        check(pending.file.isFile) { "The staged share is missing" }
        pruneCompleted(directory, now, reserve = 1)
        val destination = File(directory, "$COMPLETED_PREFIX${pending.token}-${pending.displayName}")
        try {
            try {
                Files.move(pending.file.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(pending.file.toPath(), destination.toPath())
            }
        } catch (error: Throwable) {
            throw IllegalStateException("The staged share could not be completed", error)
        }
        return destination
    }

    fun discard(pending: Pending) {
        pending.file.delete()
    }

    @Synchronized
    fun prune(directory: File, now: Long = System.currentTimeMillis()) {
        pruneCompleted(directory, now, reserve = 0)
        pruneStalePending(directory, now)
    }

    private fun pruneCompleted(directory: File, now: Long, reserve: Int) {
        val files = directory.listFiles()
            ?.filter { it.isFile && isShareName(it.name) }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        val keep = (MAX_FILES - reserve).coerceAtLeast(0)
        files.forEachIndexed { index, file ->
            if (index >= keep || now - file.lastModified() > MAX_AGE_MS) file.delete()
        }
    }

    private fun pruneStalePending(directory: File, now: Long) {
        directory.listFiles()
            ?.filter { it.isFile && isPendingName(it.name) }
            ?.forEach { file ->
                if (now - file.lastModified() > MAX_AGE_MS) file.delete()
            }
    }

    private fun newToken(): String = UUID.randomUUID().toString().replace("-", "")
}
