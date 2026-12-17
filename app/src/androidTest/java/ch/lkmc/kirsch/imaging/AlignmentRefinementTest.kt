package ch.lkmc.kirsch.imaging

import android.test.InstrumentationTestCase
import android.util.Log
import java.util.Random
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Synthetic views of a flat print through a lens with radial distortion.
 * A homography cannot describe how such views relate, so they disagree by
 * a few pixels away from the centre.
 */
class AlignmentRefinementTest : InstrumentationTestCase() {
    private companion object {
        const val WIDTH = 1600
        const val HEIGHT = 1200
        const val DISTORTION = -0.06
    }

    override fun setUp() {
        super.setUp()
        check(OpenCVLoader.initLocal())
    }

    fun testLensDistortionResidualIsMeasuredAndCorrected() {
        val print = texture(WIDTH, HEIGHT, 11)
        val reference = distorted(print)
        val toView = viewHomography(140.0, -90.0, 2.0)
        val view = distorted(warped(print, toView), noiseSeed = 3)
        val toReference = toView.inv()
        val referenceGray = gray(reference)
        val aligned = Mat()
        val valid = Mat()
        val plain = Mat()
        try {
            val outcome = AlignmentRefinement(referenceGray).use { warpAndRefine(it, view, toReference, reference.size(), aligned, valid) }
            val before = requireNotNull(outcome.homographyOnly) { "Alignment was not measurable" }
            val after = requireNotNull(outcome.corrected) { "No correction was applied: ${before.toJson()}" }
            Log.i("KirschAlignmentTest", "distortion before=${before.toJson()} after=${after.toJson()}")
            assertTrue("Distortion did not misalign the homography: ${before.toJson()}", before.p90Pixels!! > 2.0)
            assertTrue("Correction left misalignment: ${after.toJson()}", after.aligned && after.p90Pixels!! < 1.2)
            assertTrue("Correction barely helped: ${after.toJson()}", after.p90Pixels!! < before.p90Pixels!! / 5)

            // Judge the pixels independently of the tracker.
            Imgproc.warpPerspective(view, plain, toReference, reference.size())
            val plainError = interiorError(plain, reference, valid)
            val correctedError = interiorError(aligned, reference, valid)
            Log.i("KirschAlignmentTest", "distortion interior_mae plain=$plainError corrected=$correctedError")
            assertTrue("Corrected pixels match no better: $correctedError vs $plainError", correctedError < plainError * 0.6)
        } finally {
            listOf(print, reference, toView, view, toReference, referenceGray, aligned, valid, plain).forEach(Mat::release)
        }
    }

    fun testAlignedViewKeepsTheHomographyWarp() {
        // Without lens distortion the homography already lines the view up,
        // so no correction is fitted.
        val print = texture(WIDTH, HEIGHT, 11)
        val toView = viewHomography(140.0, -90.0, 2.0)
        val view = distorted(warped(print, toView), noiseSeed = 3, strength = 0.0)
        val toReference = toView.inv()
        val referenceGray = gray(print)
        val aligned = Mat()
        val valid = Mat()
        val expected = Mat()
        val difference = Mat()
        try {
            val outcome = AlignmentRefinement(referenceGray).use { warpAndRefine(it, view, toReference, print.size(), aligned, valid) }
            val measured = requireNotNull(outcome.homographyOnly) { "Alignment was not measurable" }
            Log.i("KirschAlignmentTest", "aligned=${measured.toJson()}")
            // The same thresholds that skip the correction passes.
            assertTrue(
                "The homography did not line up: ${measured.toJson()}",
                measured.p90Pixels!! <= 0.5 && measured.tracked >= 0.9 * measured.points,
            )
            assertNull("An aligned view was corrected: ${outcome.corrected?.toJson()}", outcome.corrected)
            Imgproc.warpPerspective(view, expected, toReference, print.size())
            Core.absdiff(aligned, expected, difference)
            assertEquals("The homography warp was changed", 0, Core.countNonZero(difference.reshape(1)))
        } finally {
            listOf(print, toView, view, toReference, referenceGray, aligned, valid, expected, difference).forEach(Mat::release)
        }
    }

