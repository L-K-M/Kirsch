package ch.lkmc.kirsch.imaging

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureFrameLoaderTest {
    @Test
    fun i420ByteCountMatchesEvenDimensions() {
        assertEquals(6L, CaptureFrameLoader.expectedI420Bytes(2, 2))
        assertEquals(12L, CaptureFrameLoader.expectedI420Bytes(4, 2))
        assertEquals(18_000_000L, CaptureFrameLoader.expectedI420Bytes(4000, 3000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun i420RejectsOddWidth() {
        CaptureFrameLoader.expectedI420Bytes(3, 2)
    }

    @Test(expected = IllegalArgumentException::class)
    fun i420RejectsOddHeight() {
        CaptureFrameLoader.expectedI420Bytes(2, 3)
    }

    @Test(expected = IllegalArgumentException::class)
    fun i420RejectsEmptyDimensions() {
        CaptureFrameLoader.expectedI420Bytes(0, 2)
    }

    @Test
    fun i420RejectsDimensionsPastDecoderLimits() {
        val error = runCatching { CaptureFrameLoader.expectedI420Bytes(40_000, 20_000) }.exceptionOrNull()
        assertEquals(IllegalArgumentException::class.java, error!!.javaClass)
        assertEquals("I420 image dimensions exceed decoder limits", error.message)
    }
}
