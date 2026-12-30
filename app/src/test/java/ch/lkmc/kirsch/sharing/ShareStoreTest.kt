package ch.lkmc.kirsch.sharing

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareStoreTest {
    private fun directory(): File = Files.createTempDirectory("share-store-test").toFile().apply { deleteOnExit() }

    @Test
    fun acceptsOnlyStagedShareNamesAndRestoresDisplayName() {
        assertTrue(ShareStore.isShareName("share-Kirsch-20261228-120000.jpg"))
        assertFalse(ShareStore.isShareName("gallery-export-123.jpg"))
        assertFalse(ShareStore.isShareName("share-../other.jpg"))
        assertFalse(ShareStore.isShareName("share-name.png"))
        assertEquals("Kirsch-20261228-120000.jpg", ShareStore.displayName("share-Kirsch-20261228-120000.jpg"))
    }

    @Test
    fun createsUniqueStagedFilesWithoutOverwritingAnEarlierShare() {
        val directory = directory()
        try {
            val first = ShareStore.newStagedFile(directory, "Kirsch-20261228-120000.jpg")
            first.writeBytes(byteArrayOf(1))
            val second = ShareStore.newStagedFile(directory, "Kirsch-20261228-120000.jpg")
            second.writeBytes(byteArrayOf(2))
            assertTrue(first.name != second.name)
            assertEquals(1, first.readBytes()[0].toInt())
            assertEquals(2, second.readBytes()[0].toInt())
            assertTrue(ShareStore.isShareName(first.name))
            assertTrue(ShareStore.isShareName(second.name))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun pruneKeepsNewestSharesAndDropsOldOrExcessFiles() {
        val directory = directory()
        try {
            val now = 1_800_000_000_000L
            val files = (1..8).map { index ->
                File(directory, "share-Kirsch-$index.jpg").apply {
                    writeBytes(byteArrayOf(index.toByte()))
                    setLastModified(now - index * 1_000L)
                }
            }
            val staleNewest = File(directory, "share-Kirsch-0.jpg").apply {
                writeBytes(byteArrayOf(0))
                setLastModified(now - ShareStore.MAX_AGE_MS - 1_000L)
            }
            val unrelated = File(directory, "other.jpg").apply {
                writeBytes(byteArrayOf(9))
                setLastModified(now - ShareStore.MAX_AGE_MS - 1_000L)
            }
            ShareStore.prune(directory, now)
            assertFalse(staleNewest.exists())
            assertTrue("Only share copies are pruned", unrelated.exists())
            assertTrue(files[0].exists())
            assertTrue(files[1].exists())
            assertTrue(files[2].exists())
            assertTrue(files[3].exists())
            assertTrue(files[4].exists())
            assertTrue(files[5].exists())
            assertFalse(files[6].exists())
            assertFalse(files[7].exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
