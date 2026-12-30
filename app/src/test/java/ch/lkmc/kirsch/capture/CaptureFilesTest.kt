package ch.lkmc.kirsch.capture

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureFilesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun streamsBytesWhileHashingWithoutReReading() {
        val destination = File(temporary.root, "frame.i420")
        val first = byteArrayOf(1, 2, 3, 4)
        val second = byteArrayOf(5, 6, 7)

        val written = CaptureFiles.writeAtomically(destination) { output ->
            output.write(first)
            output.write(second, 1, 2)
        }

        val expected = first + second.copyOfRange(1, 3)
        assertArrayEquals(expected, destination.readBytes())
        assertEquals(expected.size.toLong(), written.bytes)
        assertEquals(sha256(expected), written.sha256)
        assertFalse(File(temporary.root, "frame.i420.partial").exists())
    }

    @Test
    fun writeBytesAtomicallyMatchesTheManifestDigest() {
        val destination = File(temporary.root, "camera.json")
        val bytes = "{\"schema\":\"test\"}\n".toByteArray()

        val written = CaptureFiles.writeBytesAtomically(destination, bytes)

        assertArrayEquals(bytes, destination.readBytes())
        assertEquals(sha256(bytes), written.sha256)
        assertEquals(bytes.size.toLong(), written.bytes)
    }

    @Test
    fun failedWriteDeletesThePartialFileAndLeavesNoDestination() {
        val destination = File(temporary.root, "frame.i420")

        assertThrows(IOException::class.java) {
            CaptureFiles.writeAtomically(destination) { output ->
                output.write(byteArrayOf(1, 2))
                throw IOException("disk full")
            }
        }

        assertFalse(destination.exists())
        assertFalse(File(temporary.root, "frame.i420.partial").exists())
    }

    @Test
    fun refusesToOverwriteAnExistingCaptureFile() {
        val destination = File(temporary.root, "frame.i420")
        destination.writeBytes(byteArrayOf(9, 9))

        assertThrows(IllegalStateException::class.java) {
            CaptureFiles.writeBytesAtomically(destination, byteArrayOf(1, 2))
        }

        assertArrayEquals(byteArrayOf(9, 9), destination.readBytes())
        assertFalse(File(temporary.root, "frame.i420.partial").exists())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
