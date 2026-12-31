package ch.lkmc.kirsch.imaging

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.geometry.Geometry
import org.opencv.imgproc.Imgproc

object ConservativeFusion {
    data class Result(val image: Mat, val confidence: Mat, val failure: Mat)

    /**
     * A pixel's registered views, sorted by luma, split into the sample the
     * glare policy anchors on and the contiguous run of samples that agree
     * with it. [first] is inclusive, [lastExclusive] exclusive; both are
     * positions in the sorted arrays, not frame indices. An empty selection
     * ([lastExclusive] == [first]) means the pixel had no valid view.
     */
    data class Selection(val anchor: Int, val first: Int, val lastExclusive: Int) {
        val size: Int get() = lastExclusive - first
    }

    /**
     * A view is a temporal outlier when the brightest sample sits this far
     * above the low-percentile sample. Specular highlights on a glossy print
     * move between views; the surface underneath does not.
     */
    const val OUTLIER_SPREAD = 24

    /** ...and when the median has also been pulled up this far above the low sample. */
    const val OUTLIER_MEDIAN_LIFT = 10

    /**
     * Samples within this many luma code values of the anchor are treated as
     * agreeing observations of the same surface and are averaged.
     *
     * Averaging matters: selecting a single sample per pixel keeps
     * single-frame noise in full and, because neighbouring pixels can resolve
     * to different frames, adds a switching speckle that no single input
     * frame has. Averaging the agreeing run removes both without changing
     * which samples the glare policy considers acceptable.
     *
     * The value stays strictly below [OUTLIER_SPREAD] so a sample far enough
     * above the anchor to have triggered outlier rejection can never rejoin
     * through the agreement window.
     */
    const val AGREEMENT_TOLERANCE = 10

    private const val COLOR_AGREEMENT_TOLERANCE = 16
    private const val MINIMUM_CLEAN_VIEWS = 2
    private const val HIGHLIGHT_SUPPORT_DIAMETER = 11
    private const val HIGHLIGHT_FRINGE_RADIUS = 24
    private const val MINIMUM_HIGHLIGHT_DENSITY = 0.70
    private const val DETAIL_DIAMETER = 7
    private const val DETAIL_CONTRAST = 7
    private const val DETAIL_AGREEMENT_TOLERANCE = 2

    /**
     * Where replacement stops inside glare that lacks two clean views, the
     * correction fades in over this many pixels instead of ending in a hard
     * edge beside the remaining glare.
     */
    private const val UNSUPPORTED_GLARE_FEATHER = 16.0

    /**
     * Anchors on a sample and returns the run of samples that agree with it.
     *
     * The anchor is the median view, or the low-percentile view when the
     * spread across views indicates a moving highlight. This is the
     * conservative glare decision and is unchanged; the agreement run only
     * decides how many of the acceptable samples are averaged together.
     *
     * [sortedLumas] must be ascending over its first [validCount] entries.
     */
    fun select(
        sortedLumas: IntArray,
        validCount: Int,
        tolerance: Int = AGREEMENT_TOLERANCE,
    ): Selection {
        require(validCount >= 0 && validCount <= sortedLumas.size)
        require(tolerance >= 0)
        if (validCount == 0) return Selection(anchor = -1, first = 0, lastExclusive = 0)
        val anchor = if (validCount < 3) {
            validCount / 2
        } else {
            val low = (validCount - 1) / 5
            val median = (validCount - 1) / 2
            val movingHighlight = sortedLumas[validCount - 1] - sortedLumas[low] >= OUTLIER_SPREAD &&
                sortedLumas[median] - sortedLumas[low] >= OUTLIER_MEDIAN_LIFT
            if (movingHighlight) low else median
        }
        return agreeingRun(sortedLumas, validCount, anchor, tolerance)
    }

    private fun agreeingRun(sortedLumas: IntArray, validCount: Int, anchor: Int, tolerance: Int): Selection {
        val anchorLuma = sortedLumas[anchor]
        var first = anchor
        while (first > 0 && anchorLuma - sortedLumas[first - 1] <= tolerance) first -= 1
        var lastExclusive = anchor + 1
        while (lastExclusive < validCount && sortedLumas[lastExclusive] - anchorLuma <= tolerance) {
            lastExclusive += 1
        }
        return Selection(anchor, first, lastExclusive)
    }

