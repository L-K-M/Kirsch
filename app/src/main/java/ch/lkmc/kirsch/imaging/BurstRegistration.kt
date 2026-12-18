package ch.lkmc.kirsch.imaging

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.KeyPoint
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc

object BurstRegistration {
    private const val MINIMUM_MATCHES = 12
    // Before registration the score also changes with framing and glare
    // position, by up to about a third between equally sharp views. This
    // only skips views too blurred to be worth registering (about 12 px of
    // motion blur in synthetic sweeps). [MatchedDetail] makes the actual blur
    // decision on the registered pixels.
    private const val MINIMUM_PREFILTER_SHARPNESS_RATIO = 0.1
    // A registered view with too little detail to compare (almost all of the
    // overlap clipped or changed by glare) gets the gate that applied before
    // [MatchedDetail]: its score must reach this fraction of the reference's.
    private const val UNMEASURED_MINIMUM_SHARPNESS_RATIO = 0.6
    private const val MAX_PATCH_SIDE = 320
    private const val OUTLIER_DISCOUNT = 0.75
    // White noise variance scales with the sum of squared filter weights.
    // The mixed second derivative has gain 36, the Laplacian after a
    // separable [1, 2, 1] / 4 blur has gain 13/32.
    private const val NOISE_VARIANCE_RATIO = (13.0 / 32.0) / 36.0
    private const val MIN_RETAINED_VARIANCE = 0.10
    private const val MAXIMUM_RESIDUAL_PIXELS = 1.5
    private const val MINIMUM_INLIER_RATIO = 0.35
    // Lens distortion and a print that is not quite flat leave matches
    // several pixels from any single homography, so the inlier ratio can
    // fall below MINIMUM_INLIER_RATIO for views that line up once corrected.
    // Between the two ratios, a view registers only when AlignmentRefinement
    // measures it aligned on the pixels.
    private const val MINIMUM_MEASURED_INLIER_RATIO = 0.15

    /**
     * Supplies further views, one at a time, when earlier ones fail
     * registration. [next] receives the frame indices that have registered so
     * far and returns null when no views remain. Registration owns and
     * releases each returned image.
     */
    fun interface ViewSource {
        fun next(acceptedFrames: List<Int>): CaptureFrameLoader.LoadedFrame?
    }

    /**
     * Thrown by a [ViewSource] that could not load frame [frameIndex]. The
     * source has already moved past that view, so the search continues.
     */
    class UnreadableViewException(val frameIndex: Int, cause: Exception) :
        Exception("Frame $frameIndex could not be loaded: ${cause.message ?: cause.javaClass.simpleName}", cause)

    /**
     * [aligned] and [validMasks] hold registered views only. Rejected views
     * appear in [report] alone, so trying further views keeps no
     * full-resolution image for a view that failed.
     */
    data class Result(
        val aligned: List<Mat>,
        val validMasks: List<Mat>,
        val report: JSONArray,
        /** Position of the reference within [aligned]. */
        val referenceIndex: Int,
        val acceptedFrameCount: Int,
    )

    internal class Assessment(
        val scores: List<Double>,
        val referenceIndex: Int = scores.indices.maxWith(
            compareBy<Int> { scores[it] }.thenBy { -abs(it - scores.size / 2) },
        ),
    )

    /** Use the same native detail measurements for fallback, calibration and registration. */
    internal fun assess(frames: List<CaptureFrameLoader.LoadedFrame>): Assessment {
        require(frames.isNotEmpty())
        return Assessment(frames.map { sharpness(it.bgr) })
    }

    /**
     * Consumes the input Mats, including on failure, to bound full-resolution native memory.
     *
     * A sweep usually holds more views than fit in memory at once. When fewer
     * than [frames].size views register, views from [substitutes] are tried
     * until that many have registered or none remain, so a few rejected views
     * do not discard the whole sweep. Substitutes pass the same sharpness and
     * geometry gates. A view the source reports as unreadable is recorded and
     * skipped. Any other exception from the source ends the search, keeping
     * the views already registered; errors such as running out of memory
     * still fail registration.
     */
    internal fun register(
        frames: List<CaptureFrameLoader.LoadedFrame>,
        assessment: Assessment? = null,
        substitutes: ViewSource? = null,
    ): Result = try {
        registerFrames(frames, assessment ?: assess(frames), substitutes)
    } finally {
        frames.forEach { it.bgr.release() }
    }

