package ch.lkmc.kirsch.capture

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Writes capture files atomically while computing their SHA-256 so the
 * capture IO path does not re-read every frame from storage to build the
 * manifest.
 */
internal object CaptureFiles {
    data class Written(val file: File, val sha256: String, val bytes: Long)

    fun writeAtomically(destination: File, writeBody: (OutputStream) -> Unit): Written {
        val directory = destination.parentFile ?: error("Capture file has no parent directory: $destination")
        check(!destination.exists()) { "Refusing to overwrite $destination" }
        val temporary = File(directory, "${destination.name}.partial")
        val sha256: String
        val bytes: Long
        try {
            val written = FileOutputStream(temporary).use { file ->
                val hashing = HashingOutputStream(file)
                writeBody(hashing)
                hashing.flush()
                file.fd.sync()
                hashing.bytes to hashing.hexDigest()
            }
            bytes = written.first
            sha256 = written.second
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
        try {
            moveAtomically(temporary, destination)
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
        return Written(destination, sha256, bytes)
    }

    fun writeBytesAtomically(destination: File, bytes: ByteArray): Written =
        writeAtomically(destination) { output -> output.write(bytes) }

    fun writeJsonAtomically(destination: File, value: org.json.JSONObject): Written =
        writeBytesAtomically(destination, (value.toString(2) + "\n").toByteArray(Charsets.UTF_8))

    private fun moveAtomically(source: File, destination: File) {
        check(!destination.exists()) { "Refusing to overwrite $destination" }
        check(source.renameTo(destination)) { "Unable to finalize $destination" }
    }

    private class HashingOutputStream(private val out: OutputStream) : OutputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            digest.update(b.toByte())
            bytes += 1
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            digest.update(b, off, len)
            bytes += len
        }

        override fun flush() = out.flush()

        override fun close() = out.close()

        fun hexDigest(): String = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }
}
