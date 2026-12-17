package ch.lkmc.kirsch.imaging

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import org.json.JSONObject
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video

/**
 * Measures how well a registered view lines up with the reference on the
 * pixels themselves, and removes the smooth misalignment that a single
 * homography leaves.
 *
 * A homography is exact only for a flat print seen through a lens without
 * distortion. Phone lenses keep some radial distortion, so views taken from
 * different directions disagree by one to several pixels toward the edges.
 * Feature matching counts those matches as outliers. That can reject views
 * that line up well once the residual is corrected, and it accepts others
 * that are a few pixels off.
 *
 * The measurement tracks a grid of textured points at half resolution with
 * pyramidal Lucas-Kanade, forward and back, and keeps the points whose two
 * directions agree. High-passed images keep broad glare from biasing the
 * flow, and points near clipped pixels are skipped. Unrelated content
 * almost never tracks consistently.
 *
 * The correction is the median displacement in each cell of a coarse grid,
 * smoothed and filled across cells without points, and applied together
 * with the homography in one interpolation. Three passes remove most of the
 * residual. Images too small to measure keep the homography alone.
 */
internal class AlignmentRefinement(referenceGray: Mat) : AutoCloseable {
    internal companion object {
        /** Share of measurable points that must track consistently in both directions. */
        const val MINIMUM_TRACKED_FRACTION = 0.4

        /** 90th-percentile residual, in full-resolution pixels, of a view that counts as aligned. */
        const val MAXIMUM_RESIDUAL_P90_PIXELS = 1.5

        /** Fewer measurable points than this leave alignment unmeasured. */
        const val MINIMUM_POINTS = 60

        private const val GRID = 24
        private const val WINDOW = 31
        private const val PYRAMID_LEVELS = 3
        private const val FORWARD_BACKWARD_LIMIT = 0.2
        private const val HIGH_PASS_SIGMA = 6.0
        private const val HIGH_PASS_GAIN = 2.0

        // Above the structure-tensor eigenvalue of sensor noise alone in the
        // high-passed image (below 1e-4 even at strong noise) and below that
        // of ordinary print texture (around 5e-3).
        private const val MINIMUM_TEXTURE = 5e-4
        private const val MAXIMUM_CLIPPED_FRACTION = 0.05
        private const val CELL = 64
        private const val MINIMUM_CELL_POINTS = 3
        private const val MINIMUM_FIELD_CELLS = 12
        private const val SMOOTHING_SIGMA_CELLS = 1.2
        private const val PASSES = 3

        /** Passes stop once nine in ten points track and the residual is this small. */
        private const val GOOD_ENOUGH_P90_PIXELS = 0.5

        /** A pass may lose this share of tracked points and still count. */
        private const val TRACKED_SHARE_SLACK = 0.05
        private const val STRIP_ROWS = 64
        private const val MAP_STEP = 8
    }

    class Measurement(val points: Int, val tracked: Int, val medianPixels: Double?, val p90Pixels: Double?) {
        val aligned: Boolean
            get() = tracked >= points * MINIMUM_TRACKED_FRACTION &&
                p90Pixels != null && p90Pixels <= MAXIMUM_RESIDUAL_P90_PIXELS

        fun toJson(): JSONObject = JSONObject().put("points", points).put("tracked", tracked)
            .put("median_px", medianPixels ?: JSONObject.NULL).put("p90_px", p90Pixels ?: JSONObject.NULL)
    }

    /**
     * [homographyOnly] measures the plain homography warp, [corrected] the
     * returned pixels when the correction was applied. Both are null when
     * the view had too few measurable points or [failure] stopped the
     * measurement.
     */
    class Outcome(val homographyOnly: Measurement?, val corrected: Measurement?, val failure: String? = null) {
        val final: Measurement? get() = corrected ?: homographyOnly

        fun toJson(): Any {
            if (failure != null) return JSONObject().put("error", failure)
            val measured = final ?: return JSONObject.NULL
            return measured.toJson().put("corrected", corrected != null)
                .also { json -> if (corrected != null) json.put("homography_only", homographyOnly?.toJson()) }
        }
    }

