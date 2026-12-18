package ch.lkmc.kirsch.capture

import android.test.AndroidTestCase
import java.nio.ByteBuffer
import kotlin.random.Random
import org.opencv.android.OpenCVLoader

@Suppress("DEPRECATION")
class SweepFrameAnalyzerTest : AndroidTestCase() {
    override fun setUp() {
        super.setUp()
        assertTrue(OpenCVLoader.initLocal())
    }

    fun testFlatSceneDoesNotReportReliableMotion() {
        val analyzer = SweepFrameAnalyzer()
        val luma = ByteBuffer.wrap(ByteArray(256 * 192) { 128.toByte() })
        try {
            analyzer.measureLuma(luma, 256, 1, 0, 0, 256, 192)
            val stationary = analyzer.measureLuma(luma, 256, 1, 0, 0, 256, 192)
            assertTrue("textureless response=${stationary.trackingResponse}", stationary.trackingResponse < 0.1)
        } finally {
            analyzer.release()
        }
    }

    fun testGuidedStopsUseMeasuredMotionInPortraitOrientation() {
        val width = 256
        val height = 192
        val texture = Random(61).nextBytes(width * height)
        val analyzer = SweepFrameAnalyzer()
        val policy = SweepPolicy(width, outputQuarterTurns = 1)
        var time = 0L
        fun observe(x: Int, y: Int): SweepPolicy.Decision {
            val luma = ByteBuffer.wrap(ByteArray(texture.size) { index ->
                texture[(index / width - y).mod(height) * width + (index % width - x).mod(width)]
            })
            val frame = analyzer.measureLuma(luma, width, 1, 0, 0, width, height)
            time += 50_000_000L
            return policy.observe(frame.shiftX, frame.shiftY, frame.sharpness, time, frame.trackingResponse)
        }
        try {
            var x = 0
            var y = 0
            // Right, down, left, up in display coordinates. Move through the
            // origin between stops, keeping no intermediate images.
            for ((index, target) in listOf(0 to 0, 0 to 30, -30 to 0, 0 to -30, 30 to 0).withIndex()) {
                while (x != target.first || y != target.second) {
                    x += (target.first - x).coerceIn(-2, 2)
                    y += (target.second - y).coerceIn(-2, 2)
                    assertFalse(observe(x, y).keep)
                }
                val held = List(10) { observe(x, y) }
                assertEquals(1, held.count { it.keep })
                assertEquals(index + 1, held.last().keptCount)
                assertEquals(index == 4, held.last().complete)
            }
        } finally {
            analyzer.release()
        }
    }

    fun testTranslatedNativeFrameUsesTheDeclaredAnalysisWidth() {
        val width = 4032
        val height = 3024
        val texture = Random(7910).nextBytes(256 * 192)
        fun frame(shift: Int) = ByteBuffer.wrap(ByteArray(width * height) { index ->
            val x = ((index % width - shift + width) % width) * 256 / width
            val y = index / width * 192 / height
            texture[y * 256 + x]
        })
        val analyzer = SweepFrameAnalyzer()
        try {
            analyzer.measureLuma(frame(0), width, 1, 0, 0, width, height)
            // 126 / 4032 * 256 = 8 analysis pixels. Integer-step decimation
            // used to produce 268 pixels while the policy assumed 256.
            val shifted = analyzer.measureLuma(frame(126), width, 1, 0, 0, width, height)
            assertTrue("tracking response=${shifted.trackingResponse}", shifted.trackingResponse > 0.5)
            assertEquals(8.0, shifted.shiftX, 0.25)
            assertEquals(0.0, shifted.shiftY, 0.25)
        } finally {
            analyzer.release()
        }
    }
}
