package ch.lkmc.kirsch.scan

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanFileWriterTest {
    private fun tempDirectory(): File = Files.createTempDirectory("scan-file-writer-test").toFile()

    private fun File.temporaryEntries(): List<String> =
        listFiles().orEmpty().filter { it.name.contains(".partial") }.map(File::getName)

    private fun ownedTemporary(destination: File, uuid: String = UUID.randomUUID().toString()): String {
        val extension = destination.extension
        val suffix = if (extension.isEmpty()) "" else ".$extension"
        return ".${destination.nameWithoutExtension}.$uuid.partial$suffix"
    }

    private fun File.oldTimestamp(): File = apply {
        check(setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L))
    }

    @Test
    fun publishesBytesAndReplacesExistingFileWithoutTemporaryLeftovers() {
        val root = tempDirectory()
        try {
            val destination = File(root, "scan.json")
            ScanFileWriter.writeBytes(destination, "first\n".toByteArray())
            assertEquals("first\n", destination.readText())

            ScanFileWriter.writeBytes(destination, "second\n".toByteArray())
            assertEquals("second\n", destination.readText())
            assertTrue(root.temporaryEntries().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun temporaryNamesKeepFinalExtensionForEveryScanFormat() {
        val root = tempDirectory()
        try {
            val names = listOf(
                "fused.png",
                "acquisition-master.jpg",
                "acquisition-master.tif",
                "confidence.png",
                "failure.png",
                "scan.json",
            )
            for (name in names) {
                val destination = File(root, name)
                var temporaryName: String? = null
                ScanFileWriter.write(destination, "write failed") { temporary ->
                    temporaryName = temporary.name
                    assertTrue("temporary must stay hidden: ${temporary.name}", temporary.name.startsWith("."))
                    assertTrue("temporary must differ from destination", temporary.name != name)
                    temporary.writeBytes(byteArrayOf(1, 2, 3))
                    true
                }
                val expected = destination.extension
                assertTrue(
                    "temporary for $name should end with .$expected but was $temporaryName",
                    temporaryName.orEmpty().endsWith(".$expected"),
                )
                assertTrue(destination.isFile)
                assertTrue("leftover temp for $name: ${root.temporaryEntries()}", root.temporaryEntries().isEmpty())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedWritesCleanTemporaryNamesForEveryImageFormat() {
        val root = tempDirectory()
        try {
            for (name in listOf("fused.png", "acquisition-master.jpg", "acquisition-master.tif")) {
                val destination = File(root, name).apply { writeText("existing") }
                var temporary: File? = null
                assertThrows(IOException::class.java) {
                    ScanFileWriter.write(destination, "write failed") { file ->
                        temporary = file
                        file.writeBytes(byteArrayOf(1))
                        false
                    }
                }
                assertTrue(temporary?.name.orEmpty().endsWith(".${destination.extension}"))
                assertFalse("failed write left ${temporary?.name}", temporary!!.exists())
                assertEquals("existing", destination.readText())
                assertTrue(root.temporaryEntries().isEmpty())
                destination.delete()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun onlyOldWriterOwnedPartialsAreRemoved() {
        val root = tempDirectory()
        try {
            val destination = File(root, "fused.png")
            val stale = File(root, ownedTemporary(destination)).apply { writeText("stale") }.oldTimestamp()
            val fresh = File(root, ownedTemporary(destination)).apply { writeText("fresh") }
            val oldOtherDestination = File(root, ownedTemporary(File(root, "confidence.png")))
                .apply { writeText("other") }.oldTimestamp()
            val oldForeign = File(root, ".fused.png.00000000-0000-0000-0000-000000000000.partial")
                .apply { writeText("foreign") }.oldTimestamp()
            val oldNotUuid = File(root, ".fused.notes.partial.png")
                .apply { writeText("notes") }.oldTimestamp()
            val unrelated = File(root, "notes.txt").apply { writeText("keep") }

            ScanFileWriter.write(destination, "write failed") { temporary ->
                temporary.writeBytes(byteArrayOf(1))
                true
            }

            assertFalse(stale.exists())
            assertTrue(fresh.isFile)
            assertTrue(oldOtherDestination.isFile)
            assertTrue(oldForeign.isFile)
            assertTrue(oldNotUuid.isFile)
            assertTrue(unrelated.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun concurrentWriterDoesNotDeleteLiveTemporaryFile() {
        val root = tempDirectory()
        try {
            val destination = File(root, "fused.png")
            val ready = CountDownLatch(1)
            val release = CountDownLatch(1)
            val firstError = AtomicReference<Throwable?>()
            var liveTemporary: File? = null
            val first = Thread({
                try {
                    ScanFileWriter.write(destination, "first write failed") { temporary ->
                        liveTemporary = temporary
                        temporary.writeBytes(byteArrayOf(1))
                        temporary.oldTimestamp()
                        ready.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        true
                    }
                } catch (error: Throwable) {
                    firstError.set(error)
                }
            }, "scan-file-writer-live-test")
            first.start()
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val observed = requireNotNull(liveTemporary)
            try {
                ScanFileWriter.write(destination, "second write failed") { temporary ->
                    temporary.writeBytes(byteArrayOf(2))
                    true
                }
                assertTrue("a second writer removed a live temporary file", observed.isFile)
            } finally {
                release.countDown()
                first.join(5000)
            }
            assertNull(firstError.get())
            assertFalse(observed.exists())
            assertTrue(root.temporaryEntries().isEmpty())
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
            assertTrue(root.temporaryEntries().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedMoveRemovesTemporaryAndPreservesUnreplaceableDestination() {
        val root = tempDirectory()
        try {
            val destination = File(root, "acquisition-master.jpg").apply { mkdirs() }
            val child = File(destination, "keep.txt").apply { writeText("keep") }
            assertThrows(IOException::class.java) {
                ScanFileWriter.write(destination, "write failed") { temporary ->
                    temporary.writeText("candidate")
                    true
                }
            }
            assertTrue(child.isFile)
            assertTrue(root.temporaryEntries().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
