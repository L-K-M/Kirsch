package ch.lkmc.kirsch.imaging

import kotlin.math.sqrt
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Compares the fine detail of a registered view with the reference on the
 * same print pixels.
 *
 * A score taken before registration also changes with framing and with
 * where the glare sits, so it cannot tell a blurred view from one that
 * shows a flatter part of the print. After registration, both images show
 * the same pixels. Excluding saturated and moving-glare pixels leaves
 * motion blur as the main cause of lost detail.
 *
 * Detail is measured at half resolution. There, the interpolation of the
 * perspective warp barely changes the result, while motion blur of a few
 * sensor pixels still does. Synthetic sweeps give a ratio of about 0.98 for
 * a sharp view, 0.87 at 3 px of motion blur, 0.83 at 4 px and 0.73 at 6 px,
 * whether the glare or framing changes.
 */
internal class MatchedDetail(referenceGray: Mat) : AutoCloseable {
    companion object {
        /** Views must keep this fraction of the reference's detail (about 4.5 px of extra blur). */
        const val MINIMUM_RATIO = 0.8

        private const val LOW_PASS_SIGMA = 3.0
        private const val MAXIMUM_LOW_PASS_DIFFERENCE = 12.0
        // Bright paper often sits above 235, so only pixels within a few
        // levels of clipping are skipped at the top.
        private const val MINIMUM_LUMA = 16.0
        private const val MAXIMUM_LUMA = 250.0
        private const val BORDER_EROSION = 5.0
        private const val MINIMUM_MEASURED_FRACTION = 0.05

        // The reference choice's white-noise calibration: the mixed second
        // derivative has gain 36, the Laplacian after a 3x3 Gaussian blur
        // 13/32. After pyrDown the noise is no longer white, and the exact
        // ratio is about 0.075, so this removes only about 15% of the noise
        // energy. The exact ratio was tried: where noise dominates it divides
        // two near-zero differences, and a blank area with strong noise
        // measured 1.2 to 1.7 instead of about 0.95. MINIMUM_RATIO is
        // calibrated with this partial discount.
        private const val NOISE_VARIANCE_RATIO = (13.0 / 32.0) / 36.0
        private const val MIN_RETAINED_VARIANCE = 0.10
    }

    // Held for the whole registration, so the masks and the low-pass image
    // are 8 bit: rounding by half a level does not matter against the
    // threshold of 12.
    private val referenceInRange = Mat()
    private val low = Mat()
    private val laplacianEnergy = Mat()
    private val noiseEnergy = Mat()

    init {
        val luma = Mat()
        val blurred = Mat()
        try {
            halfScale(referenceGray, luma)
            Core.inRange(luma, Scalar(MINIMUM_LUMA), Scalar(MAXIMUM_LUMA), referenceInRange)
            Imgproc.GaussianBlur(luma, blurred, Size(0.0, 0.0), LOW_PASS_SIGMA)
            blurred.convertTo(low, CvType.CV_8U)
            energies(luma, laplacianEnergy, noiseEnergy)
        } catch (error: Throwable) {
            close()
            throw error
        } finally {
            luma.release()
            blurred.release()
        }
    }

    /**
     * Returns the detail ratio of [warped] over the reference, in standard
     * deviation units, or null when fewer than 5% of the pixels can be
     * compared or the reference shows no detail there. [valid] marks pixels
     * that [warped] covers.
     */
    fun ratio(warped: Mat, valid: Mat): Double? {
        val temporary = mutableListOf<Mat>()
        try {
            val gray = Mat().also(temporary::add)
            Imgproc.cvtColor(warped, gray, Imgproc.COLOR_BGR2GRAY)
            val view = Mat().also(temporary::add)
            halfScale(gray, view)
            val mask = comparableMask(view, valid, temporary)
            val measured = Core.countNonZero(mask)
            if (measured < mask.total() * MINIMUM_MEASURED_FRACTION) return null
            val viewLaplacian = Mat().also(temporary::add)
            val viewNoise = Mat().also(temporary::add)
            energies(view, viewLaplacian, viewNoise)
            val viewDetail = discounted(viewLaplacian, viewNoise, mask)
            val referenceDetail = discounted(laplacianEnergy, noiseEnergy, mask)
            if (referenceDetail <= 0.0 || !referenceDetail.isFinite() || !viewDetail.isFinite()) return null
            return sqrt(viewDetail / referenceDetail)
        } finally {
            temporary.forEach(Mat::release)
        }
    }

    private fun comparableMask(view: Mat, valid: Mat, temporary: MutableList<Mat>): Mat {
        val mask = Mat().also(temporary::add)
        Imgproc.resize(valid, mask, view.size(), 0.0, 0.0, Imgproc.INTER_NEAREST)
        Imgproc.threshold(mask, mask, 254.0, 255.0, Imgproc.THRESH_BINARY)
        val kernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_RECT, Size(BORDER_EROSION, BORDER_EROSION),
        ).also(temporary::add)
        Imgproc.erode(mask, mask, kernel)
        val inRange = Mat().also(temporary::add)
        Core.bitwise_and(mask, referenceInRange, mask)
        Core.inRange(view, Scalar(MINIMUM_LUMA), Scalar(MAXIMUM_LUMA), inRange)
        Core.bitwise_and(mask, inRange, mask)
        // Moving glare and shadows change the local brightness; blur does not.
        val viewLow = Mat().also(temporary::add)
        val viewLowBytes = Mat().also(temporary::add)
        Imgproc.GaussianBlur(view, viewLow, Size(0.0, 0.0), LOW_PASS_SIGMA)
        viewLow.convertTo(viewLowBytes, CvType.CV_8U)
        Core.absdiff(viewLowBytes, low, viewLowBytes)
        Imgproc.threshold(viewLowBytes, inRange, MAXIMUM_LOW_PASS_DIFFERENCE, 255.0, Imgproc.THRESH_BINARY_INV)
        Core.bitwise_and(mask, inRange, mask)
        return mask
    }

    private fun discounted(laplacian: Mat, noise: Mat, mask: Mat): Double {
        val energy = Core.mean(laplacian, mask).`val`[0]
        val sensor = Core.mean(noise, mask).`val`[0] * NOISE_VARIANCE_RATIO
        return maxOf(energy - sensor, energy * MIN_RETAINED_VARIANCE)
    }

    private fun halfScale(gray: Mat, destination: Mat) {
        val half = Mat()
        try {
            Imgproc.pyrDown(gray, half)
            half.convertTo(destination, CvType.CV_32F)
        } finally {
            half.release()
        }
    }

    private fun energies(luma: Mat, laplacian: Mat, noise: Mat) {
        val smoothed = Mat()
        try {
            Imgproc.GaussianBlur(luma, smoothed, Size(3.0, 3.0), 0.0)
            Imgproc.Laplacian(smoothed, laplacian, CvType.CV_32F)
            Core.multiply(laplacian, laplacian, laplacian)
            // The mixed derivative ignores straight horizontal and vertical
            // edges but responds to sensor noise.
            Imgproc.Sobel(luma, noise, CvType.CV_32F, 2, 2, 3)
            Core.multiply(noise, noise, noise)
        } finally {
            smoothed.release()
        }
    }

    override fun close() {
        referenceInRange.release()
        low.release()
        laplacianEnergy.release()
        noiseEnergy.release()
    }
}