    private fun registerFrames(
        frames: List<CaptureFrameLoader.LoadedFrame>,
        assessment: Assessment,
        substitutes: ViewSource?,
    ): Result {
        val scores = assessment.scores
        val referenceIndex = assessment.referenceIndex
        val reference = frames[referenceIndex].bgr
        val minimumSharpness = scores[referenceIndex] * MINIMUM_PREFILTER_SHARPNESS_RATIO
        val minimumUnmeasuredSharpness = scores[referenceIndex] * UNMEASURED_MINIMUM_SHARPNESS_RATIO
        val orb = ORB.create(8_000)
        val matcher = DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE_HAMMING)
        val referenceGray = gray(reference)
        var detail: MatchedDetail? = null
        var aligner: AlignmentRefinement? = null
        val referenceKeypoints = org.opencv.core.MatOfKeyPoint()
        val referenceDescriptors = Mat()
        val emptyMask = Mat()
        val aligned = ArrayList<Mat>(frames.size)
        val masks = ArrayList<Mat>(frames.size)
        val acceptedFrames = ArrayList<Int>(frames.size)
        var alignedReferenceIndex = -1
        try {
            orb.detectAndCompute(referenceGray, emptyMask, referenceKeypoints, referenceDescriptors)
            require(referenceDescriptors.rows() >= MINIMUM_MATCHES) { "Reference frame has too few features for safe fusion" }
            val matchedDetail = MatchedDetail(referenceGray).also { detail = it }
            val alignment = AlignmentRefinement(referenceGray).also { aligner = it }
            referenceGray.release()
            val referencePoints = referenceKeypoints.toArray()
            val reports = JSONArray()
            fun attempt(frame: CaptureFrameLoader.LoadedFrame, score: Double): JSONObject {
                val registration = if (score < minimumSharpness) {
                    rejected("frame_too_blurred")
                } else {
                    registerOne(
                        frame, reference, referencePoints, referenceDescriptors, orb, matcher, matchedDetail, alignment,
                        lowScore = score < minimumUnmeasuredSharpness,
                    )
                }
                if (registration.accepted) {
                    aligned += requireNotNull(registration.image)
                    masks += requireNotNull(registration.mask)
                    acceptedFrames += frame.index
                }
                return registration.report.put("frame", frame.index).put("sharpness", score)
            }
            frames.forEachIndexed { index, frame ->
                if (index == referenceIndex) {
                    alignedReferenceIndex = aligned.size
                    aligned += reference.clone()
                    masks += Mat(reference.rows(), reference.cols(), CvType.CV_8UC1, Scalar(255.0))
                    acceptedFrames += frame.index
                    reports.put(JSONObject().put("frame", frame.index).put("reference", true).put("sharpness", scores[index]))
                    return@forEachIndexed
                }
                reports.put(attempt(frame, scores[index]))
                frame.bgr.release()
            }
            while (substitutes != null && acceptedFrames.size < frames.size) {
                val frame = try {
                    substitutes.next(acceptedFrames.toList())
                } catch (error: UnreadableViewException) {
                    reports.put(
                        JSONObject().put("frame", error.frameIndex).put("substitute", true)
                            .put("error", "substitute_unreadable").put("detail", error.message),
                    )
                    continue
                } catch (error: Exception) {
                    reports.put(
                        JSONObject().put("substitute", true).put("error", "substitute_source_failed")
                            .put("detail", error.message ?: error.javaClass.simpleName),
                    )
                    null
                } ?: break
                try {
                    reports.put(attempt(frame, sharpness(frame.bgr)).put("substitute", true))
                } finally {
                    frame.bgr.release()
                }
            }
            return Result(aligned, masks, reports, alignedReferenceIndex, acceptedFrames.size)
        } catch (error: Throwable) {
            aligned.forEach(Mat::release)
            masks.forEach(Mat::release)
            throw error
        } finally {
            detail?.close()
            aligner?.close()
            referenceGray.release()
            referenceDescriptors.release()
            referenceKeypoints.release()
            emptyMask.release()
            orb.clear()
            matcher.clear()
        }
    }

    /** [image] and [mask] are present exactly when [accepted]. */
    private class RegisteredFrame(
        val image: Mat?,
        val mask: Mat?,
        val report: JSONObject,
        val accepted: Boolean,
    )

    private fun registerOne(
        frame: CaptureFrameLoader.LoadedFrame,
        reference: Mat,
        referencePoints: Array<KeyPoint>,
        referenceDescriptors: Mat,
        orb: ORB,
        matcher: DescriptorMatcher,
        detail: MatchedDetail,
        aligner: AlignmentRefinement,
        lowScore: Boolean,
    ): RegisteredFrame {
        val temporary = mutableListOf<Mat>()
        val pairs = mutableListOf<org.opencv.core.MatOfDMatch>()
        val warped = Mat()
        val valid = Mat()
        var accepted = false
        try {
            val gray = gray(frame.bgr).also(temporary::add)
            val keypoints = org.opencv.core.MatOfKeyPoint().also(temporary::add)
            val descriptors = Mat().also(temporary::add)
            orb.detectAndCompute(gray, Mat().also(temporary::add), keypoints, descriptors)
            if (descriptors.rows() < MINIMUM_MATCHES) return rejected("insufficient_features")
            matcher.knnMatch(descriptors, referenceDescriptors, pairs, 2)
            val good = pairs.mapNotNull { pair ->
                val matches = pair.toArray()
                matches.firstOrNull()?.takeIf {
                    matches.size >= 2 && it.distance < 0.75f * matches[1].distance
                }
            }.distinctBy { it.trainIdx }
            if (good.size < MINIMUM_MATCHES) return rejected("insufficient_matches", good.size)
            val framePoints = keypoints.toArray()
            val sourcePoints = MatOfPoint2f(*good.map { framePoints[it.queryIdx].pt }.toTypedArray()).also(temporary::add)
            val destinationPoints = MatOfPoint2f(*good.map { referencePoints[it.trainIdx].pt }.toTypedArray()).also(temporary::add)
            val inlierMask = Mat().also(temporary::add)
            val homography = Calib3d.findHomography(
                sourcePoints, destinationPoints, Calib3d.USAC_MAGSAC, MAXIMUM_RESIDUAL_PIXELS, inlierMask,
            ).also(temporary::add)
            if (homography.empty()) return rejected("homography_failed", good.size)
            val maskBytes = ByteArray(inlierMask.rows())
            inlierMask.get(0, 0, maskBytes)
            val inliers = maskBytes.indices.filter { maskBytes[it].toInt() != 0 }
            if (inliers.size < MINIMUM_MATCHES || inliers.size < good.size * MINIMUM_MEASURED_INLIER_RATIO) {
                return rejected("insufficient_inliers", good.size, inliers.size)
            }
            val needsMeasuredAlignment = inliers.size < good.size * MINIMUM_INLIER_RATIO
            val sourceArray = sourcePoints.toArray()
            val destinationArray = destinationPoints.toArray()
            val inlierSources = inliers.map(sourceArray::get)
            val inlierDestinations = inliers.map(destinationArray::get)
            if (!hasCoverage(inlierSources, frame.bgr.size()) || !hasCoverage(inlierDestinations, reference.size())) {
                return rejected("localized_inliers", good.size, inliers.size)
            }
            val inlierSource = MatOfPoint2f(*inlierSources.toTypedArray()).also(temporary::add)
            val projected = MatOfPoint2f().also(temporary::add)
            Core.perspectiveTransform(inlierSource, projected, homography)
            val projectedArray = projected.toArray()
            val meanResidual = inliers.indices.sumOf { position ->
                val expected = inlierDestinations[position]
                val actual = projectedArray[position]
                hypot(expected.x - actual.x, expected.y - actual.y)
            } / inliers.size
            if (!meanResidual.isFinite() || meanResidual > MAXIMUM_RESIDUAL_PIXELS) {
                return rejected("residual_too_high", good.size, inliers.size)
            }
            val corners = MatOfPoint2f(
                Point(0.0, 0.0), Point(frame.bgr.cols().toDouble(), 0.0),
                Point(frame.bgr.cols().toDouble(), frame.bgr.rows().toDouble()), Point(0.0, frame.bgr.rows().toDouble()),
            ).also(temporary::add)
            val projectedCorners = MatOfPoint2f().also(temporary::add)
            Core.perspectiveTransform(corners, projectedCorners, homography)
            if (!plausibleFootprint(projectedCorners.toArray(), reference.size())) {
                return rejected("implausible_homography", good.size, inliers.size)
            }
            // YUV is already tone mapped. Sensor exposure ratios are not RGB
            // gains: use robust observations of matched, unclipped features.
            val gain = observedGain(frame.bgr, reference, inlierSources, inlierDestinations)
            if (gain !in 0.8..1.25) return rejected("exposure_change_too_large", good.size, inliers.size)
            val normalized = Mat().also(temporary::add)
            frame.bgr.convertTo(normalized, CvType.CV_8UC3, gain)
            Imgproc.warpPerspective(normalized, warped, homography, reference.size())
            val sourceMask = Mat(frame.bgr.rows(), frame.bgr.cols(), CvType.CV_8UC1, Scalar(255.0)).also(temporary::add)
            Imgproc.warpPerspective(sourceMask, valid, homography, reference.size(), Imgproc.INTER_LINEAR)
            // The same interpolation footprint as the image must be wholly
            // inside the source. Nearest masks admitted dark border mixtures.
            Imgproc.threshold(valid, valid, 254.0, 255.0, Imgproc.THRESH_BINARY)
            if (Core.countNonZero(valid) < reference.total() * 0.5) {
                return rejected("insufficient_overlap", good.size, inliers.size)
            }
            // Blur is judged before alignment, so a blurred view does not
            // pay for the correction passes.
            val detailRatio = detail.ratio(warped, valid)
            val blurred = if (detailRatio != null) detailRatio < MatchedDetail.MINIMUM_RATIO else lowScore
            if (blurred) {
                return rejected("frame_too_blurred", good.size, inliers.size).also {
                    it.report.put("detail_ratio", detailRatio ?: JSONObject.NULL)
                }
            }
            val alignment = aligner.refine(normalized, homography, warped, valid)
            if (needsMeasuredAlignment && alignment.final?.aligned != true) {
                return rejected("insufficient_inliers", good.size, inliers.size).also {
                    it.report.put("alignment", alignment.toJson())
                }
            }
            accepted = true
            return RegisteredFrame(
                warped, valid,
                JSONObject().put("matches", good.size).put("inliers", inliers.size)
                    .put("mean_residual_px", meanResidual).put("observed_rgb_gain", gain)
                    .put("detail_ratio", detailRatio ?: JSONObject.NULL)
                    .put("alignment", alignment.toJson()),
                accepted = true,
            )
        } finally {
            temporary.forEach(Mat::release)
            pairs.forEach(Mat::release)
            if (!accepted) {
                warped.release()
                valid.release()
            }
        }
    }

    private fun sharpness(image: Mat): Double {
        // Resizing the whole frame hides motion blur a few sensor pixels wide.
        // Sample the middle three quarters at native scale, away from the
        // table around the print. Smooth just enough to limit sensor noise.
        val width = (image.cols() / 4).coerceIn(1, MAX_PATCH_SIDE)
        val height = (image.rows() / 4).coerceIn(1, MAX_PATCH_SIDE)
        val patchGray = Mat()
        val response = Mat()
        val mean = MatOfDouble()
        val deviation = MatOfDouble()
        val scores = DoubleArray(9)
        fun responseVariance(): Double {
            Core.meanStdDev(response, mean, deviation)
            val sigma = deviation.toArray()[0]
            return sigma * sigma
        }
        try {
            for (row in 1..3) for (column in 1..3) {
                val x = image.cols() * column / 4 - width / 2
                val y = image.rows() * row / 4 - height / 2
                val patch = image.submat(y, y + height, x, x + width)
                try {
                    Imgproc.cvtColor(patch, patchGray, Imgproc.COLOR_BGR2GRAY)
                } finally {
                    patch.release()
                }
                // The mixed derivative ignores straight horizontal and vertical
                // edges but responds strongly to sensor noise. Cap the discount
                // because real texture can also excite both axes.
                Imgproc.Sobel(patchGray, response, CvType.CV_16S, 2, 2, 3)
                val noise = responseVariance() * NOISE_VARIANCE_RATIO
                patchGray.convertTo(patchGray, CvType.CV_32F)
                Imgproc.GaussianBlur(patchGray, patchGray, Size(3.0, 3.0), 0.0)
                Imgproc.Laplacian(patchGray, response, CvType.CV_32F)
                val variance = responseVariance()
                scores[(row - 1) * 3 + column - 1] = sqrt(maxOf(variance - noise, variance * MIN_RETAINED_VARIANCE))
            }
            // Limit the influence of a single high-contrast border or reflection.
            // Keep some weight even when all the detail is in one patch.
            scores.sort()
            val excess = scores.last() - scores[scores.lastIndex - 1]
            val typicalDeviation = (scores.sum() - excess * OUTLIER_DISCOUNT) / scores.size
            // Keep the relative blur gate in variance units.
            return typicalDeviation * typicalDeviation
        } finally {
            patchGray.release()
            response.release()
            mean.release()
            deviation.release()
        }
    }

    private fun hasCoverage(points: List<Point>, size: Size): Boolean {
        val width = points.maxOf { it.x } - points.minOf { it.x }
        val height = points.maxOf { it.y } - points.minOf { it.y }
        return width >= size.width * 0.25 && height >= size.height * 0.25 && width * height >= size.area() * 0.1
    }

    private fun plausibleFootprint(points: Array<Point>, size: Size): Boolean {
        if (points.size != 4 || points.any { !it.x.isFinite() || !it.y.isFinite() }) return false
        var twiceArea = 0.0
        for (index in points.indices) {
            val first = points[index]
            val second = points[(index + 1) % 4]
            val third = points[(index + 2) % 4]
            if ((second.x - first.x) * (third.y - second.y) - (second.y - first.y) * (third.x - second.x) <= 0) return false
            twiceArea += first.x * second.y - first.y * second.x
        }
        return twiceArea / (2.0 * size.area()) in 0.5..2.0
    }

    private fun observedGain(source: Mat, reference: Mat, sourcePoints: List<Point>, referencePoints: List<Point>): Double {
        val ratios = sourcePoints.indices.step(maxOf(1, sourcePoints.size / 300)).mapNotNull { index ->
            val sourceLuma = neighborhoodLuma(source, sourcePoints[index])
            val referenceLuma = neighborhoodLuma(reference, referencePoints[index])
            if (sourceLuma in 32.0..220.0 && referenceLuma in 32.0..220.0) referenceLuma / sourceLuma else null
        }.sorted()
        if (ratios.size < MINIMUM_MATCHES) return 1.0
        // The caller rejects large changes, which cannot be compensated
        // safely in an 8-bit rendered image without clipping detail.
        return ratios[ratios.size / 2]
    }

    private fun neighborhoodLuma(image: Mat, point: Point): Double {
        val x = point.x.roundToInt().coerceIn(2, image.cols() - 3)
        val y = point.y.roundToInt().coerceIn(2, image.rows() - 3)
        val patch = image.submat(y - 2, y + 3, x - 2, x + 3)
        return try {
            val channels = Core.mean(patch).`val`
            (29 * channels[0] + 150 * channels[1] + 77 * channels[2]) / 256
        } finally {
            patch.release()
        }
    }

    private fun rejected(reason: String, matches: Int? = null, inliers: Int? = null): RegisteredFrame {
        val report = JSONObject().put("error", reason)
        if (matches != null) report.put("matches", matches)
        if (inliers != null) report.put("inliers", inliers)
        return RegisteredFrame(image = null, mask = null, report = report, accepted = false)
    }

    private fun gray(image: Mat): Mat {
        val result = Mat()
        try {
            Imgproc.cvtColor(image, result, Imgproc.COLOR_BGR2GRAY)
            return result
        } catch (error: Throwable) {
            result.release()
            throw error
        }
    }
}
