package ch.lkmc.kirsch.scan

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanPathsTest {
    @Test
    fun resolvesNestedAssetsInsideTheScanRoot() {
        val root = Files.createTempDirectory("scan-paths-test").toFile()
        try {
            val asset = File(root, "derivatives/active.jpg").apply {
                check(parentFile?.mkdirs() == true)
                writeBytes(byteArrayOf(1))
            }
            assertEquals(asset.canonicalFile, ScanPaths.resolve(root, "derivatives/active.jpg"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsAbsoluteParentAndDotSegmentsAndEscapes() {
        val parent = Files.createTempDirectory("scan-paths-parent").toFile()
        try {
            val root = File(parent, "scan").apply { mkdirs() }
            val outside = File(parent, "outside.jpg").apply { writeBytes(byteArrayOf(1)) }
            for (path in listOf(
                "",
                "/etc/passwd",
                outside.absolutePath,
                "../outside.jpg",
                "derivatives/../../outside.jpg",
                "./active.jpg",
                "derivatives//active.jpg",
                "derivatives\\..\\outside.jpg",
            )) {
                val failed = runCatching { ScanPaths.resolve(root, path) }.isFailure
                assertTrue("Rejected $path", failed)
            }
        } finally {
            parent.deleteRecursively()
        }
    }
}