    fun testUnrelatedContentIsNotMeasuredAsAligned() {
        val reference = texture(WIDTH, HEIGHT, 11)
        val other = texture(WIDTH, HEIGHT, 12)
        val identity = Mat.eye(3, 3, CvType.CV_64FC1)
        val referenceGray = gray(reference)
        val aligned = Mat()
        val valid = Mat()
        try {
            val outcome = AlignmentRefinement(referenceGray).use { warpAndRefine(it, other, identity, reference.size(), aligned, valid) }
            val measured = requireNotNull(outcome.final)
            Log.i("KirschAlignmentTest", "unrelated=${measured.toJson()}")
            assertFalse("Unrelated content counted as aligned: ${measured.toJson()}", measured.aligned)
            assertTrue("Unrelated content tracked: ${measured.toJson()}", measured.tracked < measured.points * 0.1)
        } finally {
            listOf(reference, other, identity, referenceGray, aligned, valid).forEach(Mat::release)
        }
    }

    fun testDistortedSweepRegistersWithCorrectedAlignment() {
        val print = texture(WIDTH, HEIGHT, 21)
        val homographies = listOf(
            viewHomography(0.0, 0.0, 0.0),
            viewHomography(-170.0, 110.0, -2.5),
            viewHomography(190.0, 130.0, 3.0),
        )
        val frames = homographies.mapIndexed { index, toView ->
            val flat = warped(print, toView)
            CaptureFrameLoader.LoadedFrame(index, distorted(flat, noiseSeed = 40 + index), 1.0, 8).also { flat.release() }
        }
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames, BurstRegistration.assess(frames))
            val reports = (0 until result.report.length()).map(result.report::getJSONObject)
            Log.i("KirschAlignmentTest", "sweep=$reports")
            assertEquals("Views were rejected: $reports", 3, result.acceptedFrameCount)
            reports.filterNot { it.optBoolean("reference") }.forEach { report ->
                val alignment = report.getJSONObject("alignment")
                assertTrue("View was not corrected: $report", alignment.getBoolean("corrected"))
                assertTrue("View stays misaligned: $report", alignment.getDouble("p90_px") < 1.0)
            }
        } finally {
            print.release()
            homographies.forEach(Mat::release)
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testViewWithFewInliersRegistersOnceMeasuredAligned() {
        // Stronger distortion between views from opposite sides leaves about
        // a quarter of the matches within 1.5 px of one homography.
        val print = texture(WIDTH, HEIGHT, 21)
        val homographies = listOf(viewHomography(-150.0, -90.0, -2.0), viewHomography(150.0, 90.0, 2.0))
        val frames = homographies.mapIndexed { index, toView ->
            val flat = warped(print, toView)
            CaptureFrameLoader.LoadedFrame(index, distorted(flat, noiseSeed = 60 + index, strength = -0.10), 1.0, 8)
                .also { flat.release() }
        }
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames, BurstRegistration.Assessment(listOf(2.0, 1.0)))
            val view = result.report.getJSONObject(0).takeUnless { it.optBoolean("reference") } ?: result.report.getJSONObject(1)
            Log.i("KirschAlignmentTest", "few_inliers=$view")
            val ratio = view.getInt("inliers").toDouble() / view.getInt("matches")
            assertTrue("The view no longer tests the low inlier ratio: $view", ratio in 0.15..0.30)
            assertFalse("A measured, aligned view was rejected: $view", view.has("error"))
            val alignment = view.getJSONObject("alignment")
            assertTrue("View was not corrected: $view", alignment.getBoolean("corrected"))
            assertTrue("View stays misaligned: $view", alignment.getDouble("p90_px") <= AlignmentRefinement.MAXIMUM_RESIDUAL_P90_PIXELS)
            assertTrue(
                "Homography alone was not misaligned: $view",
                alignment.getJSONObject("homography_only").getDouble("p90_px") > 4.0,
            )
            assertEquals(2, result.acceptedFrameCount)
        } finally {
            print.release()
            homographies.forEach(Mat::release)
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testMeasurementFailureKeepsTheHomographyWarp() {
        val reference = texture(WIDTH, HEIGHT, 11)
        val referenceGray = gray(reference)
        val identity = Mat.eye(3, 3, CvType.CV_64FC1)
        val singular = Mat.zeros(3, 3, CvType.CV_64FC1)
        val aligned = Mat()
        val valid = Mat()
        val expected = Mat()
        val difference = Mat()
        try {
            AlignmentRefinement(referenceGray).use { aligner ->
                // The caller's homography-only warp, then a measurement that fails.
                Imgproc.warpPerspective(reference, aligned, identity, reference.size())
                aligned.copyTo(expected)
                valid.create(reference.rows(), reference.cols(), CvType.CV_8UC1)
                valid.setTo(Scalar(255.0))
                val outcome = aligner.refine(reference, singular, aligned, valid)
                assertNotNull("A singular homography was not reported", outcome.failure)
                assertNull(outcome.final)
                Core.absdiff(aligned, expected, difference)
                assertEquals(0, Core.countNonZero(difference.reshape(1)))
                assertEquals(reference.total().toInt(), Core.countNonZero(valid))
            }
        } finally {
            listOf(reference, referenceGray, identity, singular, aligned, valid, expected, difference).forEach(Mat::release)
        }
    }

    /** The registration order: the plain homography warp first, then the measurement. */
    private fun warpAndRefine(
        aligner: AlignmentRefinement, source: Mat, homography: Mat, size: Size, warped: Mat, valid: Mat,
    ): AlignmentRefinement.Outcome {
        Imgproc.warpPerspective(source, warped, homography, size)
        val sourceMask = Mat(source.rows(), source.cols(), CvType.CV_8UC1, Scalar(255.0))
        try {
            Imgproc.warpPerspective(sourceMask, valid, homography, size, Imgproc.INTER_LINEAR)
        } finally {
            sourceMask.release()
        }
        Imgproc.threshold(valid, valid, 254.0, 255.0, Imgproc.THRESH_BINARY)
        return aligner.refine(source, homography, warped, valid)
    }

    /** Maps print coordinates to an undistorted view: a shift, a rotation and slight perspective. */
    private fun viewHomography(shiftX: Double, shiftY: Double, degrees: Double): Mat {
        val angle = Math.toRadians(degrees)
        val centerX = WIDTH / 2.0
        val centerY = HEIGHT / 2.0
        val rotation = Mat(3, 3, CvType.CV_64FC1).apply {
            put(0, 0, cos(angle), -sin(angle), 0.0, sin(angle), cos(angle), 0.0, 4e-5, -3e-5, 1.0)
        }
        val toCenter = Mat.eye(3, 3, CvType.CV_64FC1).apply { put(0, 2, -centerX); put(1, 2, -centerY) }
        val back = Mat.eye(3, 3, CvType.CV_64FC1).apply { put(0, 2, centerX - shiftX); put(1, 2, centerY - shiftY) }
        val result = Mat()
        val step = Mat()
        try {
            Core.gemm(rotation, toCenter, 1.0, Mat(), 0.0, step)
            Core.gemm(back, step, 1.0, Mat(), 0.0, result)
            return result
        } finally {
            rotation.release()
            toCenter.release()
            back.release()
            step.release()
        }
    }

    private fun warped(print: Mat, toView: Mat): Mat = Mat().also {
        Imgproc.warpPerspective(print, it, toView, print.size(), Imgproc.INTER_CUBIC, Core.BORDER_REFLECT)
    }

    /**
     * Barrel distortion r' = r (1 + k r²), r normalised by the half diagonal,
     * then optional sensor noise. Releases nothing; returns a new image.
     */
    private fun distorted(image: Mat, noiseSeed: Int? = null, strength: Double = DISTORTION): Mat {
        val width = image.cols()
        val height = image.rows()
        val centerX = width / 2.0
        val centerY = height / 2.0
        val norm = hypot(centerX, centerY)
        val mapX = FloatArray(width * height)
        val mapY = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val nx = (x - centerX) / norm
                val ny = (y - centerY) / norm
                val factor = 1 + strength * (nx * nx + ny * ny)
                mapX[y * width + x] = (centerX + nx * factor * norm).toFloat()
                mapY[y * width + x] = (centerY + ny * factor * norm).toFloat()
            }
        }
        val xMap = Mat(height, width, CvType.CV_32FC1).also { it.put(0, 0, mapX) }
        val yMap = Mat(height, width, CvType.CV_32FC1).also { it.put(0, 0, mapY) }
        val output = Mat()
        try {
            Imgproc.remap(image, output, xMap, yMap, Imgproc.INTER_CUBIC, Core.BORDER_REFLECT)
        } finally {
            xMap.release()
            yMap.release()
        }
        if (noiseSeed != null) {
            val random = Random(noiseSeed.toLong())
            val noise = Mat(height, width, CvType.CV_16SC3)
            noise.put(0, 0, ShortArray(width * height * 3) { (random.nextGaussian() * 2.0).toInt().toShort() })
            val widened = Mat()
            output.convertTo(widened, CvType.CV_16SC3)
            Core.add(widened, noise, widened)
            widened.convertTo(output, CvType.CV_8UC3)
            noise.release()
            widened.release()
        }
        return output
    }

    /** Mean absolute grey difference over valid pixels at least 40 px inside the overlap. */
    private fun interiorError(image: Mat, truth: Mat, valid: Mat): Double {
        val a = gray(image)
        val b = gray(truth)
        val difference = Mat()
        val inner = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(81.0, 81.0))
        try {
            Imgproc.erode(valid, inner, kernel)
            Core.absdiff(a, b, difference)
            return Core.mean(difference, inner).`val`[0]
        } finally {
            listOf(a, b, difference, inner, kernel).forEach(Mat::release)
        }
    }

    private fun gray(image: Mat): Mat = Mat().also { Imgproc.cvtColor(image, it, Imgproc.COLOR_BGR2GRAY) }

    /** A colour print with detail at several scales and lettering. */
    private fun texture(width: Int, height: Int, seed: Long): Mat {
        val random = Random(seed)
        val sum = Mat.zeros(height, width, CvType.CV_32FC1)
        val layer = Mat(height, width, CvType.CV_32FC1)
        val values = FloatArray(width * height)
        try {
            for ((sigma, weight) in listOf(0.0 to 0.6, 1.2 to 1.0, 3.0 to 1.4, 8.0 to 2.0)) {
                for (index in values.indices) values[index] = random.nextGaussian().toFloat()
                layer.put(0, 0, values)
                if (sigma > 0) Imgproc.GaussianBlur(layer, layer, Size(0.0, 0.0), sigma)
                val mean = MatOfDouble()
                val deviation = MatOfDouble()
                Core.meanStdDev(layer, mean, deviation)
                Core.scaleAdd(layer, weight / deviation.toArray()[0], sum, sum)
                mean.release()
                deviation.release()
            }
            val grey = Mat()
            sum.convertTo(grey, CvType.CV_8UC1, 14.0, 120.0)
            val print = Mat()
            Imgproc.cvtColor(grey, print, Imgproc.COLOR_GRAY2BGR)
            grey.release()
            repeat(60) { index ->
                val color = Scalar(random.nextInt(220).toDouble(), random.nextInt(220).toDouble(), random.nextInt(220).toDouble())
                Imgproc.putText(
                    print, "K$index", Point(random.nextInt(width - 80).toDouble(), 40.0 + random.nextInt(height - 60)),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 0.6 + random.nextDouble(), color, 2, Imgproc.LINE_AA,
                )
            }
            return print
        } finally {
            sum.release()
            layer.release()
        }
    }
}