    /**
     * [contributingFrameCount] is how many of [images] can actually supply a
     * sample — registration rejects arrive here as zero images behind an
     * all-zero mask and never raise a pixel's valid count, so scaling
     * confidence by `images.size` would report a ceiling the map can never
     * reach.
     */
    fun fuse(
        images: List<Mat>,
        masks: List<Mat>,
        referenceIndex: Int,
        contributingFrameCount: Int = images.size,
    ): Result = fuseInternal(images, masks, referenceIndex, contributingFrameCount, defaultWorkers(images))

    /** Explicit worker count for deterministic parallel-versus-sequential tests. */
    internal fun fuseWithWorkers(
        images: List<Mat>,
        masks: List<Mat>,
        referenceIndex: Int,
        contributingFrameCount: Int,
        workers: Int,
    ): Result = fuseInternal(images, masks, referenceIndex, contributingFrameCount, workers)

    private fun defaultWorkers(images: List<Mat>): Int {
        val height = images.firstOrNull()?.rows() ?: return 1
        if (height <= 0) return 1
        return min(height, maxOf(1, Runtime.getRuntime().availableProcessors() - 1))
    }

    private fun fuseInternal(
        images: List<Mat>,
        masks: List<Mat>,
        referenceIndex: Int,
        contributingFrameCount: Int,
        requestedWorkers: Int,
    ): Result {
        require(images.isNotEmpty() && images.size == masks.size)
        require(referenceIndex in images.indices)
        val height = images[0].rows()
        val width = images[0].cols()
        require(images.all { it.rows() == height && it.cols() == width && it.type() == CvType.CV_8UC3 })
        require(height > 0 && width > 0)
        require(masks.all { it.rows() == height && it.cols() == width && it.type() == CvType.CV_8UC1 })
        require(requestedWorkers >= 1)
        val confidenceDivisor = contributingFrameCount.coerceIn(1, images.size)
        val output = Mat()
        val confidence = Mat()
        val failure = Mat()
        val supportedHighlights = Mat()
        val replacementWeights = Mat()
        val details = Mat()
        // Both highlight rows and fusion rows are independent, so splitting the
        // row range across workers is a pure speedup: the output is
        // byte-identical to the sequential order. Mat.get/put on disjoint rows
        // are plain native copies with no shared state, and Future.get provides
        // the happens-before edge for the workers' writes.
        val workers = requestedWorkers.coerceAtMost(height)
        try {
            output.create(height, width, CvType.CV_8UC3)
            confidence.create(height, width, CvType.CV_8UC1)
            failure.create(height, width, CvType.CV_8UC1)
            supportedHighlights.create(height, width, CvType.CV_8UC1)
            val glareDonors = GlareDonors(images, masks, referenceIndex)
            val unsupportedGlare = findSupportedHighlights(
                images, masks, referenceIndex, glareDonors, supportedHighlights, workers,
            )
            try {
                featherTowards(unsupportedGlare, replacementWeights)
            } finally {
                unsupportedGlare.release()
            }
            findDetail(images[referenceIndex], details)
            forEachRowBand(workers, height) { rowStart, rowEnd ->
                fuseRows(images, masks, glareDonors, supportedHighlights, replacementWeights, details, referenceIndex, rowStart, rowEnd, width, confidenceDivisor, output, confidence, failure)
            }
            return Result(output, confidence, failure)
        } catch (error: Throwable) {
            output.release()
            confidence.release()
            failure.release()
            throw error
        } finally {
            supportedHighlights.release()
            replacementWeights.release()
            details.release()
        }
    }

