package ch.lkmc.kirsch.scan

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class ScanStorageTest {
    private fun tempDirectory(): File = Files.createTempDirectory("scan-storage-test").toFile()

    @Test
    fun missingDirectoryUsesNoBytes() {
        val root = tempDirectory()
        try {
            assertEquals(0L, ScanStorage.directoryBytes(File(root, "absent")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sumsRegularFilesInNestedDirectories() {
        val root = tempDirectory()
        try {
            File(root, "capture.json").writeBytes(ByteArray(12))
            val frames = File(root, "frames").apply { mkdirs() }
            File(frames, "frame-00.i420").writeBytes(ByteArray(100))
            val nested = File(root, "working/nested").apply { mkdirs() }
            File(nested, ".fused.png.partial").writeBytes(ByteArray(7))
            assertEquals(119L, ScanStorage.directoryBytes(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ignoresSymbolicLinksToFilesAndDirectories() {
        val root = tempDirectory()
        val outside = tempDirectory()
        try {
            val outsideFile = File(outside, "outside.bin").apply { writeBytes(ByteArray(50)) }
            File(root, "kept.bin").writeBytes(ByteArray(5))
            Files.createSymbolicLink(File(root, "linked-file.bin").toPath(), outsideFile.toPath())
            Files.createSymbolicLink(File(root, "linked-dir").toPath(), outside.toPath())
            assertEquals(5L, ScanStorage.directoryBytes(root))
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }
}
