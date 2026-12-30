package ch.lkmc.kirsch.sharing

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareStoreTest {
    private fun directory(): File = Files.createTempDirectory("share-store-test").toFile().apply { deleteOnExit() }

    private fun token(index: Int): String = index.toString(16).padStart(32, '0')

    @Test
    fun acceptsOnlyCompletedShareNamesAndRestoresDisplayName() {
        val name = "share-${token(1)}-Kirsch-20261228-120000.jpg"
        assertTrue(ShareStore.isShareName(name))
        assertEquals("Kirsch-20261228-120000.jpg", ShareStore.displayName(name))
        assertFalse(ShareStore.isShareName(".pending-${token(1)}.jpg"))
        assertTrue(ShareStore.isPendingName(".pending-${token(1)}.jpg"))
        assertFalse(ShareStore.isShareName("share-Kirsch-20261228-120000.jpg"))
        assertFalse(ShareStore.isShareName("share-${token(1)}-../other.jpg"))
        assertFalse(ShareStore.isShareName("gallery-export-123.jpg"))
        assertFalse(ShareStore.isShareName("share-${token(1)}-name.png"))
    }

    @Test
    fun reservesUniquePendingSlotsAtomicallyAndKeepsOtherCallersFilesOnCleanup() {
        val directory = directory()
        try {
            val first = ShareStore.prepare(directory, "Kirsch-20261228-120000.jpg")
            val second = ShareStore.prepare(directory, "Kirsch-20261228-120000.jpg")
            assertNotEquals(first.token, second.token)
            assertNotEquals(first.file.name, second.file.name)
            assertTrue(first.file.isFile)
            assertTrue(second.file.isFile)

            assertTrue(runCatching { ShareStore.prepare(directory, "Kirsch-20261228-120000.jpg", first.token) }.isFailure)
            assertTrue("A rejected reservation must keep the original pending file", first.file.isFile)

            ShareStore.discard(first)
            assertFalse(first.file.exists())
            assertTrue("Discarding one share must not delete another caller's file", second.file.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun preparingAShareClearsAbandonedWritesAndPreservesFreshOnes() {
        val directory = directory()
        try {
            val name = "Kirsch-20261228-120000.jpg"
            val active = ShareStore.prepare(directory, name)
            active.file.writeText("in progress")
            val old = System.currentTimeMillis() - 2 * ShareStore.MAX_AGE_MS
            val abandoned = File(directory, ".pending-${token(1)}.jpg")
            val unrelated = File(directory, "other.jpg")
            for (file in listOf(abandoned, unrelated)) {
                file.writeText("old")
                assertTrue(file.setLastModified(old))
            }

            val next = ShareStore.prepare(directory, name)
            assertFalse("Interrupted share should be removed", abandoned.exists())
            assertEquals("in progress", active.file.readText())
            assertEquals("old", unrelated.readText())
            assertTrue(next.file.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun neverReusesACompletedNameOrUriAfterCleanup() {
        val directory = directory()
        try {
            val first = ShareStore.prepare(directory, "Kirsch-20261228-120000.jpg")
            first.file.writeBytes(byteArrayOf(1))
            val firstCompleted = ShareStore.commit(first)
            firstCompleted.setLastModified(1_000L)
            ShareStore.prune(directory, now = 1_000L + ShareStore.MAX_AGE_MS + 1L)
            assertFalse(firstCompleted.exists())

            val second = ShareStore.prepare(directory, "Kirsch-20261228-120000.jpg")
            second.file.writeBytes(byteArrayOf(2))
            val secondCompleted = ShareStore.commit(second)
            assertNotEquals(firstCompleted.name, secondCompleted.name)
            assertEquals("Kirsch-20261228-120000.jpg", ShareStore.displayName(secondCompleted.name))
            assertEquals("Kirsch-20261228-120000.jpg", ShareStore.displayName(firstCompleted.name))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun keepsCompletedSharesWithinTheLimitAfterStagingAndStalePendingCleanup() {
        val directory = directory()
        try {
            val now = 1_800_000_000_000L
            repeat(ShareStore.MAX_FILES + 2) { index ->
                val pending = ShareStore.prepare(directory, "Kirsch-20261228-12000$index.jpg")
                pending.file.writeBytes(byteArrayOf(index.toByte()))
                pending.file.setLastModified(now - index * 1_000L)
                val completed = ShareStore.commit(pending, now)
                completed.setLastModified(now - index * 1_000L)
            }
            val completed = directory.listFiles().orEmpty().filter { ShareStore.isShareName(it.name) }
            assertEquals(ShareStore.MAX_FILES, completed.size)

            val freshPending = ShareStore.prepare(directory, "Kirsch-20261228-120100.jpg")
            freshPending.file.setLastModified(now)
            val stalePending = directory.listFiles().orEmpty().first { it == freshPending.file }
            val oldPending = ShareStore.prepare(directory, "Kirsch-20261228-120101.jpg")
            oldPending.file.setLastModified(now - ShareStore.MAX_AGE_MS - 1_000L)
            ShareStore.prune(directory, now)
            assertTrue("A pending write must not be pruned while fresh", stalePending.exists())
            assertFalse("An abandoned pending write should eventually be cleaned", oldPending.file.exists())
            val afterPrune = directory.listFiles().orEmpty().filter { ShareStore.isShareName(it.name) }
            assertTrue(afterPrune.size <= ShareStore.MAX_FILES)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun pruneKeepsNewestCompletedSharesAndDropsOldOrExcessFiles() {
        val directory = directory()
        try {
            val now = 1_800_000_000_000L
            val files = (1..8).map { index ->
                File(directory, "share-${token(index)}-Kirsch-$index.jpg").apply {
                    writeBytes(byteArrayOf(index.toByte()))
                    setLastModified(now - index * 1_000L)
                }
            }
            val staleNewest = File(directory, "share-${token(0)}-Kirsch-0.jpg").apply {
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
