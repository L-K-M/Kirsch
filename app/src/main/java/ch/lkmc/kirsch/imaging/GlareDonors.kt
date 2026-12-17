package ch.lkmc.kirsch.imaging

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * A reflection lifts a patch of the reference. A displaced edge can also
 * look darker in other views, but usually has a nearby edge of the opposite
 * sign. Exclude those views locally, without losing their evidence elsewhere.
 * A shadow next to a reflection can give the same signal. Leaving glare
 * there is preferable to copying a second edge into the print.
 *
 * The evidence is gathered on a coarse grid, then interpolated back to full
 * resolution before the decision. Deciding per grid cell made the excluded
 * areas, and so the glare left behind, end in axis-aligned blocks.
 */
internal class GlareDonors(images: List<Mat>, masks: List<Mat>, referenceIndex: Int) {
    private companion object {
        const val CELL_SIZE = 8
        const val NEIGHBORHOOD_CELLS = 9.0
        const val MAX_OPPOSITE_FRACTION = 0.10
    }

    private val width = images.first().cols()
    private val height = images.first().rows()
    private val columns = maxOf(1, width / CELL_SIZE)
    private val rows = maxOf(1, height / CELL_SIZE)

    /** Full-resolution masks, 255 where a view may not donate; null for the reference. */
    private val excluded: List<Mat?>

    init {
        val masksByView = MutableList<Mat?>(images.size) { null }
        // Downsample the binary evidence after differencing. Averaging
        // first would cancel opposite shifts of small printed details.
        val reference = Mat()
        val brighter = Mat()
        val grid = Mat()
        try {
            Imgproc.cvtColor(images[referenceIndex], reference, Imgproc.COLOR_BGR2GRAY)
            images.forEachIndexed { index, image ->
                if (index == referenceIndex) return@forEachIndexed
                Imgproc.cvtColor(image, brighter, Imgproc.COLOR_BGR2GRAY)
                Core.subtract(brighter, reference, brighter)
                Imgproc.threshold(brighter, brighter, ConservativeFusion.OUTLIER_SPREAD - 1.0, 255.0, Imgproc.THRESH_BINARY)
                Core.bitwise_and(brighter, masks[index], brighter)
                Imgproc.resize(brighter, grid, Size(columns.toDouble(), rows.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                Imgproc.blur(grid, grid, Size(NEIGHBORHOOD_CELLS, NEIGHBORHOOD_CELLS))
                val mask = Mat()
                masksByView[index] = mask
                Imgproc.resize(grid, mask, Size(width.toDouble(), height.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
                Imgproc.threshold(mask, mask, 255.0 * MAX_OPPOSITE_FRACTION, 255.0, Imgproc.THRESH_BINARY)
            }
        } catch (error: Throwable) {
            masksByView.forEach { it?.release() }
            throw error
        } finally {
            reference.release()
            brighter.release()
            grid.release()
        }
        excluded = masksByView
    }

    /** Copies row [y] of [frame]'s exclusion mask into [destination]; all zero for the reference. */
    fun excludedRow(frame: Int, y: Int, destination: ByteArray) {
        val mask = excluded[frame]
        if (mask == null) destination.fill(0) else mask.get(y, 0, destination)
    }

    fun release() {
        excluded.forEach { it?.release() }
    }
}
