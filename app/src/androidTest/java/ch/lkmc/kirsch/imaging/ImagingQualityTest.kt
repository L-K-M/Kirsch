package ch.lkmc.kirsch.imaging

import android.test.InstrumentationTestCase
import android.util.Log
import android.hardware.camera2.CameraMetadata
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Point
import org.opencv.geometry.Geometry
import org.opencv.imgproc.Imgproc

/** Exercises the bundled native OpenCV path, rather than mocked JVM Mats. */
class ImagingQualityTest : InstrumentationTestCase() {
    override fun setUp() {
        super.setUp()
        check(OpenCVLoader.initLocal())
    }

    fun testRenderedBrightnessIsPreservedWhenMetadataExposureDiffers() {
        // Camera YUV is already tone mapped. Identical rendered pixels must
        // remain identical even if the sensor exposure products differ.
        val source = texturedImage()
        val frames = listOf(1.0, 2.0, 4.0).mapIndexed { index, exposure ->
            CaptureFrameLoader.LoadedFrame(index, source.clone(), exposure, 8)
        }
        val result = BurstRegistration.register(frames)
        try {
            assertEquals(3, result.acceptedFrameCount)
            result.aligned.forEach { image ->
                assertTrue("Metadata gain changed rendered brightness", Core.norm(source, image, Core.NORM_INF) <= 1.0)
            }
        } finally {
            source.release()
            result.aligned.forEach(Mat::release)
            result.validMasks.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testEqualLumaDifferentColorsDoNotBlendIntoReference() {
        // These colors have practically equal luma but disagree by 80 code
        // values in blue. Luma-only averaging invents an intermediate color.
        val reference = Mat(4, 4, CvType.CV_8UC3, Scalar(80.0, 120.0, 100.0))
        val other = Mat(4, 4, CvType.CV_8UC3, Scalar(160.0, 104.0, 100.0))
        val images = listOf(reference, other, reference.clone())
        val masks = images.map { Mat(4, 4, CvType.CV_8UC1, Scalar(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            assertEquals(0.0, Core.norm(reference, result.image, Core.NORM_INF))
            assertEquals(170.0, result.confidence.get(0, 0)[0])
        } finally {
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testReferenceFavorsNativePrintDetailOverBusySurroundings() {
        // A 4 px period vanishes when a 4000 px frame is reduced to 1000.
        // The outer strip is the tabletop entering a moving frame.
        val width = 4000
        val height = 1800
        val print = Mat(height, width, CvType.CV_8UC3)
        val row = ByteArray(width * 3) { if (it / 3 % 4 < 2) 100 else 140.toByte() }
        repeat(height) { print.put(it, 0, row) }
        val soft = Mat()
        Imgproc.GaussianBlur(print, soft, org.opencv.core.Size(9.0, 9.0), 1.8)
        for (x in 0 until 360 step 16) {
            Imgproc.rectangle(soft, Point(x.toDouble(), 0.0), Point(x + 7.0, height - 1.0), Scalar.all(40.0), -1)
        }
        val frames = listOf(print, soft).mapIndexed { index, image ->
            CaptureFrameLoader.LoadedFrame(index, image, 1.0, 8)
        }
        try {
            assertEquals("Sharp native print should win over a high-contrast border", 0, BurstRegistration.assess(frames).referenceIndex)
        } finally {
            frames.forEach { it.bgr.release() }
        }
    }

    fun testLowContrastDetailSurvivesOnePixelRegistrationErrors() {
        // Small changes at fine edges fit inside the per-pixel noise tolerance.
        // Averaging the shifted copies erases lettering and creates a second edge.
        val images = listOf(0, 1, -1, 1, -1).map { offset ->
            val image = Mat(128, 128, CvType.CV_8UC3, Scalar.all(120.0))
            for (x in 8 until 120 step 4) {
                Imgproc.line(image, Point(x + offset.toDouble(), 8.0), Point(x + offset.toDouble(), 119.0), Scalar.all(111.0))
            }
            image
        }
        checkFusion(images) { result ->
            val error = Core.norm(images.first(), result.image, Core.NORM_L1) / (128 * 128 * 3)
            Log.i("KirschQualityTest", "low_contrast rgb_mae=$error")
            assertTrue("Shifted texture bled into the reference: $error", error < 0.5)
            assertEquals(51.0, result.confidence.get(64, 64)[0])
        }
    }

    fun testSensorNoiseCannotMakeASoftFrameOutrankTheSharpPrint() {
        val sharp = Mat(640, 640, CvType.CV_8UC3, Scalar.all(135.0))
        for (y in 24 until 630 step 40) {
            Imgproc.putText(sharp, "Kirsch 123   Kirsch 123   Kirsch 123", Point(8.0, y.toDouble()),
                Imgproc.FONT_HERSHEY_COMPLEX, 0.9, Scalar.all(105.0), 1, Imgproc.LINE_AA)
        }
        val soft = Mat()
        Imgproc.GaussianBlur(sharp, soft, org.opencv.core.Size(11.0, 11.0), 2.5)
        val noise = Random(37)
        val row = ByteArray(soft.cols() * 3)
        repeat(soft.rows()) { y ->
            soft.get(y, 0, row)
            for (offset in row.indices step 3) {
                val delta = noise.nextInt(25) - 12
                for (channel in offset..offset + 2) row[channel] = (row[channel] + delta).toByte()
            }
            soft.put(y, 0, row)
        }
        val frames = listOf(sharp, soft).mapIndexed { index, image -> CaptureFrameLoader.LoadedFrame(index, image, 1.0, 8) }
        try {
            val assessment = BurstRegistration.assess(frames)
            Log.i("KirschQualityTest", "sharp_then_noisy scores=${assessment.scores}")
            assertEquals("Noise outranked the sharp print: ${assessment.scores}", 0, assessment.referenceIndex)
        } finally {
            frames.forEach { it.bgr.release() }
        }
    }

    fun testPrintWithOnlyOneDetailedRegionKeepsItsSharpFrame() {
        val print = Mat(640, 640, CvType.CV_8UC3, Scalar.all(128.0))
        Imgproc.putText(print, "1980", Point(263.0, 326.0), Imgproc.FONT_HERSHEY_COMPLEX, 1.2, Scalar.all(24.0), 2)
        val soft = Mat()
        Imgproc.GaussianBlur(print, soft, org.opencv.core.Size(11.0, 11.0), 3.0)
        val frames = listOf(print, soft).mapIndexed { index, image -> CaptureFrameLoader.LoadedFrame(index, image, 1.0, 8) }
        try {
            assertEquals(0, BurstRegistration.assess(frames).referenceIndex)
        } finally {
            frames.forEach { it.bgr.release() }
        }
    }

    fun testFlatPatchStillBenefitsFromMultipleViews() {
        val images = listOf(122, 118, 120).map { Mat(64, 64, CvType.CV_8UC3, Scalar.all(it.toDouble())) }
        checkFusion(images) { result ->
            assertEquals(120.0, result.image.get(32, 32)[0])
            assertEquals(255.0, result.confidence.get(32, 32)[0])
        }
    }

    fun testGradualGlareDoesNotLeaveABrightRim() {
        val print = Mat(160, 160, CvType.CV_8UC3, Scalar.all(105.0))
        val reflection = print.clone()
        val row = ByteArray(160 * 3) {
            val lift = (64 - kotlin.math.abs(it / 3 - 80)).coerceAtLeast(0)
            (105 + lift).toByte()
        }
        repeat(160) { reflection.put(it, 0, row) }
        checkFusion(listOf(reflection, print, print.clone())) { result ->
            val pixels = ByteArray(160 * 3)
            result.image.get(80, 0, pixels)
            val maxStep = (1 until 160).maxOf { x -> kotlin.math.abs((pixels[x * 3].toInt() and 255) - (pixels[(x - 1) * 3].toInt() and 255)) }
            Log.i("KirschQualityTest", "glare_rim max_step=$maxStep")
            assertTrue("Gradual reflection left an abrupt edge: $maxStep", maxStep <= 4)
            assertEquals(105.0, result.image.get(80, 80)[0])
        }
    }

    fun testMovingPatternCannotPunchHolesInThePrint() {
        // A locally displaced region can have matching dark samples in
        // multiple views even when the rest of the scene aligns perfectly.
        val images = listOf(0, 13, 14, 15, 16).map { shift ->
            val image = Mat(256, 256, CvType.CV_8UC3, Scalar.all(128.0))
            val pixels = ByteArray(256 * 256 * 3) { index ->
                val x = index / 3 % 256
                val y = index / 3 / 256
                val white = ((x + shift) / 24 + y / 24) % 2 == 0
                if (white) 190.toByte() else 45
            }
            image.put(0, 0, pixels)
            image
        }
        checkFusion(images) { result ->
            val error = Core.norm(images.first(), result.image, Core.NORM_L1) / (256 * 256 * 3)
            Log.i("KirschQualityTest", "moving_pattern rgb_mae=$error")
            assertTrue("Dark ghosts from displaced squares: $error", error < 1.0)
        }
    }

    fun testOffsetCopiesOfTheSameEdgeDoNotAuthorizeReplacement() {
        val images = listOf(0, 5, 5).map { shift ->
            val image = Mat(128, 128, CvType.CV_8UC3, Scalar.all(180.0))
            Imgproc.rectangle(image, Point(0.0, 0.0), Point(50.0 + shift, 127.0), Scalar.all(60.0), -1)
            image
        }
        checkFusion(images) { result -> assertEquals(0.0, Core.norm(images.first(), result.image, Core.NORM_INF)) }
    }

    fun testFineWhiteLinesDoNotBreakUpAReflection() {
        // Every 7x7 area of this print contains a white line where glare
        // produces little or no increase. The neighboring ink is recoverable.
        val print = Mat(128, 128, CvType.CV_8UC3, Scalar.all(108.0))
        for (y in 0 until 128 step 6) {
            Imgproc.line(print, Point(0.0, y.toDouble()), Point(127.0, y.toDouble()), Scalar.all(255.0))
        }
        val reflection = print.clone()
        val area = reflection.submat(16, 112, 16, 112)
        Core.add(area, Scalar.all(75.0), area)
        area.release()
        checkFusion(listOf(reflection, print, print.clone())) { result ->
            val error = Core.norm(print, result.image, Core.NORM_L1) / (128 * 128 * 3)
            Log.i("KirschQualityTest", "striped_glare rgb_mae=$error")
            assertTrue("White lines prevented recovery of adjacent ink: $error", error < 2.0)
        }
    }

    fun testGlareWithoutTwoCleanViewsFadesInsteadOfEndingInBlocks() {
        // Neighbouring reflections leave parts of the reference glare with
        // only one clean view. That glare stays, but its boundary with the
        // corrected area must follow the light, not a grid or square kernel.
        val print = smoothTonePrint()
        val views = listOf(256.0 to 256.0, 400.0 to 256.0, 256.0 to 420.0).mapIndexed { index, (x, y) ->
            withGlare(print, Point(x, y), noiseSeed = 11 * index + 5)
        }
        val masks = views.map { Mat(it.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(views, masks, referenceIndex = 0)
        val gray = Mat()
        try {
            Imgproc.cvtColor(result.image, gray, Imgproc.COLOR_BGR2GRAY)
            // Single pixels where a second clean view narrowly fails the
            // noise tolerance stay bright, as before. The median keeps cuts
            // and removes those isolated dots.
            Imgproc.medianBlur(gray, gray, 3)
            val pixels = ByteArray(512 * 512)
            gray.get(0, 0, pixels)
            fun luma(x: Int, y: Int) = pixels[y * 512 + x].toInt() and 0xff
            var hardSteps = 0
            for (y in 120 until 392) for (x in 120 until 392) {
                if (maxOf(abs(luma(x + 1, y) - luma(x, y)), abs(luma(x, y + 1) - luma(x, y))) >= 30) hardSteps++
            }
            val printCenter = print.get(220, 200)
            val corrected = result.image.get(220, 200)
            // Between the reference's and view 1's reflections only view 2
            // is clean: that glare must stay.
            val kept = result.image.get(256, 330)
            val keptReference = views[0].get(256, 330)
            val keptPrint = print.get(256, 330)
            Log.i(
                "KirschQualityTest",
                "unsupported_glare hard_steps=$hardSteps corrected=${corrected.toList()} print=${printCenter.toList()} " +
                    "kept=${kept.toList()} reference=${keptReference.toList()} under=${keptPrint.toList()}",
            )
            assertTrue("Glare left behind ends in a hard cut: $hardSteps steps", hardSteps <= 20)
            assertTrue("Glare with two clean views was not corrected", abs(corrected[1] - printCenter[1]) <= 6)
            assertTrue("The test lost its unsupported glare", keptReference[1] - keptPrint[1] >= 30)
            assertTrue("Glare with one clean view was replaced", abs(kept[1] - keptReference[1]) <= 6)
        } finally {
            gray.release()
            print.release()
            views.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testSmallHoleInAReflectionKeepsTheCorrectionAroundIt() {
        // Light print detail under a reflection can leave a small spot that
        // is barely lifted. The reflection around it must still be removed.
        val clean = Mat(96, 96, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(16.0, 16.0), Point(79.0, 79.0), Scalar(170.0, 190.0, 210.0), -1)
        Imgproc.circle(reference, Point(48.0, 48.0), 3, Scalar(100.0, 120.0, 140.0), -1)
        val images = listOf(reference, clean.clone(), clean.clone())
        val masks = images.map { Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            var uncorrected = 0
            for (y in 36..60) for (x in 36..60) {
                val radius = kotlin.math.hypot(x - 48.0, y - 48.0)
                if (radius in 4.0..10.0 && abs(result.image.get(y, x)[1] - 120.0) > 2) uncorrected++
            }
            assertEquals("Glare stayed in a ring around the hole", 0, uncorrected)
        } finally {
            clean.release()
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testShadowInOneViewDoesNotFadeTheCorrectionNearby() {
        // A shadow in one view looks like glare that lacks two clean views.
        // Apart from the reflection it must not weaken the correction.
        val clean = Mat(96, 128, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(16.0, 16.0), Point(63.0, 79.0), Scalar(170.0, 190.0, 210.0), -1)
        val shadowed = clean.clone()
        Imgproc.rectangle(shadowed, Point(76.0, 16.0), Point(95.0, 79.0), Scalar(50.0, 70.0, 90.0), -1)
        val images = listOf(reference, clean.clone(), clean.clone(), shadowed)
        val masks = images.map { Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            var uncorrected = 0
            for (y in 20..75) for (x in 20..62) if (abs(result.image.get(y, x)[1] - 120.0) > 2) uncorrected++
            assertEquals("A shadow 12 px away faded the correction", 0, uncorrected)
            assertEquals("The shadowed view darkened the print", 120.0, result.image.get(48, 85)[1], 2.0)
        } finally {
            clean.release()
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testCorrectionFadesWhereAViewStopsCovering() {
        // Registration masks end in straight lines. Past the edge of both
        // clean views only the reference remains, so no view shows the glare
        // as an outlier there. It stays, and the correction must not end
        // in a cut.
        val clean = Mat(96, 128, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(8.0, 16.0), Point(119.0, 79.0), Scalar(170.0, 190.0, 210.0), -1)
        val images = listOf(reference, clean.clone(), clean.clone())
        val masks = images.map { Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        for (mask in masks.drop(1)) Imgproc.rectangle(mask, Point(64.0, 0.0), Point(127.0, 95.0), Scalar.all(0.0), -1)
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            val row = (8..119).map { x -> result.image.get(48, x)[1] }
            val largestStep = row.zipWithNext { a, b -> abs(b - a) }.maxOrNull() ?: 0.0
            Log.i("KirschQualityTest", "coverage_edge row=${row.map { it.toInt() }}")
            assertTrue("The correction ends in a cut: $largestStep", largestStep < 30)
            assertEquals("Glare with two clean views was not corrected", 120.0, result.image.get(48, 40)[1], 2.0)
            assertEquals("Glare with one clean view was replaced", 190.0, result.image.get(48, 72)[1], 2.0)
        } finally {
            clean.release()
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testCorrectionFadesWhereEveryViewShowsGlare() {
        // Past the middle the other views show reflections of their own,
        // 20 and 30 levels below the reference's. No view is clean there, and
        // the spread is too small to call the reference an outlier. The glare
        // stays, and the correction must not end in a cut.
        val clean = Mat(96, 128, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(8.0, 16.0), Point(119.0, 79.0), Scalar(170.0, 190.0, 210.0), -1)
        val images = listOf(reference) + listOf(50.0, 60.0).map { lift ->
            clean.clone().also {
                Imgproc.rectangle(it, Point(64.0, 16.0), Point(119.0, 79.0), Scalar(100.0 + lift, 120.0 + lift, 140.0 + lift), -1)
            }
        }
        val masks = images.map { Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            val row = (8..119).map { x -> result.image.get(48, x)[1] }
            val largestStep = row.zipWithNext { a, b -> abs(b - a) }.maxOrNull() ?: 0.0
            Log.i("KirschQualityTest", "glare_everywhere row=${row.map { it.toInt() }}")
            assertTrue("The correction ends in a cut: $largestStep", largestStep < 30)
            assertEquals("Glare with two clean views was not corrected", 120.0, result.image.get(48, 30)[1], 2.0)
            assertTrue("Glare without a clean view was replaced", result.image.get(48, 100)[1] >= 180.0)
        } finally {
            clean.release()
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testFusionOutputMatchesForSequentialAndParallelWorkers() {
        // Highlight detection and row fusion are threaded independently by
        // row bands; every worker count must produce the same bytes.
        val print = smoothTonePrint()
        val views = listOf(256.0 to 256.0, 400.0 to 256.0, 256.0 to 420.0).mapIndexed { index, (x, y) ->
            withGlare(print, Point(x, y), noiseSeed = 11 * index + 5)
        }
        val masks = views.map { Mat(it.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val sequential = ConservativeFusion.fuseWithWorkers(views, masks, referenceIndex = 0, contributingFrameCount = views.size, workers = 1)
        val parallel = ConservativeFusion.fuseWithWorkers(views, masks, referenceIndex = 0, contributingFrameCount = views.size, workers = 4)
        try {
            assertEquals("Parallel workers changed fused pixels", 0.0, Core.norm(sequential.image, parallel.image, Core.NORM_INF), 0.0)
            assertEquals("Parallel workers changed confidence", 0.0, Core.norm(sequential.confidence, parallel.confidence, Core.NORM_INF), 0.0)
            assertEquals("Parallel workers changed failure map", 0.0, Core.norm(sequential.failure, parallel.failure, Core.NORM_INF), 0.0)
        } finally {
            print.release()
            views.forEach(Mat::release)
            masks.forEach(Mat::release)
            listOf(sequential, parallel).forEach { result ->
                result.image.release()
                result.confidence.release()
                result.failure.release()
            }
        }
    }

    fun testFusionDoesNotAddNoiseToFlatPrint() {
        val print = smoothTonePrint()
        val shifts = listOf(0.0 to 0.0, 0.9 to -0.45, -0.63 to 0.9, 0.27 to 0.72, -0.9 to -0.36)
        val views = shifts.mapIndexed { index, (dx, dy) -> withGlare(print, null, noiseSeed = 31 * index + 2, dx = dx, dy = dy) }
        val masks = views.map { Mat(it.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(views, masks, referenceIndex = 0)
        try {
            val reference = highPassRms(views[0])
            val fused = highPassRms(result.image)
            Log.i("KirschQualityTest", "flat_noise reference=$reference fused=$fused")
            assertTrue("Fusion added fine-scale noise: $fused versus $reference", fused <= reference)
        } finally {
            print.release()
            views.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    /** Smooth photographic tones without hard edges, 512 x 512, 32-bit float BGR. */
    private fun smoothTonePrint(): Mat {
        val random = Random(5)
        val print = Mat(512, 512, CvType.CV_32FC3)
        val pixels = FloatArray(512 * 512 * 3)
        for (y in 0 until 512) for (x in 0 until 512) {
            val base = 70.0 + 0.18 * x + 0.08 * y
            pixels[(y * 512 + x) * 3] = (base + 20).toFloat()
            pixels[(y * 512 + x) * 3 + 1] = base.toFloat()
            pixels[(y * 512 + x) * 3 + 2] = (base - 15).toFloat()
        }
        print.put(0, 0, pixels)
        repeat(25) {
            val color = Scalar(random.nextInt(60) - 30.0, random.nextInt(60) - 30.0, random.nextInt(60) - 30.0)
            val blob = Mat.zeros(512, 512, CvType.CV_32FC3)
            Imgproc.circle(blob, Point(random.nextInt(512).toDouble(), random.nextInt(512).toDouble()), 20 + random.nextInt(60), color, -1)
            Imgproc.GaussianBlur(blob, blob, org.opencv.core.Size(0.0, 0.0), 12.0)
            Core.add(print, blob, print)
            blob.release()
        }
        return print
    }

    /** One 8-bit view of [print]: shifted, with an optional soft reflection, sensor noise and a YUV 4:2:0 round trip. */
    private fun withGlare(print: Mat, glare: Point?, noiseSeed: Int, dx: Double = 0.0, dy: Double = 0.0): Mat {
        val transform = Mat.eye(2, 3, CvType.CV_64FC1)
        transform.put(0, 2, dx)
        transform.put(1, 2, dy)
        val view = Mat()
        val noise = Mat(print.size(), CvType.CV_32FC3)
        val bytes = Mat()
        val yuv = Mat()
        try {
            Imgproc.warpAffine(print, view, transform, print.size(), Imgproc.INTER_CUBIC, Core.BORDER_REFLECT)
            if (glare != null) {
                val light = Mat.zeros(print.size(), CvType.CV_32FC3)
                Imgproc.circle(light, glare, 80, Scalar.all(150.0), -1)
                Imgproc.GaussianBlur(light, light, org.opencv.core.Size(0.0, 0.0), 20.0)
                Core.add(view, light, view)
                light.release()
            }
            Core.setRNGSeed(noiseSeed)
            Core.randn(noise, 0.0, 1.5)
            Core.add(view, noise, view)
            view.convertTo(bytes, CvType.CV_8UC3)
            Imgproc.cvtColor(bytes, yuv, Imgproc.COLOR_BGR2YUV_I420)
            Imgproc.cvtColor(yuv, bytes, Imgproc.COLOR_YUV2BGR_I420)
            return bytes.clone()
        } finally {
            transform.release()
            view.release()
            noise.release()
            bytes.release()
            yuv.release()
        }
    }

    /** RMS of the detail finer than a 1.5 px Gaussian, inside a 16 px border. */
    private fun highPassRms(image: Mat): Double {
        val values = Mat()
        val low = Mat()
        try {
            image.convertTo(values, CvType.CV_32F)
            Imgproc.GaussianBlur(values, low, org.opencv.core.Size(0.0, 0.0), 1.5)
            Core.subtract(values, low, values)
            Core.multiply(values, values, values)
            val inner = values.submat(16, values.rows() - 16, 16, values.cols() - 16)
            return try {
                kotlin.math.sqrt(Core.mean(inner).`val`.take(3).average())
            } finally {
                inner.release()
            }
        } finally {
            values.release()
            low.release()
        }
    }

    fun testLoneDarkOutlierDoesNotHideTwoCleanViewsUnderGlare() {
        val images = listOf(210, 40, 110, 112, 215).map { Mat(64, 64, CvType.CV_8UC3, Scalar.all(it.toDouble())) }
        checkFusion(images) { result ->
            assertEquals(111.0, result.image.get(32, 32)[0])
            assertEquals(102.0, result.confidence.get(32, 32)[0])
        }
    }

    private fun checkFusion(images: List<Mat>, check: (ConservativeFusion.Result) -> Unit) {
        val masks = images.map { Mat(it.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            check(result)
        } finally {
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testMaskEncodingDoesNotChangeGlareDonorEvidence() {
        // Fusion treats any nonzero mask byte as coverage. A mask filled with
        // 1 rather than 255 must exclude the same displaced bright view as a
        // 0/255 mask, leaving this glare where only one clean view remains.
        val clean = Mat(96, 128, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(16.0, 16.0), Point(79.0, 79.0), Scalar(170.0, 190.0, 210.0), -1)
        val cleanView = clean.clone()
        val patched = clean.clone()
        Imgproc.rectangle(patched, Point(96.0, 0.0), Point(127.0, 95.0), Scalar(230.0, 250.0, 255.0), -1)
        val images = listOf(reference, cleanView, patched)
        fun masks(value: Int) = List(images.size) { index ->
            Mat(clean.size(), CvType.CV_8UC1, Scalar(if (index == 0) 255.0 else value.toDouble()))
        }
        val fullMasks = masks(255)
        val byteMasks = masks(1)
        val full = ConservativeFusion.fuse(images, fullMasks, referenceIndex = 0)
        val byte = ConservativeFusion.fuse(images, byteMasks, referenceIndex = 0)
        try {
            val referencePixel = reference.get(48, 76)[1]
            Log.i("KirschQualityTest", "mask_encoding reference=$referencePixel full=${full.image.get(48, 76)[1]} byte=${byte.image.get(48, 76)[1]}")
            assertEquals("A one-clean-view reflection was replaced with a 255 mask", referencePixel, full.image.get(48, 76)[1], 2.0)
            assertEquals("A one-clean-view reflection was replaced with a byte mask", referencePixel, byte.image.get(48, 76)[1], 2.0)
            assertEquals("Mask encoding changed fused pixels", 0.0, Core.norm(full.image, byte.image, Core.NORM_INF))
            assertEquals("Mask encoding changed confidence", 0.0, Core.norm(full.confidence, byte.confidence, Core.NORM_INF))
            assertEquals("Mask encoding changed failure map", 0.0, Core.norm(full.failure, byte.failure, Core.NORM_INF))
        } finally {
            listOf(clean, reference, cleanView, patched).forEach(Mat::release)
            fullMasks.forEach(Mat::release)
            byteMasks.forEach(Mat::release)
            full.image.release()
            full.confidence.release()
            full.failure.release()
            byte.image.release()
            byte.confidence.release()
            byte.failure.release()
        }
    }

    fun testMaskedReferencePixelsDoNotCreateGlareDonorEvidence() {
        // Values under a zero reference mask are not part of the registered
        // reference. They must not leak through the coarse donor blur and
        // exclude valid donors in neighbouring covered pixels.
        val referenceA = Mat(64, 64, CvType.CV_8UC3, Scalar.all(90.0))
        val referenceB = referenceA.clone()
        Imgproc.rectangle(referenceB, Point(0.0, 0.0), Point(15.0, 15.0), Scalar.all(110.0), -1)
        val other = Mat(64, 64, CvType.CV_8UC3, Scalar.all(120.0))
        val referenceMask = Mat(64, 64, CvType.CV_8UC1, Scalar.all(255.0))
        Imgproc.rectangle(referenceMask, Point(0.0, 0.0), Point(15.0, 15.0), Scalar.all(0.0), -1)
        val otherMask = Mat(64, 64, CvType.CV_8UC1, Scalar.all(255.0))
        val imagesA = listOf(referenceA, other)
        val imagesB = listOf(referenceB, other)
        val masks = listOf(referenceMask, otherMask)
        val donorsA = GlareDonors(imagesA, masks, referenceIndex = 0)
        val donorsB = GlareDonors(imagesB, masks, referenceIndex = 0)
        val rowA = ByteArray(64)
        val rowB = ByteArray(64)
        try {
            for (y in 0 until 64) {
                donorsA.excludedRow(1, y, rowA)
                donorsB.excludedRow(1, y, rowB)
                assertTrue("Row $y depends on masked-out reference pixels", rowA.contentEquals(rowB))
            }
        } finally {
            listOf(referenceA, referenceB, other, referenceMask, otherMask).forEach(Mat::release)
        }
    }

    fun testSmallResidualShiftsPreserveOrdinaryPrintDetail() {
        val reference = printedDetailImage()
        try {
            for (residualPixels in listOf(0.0, 0.75, 1.5, 3.0)) {
                // Registration can leave local sampling errors without glare.
                // A displaced dark letter must not replace the sharp reference.
                val images = listOf(reference.clone()) + listOf(1.0, -1.0).map { direction ->
                    val transform = Mat.eye(2, 3, CvType.CV_64FC1)
                    transform.put(0, 2, direction * residualPixels)
                    transform.put(1, 2, -direction * residualPixels / 2)
                    try {
                        Mat().also {
                            Imgproc.warpAffine(
                                reference, it, transform, reference.size(),
                                Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE,
                            )
                        }
                    } finally {
                        transform.release()
                    }
                }
                val masks = images.map { Mat(reference.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
                val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
                val difference = Mat()
                try {
                    Core.absdiff(reference, result.image, difference)
                    val error = Core.mean(difference).`val`.take(3).average()
                    Log.i("KirschQualityTest", "ordinary_print residual_px=$residualPixels fused_rgb_mae=$error")
                    assertTrue("Residual shifts changed ordinary print detail: $error at $residualPixels px", error < 1.0)
                    assertTrue(
                        "Fusion invented large color changes without glare at $residualPixels px",
                        Core.norm(reference, result.image, Core.NORM_INF) <= 16.0,
                    )
                } finally {
                    difference.release()
                    images.forEach(Mat::release)
                    masks.forEach(Mat::release)
                    result.image.release()
                    result.confidence.release()
                    result.failure.release()
                }
            }
        } finally {
            reference.release()
        }
    }

    fun testTwoCleanViewsRemoveBroadReferenceGlare() {
        val clean = Mat(96, 96, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(20.0, 20.0), Point(75.0, 75.0), Scalar(170.0, 190.0, 210.0), -1)
        val images = listOf(reference, clean.clone(), clean.clone())
        val masks = images.map { Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            assertEquals(0.0, Core.norm(clean, result.image, Core.NORM_INF))
            assertEquals(170.0, result.confidence.get(48, 48)[0])
        } finally {
            clean.release()
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testOneDarkerShadowDoesNotReplaceReference() {
        val reference = Mat(96, 96, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val shadow = reference.clone()
        Imgproc.rectangle(shadow, Point(20.0, 20.0), Point(75.0, 75.0), Scalar(40.0, 60.0, 80.0), -1)
        val images = listOf(reference, shadow, reference.clone())
        val masks = images.map { Mat(reference.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            assertEquals(0.0, Core.norm(reference, result.image, Core.NORM_INF))
        } finally {
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testOneCleanViewCannotRemoveReferenceGlare() {
        val clean = Mat(96, 96, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(20.0, 20.0), Point(75.0, 75.0), Scalar(170.0, 190.0, 210.0), -1)
        val images = listOf(reference, clean.clone(), reference.clone())
        val masks = images.map { Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            assertEquals(0.0, Core.norm(reference, result.image, Core.NORM_INF))
        } finally {
            clean.release()
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testMaskedCleanViewCannotAuthorizeGlareRemoval() {
        val clean = Mat(96, 96, CvType.CV_8UC3, Scalar(100.0, 120.0, 140.0))
        val reference = clean.clone()
        Imgproc.rectangle(reference, Point(20.0, 20.0), Point(75.0, 75.0), Scalar(170.0, 190.0, 210.0), -1)
        val images = listOf(reference, clean.clone(), clean.clone())
        val masks = listOf(
            Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)),
            Mat(clean.size(), CvType.CV_8UC1, Scalar.all(255.0)),
            Mat.zeros(clean.size(), CvType.CV_8UC1),
        )
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0, contributingFrameCount = 2)
        try {
            assertEquals(0.0, Core.norm(reference, result.image, Core.NORM_INF))
        } finally {
            clean.release()
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testBroadColorDisagreementDoesNotMasqueradeAsGlare() {
        val reference = Mat(96, 96, CvType.CV_8UC3, Scalar(140.0, 160.0, 180.0))
        // Lower luma with a brighter blue channel changes hue, rather than
        // removing a neutral reflection from the reference's surface.
        val other = Mat(96, 96, CvType.CV_8UC3, Scalar(180.0, 80.0, 80.0))
        val images = listOf(reference, other, other.clone())
        val masks = images.map { Mat(reference.size(), CvType.CV_8UC1, Scalar.all(255.0)) }
        val result = ConservativeFusion.fuse(images, masks, referenceIndex = 0)
        try {
            assertEquals(0.0, Core.norm(reference, result.image, Core.NORM_INF))
        } finally {
            images.forEach(Mat::release)
            masks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
        }
    }

    fun testBlurredMiddleFrameDoesNotBecomeReference() {
        val sharp = texturedImage()
        val blurred = Mat()
        Imgproc.GaussianBlur(sharp, blurred, org.opencv.core.Size(11.0, 11.0), 4.0)
        val frames = listOf(sharp.clone(), blurred, sharp.clone()).mapIndexed { index, image ->
            CaptureFrameLoader.LoadedFrame(index, image, 1.0, 8)
        }
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames)
            val reference = (0 until result.report.length()).map(result.report::getJSONObject).single { it.optBoolean("reference") }
            assertTrue("Blurred middle observation was chosen", reference.getInt("frame") != 1)
            assertEquals(0.0, Core.norm(sharp, result.aligned[result.referenceIndex], Core.NORM_INF))
        } finally {
            sharp.release()
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testGlareThatLowersTheSharpnessScoreDoesNotRejectASharpView() {
        val print = multiscalePrint()
        val reference = view(print, 60, 60, 640)
        // Saturated glare over most of the fixed scoring patches lowers the
        // pre-registration score as much as heavy blur would.
        val glared = view(print, 72, 51, 640)
        for (center in listOf(Point(320.0, 320.0), Point(160.0, 480.0), Point(480.0, 160.0))) {
            Imgproc.circle(glared, center, 120, Scalar.all(255.0), -1, Imgproc.LINE_AA)
        }
        val frames = listOf(reference, glared).mapIndexed { index, image ->
            CaptureFrameLoader.LoadedFrame(index, image, 1.0, 8)
        }
        val scores = BurstRegistration.assess(frames).scores
        var result: BurstRegistration.Result? = null
        try {
            assertTrue("Glare did not lower the score enough to test the gate: $scores", scores[1] < scores[0] * 0.6)
            result = BurstRegistration.register(frames)
            val attempt = result.report.getJSONObject(1)
            Log.i("KirschQualityTest", "glare score_ratio=${scores[1] / scores[0]} detail_ratio=${attempt.optDouble("detail_ratio")}")
            assertFalse("A sharp view with glare was rejected: $attempt", attempt.has("error"))
            assertTrue("Sharp view lost detail: $attempt", attempt.getDouble("detail_ratio") > 0.9)
            assertEquals(2, result.acceptedFrameCount)
        } finally {
            print.release()
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testMotionBlurIsJudgedOnRegisteredPixels() {
        val print = multiscalePrint()
        val frames = listOf(
            CaptureFrameLoader.LoadedFrame(0, view(print, 60, 60, 640), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(1, motionBlurred(view(print, 66, 54, 640), 2), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(2, motionBlurred(view(print, 52, 68, 640), 9), 1.0, 8),
        )
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames)
            val attempts = (0 until result.report.length()).map(result.report::getJSONObject).associateBy { it.getInt("frame") }
            val heavy = attempts.getValue(2)
            Log.i("KirschQualityTest", "blur_attempts=${attempts.values}")
            // The sharp view and the slightly blurred one register either way
            // round, whichever the reference choice prefers.
            for (frame in 0..1) assertFalse("View $frame was rejected: ${attempts[frame]}", attempts.getValue(frame).has("error"))
            assertEquals("frame_too_blurred", heavy.getString("error"))
            assertTrue("Blur was not measured after registration: $heavy", heavy.getDouble("detail_ratio") < 0.8)
            assertEquals(2, result.acceptedFrameCount)
        } finally {
            print.release()
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testBlurOnABrightPageIsMeasured() {
        // Paper above 235 once left only the few words comparable, under 5%
        // of the view, so blur on a page could not be measured.
        val page = brightPage(244.0, 4.0, 6)
        val reference = view(page, 60, 60, 640)
        val blurred = motionBlurred(view(page, 60, 60, 640), 5)
        page.release()
        val gray = Mat().also { Imgproc.cvtColor(reference, it, Imgproc.COLOR_BGR2GRAY) }
        val valid = Mat(640, 640, CvType.CV_8UC1, Scalar(255.0))
        try {
            val ratio = MatchedDetail(gray).use { it.ratio(blurred, valid) }
            Log.i("KirschQualityTest", "bright_page blurred=$ratio")
            assertNotNull("Blur on the page was not measured", ratio)
            assertTrue("Blur on the page was not rejected: $ratio", ratio!! < MatchedDetail.MINIMUM_RATIO)
        } finally {
            listOf(reference, blurred, gray, valid).forEach(Mat::release)
        }
    }

    fun testUnmeasurableDetailFallsBackToTheScoreGate() {
        // On paper clipped almost everywhere, heavy blur leaves too little to
        // compare after registration, so the score taken before registration
        // decides.
        val page = brightPage(254.0, 1.4, 9)
        val frames = listOf(
            CaptureFrameLoader.LoadedFrame(0, view(page, 60, 60, 640), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(1, view(page, 66, 54, 640), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(2, motionBlurred(view(page, 52, 68, 640), 9), 1.0, 8),
        )
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames)
            val attempts = (0 until result.report.length()).map(result.report::getJSONObject).associateBy { it.getInt("frame") }
            val heavy = attempts.getValue(2)
            Log.i("KirschQualityTest", "clipped_page_attempts=${attempts.values}")
            assertEquals("frame_too_blurred", heavy.getString("error"))
            assertTrue("Blur was rejected before registration: $heavy", heavy.has("matches"))
            assertTrue("Detail was measured after all: $heavy", heavy.has("detail_ratio") && heavy.isNull("detail_ratio"))
            assertEquals(2, result.acceptedFrameCount)
        } finally {
            page.release()
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testWarpInterpolationOfNoiseIsNotMeasuredAsBlur() {
        // A blank print area shows only sensor noise, and warp interpolation
        // smooths noise somewhat like blur. The noise estimate falls with it,
        // so the ratio stays near 0.95 for weak and strong noise, sub-pixel
        // and registration-sized shifts, and a small rotation.
        val warps = listOf(0.5 to 0.0, 1.5 to 0.0, 0.5 to 1.0, 1.5 to 1.0)
        val side = 480
        for (sigma in listOf(2.0, 4.0, 16.0)) {
            val random = Random(71)
            val blank = Mat(side, side, CvType.CV_8UC3).also { image ->
                image.put(0, 0, ByteArray(side * side * 3) { (128 + random.nextGaussian() * sigma).toInt().coerceIn(0, 255).toByte() })
            }
            try {
                for ((shift, degrees) in warps) {
                    val ratio = warpedRatio(blank, shift, degrees)
                    Log.i("KirschQualityTest", "noise=$sigma shift=$shift rotation=$degrees blank=$ratio")
                    assertTrue("Noise of $sigma after $shift px and $degrees degrees was measured as blur: $ratio", ratio >= 0.85)
                }
            } finally {
                blank.release()
            }
        }
        val source = multiscalePrint()
        val print = view(source, 100, 100, side)
        source.release()
        try {
            for ((shift, degrees) in warps) {
                val ratio = warpedRatio(print, shift, degrees)
                Log.i("KirschQualityTest", "shift=$shift rotation=$degrees print=$ratio")
                assertTrue("Interpolation after $shift px and $degrees degrees lost print detail: $ratio", ratio >= 0.9)
            }
        } finally {
            print.release()
        }
    }

    /** Detail ratio of [image] moved by [shift] pixels on both axes and turned [degrees] about its centre. */
    private fun warpedRatio(image: Mat, shift: Double, degrees: Double): Double {
        val gray = Mat().also { Imgproc.cvtColor(image, it, Imgproc.COLOR_BGR2GRAY) }
        val transform = Geometry.getRotationMatrix2D(Point(image.cols() / 2.0, image.rows() / 2.0), degrees, 1.0)
        transform.put(0, 2, transform.get(0, 2)[0] + shift)
        transform.put(1, 2, transform.get(1, 2)[0] + shift)
        val warped = Mat()
        val valid = Mat(image.rows(), image.cols(), CvType.CV_8UC1, Scalar(255.0))
        try {
            Imgproc.warpAffine(image, warped, transform, image.size(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            return requireNotNull(MatchedDetail(gray).use { it.ratio(warped, valid) }) { "Nothing comparable" }
        } finally {
            listOf(gray, transform, warped, valid).forEach(Mat::release)
        }
    }

    fun testRejectedViewsAreReplacedUntilTheViewBudgetIsMet() {
        val print = largeTexture()
        // The reference follows a rejected view, so its position among the
        // registered views differs from its input position.
        val frames = listOf(
            CaptureFrameLoader.LoadedFrame(0, blankView(), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(1, view(print, 20, 20), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(2, blankView(), 1.0, 8),
        )
        val pending = ArrayDeque(listOf(
            CaptureFrameLoader.LoadedFrame(3, blankView(), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(4, view(print, 26, 17), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(5, view(print, 15, 24), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(6, view(print, 23, 25), 1.0, 8),
        ))
        val offered = mutableListOf<CaptureFrameLoader.LoadedFrame>()
        val acceptedSeen = mutableListOf<List<Int>>()
        val expectedReference = frames[1].bgr.clone()
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames) { accepted ->
                acceptedSeen += accepted
                pending.removeFirstOrNull()?.also(offered::add)
            }
            assertEquals(3, result.acceptedFrameCount)
            assertEquals(3, result.aligned.size)
            assertEquals(3, result.validMasks.size)
            assertEquals(0, result.referenceIndex)
            assertEquals(0.0, Core.norm(expectedReference, result.aligned[result.referenceIndex], Core.NORM_INF))
            assertEquals("The search continued after the view budget was met", 1, pending.size)
            assertEquals(listOf(listOf(1), listOf(1), listOf(1, 4)), acceptedSeen)
            assertTrue("Registration kept a substitute image", offered.all { it.bgr.empty() })
            val attempts = (0 until result.report.length()).map(result.report::getJSONObject)
            assertEquals(listOf(0, 1, 2, 3, 4, 5), attempts.map { it.getInt("frame") })
            assertEquals(listOf(false, true, false, false, false, false), attempts.map { it.optBoolean("reference") })
            assertEquals(listOf(false, false, false, true, true, true), attempts.map { it.optBoolean("substitute") })
            assertEquals("frame_too_blurred", attempts[3].getString("error"))
            assertFalse(attempts[4].has("error"))
            assertFalse(attempts[5].has("error"))
        } finally {
            print.release()
            expectedReference.release()
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            pending.forEach { it.bgr.release() }
            frames.forEach { it.bgr.release() }
        }
    }

    fun testUnreadableSubstituteIsSkipped() {
        val print = largeTexture()
        val frames = listOf(
            CaptureFrameLoader.LoadedFrame(0, view(print, 20, 20), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(1, view(print, 26, 17), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(2, blankView(), 1.0, 8),
        )
        var calls = 0
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames) {
                calls++
                when (calls) {
                    1 -> throw BurstRegistration.UnreadableViewException(
                        9, IllegalArgumentException("Acquisition asset hash mismatch: frames/frame-09.i420"),
                    )
                    2 -> CaptureFrameLoader.LoadedFrame(10, view(print, 15, 24), 1.0, 8)
                    else -> null
                }
            }
            assertEquals(2, calls)
            assertEquals(3, result.acceptedFrameCount)
            val unreadable = result.report.getJSONObject(3)
            assertEquals(9, unreadable.getInt("frame"))
            assertEquals("substitute_unreadable", unreadable.getString("error"))
            assertTrue(unreadable.getString("detail").contains("frame-09"))
            assertEquals(10, result.report.getJSONObject(4).getInt("frame"))
        } finally {
            print.release()
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testFailingViewSourceKeepsRegisteredViews() {
        val print = largeTexture()
        val frames = listOf(
            CaptureFrameLoader.LoadedFrame(0, view(print, 20, 20), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(1, view(print, 26, 17), 1.0, 8),
            CaptureFrameLoader.LoadedFrame(2, blankView(), 1.0, 8),
        )
        var calls = 0
        var result: BurstRegistration.Result? = null
        try {
            result = BurstRegistration.register(frames) {
                calls++
                throw IllegalStateException("capture package closed")
            }
            assertEquals(1, calls)
            assertEquals(2, result.acceptedFrameCount)
            assertEquals(2, result.aligned.size)
            val last = result.report.getJSONObject(result.report.length() - 1)
            assertEquals("substitute_source_failed", last.getString("error"))
            assertTrue(last.getString("detail").contains("closed"))
        } finally {
            print.release()
            result?.aligned?.forEach(Mat::release)
            result?.validMasks?.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testDuplicateFrameIndicesAreRejected() {
        val directory = File(instrumentation.targetContext.cacheDir, "duplicate-${UUID.randomUUID()}")
        check(directory.mkdirs())
        try {
            val record = JSONObject().put("frame_index", 0).put("width", 2).put("height", 2).put("files", JSONArray())
            File(directory, "capture.json").writeText(JSONObject()
                .put("status", "accepted").put("mode", "yuv-420-888")
                .put("frames", JSONArray().put(record).put(JSONObject(record.toString())))
                .toString())
            try {
                CaptureFrameLoader.open(directory)
                fail("Accepted duplicate frame indices")
            } catch (error: IllegalArgumentException) {
                assertTrue(error.message.orEmpty().contains("unique"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    fun testI420PayloadIsVerifiedBeforeDecode() {
        val directory = File(instrumentation.targetContext.cacheDir, "i420-${UUID.randomUUID()}")
        check(directory.mkdirs())
        val payload = File(directory, "frame.i420")
        val manifest = File(directory, "capture.json")
        fun writeManifest(width: Int, height: Int, record: JSONObject) {
            manifest.writeText(JSONObject()
                .put("status", "accepted").put("mode", "yuv-420-888")
                .put("frames", JSONArray().put(JSONObject()
                    .put("frame_index", 0).put("width", width).put("height", height)
                    .put("files", JSONArray().put(record))))
                .toString())
        }
        try {
            val bytes = ByteArray(24) { (it * 7).toByte() }
            payload.writeBytes(bytes)
            val validRecord = assetRecord(payload, "i420")
            writeManifest(4, 4, validRecord)
            val frames = CaptureFrameLoader.load(directory).second
            try {
                assertEquals(1, frames.size)
                assertEquals(4, frames.single().bgr.cols())
                assertEquals(4, frames.single().bgr.rows())
            } finally {
                frames.forEach { it.bgr.release() }
            }

            payload.writeBytes(ByteArray(24) { (bytes[it].toInt() xor 0x55).toByte() })
            writeManifest(4, 4, validRecord)
            val tampered = runCatching { CaptureFrameLoader.load(directory) }.exceptionOrNull()
            assertTrue("Tampered payload was accepted", tampered is IllegalArgumentException)
            assertTrue("Tampered payload failed for the wrong reason: ${tampered!!.message}", tampered.message.orEmpty().contains("hash mismatch"))

            payload.writeBytes(bytes)
            writeManifest(2, 2, assetRecord(payload, "i420"))
            val mismatched = runCatching { CaptureFrameLoader.load(directory) }.exceptionOrNull()
            assertTrue("Mismatched dimensions were accepted", mismatched is IllegalArgumentException)
            assertTrue("Mismatched dimensions failed for the wrong reason: ${mismatched!!.message}", mismatched.message.orEmpty().contains("Invalid I420 byte count"))
        } finally {
            directory.deleteRecursively()
        }
    }

    fun testShiftedViewsRemoveMovingGlareWithoutLosingTexture() {
        val clean = texturedColorImage()
        val shifts = listOf(0 to 0, 8 to -3, -7 to 5, 5 to 8, -4 to -8)
        val centers = listOf(80 to 80, 240 to 80, 80 to 240, 240 to 240, 160 to 160)
        val truths = shifts.map { (x, y) ->
            val transform = Mat.eye(3, 3, CvType.CV_64FC1)
            transform.put(0, 2, x.toDouble())
            transform.put(1, 2, y.toDouble())
            try {
                Mat().also { Imgproc.warpPerspective(clean, it, transform, clean.size()) }
            } finally {
                transform.release()
            }
        }
        val frames = truths.mapIndexed { index, truth ->
            val image = truth.clone()
            val glare = Mat.zeros(image.size(), CvType.CV_8UC3)
            Imgproc.circle(glare, Point(centers[index].first.toDouble(), centers[index].second.toDouble()), 35, Scalar.all(70.0), -1)
            Core.add(image, glare, image)
            glare.release()
            CaptureFrameLoader.LoadedFrame(index, image, 1.0, 8)
        }
        val referenceIndex = BurstRegistration.assess(frames).referenceIndex
        val reference = frames[referenceIndex].bgr.clone()
        val registration = BurstRegistration.register(frames)
        val result = ConservativeFusion.fuse(registration.aligned, registration.validMasks, registration.referenceIndex, registration.acceptedFrameCount)
        try {
            assertEquals(5, registration.acceptedFrameCount)
            val referenceError = interiorError(reference, truths[referenceIndex])
            val fusedError = interiorError(result.image, truths[referenceIndex])
            Log.i("KirschQualityTest", "synthetic reference_rgb_mae=$referenceError fused_rgb_mae=$fusedError improvement=${1 - fusedError / referenceError}")
            assertTrue("The reference must contain measurable glare", referenceError > 3.0)
            assertTrue("Fusion did not improve glare: $fusedError versus $referenceError", fusedError < referenceError * 0.3)
            assertTrue("Registration/fusion degraded fine color texture: $fusedError", fusedError < 2.0)
        } finally {
            clean.release()
            truths.forEach(Mat::release)
            reference.release()
            registration.aligned.forEach(Mat::release)
            registration.validMasks.forEach(Mat::release)
            result.image.release()
            result.confidence.release()
            result.failure.release()
            frames.forEach { it.bgr.release() }
        }
    }

    fun testLocalizedMatchesDoNotAuthorizeWholeImageFusion() {
        val image = Mat(320, 320, CvType.CV_8UC3, Scalar.all(110.0))
        val texture = texturedImage()
        val sourcePatch = texture.submat(0, 60, 0, 60)
        val targetPatch = image.submat(130, 190, 130, 190)
        sourcePatch.copyTo(targetPatch)
        sourcePatch.release()
        targetPatch.release()
        texture.release()
        val frames = List(3) { CaptureFrameLoader.LoadedFrame(it, image.clone(), 1.0, 8) }
        val registration = BurstRegistration.register(frames)
        try {
            assertEquals(1, registration.acceptedFrameCount)
            assertEquals("localized_inliers", registration.report.getJSONObject(0).getString("error"))
        } finally {
            image.release()
            registration.aligned.forEach(Mat::release)
            registration.validMasks.forEach(Mat::release)
            frames.forEach { it.bgr.release() }
        }
    }

    fun testPackedImageCropKeepsFullStreamCalibrationThroughLoader() {
        val directory = File(instrumentation.targetContext.cacheDir, "intrinsics-${UUID.randomUUID()}")
        check(directory.mkdirs())
        var frames = emptyList<CaptureFrameLoader.LoadedFrame>()
        try {
            val payload = File(directory, "frame.i420")
            payload.writeBytes(ByteArray(80 * 70 * 3 / 2) { if (it < 80 * 70) 100 else 128.toByte() })
            val characteristics = File(directory, "characteristics.json")
            val active = JSONObject().put("left", 0).put("top", 0).put("right", 4000).put("bottom", 3000)
            characteristics.writeText(JSONObject()
                .put("camera_id", "camera")
                .put("sensor_active_array", active)
                .put("sensor_pre_correction_active_array", active)
                .put("sensor_pixel_array", JSONObject().put("width", 4000).put("height", 3000))
                .put("sensor_physical_size_mm", JSONObject().put("width", 6.0).put("height", 4.5))
                .put("capture_size", JSONObject().put("width", 120).put("height", 90))
                .toString())
            val metadata = File(directory, "metadata.json")
            metadata.writeText(JSONObject()
                .put("lens_focal_length_mm", 4.0)
                .put("distortion_correction_mode", CameraMetadata.DISTORTION_CORRECTION_MODE_FAST)
                .put("image_crop_region", JSONObject().put("left", 20).put("top", 10).put("right", 100).put("bottom", 80))
                .toString())
            File(directory, "capture.json").writeText(JSONObject()
                .put("status", "accepted").put("mode", "yuv-420-888")
                .put("camera", JSONObject().put("characteristics_file", assetRecord(characteristics, "camera-characteristics")))
                .put("frames", JSONArray().put(JSONObject()
                    .put("frame_index", 0).put("width", 80).put("height", 70)
                    .put("files", JSONArray().put(assetRecord(payload, "i420")).put(assetRecord(metadata, "capture-metadata")))))
                .toString())

            frames = CaptureFrameLoader.load(directory).second
            assertEquals(1, frames.size)
            assertEquals(80, frames.single().bgr.cols())
            assertEquals(70, frames.single().bgr.rows())
            val intrinsics = requireNotNull(frames.single().intrinsics)
            assertEquals(80.0, intrinsics.focalX, 1e-9)
            assertEquals(80.0, intrinsics.focalY, 1e-9)
            assertEquals(40.0, intrinsics.centerX, 1e-9)
            assertEquals(35.0, intrinsics.centerY, 1e-9)
        } finally {
            frames.forEach { it.bgr.release() }
            directory.deleteRecursively()
        }
    }

    private fun assetRecord(file: File, role: String): JSONObject = JSONObject()
        .put("path", file.name).put("role", role).put("bytes", file.length())
        .put("sha256", MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) })

    private fun interiorError(image: Mat, truth: Mat): Double {
        val difference = Mat()
        Core.absdiff(image, truth, difference)
        val interior = difference.submat(20, 300, 20, 300)
        return try {
            Core.mean(interior).`val`.take(3).average()
        } finally {
            interior.release()
            difference.release()
        }
    }

    private fun texturedColorImage(): Mat {
        val random = Random(93)
        val pixels = ByteArray(320 * 320 * 3) { (80 + random.nextInt(100)).toByte() }
        return Mat(320, 320, CvType.CV_8UC3).also { it.put(0, 0, pixels) }
    }

    private fun printedDetailImage(): Mat {
        val image = Mat(320, 320, CvType.CV_8UC3, Scalar(220.0, 224.0, 220.0))
        Imgproc.putText(image, "SCAN", Point(15.0, 58.0), Imgproc.FONT_HERSHEY_COMPLEX, 1.05, Scalar.all(24.0), 2, Imgproc.LINE_AA)
        Imgproc.putText(image, "DETAIL", Point(15.0, 112.0), Imgproc.FONT_HERSHEY_COMPLEX, 1.05, Scalar.all(24.0), 2, Imgproc.LINE_AA)
        listOf(Scalar(20.0, 205.0, 235.0), Scalar(50.0, 55.0, 190.0), Scalar(180.0, 100.0, 50.0)).forEachIndexed { index, color ->
            val left = 180.0 + index * 50.0
            Imgproc.rectangle(image, Point(left, 145.0), Point(left + 20.0, 290.0), color, -1)
        }
        for (y in 150 until 290 step 8) {
            for (x in 25 until 150 step 8) {
                val color = if ((x / 8 + y / 8) % 2 == 0) Scalar.all(30.0) else Scalar(65.0, 85.0, 145.0)
                Imgproc.circle(image, Point(x.toDouble(), y.toDouble()), 2, color, -1, Imgproc.LINE_AA)
            }
        }
        return image
    }

    /** A grey print larger than one view, so views are exact translations without borders. */
    private fun largeTexture(): Mat {
        val random = Random(61)
        val pixels = ByteArray(360 * 360 * 3)
        for (offset in pixels.indices step 3) {
            val value = 40 + random.nextInt(170)
            for (channel in 0..2) pixels[offset + channel] = value.toByte()
        }
        return Mat(360, 360, CvType.CV_8UC3).also { it.put(0, 0, pixels) }
    }

    /** A colour print with detail at several scales, so features survive blur that removes fine detail. */
    private fun multiscalePrint(): Mat {
        val random = Random(29)
        val print = multiscaleTexture(random, 14.0, 120.0)
        for (index in 0 until 30) {
            val color = Scalar(random.nextInt(220).toDouble(), random.nextInt(220).toDouble(), random.nextInt(220).toDouble())
            Imgproc.putText(
                print, "K$index", Point(random.nextInt(680).toDouble(), 40.0 + random.nextInt(700)),
                Imgproc.FONT_HERSHEY_SIMPLEX, 0.6 + random.nextDouble(), color, 2, Imgproc.LINE_AA,
            )
        }
        return print
    }

    /** Paper at about [paper] with faint texture of [texture] levels, and [words] dark words to register on. */
    private fun brightPage(paper: Double, texture: Double, words: Int): Mat {
        val page = multiscaleTexture(Random(29), texture / 2.7, paper)
        for (index in 0 until words) {
            Imgproc.putText(
                page, "Kirsch ${index * 37 % 1000}", Point(40.0 + index % 3 * 230, 90.0 + index / 3 * 230),
                Imgproc.FONT_HERSHEY_SIMPLEX, 0.9, Scalar.all(40.0), 2, Imgproc.LINE_AA,
            )
        }
        return page
    }

    /** 760-pixel grey texture with detail at several scales; its sum has a standard deviation of about 2.7 before [scale]. */
    private fun multiscaleTexture(random: Random, scale: Double, offset: Double): Mat {
        val side = 760
        val sum = Mat.zeros(side, side, CvType.CV_32FC1)
        val layer = Mat(side, side, CvType.CV_32FC1)
        val values = FloatArray(side * side)
        val gray = Mat()
        try {
            for ((sigma, weight) in listOf(0.0 to 0.6, 1.2 to 1.0, 3.0 to 1.4, 8.0 to 2.0)) {
                for (index in values.indices) values[index] = random.nextGaussian().toFloat()
                layer.put(0, 0, values)
                if (sigma > 0) Imgproc.GaussianBlur(layer, layer, org.opencv.core.Size(0.0, 0.0), sigma)
                val mean = org.opencv.core.MatOfDouble()
                val deviation = org.opencv.core.MatOfDouble()
                Core.meanStdDev(layer, mean, deviation)
                Core.scaleAdd(layer, weight / deviation.toArray()[0], sum, sum)
                mean.release()
                deviation.release()
            }
            sum.convertTo(gray, CvType.CV_8UC1, scale, offset)
            return Mat().also { Imgproc.cvtColor(gray, it, Imgproc.COLOR_GRAY2BGR) }
        } finally {
            sum.release()
            layer.release()
            gray.release()
        }
    }

    /** Horizontal motion blur of [length] pixels, applied in place. */
    private fun motionBlurred(image: Mat, length: Int): Mat {
        val kernel = Mat(1, length, CvType.CV_32FC1, Scalar.all(1.0 / length))
        try {
            Imgproc.filter2D(image, image, -1, kernel)
            return image
        } finally {
            kernel.release()
        }
    }

    private fun view(print: Mat, x: Int, y: Int, side: Int = 320): Mat {
        val window = print.submat(y, y + side, x, x + side)
        return try {
            window.clone()
        } finally {
            window.release()
        }
    }

    private fun blankView(): Mat = Mat(320, 320, CvType.CV_8UC3, Scalar.all(128.0))

    private fun texturedImage(): Mat {
        val random = Random(47)
        val pixels = ByteArray(320 * 320 * 3)
        for (offset in pixels.indices step 3) {
            val value = 40 + random.nextInt(170)
            for (channel in 0..2) pixels[offset + channel] = value.toByte()
        }
        return Mat(320, 320, CvType.CV_8UC3).also { it.put(0, 0, pixels) }
    }
}
