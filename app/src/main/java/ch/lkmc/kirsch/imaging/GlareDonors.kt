package ch.lkmc.kirsch.imaging

import kotlin.math.min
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
 *
 * Any nonzero mask byte means the view covers that pixel, as in fusion's row
 * pass, so masks are normalized before they gate the evidence. Evidence is
 * also limited to pixels the reference covers: comparing against a masked-out
 * reference value would leak unreliable differences into valid neighbours
 * through the coarse blur.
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

    /**
     * Per view, the blurred share (0 to 255) of each coarse cell where the
     * view is brighter than the reference; null for the reference. Kept
     * coarse and interpolated per row: a full-resolution mask per view
     * would hold another 12 MB per view at 4000 x 3000.
     */
    private val evidence: List<ByteArray?>

    // Bilinear sampling of the grid at each full-resolution column, with the
    // pixel-centre convention of Imgproc.resize.
    private val leftColumn = IntArray(width)
    private val rightColumn = IntArray(width)
    private val columnWeight = FloatArray(width)

    init {
        val evidenceByView = MutableList<ByteArray?>(images.size) { null }
        // Downsample the binary evidence after differencing. Averaging
        // first would cancel opposite shifts of small printed details.
        val reference = Mat()
        val referenceMask = Mat()
        val brighter = Mat()
        val mask = Mat()
        val grid = Mat()
        try {
            Imgproc.cvtColor(images[referenceIndex], reference, Imgproc.COLOR_BGR2GRAY)
            Imgproc.threshold(masks[referenceIndex], referenceMask, 0.0, 255.0, Imgproc.THRESH_BINARY)
            images.forEachIndexed { index, image ->
                if (index == referenceIndex) return@forEachIndexed
                Imgproc.cvtColor(image, brighter, Imgproc.COLOR_BGR2GRAY)
                Core.subtract(brighter, reference, brighter)
                Imgproc.threshold(brighter, brighter, ConservativeFusion.OUTLIER_SPREAD - 1.0, 255.0, Imgproc.THRESH_BINARY)
                Imgproc.threshold(masks[index], mask, 0.0, 255.0, Imgproc.THRESH_BINARY)
                Core.bitwise_and(brighter, mask, brighter)
                Core.bitwise_and(brighter, referenceMask, brighter)
                Imgproc.resize(brighter, grid, Size(columns.toDouble(), rows.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                Imgproc.blur(grid, grid, Size(NEIGHBORHOOD_CELLS, NEIGHBORHOOD_CELLS))
                evidenceByView[index] = ByteArray(columns * rows).also { grid.get(0, 0, it) }
            }
        } finally {
            reference.release()
            referenceMask.release()
            brighter.release()
            mask.release()
            grid.release()
        }
        evidence = evidenceByView
        for (x in 0 until width) {
            val u = ((x + 0.5) * columns / width - 0.5).coerceIn(0.0, columns - 1.0)
            leftColumn[x] = u.toInt()
            rightColumn[x] = min(columns - 1, leftColumn[x] + 1)
            columnWeight[x] = (u - leftColumn[x]).toFloat()
        }
    }

    /** Reusable float buffer for one [excludedRow] call. */
    fun newRowScratch(): FloatArray = FloatArray(columns)

    /**
     * Writes row [y] of [frame]'s exclusion mask into [destination]: -1
     * (255) where the view may not donate, else 0; all zero for the
     * reference. Safe to call from several threads.
     */
    fun excludedRow(frame: Int, y: Int, destination: ByteArray) =
        excludedRow(frame, y, destination, newRowScratch())

    /**
     * Same as [excludedRow] but reuses [row] instead of allocating a float
     * row per call. Each thread needs its own scratch array.
     */
    fun excludedRow(frame: Int, y: Int, destination: ByteArray, row: FloatArray) {
        check(row.size >= columns) { "Row scratch is smaller than the donor grid" }
        val grid = evidence[frame]
        if (grid == null) {
            destination.fill(0)
            return
        }
        val v = ((y + 0.5) * rows / height - 0.5).coerceIn(0.0, rows - 1.0)
        val top = v.toInt()
        val bottom = min(rows - 1, top + 1)
        val rowWeight = (v - top).toFloat()
        for (column in 0 until columns) {
            val upper = grid[top * columns + column].toInt() and 0xff
            val lower = grid[bottom * columns + column].toInt() and 0xff
            row[column] = upper + (lower - upper) * rowWeight
        }
        val threshold = (255 * MAX_OPPOSITE_FRACTION).toFloat()
        for (x in 0 until width) {
            val left = row[leftColumn[x]]
            val value = left + (row[rightColumn[x]] - left) * columnWeight[x]
            destination[x] = if (value > threshold) -1 else 0
        }
    }
}