    private fun forEachRowBand(workers: Int, height: Int, action: (Int, Int) -> Unit) {
        if (workers <= 1) {
            action(0, height)
            return
        }
        val executor = Executors.newFixedThreadPool(workers)
        try {
            val bandRows = (height + workers - 1) / workers
            val bands = (0 until workers).mapNotNull { band ->
                val rowStart = band * bandRows
                val rowEnd = min(height, rowStart + bandRows)
                if (rowStart >= rowEnd) {
                    null
                } else {
                    executor.submit { action(rowStart, rowEnd) }
                }
            }
            try {
                bands.forEach { band -> band.get() }
            } catch (error: ExecutionException) {
                // Best-effort cancellation: the row loops are compute-bound
                // native calls, so interruption may not stop bands that already
                // started; the first failure is what the caller reports either
                // way.
                executor.shutdownNow()
                throw error.cause ?: error
            } catch (interrupted: InterruptedException) {
                executor.shutdownNow()
                Thread.currentThread().interrupt()
                throw interrupted
            }
        } finally {
            executor.shutdown()
            // On success every future was already awaited, so this returns
            // immediately. After a failure it blocks until the surviving bands
            // stop, guaranteeing no worker touches shared Mats once the caller
            // unwinds.
            var interrupted = false
            while (!executor.isTerminated) {
                try {
                    executor.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /**
     * Writes 255 at least [UNSUPPORTED_GLARE_FEATHER] pixels away from
     * [unsupported] and ramps to 0 on it. An empty [unsupported] gives 255
     * everywhere, so supported glare that ends in clean print keeps its full
     * correction.
     *
     * The ramp is computed at half resolution: a full-resolution float
     * distance map would take 48 MB at 4000 x 3000, and a 16 px ramp loses
     * nothing at half the resolution.
     */
    private fun featherTowards(unsupported: Mat, weights: Mat) {
        if (Core.countNonZero(unsupported) == 0) {
            // distanceTransform has no zero pixel to measure from and
            // returns 0 everywhere, which would disable every correction.
            weights.create(unsupported.size(), CvType.CV_8UC1)
            weights.setTo(Scalar.all(255.0))
            return
        }
        val half = Mat()
        val distance = Mat()
        try {
            val halfSize = Size(ceil(unsupported.cols() / 2.0), ceil(unsupported.rows() / 2.0))
            Imgproc.resize(unsupported, half, halfSize, 0.0, 0.0, Imgproc.INTER_AREA)
            // Any unsupported pixel in a 2 x 2 block counts, so the ramp
            // never starts inside glare that stays.
            Imgproc.threshold(half, half, 0.0, 255.0, Imgproc.THRESH_BINARY_INV)
            Imgproc.distanceTransform(half, distance, Geometry.DIST_L2, Imgproc.DIST_MASK_PRECISE)
            distance.convertTo(half, CvType.CV_8U, 255.0 / (UNSUPPORTED_GLARE_FEATHER / 2))
            Imgproc.resize(half, weights, unsupported.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        } finally {
            half.release()
            distance.release()
        }
    }

    /**
     * Keeps only the regions of [unsupported] that touch the [supported]
     * correction. Only those border corrected pixels; a separate region
     * would just fade correct pixels near, for example, a shadow in one
     * view. Regions are compared on 4 x 4 blocks with one block of slack,
     * because the density test trims a few pixels from every region's edge.
     * A shadow within that distance of corrected glare still looks like
     * glare without clean views, and still fades the correction beside it.
     */
    private fun keepTouching(unsupported: Mat, supported: Mat) {
        if (Core.countNonZero(unsupported) == 0) return
        val blocks = Size(ceil(unsupported.cols() / 4.0), ceil(unsupported.rows() / 4.0))
        val small = Mat()
        val seeds = Mat()
        val labels = Mat()
        val kept = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        try {
            Imgproc.resize(unsupported, small, blocks, 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.threshold(small, small, 0.0, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.resize(supported, seeds, blocks, 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.threshold(seeds, seeds, 0.0, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.dilate(seeds, seeds, kernel)
            val regions = Imgproc.connectedComponents(small, labels, 8, CvType.CV_32S)
            val count = (blocks.width * blocks.height).toInt()
            val labelValues = IntArray(count).also { labels.get(0, 0, it) }
            val seedValues = ByteArray(count).also { seeds.get(0, 0, it) }
            val touching = BooleanArray(regions)
            for (index in 0 until count) if (seedValues[index].toInt() != 0) touching[labelValues[index]] = true
            touching[0] = false
            kept.create(small.size(), CvType.CV_8UC1)
            kept.put(0, 0, ByteArray(count) { if (touching[labelValues[it]]) -1 else 0 })
            Imgproc.resize(kept, kept, unsupported.size(), 0.0, 0.0, Imgproc.INTER_NEAREST)
            Core.bitwise_and(unsupported, kept, unsupported)
        } finally {
            small.release()
            seeds.release()
            labels.release()
            kept.release()
            kernel.release()
        }
    }

    // Even a one-pixel shift can erase a faint line while every sample
    // passes the flat-area noise tolerance. Protect a neighborhood on both
    // sides of the line, including color edges with little luma change.
    private fun findDetail(reference: Mat, details: Mat) {
        val diameter = DETAIL_DIAMETER.toDouble()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(diameter, diameter))
        val plane = Mat()
        try {
            for (channel in 0..2) {
                Core.extractChannel(reference, plane, channel)
                Imgproc.morphologyEx(plane, plane, Imgproc.MORPH_GRADIENT, kernel)
                if (channel == 0) plane.copyTo(details) else Core.max(details, plane, details)
            }
        } finally {
            kernel.release()
            plane.release()
        }
    }

    // A single dark sample (such as a shadow) must neither authorize a
    // replacement nor hide a pair of agreeing observations above it.
    private fun cleanAnchor(
        imageRows: List<ByteArray>, offset: Int, indices: IntArray, lumas: IntArray,
        count: Int, referenceIndex: Int,
    ): Int {
        if (count < MINIMUM_CLEAN_VIEWS + 1) return -1
        val reference = imageRows[referenceIndex]
        val referenceLuma = lumas[(0 until count).first { indices[it] == referenceIndex }]
        for (candidate in 0 until count) {
            if (referenceLuma - lumas[candidate] <= AGREEMENT_TOLERANCE) break
            val anchor = imageRows[indices[candidate]]
            var liftedChannels = 0
            var darkerChannel = false
            for (channel in 0..2) {
                val lift = (reference[offset + channel].toInt() and 0xff) - (anchor[offset + channel].toInt() and 0xff)
                if (lift >= AGREEMENT_TOLERANCE) liftedChannels++
                if (lift < -COLOR_AGREEMENT_TOLERANCE) darkerChannel = true
            }
            if (darkerChannel || liftedChannels < 2) continue
            var agreeing = 1
            for (other in candidate + 1 until count) {
                if (lumas[other] - lumas[candidate] > AGREEMENT_TOLERANCE ||
                    referenceLuma - lumas[other] <= AGREEMENT_TOLERANCE
                ) break
                if (colorsAgree(imageRows[indices[other]], anchor, offset)) agreeing++
                if (agreeing >= MINIMUM_CLEAN_VIEWS) return candidate
            }
        }
        return -1
    }

    /**
     * Fills [highlights] with the glare lift that may be replaced and returns
     * a mask of glare beside it that may not, because fewer than two clean
     * views agree there or too few views cover it. The caller releases the
     * returned mask.
     */
    private fun findSupportedHighlights(
        images: List<Mat>, masks: List<Mat>, referenceIndex: Int, donors: GlareDonors, highlights: Mat, workers: Int,
    ): Mat {
        val width = highlights.cols()
        val candidates = Mat()
        val support = Mat()
        val diameter = HIGHLIGHT_SUPPORT_DIAMETER.toDouble()
        val size = Size(diameter, diameter)
        var kernel: Mat? = null
        var fringe: Mat? = null
        try {
            candidates.create(highlights.rows(), width, CvType.CV_8UC1)
            forEachRowBand(workers, highlights.rows()) { rowStart, rowEnd ->
                highlightRows(images, masks, referenceIndex, donors, highlights, candidates, rowStart, rowEnd)
            }
            // Requiring a completely solid patch loses reflections crossing
            // white print detail or gaps in registration. Seek a dense core,
            // then admit only pixels that independently passed the color and
            // two-view tests. Thin displaced edges cannot form a core alone.
            // The density is a plain mean, so holes in a reflection count by
            // area; round dilations keep the corrected area from ending in
            // axis-aligned blocks.
            kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, size)
            val fringeDiameter = 2.0 * HIGHLIGHT_FRINGE_RADIUS + 1
            fringe = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(fringeDiameter, fringeDiameter))

            fun dense(binary: Mat) {
                Imgproc.blur(binary, binary, size)
                Imgproc.threshold(binary, binary, 255.0 * MINIMUM_HIGHLIGHT_DENSITY, 255.0, Imgproc.THRESH_BINARY)
            }

            fun retainSupported(minimumLift: Int, expansion: Mat) {
                Imgproc.threshold(highlights, support, minimumLift - 1.0, 255.0, Imgproc.THRESH_BINARY)
                dense(support)
                Imgproc.dilate(support, support, expansion)
                Core.bitwise_and(highlights, support, highlights)
            }

            // Only a strong reflection authorizes correction. Its fading
            // fringe must still have its own local, multi-view support.
            retainSupported(OUTLIER_SPREAD, fringe)
            retainSupported(AGREEMENT_TOLERANCE + 1, kernel)

            // Glare that stays: dense, so thin displaced edges, where one
            // view is darker, do not count, and touching the correction.
            Imgproc.threshold(highlights, support, 0.0, 255.0, Imgproc.THRESH_BINARY)
            Core.bitwise_not(support, support)
            Core.bitwise_and(candidates, support, candidates)
            dense(candidates)
            Core.bitwise_not(support, support)
            keepTouching(candidates, support)
            return candidates
        } catch (error: Throwable) {
            candidates.release()
            throw error
        } finally {
            support.release()
            fringe?.release()
            kernel?.release()
        }
    }

    /** Computes [highlights] and [candidates] for one disjoint band of rows. */
    private fun highlightRows(
        images: List<Mat>,
        masks: List<Mat>,
        referenceIndex: Int,
        donors: GlareDonors,
        highlights: Mat,
        candidates: Mat,
        rowStart: Int,
        rowEnd: Int,
    ) {
        val width = highlights.cols()
        val imageRows = images.map { ByteArray(width * 3) }
        val maskRows = masks.map { ByteArray(width) }
        val highlightRow = ByteArray(width)
        val donorRows = images.map { ByteArray(width) }
        val candidateRow = ByteArray(width)
        val sampleIndices = IntArray(images.size)
        val sampleLumas = IntArray(images.size)
        val donorScratch = donors.newRowScratch()
        for (row in rowStart until rowEnd) {
            images.forEachIndexed { index, image ->
                image.get(row, 0, imageRows[index])
                masks[index].get(row, 0, maskRows[index])
                donors.excludedRow(index, row, donorRows[index], donorScratch)
            }
            for (column in 0 until width) {
                highlightRow[column] = 0
                candidateRow[column] = 0
                if (maskRows[referenceIndex][column].toInt() and 0xff == 0) continue
                val offset = column * 3
                val count = collectSamples(imageRows, maskRows, column, sampleIndices, sampleLumas, donorRows)
                // The reference is never excluded as a donor and its mask was
                // checked above, so it is always a sample.
                val reference = (0 until count).firstOrNull { sampleIndices[it] == referenceIndex } ?: continue
                // Registration coverage, not donor exclusion: a view excluded
                // as a donor still shows how far the reference is lifted. Any
                // lift past the agreement tolerance counts: where every view
                // shows glare, the spread stays small while the corrected area
                // beside it is far darker.
                var covering = 0
                var darkest = sampleLumas[reference]
                maskRows.forEachIndexed { index, mask ->
                    if (mask[column].toInt() != 0) {
                        covering++
                        darkest = minOf(darkest, lumaAt(imageRows[index], offset))
                    }
                }
                if (covering < MINIMUM_CLEAN_VIEWS + 1 || sampleLumas[reference] - darkest > AGREEMENT_TOLERANCE) {
                    candidateRow[column] = 0xff.toByte()
                }
                val anchor = cleanAnchor(imageRows, offset, sampleIndices, sampleLumas, count, referenceIndex)
                if (anchor < 0) continue
                highlightRow[column] = (sampleLumas[reference] - sampleLumas[anchor]).toByte()
            }
            highlights.put(row, 0, highlightRow)
            candidates.put(row, 0, candidateRow)
        }
    }

    private fun collectSamples(
        imageRows: List<ByteArray>, maskRows: List<ByteArray>, column: Int,
        sampleIndices: IntArray, sampleLumas: IntArray, excludedDonorRows: List<ByteArray>?,
    ): Int {
        val offset = column * 3
        var count = 0
        imageRows.indices.forEach { index ->
            if (maskRows[index][column].toInt() and 0xff != 0 &&
                (excludedDonorRows == null || excludedDonorRows[index][column].toInt() == 0)
            ) {
                val luma = lumaAt(imageRows[index], offset)
                var insertion = count
                while (insertion > 0 && sampleLumas[insertion - 1] > luma) {
                    sampleLumas[insertion] = sampleLumas[insertion - 1]
                    sampleIndices[insertion] = sampleIndices[insertion - 1]
                    insertion--
                }
                sampleLumas[insertion] = luma
                sampleIndices[insertion] = index
                count++
            }
        }
        return count
    }

    private fun lumaAt(row: ByteArray, offset: Int): Int {
        val b = row[offset].toInt() and 0xff
        val g = row[offset + 1].toInt() and 0xff
        val r = row[offset + 2].toInt() and 0xff
        return (29 * b + 150 * g + 77 * r) shr 8
    }

    private fun colorsAgree(
        source: ByteArray, anchor: ByteArray, offset: Int, tolerance: Int = COLOR_AGREEMENT_TOLERANCE,
    ): Boolean =
        (0..2).all { channel ->
            abs((source[offset + channel].toInt() and 0xff) - (anchor[offset + channel].toInt() and 0xff)) <= tolerance
        }

    private fun fuseRows(
        images: List<Mat>,
        masks: List<Mat>,
        donors: GlareDonors,
        supportedHighlights: Mat,
        replacementWeights: Mat,
        details: Mat,
        referenceIndex: Int,
        rowStart: Int,
        rowEnd: Int,
        width: Int,
        confidenceDivisor: Int,
        output: Mat,
        confidence: Mat,
        failure: Mat,
    ) {
        val imageRows = images.map { ByteArray(width * 3) }
        val maskRows = masks.map { ByteArray(width) }
        val outputRow = ByteArray(width * 3)
        val confidenceRow = ByteArray(width)
        val failureRow = ByteArray(width)
        val detailRow = ByteArray(width)
        val highlightRow = ByteArray(width)
        val weightRow = ByteArray(width)
        val donorRows = images.map { ByteArray(width) }
        val sampleIndices = IntArray(images.size)
        val sampleLumas = IntArray(images.size)
        val donorScratch = donors.newRowScratch()
        for (row in rowStart until rowEnd) {
            images.forEachIndexed { index, image ->
                image.get(row, 0, imageRows[index])
                masks[index].get(row, 0, maskRows[index])
                donors.excludedRow(index, row, donorRows[index], donorScratch)
            }
            supportedHighlights.get(row, 0, highlightRow)
            replacementWeights.get(row, 0, weightRow)
            details.get(row, 0, detailRow)
            for (column in 0 until width) {
                val sourceOffset = column * 3
                val supportedLift = highlightRow[column].toInt() and 0xff
                val restriction = if (supportedLift > 0) donorRows else null
                val validCount = collectSamples(imageRows, maskRows, column, sampleIndices, sampleLumas, restriction)
                var allSaturated = validCount > 0
                for (index in 0 until validCount) allSaturated = allSaturated && sampleLumas[index] >= 250
                val referencePosition = (0 until validCount).firstOrNull { sampleIndices[it] == referenceIndex }
                val clean = if (supportedLift > 0 && referencePosition != null) {
                    cleanAnchor(imageRows, sourceOffset, sampleIndices, sampleLumas, validCount, referenceIndex)
                } else -1
                val lift = if (clean >= 0) supportedLift else 0
                val selection = when {
                    referencePosition == null -> select(sampleLumas, validCount)
                    clean >= 0 -> agreeingRun(sampleLumas, validCount, clean, AGREEMENT_TOLERANCE)
                    else -> agreeingRun(sampleLumas, validCount, referencePosition, AGREEMENT_TOLERANCE)
                }
                var contributors = 0
                if (selection.size == 0) {
                    outputRow[sourceOffset] = imageRows[referenceIndex][sourceOffset]
                    outputRow[sourceOffset + 1] = imageRows[referenceIndex][sourceOffset + 1]
                    outputRow[sourceOffset + 2] = imageRows[referenceIndex][sourceOffset + 2]
                } else {
                    // Prefer the unwarped reference when it agrees with the
                    // glare anchor in luma. Equal luma alone cannot establish
                    // color agreement at a shifted colored edge.
                    val referenceSelected = (selection.first until selection.lastExclusive).any {
                        sampleIndices[it] == referenceIndex
                    }
                    val colorAnchor = imageRows[
                        if (referenceSelected) referenceIndex else sampleIndices[selection.anchor]
                    ]
                    val tolerance = if (referenceSelected && (detailRow[column].toInt() and 0xff) >= DETAIL_CONTRAST) {
                        DETAIL_AGREEMENT_TOLERANCE
                    } else COLOR_AGREEMENT_TOLERANCE
                    var sumB = 0
                    var sumG = 0
                    var sumR = 0
                    for (position in selection.first until selection.lastExclusive) {
                        val source = imageRows[sampleIndices[position]]
                        if (!colorsAgree(source, colorAnchor, sourceOffset, tolerance)) continue
                        contributors++
                        sumB += source[sourceOffset].toInt() and 0xff
                        sumG += source[sourceOffset + 1].toInt() and 0xff
                        sumR += source[sourceOffset + 2].toInt() and 0xff
                    }
                    val rounding = contributors / 2
                    outputRow[sourceOffset] = ((sumB + rounding) / contributors).toByte()
                    outputRow[sourceOffset + 1] = ((sumG + rounding) / contributors).toByte()
                    outputRow[sourceOffset + 2] = ((sumR + rounding) / contributors).toByte()
                    if (lift in 1 until OUTLIER_SPREAD) {
                        // Fade out the reference's share of a normal average
                        // as glare strengthens. A hard switch leaves a bright
                        // outline at the recovery threshold.
                        val weight = OUTLIER_SPREAD - lift
                        val divisor = (OUTLIER_SPREAD - AGREEMENT_TOLERANCE) * (contributors + 1)
                        for (channel in sourceOffset..sourceOffset + 2) {
                            val recovered = outputRow[channel].toInt() and 0xff
                            val original = imageRows[referenceIndex][channel].toInt() and 0xff
                            outputRow[channel] = ((recovered * (divisor - weight) + original * weight + divisor / 2) / divisor).toByte()
                        }
                        contributors++
                    }
                    val weight = weightRow[column].toInt() and 0xff
                    if (clean >= 0 && weight < 255) {
                        for (channel in sourceOffset..sourceOffset + 2) {
                            val recovered = outputRow[channel].toInt() and 0xff
                            val original = imageRows[referenceIndex][channel].toInt() and 0xff
                            outputRow[channel] = ((recovered * weight + original * (255 - weight) + 127) / 255).toByte()
                        }
                        // The faded part of the output is the reference alone,
                        // so the maps describe the correction actually applied.
                        contributors = 1 + ((contributors - 1) * weight + 127) / 255
                    }
                }
                confidenceRow[column] = minOf(255, contributors * 255 / confidenceDivisor).toByte()
                failureRow[column] = if (validCount < 3 || contributors < 2 || allSaturated) 0xff.toByte() else 0
            }
            output.put(row, 0, outputRow)
            confidence.put(row, 0, confidenceRow)
            failure.put(row, 0, failureRow)
        }
    }
}
