package ch.lkmc.kirsch.scan

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanFileWriterTest {
    private fun tempDirectory(): File = Files.createTempDirectory("scan-file-writer-test").toFile()

    private fun File.partials(): List<String> =
        listFiles().orEmpty().filter { it.name.endsWith(".partial") }.map(File::getName)

    @Test
    fun publishesBytesAndReplacesExistingFileWithoutTemporaryLeftovers() {
        val root = tempDirectory()
        try {
            val destination = File(root, "scan.json")
            ScanFileWriter.writeBytes(destination, "first\n".toByteArray())
            assertEquals("first\n", destination.readText())

            ScanFileWriter.writeBytes(destination, "second\n".toByteArray())
            assertEquals("second\n", destination.readText())
            assertTrue(root.partials().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun removesOnlyStalePartialsForTheSameDestination() {
        val root = tempDirectory()
        try {
            val destination = File(root, "scan.json")
            val stale = File(root, ".scan.json.old.partial").apply { writeText("stale") }
            val unrelated = File(root, ".other.json.old.partial").apply { writeText("keep") }
            ScanFileWriter.writeBytes(destination, "fresh\n".toByteArray())
            assertFalse(stale.exists())
            assertTrue(unrelated.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedWriterLeavesExistingFileIntactAndRemovesItsTemporary() {
        val root = tempDirectory()
        try {
            val destination = File(root, "scan.json").apply { writeText("existing\n") }
            val error = assertThrows(IOException::class.java) {
                ScanFileWriter.write(destination, "write failed") { temporary ->
                    temporary.writeText("partial")
                    false
                }
            }
            assertEquals("write failed", error.message)
            assertEquals("existing\n", destination.readText())
            assertTrue(root.partials().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun throwingWriterCleansTemporaryAndKeepsExistingFile() {
        val root = tempDirectory()
        try {
            val destination = File(root, "scan.json").apply { writeText("existing\n") }
            assertThrows(IOException::class.java) {
                ScanFileWriter.write(destination, "write failed") { temporary ->
                    temporary.writeText("partial")
                    throw IllegalStateException("encoder failed")
                }
            }
            assertEquals("existing\n", destination.readText())
            assertTrue(root.partials().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedMoveRemovesTemporaryAndPreservesUnreplaceableDestination() {
        val root = tempDirectory()
        try {
            val destination = File(root, "scan.json").apply { mkdirs() }
            val child = File(destination, "keep.txt").apply { writeText("keep") }
            assertThrows(IOException::class.java) {
                ScanFileWriter.write(destination, "write failed") { temporary ->
                    temporary.writeText("candidate")
                    true
                }
            }
            assertTrue(child.isFile)
            assertTrue(root.partials().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