    private class Tracks(
        val points: Int,
        val x: FloatArray,
        val y: FloatArray,
        val dx: FloatArray,
        val dy: FloatArray,
    ) {
        val tracked: Int get() = x.size

        fun measurement(): Measurement? {
            if (points < MINIMUM_POINTS) return null
            if (tracked == 0) return Measurement(points, 0, null, null)
            // Half-resolution displacements, reported in full-resolution pixels.
            val residuals = DoubleArray(tracked) { 2.0 * hypot(dx[it].toDouble(), dy[it].toDouble()) }.sorted()
            return Measurement(points, tracked, percentile(residuals, 0.5), percentile(residuals, 0.9))
        }

        /** Residuals in half-resolution pixels, keyed by grid position. */
        fun residualsByPoint(): Map<Long, Double> = (0 until tracked).associate { index ->
            key(x[index], y[index]) to hypot(dx[index].toDouble(), dy[index].toDouble())
        }

        companion object {
            fun key(x: Float, y: Float): Long = (x.toLong() shl 32) or y.toLong()

            fun percentile(sorted: List<Double>, fraction: Double): Double =
                sorted[min(sorted.size - 1, (fraction * (sorted.size - 1) + 0.5).toInt())]
        }
    }

    // Held for the whole registration, so everything kept is 8 bit.
    private val referenceHighPass = Mat()
    private val referenceClipped = Mat()
    private val textured = Mat()
    // pyrDown's output size.
    private val halfSize = Size(((referenceGray.cols() + 1) / 2).toDouble(), ((referenceGray.rows() + 1) / 2).toDouble())
    private val criteria = TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 30, 0.01)

    init {
        val referenceHalf = Mat()
        val texture = Mat()
        try {
            Imgproc.pyrDown(referenceGray, referenceHalf)
            check(referenceHalf.size() == halfSize)
            highPass(referenceHalf, referenceHighPass)
            clipped(referenceHalf, referenceClipped)
            Imgproc.cornerMinEigenVal(referenceHighPass, texture, WINDOW)
            Imgproc.threshold(texture, texture, MINIMUM_TEXTURE, 255.0, Imgproc.THRESH_BINARY)
            texture.convertTo(textured, CvType.CV_8U)
        } catch (error: Throwable) {
            close()
            throw error
        } finally {
            referenceHalf.release()
            texture.release()
        }
    }

    /**
     * Measures how well [warped], the homography-only warp of [source]
     * (BGR, already gain-matched) with [homography] (source to reference),
     * lines up with the reference, and replaces [warped] and [valid] with
     * the corrected warp when a correction measurably helps. [valid] marks
     * pixels whose whole interpolation footprint lies inside [source].
     *
     * A failure while measuring keeps the homography-only warp and is
     * reported in the outcome instead of ending registration.
     */
    fun refine(source: Mat, homography: Mat, warped: Mat, valid: Mat): Outcome {
        val size = warped.size()
        val sourceGray = Mat()
        val sourceHalf = Mat()
        var overwriting = false
        try {
            val forward = DoubleArray(9).also { homography.get(0, 0, it) }
            val inverse = invert(forward)
            // Half-resolution pixel x sits at full-resolution 2x after pyrDown.
            val halfInverse = inverse.copyOf().also {
                it[2] *= 0.5
                it[5] *= 0.5
                it[6] *= 2.0
                it[7] *= 2.0
            }
            Imgproc.cvtColor(source, sourceGray, Imgproc.COLOR_BGR2GRAY)
            Imgproc.pyrDown(sourceGray, sourceHalf)
            sourceGray.release()
            val before = measureWarp(sourceHalf, halfInverse, null)
            val homographyOnly = before.measurement() ?: return Outcome(null, null)
            var best = before
            var bestField: Field? = null
            var field: Field? = null
            for (pass in 0 until PASSES) {
                if (goodEnough(best)) break
                // Too few tracked points cannot describe the whole view.
                if (best.tracked < best.points * MINIMUM_TRACKED_FRACTION) break
                field = Field.fit(best, field, halfSize.width.toInt(), halfSize.height.toInt()) ?: break
                val next = measureWarp(sourceHalf, halfInverse, field)
                if (!improves(next, best)) break
                best = next
                bestField = field
            }
            val corrected = best.measurement()
            if (bestField == null || corrected == null) return Outcome(homographyOnly, null)
            overwriting = true
            remap(source, inverse, bestField, 2.0, size, warped, valid)
            return Outcome(homographyOnly, corrected)
        } catch (error: Exception) {
            if (overwriting) {
                // A partly written correction must not mix with the plain warp.
                Imgproc.warpPerspective(source, warped, homography, size)
                val sourceMask = Mat(source.rows(), source.cols(), CvType.CV_8UC1, Scalar(255.0))
                try {
                    Imgproc.warpPerspective(sourceMask, valid, homography, size, Imgproc.INTER_LINEAR)
                } finally {
                    sourceMask.release()
                }
                Imgproc.threshold(valid, valid, 254.0, 255.0, Imgproc.THRESH_BINARY)
            }
            return Outcome(null, null, error.message ?: error.javaClass.simpleName)
        } finally {
            sourceGray.release()
            sourceHalf.release()
        }
    }

    private fun goodEnough(tracks: Tracks): Boolean {
        val residual = tracks.measurement()?.p90Pixels ?: return false
        return tracks.tracked >= 0.9 * tracks.points && residual <= GOOD_ENOUGH_P90_PIXELS
    }

    /**
     * A pass counts only when it keeps its share of tracked points and lowers
     * the 90th-percentile residual both on the points tracked in both passes
     * and on all of its own points. The first keeps a correction from winning
     * by losing the points it misaligns. The second keeps the reported
     * measurement, which the inlier gate uses, from getting worse through
     * points that only track after the correction.
     */
    private fun improves(next: Tracks, previous: Tracks): Boolean {
        if (next.points < MINIMUM_POINTS) return false
        val nextShare = next.tracked.toDouble() / next.points
        val previousShare = previous.tracked.toDouble() / previous.points
        if (nextShare < previousShare - TRACKED_SHARE_SLACK) return false
        val nextResiduals = next.residualsByPoint()
        val previousResiduals = previous.residualsByPoint()
        val common = nextResiduals.keys.filter(previousResiduals::containsKey)
        if (common.size < MINIMUM_POINTS) return false
        val nextP90 = Tracks.percentile(common.map(nextResiduals::getValue).sorted(), 0.9)
        val previousP90 = Tracks.percentile(common.map(previousResiduals::getValue).sorted(), 0.9)
        if (nextP90 >= previousP90) return false
        val nextOverall = next.measurement()?.p90Pixels ?: return false
        val previousOverall = previous.measurement()?.p90Pixels ?: return false
        return nextOverall < previousOverall
    }

    private fun measureWarp(sourceHalf: Mat, halfInverse: DoubleArray, field: Field?): Tracks {
        val view = Mat()
        val valid = Mat()
        try {
            remap(sourceHalf, halfInverse, field, 1.0, halfSize, view, valid)
            return track(view, valid)
        } finally {
            view.release()
            valid.release()
        }
    }

    /** Displacements d, in half-resolution pixels, with view(p + d) matching reference(p). */
    private fun track(view: Mat, valid: Mat): Tracks {
        val viewHighPass = Mat()
        val clip = Mat()
        val inner = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(2.0 * GRID + 1, 2.0 * GRID + 1))
        val start = MatOfPoint2f()
        val end = MatOfPoint2f()
        val back = MatOfPoint2f()
        val forwardStatus = MatOfByte()
        val backwardStatus = MatOfByte()
        val forwardError = MatOfFloat()
        val backwardError = MatOfFloat()
        try {
            highPass(view, viewHighPass)
            clipped(view, clip)
            Core.max(clip, referenceClipped, clip)
            Imgproc.blur(clip, clip, Size(WINDOW.toDouble(), WINDOW.toDouble()))
            Imgproc.erode(valid, inner, kernel)
            val width = view.cols()
            val insideRow = ByteArray(width)
            val clipRow = ByteArray(width)
            val textureRow = ByteArray(width)
            val candidates = ArrayList<Point>()
            for (y in GRID until view.rows() - GRID step GRID) {
                inner.get(y, 0, insideRow)
                clip.get(y, 0, clipRow)
                textured.get(y, 0, textureRow)
                for (x in GRID until width - GRID step GRID) {
                    if (insideRow[x].toInt() == 0) continue
                    if ((clipRow[x].toInt() and 0xff) > MAXIMUM_CLIPPED_FRACTION * 255) continue
                    if (textureRow[x].toInt() == 0) continue
                    candidates += Point(x.toDouble(), y.toDouble())
                }
            }
            if (candidates.size < MINIMUM_POINTS) {
                return Tracks(candidates.size, FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0))
            }
            start.fromList(candidates)
            val window = Size(WINDOW.toDouble(), WINDOW.toDouble())
            Video.calcOpticalFlowPyrLK(
                referenceHighPass, viewHighPass, start, end, forwardStatus, forwardError, window, PYRAMID_LEVELS, criteria,
            )
            Video.calcOpticalFlowPyrLK(
                viewHighPass, referenceHighPass, end, back, backwardStatus, backwardError, window, PYRAMID_LEVELS, criteria,
            )
            val ends = end.toArray()
            val backs = back.toArray()
            val forwardOk = forwardStatus.toArray()
            val backwardOk = backwardStatus.toArray()
            val kept = candidates.indices.filter { index ->
                val origin = candidates[index]
                forwardOk[index].toInt() == 1 && backwardOk[index].toInt() == 1 &&
                    hypot(backs[index].x - origin.x, backs[index].y - origin.y) < FORWARD_BACKWARD_LIMIT
            }
            return Tracks(
                candidates.size,
                FloatArray(kept.size) { candidates[kept[it]].x.toFloat() },
                FloatArray(kept.size) { candidates[kept[it]].y.toFloat() },
                FloatArray(kept.size) { (ends[kept[it]].x - candidates[kept[it]].x).toFloat() },
                FloatArray(kept.size) { (ends[kept[it]].y - candidates[kept[it]].y).toFloat() },
            )
        } finally {
            viewHighPass.release()
            clip.release()
            inner.release()
            kernel.release()
            start.release()
            end.release()
            back.release()
            forwardStatus.release()
            backwardStatus.release()
            forwardError.release()
            backwardError.release()
        }
    }

    /**
     * A smooth displacement field over half-resolution coordinates, stored
     * at the centres of [CELL]-pixel cells and interpolated bilinearly.
     */
    private class Field(val columns: Int, val rows: Int, val dx: FloatArray, val dy: FloatArray) {
        companion object {
            /** Fits the residual in [tracks] on top of [base], or returns null with too little evidence. */
            fun fit(tracks: Tracks, base: Field?, width: Int, height: Int): Field? {
                val columns = ceil(width / CELL.toDouble()).toInt()
                val rows = ceil(height / CELL.toDouble()).toInt()
                val members = Array(columns * rows) { ArrayList<Int>() }
                for (index in 0 until tracks.tracked) {
                    val column = min(columns - 1, (tracks.x[index] / CELL).toInt())
                    val row = min(rows - 1, (tracks.y[index] / CELL).toInt())
                    members[row * columns + column] += index
                }
                val measured = BooleanArray(columns * rows)
                val cellX = FloatArray(columns * rows)
                val cellY = FloatArray(columns * rows)
                members.forEachIndexed { cell, indices ->
                    if (indices.size < MINIMUM_CELL_POINTS) return@forEachIndexed
                    measured[cell] = true
                    cellX[cell] = median(indices.map { tracks.dx[it] })
                    cellY[cell] = median(indices.map { tracks.dy[it] })
                }
                if (measured.count { it } < MINIMUM_FIELD_CELLS) return null
                val dx = FloatArray(columns * rows)
                val dy = FloatArray(columns * rows)
                val filled = smooth(columns, rows, measured, cellX, cellY, dx, dy)
                fillHoles(columns, rows, filled, dx, dy)
                if (base != null) {
                    check(base.columns == columns && base.rows == rows)
                    for (cell in dx.indices) {
                        dx[cell] += base.dx[cell]
                        dy[cell] += base.dy[cell]
                    }
                }
                return Field(columns, rows, dx, dy)
            }

            private fun median(values: List<Float>): Float {
                val sorted = values.sorted()
                val middle = sorted.size / 2
                return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2f
            }

            /** Gaussian-weighted average of measured cells within two cells; returns which cells got a value. */
            private fun smooth(
                columns: Int, rows: Int, measured: BooleanArray, cellX: FloatArray, cellY: FloatArray,
                dx: FloatArray, dy: FloatArray,
            ): BooleanArray {
                val filled = BooleanArray(columns * rows)
                for (row in 0 until rows) {
                    for (column in 0 until columns) {
                        var weight = 0.0
                        var sumX = 0.0
                        var sumY = 0.0
                        for (j in maxOf(0, row - 2)..min(rows - 1, row + 2)) {
                            for (i in maxOf(0, column - 2)..min(columns - 1, column + 2)) {
                                val cell = j * columns + i
                                if (!measured[cell]) continue
                                val distance2 = ((i - column) * (i - column) + (j - row) * (j - row)).toDouble()
                                val w = exp(-distance2 / (2 * SMOOTHING_SIGMA_CELLS * SMOOTHING_SIGMA_CELLS))
                                weight += w
                                sumX += w * cellX[cell]
                                sumY += w * cellY[cell]
                            }
                        }
                        if (weight > 0) {
                            val cell = row * columns + column
                            dx[cell] = (sumX / weight).toFloat()
                            dy[cell] = (sumY / weight).toFloat()
                            filled[cell] = true
                        }
                    }
                }
                return filled
            }

            /** Extends the field outward so it stays continuous where nothing was measured. */
            private fun fillHoles(columns: Int, rows: Int, filled: BooleanArray, dx: FloatArray, dy: FloatArray) {
                while (!filled.all { it }) {
                    val next = filled.copyOf()
                    for (row in 0 until rows) {
                        for (column in 0 until columns) {
                            val cell = row * columns + column
                            if (filled[cell]) continue
                            var count = 0
                            var sumX = 0f
                            var sumY = 0f
                            for (j in maxOf(0, row - 1)..min(rows - 1, row + 1)) {
                                for (i in maxOf(0, column - 1)..min(columns - 1, column + 1)) {
                                    val neighbour = j * columns + i
                                    if (!filled[neighbour]) continue
                                    count++
                                    sumX += dx[neighbour]
                                    sumY += dy[neighbour]
                                }
                            }
                            if (count > 0) {
                                dx[cell] = sumX / count
                                dy[cell] = sumY / count
                                next[cell] = true
                            }
                        }
                    }
                    next.copyInto(filled)
                }
            }
        }

        /** Interpolates row [y] (half resolution) of the cell grid into [rowX] and [rowY]. */
        fun prepareRow(y: Double, rowX: FloatArray, rowY: FloatArray) {
            val v = (y / CELL - 0.5).coerceIn(0.0, rows - 1.0)
            val top = floor(v).toInt()
            val bottom = min(rows - 1, top + 1)
            val fraction = (v - top).toFloat()
            for (column in 0 until columns) {
                val upper = top * columns + column
                val lower = bottom * columns + column
                rowX[column] = dx[upper] + (dx[lower] - dx[upper]) * fraction
                rowY[column] = dy[upper] + (dy[lower] - dy[upper]) * fraction
            }
        }
    }

    /**
     * For each pixel x of a [size] output, samples [source] at
     * H⁻¹(x + scale·d(x / scale)), where H⁻¹ is [inverse] and d is [field] in
     * half-resolution pixels.
     *
     * The mapping is smooth, so it is evaluated every [MAP_STEP] pixels and
     * interpolated linearly in native code, one strip at a time to bound
     * memory. Over that distance the interpolation error is far below the
     * 1/32 pixel resolution of remap itself.
     */
    private fun remap(source: Mat, inverse: DoubleArray, field: Field?, scale: Double, size: Size, warped: Mat, valid: Mat) {
        val width = size.width.toInt()
        val height = size.height.toInt()
        // One grid point past each edge, so every output pixel lies between grid points.
        val gridColumns = (width - 1) / MAP_STEP + 2
        val gridRows = (height - 1) / MAP_STEP + 2
        val grid = FloatArray(gridColumns * gridRows * 2)
        val rowX = FloatArray(field?.columns ?: 0)
        val rowY = FloatArray(field?.columns ?: 0)
        val lastColumn = (field?.columns ?: 1) - 1.0
        for (row in 0 until gridRows) {
            val y = (row * MAP_STEP).toDouble()
            field?.prepareRow(y / scale, rowX, rowY)
            for (column in 0 until gridColumns) {
                var px = (column * MAP_STEP).toDouble()
                var py = y
                if (field != null) {
                    val u = (px / scale / CELL - 0.5).coerceIn(0.0, lastColumn)
                    val left = u.toInt()
                    val right = min(field.columns - 1, left + 1)
                    val fraction = (u - left).toFloat()
                    px += scale * (rowX[left] + (rowX[right] - rowX[left]) * fraction)
                    py += scale * (rowY[left] + (rowY[right] - rowY[left]) * fraction)
                }
                val w = inverse[6] * px + inverse[7] * py + inverse[8]
                val index = 2 * (row * gridColumns + column)
                grid[index] = ((inverse[0] * px + inverse[1] * py + inverse[2]) / w).toFloat()
                grid[index + 1] = ((inverse[3] * px + inverse[4] * py + inverse[5]) / w).toFloat()
            }
        }
        warped.create(height, width, source.type())
        valid.create(height, width, CvType.CV_8UC1)
        val coarse = Mat(gridRows, gridColumns, CvType.CV_32FC2)
        val transform = Mat(2, 3, CvType.CV_64FC1)
        val strip = Mat()
        val noMap = Mat()
        val inside = Scalar(source.cols() - 1.0, source.rows() - 1.0)
        try {
            coarse.put(0, 0, grid)
            for (top in 0 until height step STRIP_ROWS) {
                val rows = min(STRIP_ROWS, height - top)
                // Output pixel (x, y) reads grid position (x, top + y) / MAP_STEP.
                transform.put(0, 0, 1.0 / MAP_STEP, 0.0, 0.0, 0.0, 1.0 / MAP_STEP, top.toDouble() / MAP_STEP)
                Imgproc.warpAffine(
                    coarse, strip, transform, Size(width.toDouble(), rows.toDouble()),
                    Imgproc.INTER_LINEAR + Imgproc.WARP_INVERSE_MAP, Core.BORDER_REPLICATE,
                )
                // Strip headers share the outputs' memory, so both write in place.
                val target = warped.rowRange(top, top + rows)
                val validTarget = valid.rowRange(top, top + rows)
                try {
                    Imgproc.remap(source, target, strip, noMap, Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar.all(0.0))
                    // The whole interpolation footprint must lie inside the source.
                    Core.inRange(strip, Scalar(0.0, 0.0), inside, validTarget)
                } finally {
                    target.release()
                    validTarget.release()
                }
            }
        } finally {
            coarse.release()
            transform.release()
            strip.release()
            noMap.release()
        }
    }

    private fun highPass(gray: Mat, output: Mat) {
        val low = Mat()
        try {
            Imgproc.GaussianBlur(gray, low, Size(0.0, 0.0), HIGH_PASS_SIGMA)
            Core.addWeighted(gray, HIGH_PASS_GAIN, low, -HIGH_PASS_GAIN, 128.0, output)
        } finally {
            low.release()
        }
    }

    /** 255 where [gray] is clipped (outside 16..235), else 0. */
    private fun clipped(gray: Mat, output: Mat) {
        Core.inRange(gray, Scalar(16.0), Scalar(235.0), output)
        Core.bitwise_not(output, output)
    }

    private fun invert(matrix: DoubleArray): DoubleArray {
        val (a, b, c) = Triple(matrix[0], matrix[1], matrix[2])
        val (d, e, f) = Triple(matrix[3], matrix[4], matrix[5])
        val (g, h, i) = Triple(matrix[6], matrix[7], matrix[8])
        val determinant = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        require(determinant != 0.0 && determinant.isFinite()) { "Singular homography" }
        return doubleArrayOf(
            (e * i - f * h) / determinant, (c * h - b * i) / determinant, (b * f - c * e) / determinant,
            (f * g - d * i) / determinant, (a * i - c * g) / determinant, (c * d - a * f) / determinant,
            (d * h - e * g) / determinant, (b * g - a * h) / determinant, (a * e - b * d) / determinant,
        )
    }

    override fun close() {
        referenceHighPass.release()
        referenceClipped.release()
        textured.release()
    }
}
