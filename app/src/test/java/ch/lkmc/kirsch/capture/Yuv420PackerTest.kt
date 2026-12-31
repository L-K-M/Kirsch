package ch.lkmc.kirsch.capture

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class Yuv420PackerTest {
    @Test
    fun copiesPlaneWithoutPadding() {
        val source = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6))
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6),
            Yuv420Packer.copyPlane(source, rowStride = 3, pixelStride = 1, width = 3, height = 2),
        )
    }

    @Test
    fun removesRowPaddingAndInterleaving() {
        val source = ByteBuffer.wrap(
            byteArrayOf(
                10, 99, 11, 99, 0, 0,
                12, 99, 13, 99, 0, 0,
            ),
        )
        assertArrayEquals(
            byteArrayOf(10, 11, 12, 13),
            Yuv420Packer.copyPlane(source, rowStride = 6, pixelStride = 2, width = 2, height = 2),
        )
    }

    @Test
    fun appliesCropOffset() {
        val source = ByteBuffer.wrap(
            byteArrayOf(
                1, 2, 3, 4,
                5, 6, 7, 8,
                9, 10, 11, 12,
            ),
        )
        assertArrayEquals(
            byteArrayOf(6, 7, 10, 11),
            Yuv420Packer.copyPlane(
                source,
                rowStride = 4,
                pixelStride = 1,
                width = 2,
                height = 2,
                startX = 1,
                startY = 1,
            ),
        )
    }

    @Test
    fun interleavedDirectRowsStopAtTheLastSampleEvenWithCropAndPadding() {
        // Camera buffers can end on the last U or V sample, without its interleaved partner.
        val source = ByteBuffer.allocateDirect(24).apply {
            put(byteArrayOf(
                77,
                9, 9, 9, 9, 9, 9, 9, 9,
                0, 0, 1, 8, 2, 8, 7, 7,
                0, 0, 3, 8, 4,
            ))
            flip()
            position(1)
        }
        val output = ByteArray(6) { 99 }
        Yuv420Packer.copyPlaneInto(source, 8, 2, 2, 2, 1, 1, output, 1)
        assertArrayEquals(byteArrayOf(99, 1, 2, 3, 4, 99), output)
        assertEquals(1, source.position())
        source.limit(source.limit() - 1)
        val untouched = ByteArray(4)
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlaneInto(source, 8, 2, 2, 2, 1, 1, untouched, 0)
        }
        assertArrayEquals(ByteArray(4), untouched)
    }

    @Test
    fun contiguousAndInterleavedPathsAgree() {
        // The same samples laid out with pixelStride 1 and pixelStride 2 must
        // pack identically, so the bulk-row path cannot drift from the
        // per-sample one.
        val packed = ByteBuffer.wrap(
            byteArrayOf(
                1, 2, 3, 0,
                4, 5, 6, 0,
                7, 8, 9, 0,
            ),
        )
        val interleaved = ByteBuffer.wrap(
            byteArrayOf(
                1, 99, 2, 99, 3, 99, 0, 0,
                4, 99, 5, 99, 6, 99, 0, 0,
                7, 99, 8, 99, 9, 99, 0, 0,
            ),
        )
        assertArrayEquals(
            Yuv420Packer.copyPlane(packed, rowStride = 4, pixelStride = 1, width = 2, height = 2, startX = 1, startY = 1),
            Yuv420Packer.copyPlane(interleaved, rowStride = 8, pixelStride = 2, width = 2, height = 2, startX = 1, startY = 1),
        )
    }

    @Test
    fun contiguousRowsStillRejectATruncatedPlane() {
        // The last sample of the last row has to be readable; a short buffer
        // must fail the same way whichever path reads it.
        val short = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5))
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlane(short, rowStride = 3, pixelStride = 1, width = 3, height = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlane(short, rowStride = 3, pixelStride = 2, width = 3, height = 2)
        }
    }

    @Test
    fun honoursTheBuffersStartingPosition() {
        // The camera hands over buffers whose position is not always zero;
        // the bulk path must key off it rather than off index zero.
        val source = ByteBuffer.wrap(byteArrayOf(9, 9, 1, 2, 3, 4)).apply { position(2) }
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4),
            Yuv420Packer.copyPlane(source, rowStride = 2, pixelStride = 1, width = 2, height = 2),
        )
        // The source buffer's own position must be untouched.
        assertEquals(2, source.position())
    }

    @Test
    fun contiguousRowsStopAtTheRowWidth() {
        // Real camera planes are row-padded: rowStride exceeds width even
        // when pixelStride is 1. The bulk read must take the row, not the
        // padding after it.
        val source = ByteBuffer.wrap(
            byteArrayOf(
                1, 2, 3, 77, 77, 77,
                4, 5, 6, 88, 88, 88,
            ),
        )
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6),
            Yuv420Packer.copyPlane(source, rowStride = 6, pixelStride = 1, width = 3, height = 2),
        )
    }

    @Test
    fun copiesPlanesIntoOneSharedFrameBufferAtTheirOffsets() {
        val frame = ByteArray(12) { 99.toByte() }
        val y = ByteBuffer.wrap(
            byteArrayOf(
                1, 2, 3, 0,
                4, 5, 6, 0,
            ),
        )
        val interleavedChroma = ByteBuffer.wrap(byteArrayOf(8, 77, 9, 77, 0, 0))

        Yuv420Packer.copyPlaneInto(y, rowStride = 4, pixelStride = 1, width = 3, height = 2,
            startX = 0, startY = 0, destination = frame, destinationOffset = 1)
        Yuv420Packer.copyPlaneInto(interleavedChroma, rowStride = 4, pixelStride = 2,
            width = 2, height = 1, startX = 0, startY = 0, destination = frame, destinationOffset = 8)

        assertEquals(99.toByte(), frame[0])
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), frame.copyOfRange(1, 7))
        assertEquals(99.toByte(), frame[7])
        assertArrayEquals(byteArrayOf(8, 9), frame.copyOfRange(8, 10))
        assertEquals(99.toByte(), frame[10])
        assertEquals(99.toByte(), frame[11])
    }

    @Test
    fun sharedBufferCopyRejectsAShortDestination() {
        val source = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4))
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlaneInto(source, rowStride = 2, pixelStride = 1, width = 2, height = 2,
                startX = 0, startY = 0, destination = ByteArray(3), destinationOffset = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlaneInto(source, rowStride = 2, pixelStride = 1, width = 2, height = 2,
                startX = 0, startY = 0, destination = ByteArray(4), destinationOffset = 1)
        }
    }

    @Test
    fun validatesDimensionsAndPlaneOffsetsBeforeCopying() {
        val source = ByteBuffer.wrap(byteArrayOf(7, 0, 0, 8))
        assertArrayEquals(byteArrayOf(7, 8), Yuv420Packer.copyPlane(source, 8, 3, 2, 1))
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlane(source, 8, 3, -2, 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlane(source, 8, 3, 1, 1, startY = 1 shl 29)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.copyPlaneInto(source, 8, 3, 65536, 65536, 0, 0, ByteArray(4), 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.requireEvenI420Crop(0, 0, 0, 2)
        }
    }

    @Test
    fun rejectsOddI420CropGeometry() {
        assertThrows(IllegalArgumentException::class.java) {
            Yuv420Packer.requireEvenI420Crop(left = 1, top = 0, width = 4, height = 4)
        }
    }
}
