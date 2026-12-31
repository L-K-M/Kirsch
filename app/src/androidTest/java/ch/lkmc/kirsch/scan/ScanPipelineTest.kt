package ch.lkmc.kirsch.scan

import android.test.InstrumentationTestCase
import ch.lkmc.kirsch.derivative.DerivativeStore
import ch.lkmc.kirsch.archival.ArchivalMetadataStore
import ch.lkmc.kirsch.archival.ScaleAuthority
import ch.lkmc.kirsch.geometry.CameraIntrinsics
import ch.lkmc.kirsch.geometry.PrintGeometry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc

@Suppress("DEPRECATION")
class ScanPipelineTest : InstrumentationTestCase() {
    override fun setUp() {
        super.setUp()
        check(OpenCVLoader.initLocal())
    }

    fun testManualCropAndRotationPreserveFineColorDetail() {
        val root = File(instrumentation.targetContext.cacheDir, "chroma-${UUID.randomUUID()}").apply { mkdirs() }
        val source = Mat(96, 96, CvType.CV_8UC3)
        val rotated = Mat()
        try {
            val row = ByteArray(96 * 3) { index ->
                // Two nearly equal-luma colors. Subsampling erases the stripes.
                val color = if (index / 3 % 2 == 0) intArrayOf(80, 120, 100) else intArrayOf(160, 104, 100)
                color[index % 3].toByte()
            }
            repeat(source.rows()) { source.put(it, 0, row) }
            val working = File(root, "working.png")
            check(Imgcodecs.imwrite(working.absolutePath, source))
            val manifest = File(root, "scan.json").apply {
                writeText(JSONObject().put("state", "review").put("working_image_path", working.name)
                    .put("preview_path", "original.jpg").put("derivatives", JSONArray()).toString())
            }
            val crop = DerivativeStore.createManualRectification(manifest, listOf(
                Point(0.0, 0.0), Point(1.0, 0.0), Point(1.0, 1.0), Point(0.0, 1.0),
            ))
            assertColorDetail(crop.file, source)
            val turn = DerivativeStore.createRotation(manifest)
            Core.rotate(source, rotated, Core.ROTATE_90_CLOCKWISE)
            assertColorDetail(turn.file, rotated)
            val back = DerivativeStore.createRotation(manifest, DerivativeStore.Rotation.LEFT)
            assertColorDetail(back.file, source)
        } finally {
            source.release()
            rotated.release()
            root.deleteRecursively()
        }
    }

    private fun assertColorDetail(jpeg: File, expected: Mat) {
        val decoded = Imgcodecs.imread(jpeg.absolutePath)
        try {
            val error = Core.norm(expected, decoded, Core.NORM_L1) / (expected.total() * 3)
            android.util.Log.i("KirschQualityTest", "chroma_detail rgb_mae=$error")
            assertTrue("Fine color detail lost during JPEG export: $error", error < 4.0)
        } finally {
            decoded.release()
        }
    }

    fun testFullFrameRectificationKeepsEveryPixel() {
        val source = Mat(64, 96, CvType.CV_8UC3, Scalar(30.0, 90.0, 140.0))
        val output = PrintGeometry.rectify(source, PrintGeometry.fullFrame(source))
        try {
            assertEquals(source.cols(), output.cols())
            assertEquals(source.rows(), output.rows())
            assertEquals(0.0, Core.norm(source, output, Core.NORM_INF))
        } finally {
            source.release()
            output.release()
        }
    }

    fun testAcceptingOlderVersionRestoresItsRotationAndPhysicalScale() {
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "saved-version-test-${UUID.randomUUID()}").apply { mkdirs() }
        val master = File(directory, "acquisition-master.jpg")
        val source = Mat(64, 96, CvType.CV_8UC3, Scalar(40.0, 100.0, 170.0))
        try {
            check(Imgcodecs.imwrite(master.absolutePath, source))
            val manifest = File(directory, "scan.json").apply {
                writeText(JSONObject().put("state", "review").put("preview_path", master.name)
                    .put("derivatives", JSONArray().put(record(master, "acquisition-master")
                        .put("kind", "acquisition-master").put("media_type", "image/jpeg"))).toString())
            }
            ArchivalMetadataStore.record(manifest, 150.0, 100.0, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
            DerivativeStore.createRotation(manifest)
            assertEquals(100.0, ScanManifestStore.read(manifest).getJSONObject("archival_scale").getDouble("physical_width_mm"))

            DerivativeStore.accept(manifest, "content://saved-master", master.name)

            val accepted = ScanManifestStore.read(manifest)
            val scale = accepted.getJSONObject("archival_scale")
            assertEquals(150.0, scale.getDouble("physical_width_mm"))
            assertEquals(100.0, scale.getDouble("physical_height_mm"))
            assertEquals(96, scale.getInt("pixel_width"))
            assertEquals(64, scale.getInt("pixel_height"))
            assertEquals(96 * 25.4 / 150.0, scale.getDouble("sampling_frequency_ppi_x"), 1e-6)
            assertEquals(64 * 25.4 / 100.0, scale.getDouble("sampling_frequency_ppi_y"), 1e-6)
            assertEquals(master.name, accepted.getString("preview_path"))
            assertEquals(0, accepted.getInt("output_rotation_quarter_turns"))
            assertEquals(master.name, accepted.getJSONObject("extensions").getString("gallery_source_path"))
        } finally {
            source.release()
            directory.deleteRecursively()
        }
    }

    fun testSingleFrameProcessingAndManualReviewRetainGeometryAndSources() = assertSingleFramePipeline(null)

    fun testCapturedOrientationSurvivesManualReviewRotationAndAcceptance() = assertSingleFramePipeline(1)

    fun testRecordingFailureNeverDowngradesCompletedScans() {
        val context = instrumentation.targetContext
        val processor = ScanProcessor(context)
        for (state in listOf("review", "accepted")) {
            val captureId = "completed-failure-${UUID.randomUUID()}"
            val capture = File(context.cacheDir, captureId).apply { mkdirs() }
            val product = File(processor.scanRoot(), captureId)
            try {
                check(product.mkdirs())
                val manifest = File(product, "scan.json")
                manifest.writeText(JSONObject()
                    .put("schema_version", "1.0.0")
                    .put("scan_id", captureId)
                    .put("state", state)
                    .put("created_utc", "2026-01-02T03:04:05Z")
                    .put("acquisition_manifest", "capture-package:$captureId")
                    .put("processing_attempt", 2)
                    .put("preview_path", "derivatives/acquisition-master.jpg")
                    .put("derivatives", JSONArray())
                    .toString())
                processor.markFailed(File(capture, "capture.json"), IllegalStateException("late failure"))
                val after = ScanManifestStore.read(manifest)
                assertEquals(state, after.getString("state"))
                assertEquals("2026-01-02T03:04:05Z", after.getString("created_utc"))
                assertEquals("derivatives/acquisition-master.jpg", after.getString("preview_path"))
                assertEquals(2, after.getInt("processing_attempt"))
                assertFalse(after.has("error"))
            } finally {
                capture.deleteRecursively()
                product.deleteRecursively()
            }
        }
    }

    fun testRecordingFailurePreservesUnreadableManifest() {
        val processor = ScanProcessor(instrumentation.targetContext)
        val captureId = "damaged-manifest-${UUID.randomUUID()}"
        val product = File(processor.scanRoot(), captureId)
        try {
            check(product.mkdirs())
            val manifest = File(product, "scan.json")
            val partial = "{\"state\":\"accepted\","
            manifest.writeText(partial)
            val capture = File(product, "capture.json")
            runCatching { processor.markFailed(capture, IllegalStateException("late failure")) }
            assertEquals(partial, manifest.readText())
        } finally {
            product.deleteRecursively()
        }
    }

    fun testRecordingFailurePreservesExistingManifestMetadata() {
        val context = instrumentation.targetContext
        val processor = ScanProcessor(context)
        val captureId = "failed-metadata-${UUID.randomUUID()}"
        val capture = File(context.cacheDir, captureId).apply { mkdirs() }
        val product = File(processor.scanRoot(), captureId)
        try {
            check(product.mkdirs())
            val manifest = File(product, "scan.json")
            manifest.writeText(JSONObject()
                .put("schema_version", "1.0.0")
                .put("scan_id", captureId)
                .put("state", "processing")
                .put("created_utc", "2026-01-02T03:04:05Z")
                .put("acquisition_manifest", "capture-package:original")
                .put("acquisition_sha256", "a".repeat(64))
                .put("processing_attempt", 3)
                .toString())
            processor.markFailed(File(capture, "capture.json"), IllegalArgumentException("second failure"))
            val after = ScanManifestStore.read(manifest)
            assertEquals("failed", after.getString("state"))
            assertEquals("second failure", after.getString("error"))
            assertEquals("2026-01-02T03:04:05Z", after.getString("created_utc"))
            assertEquals("capture-package:original", after.getString("acquisition_manifest"))
            assertEquals("a".repeat(64), after.getString("acquisition_sha256"))
            assertEquals(3, after.getInt("processing_attempt"))
        } finally {
            capture.deleteRecursively()
            product.deleteRecursively()
        }
    }

    fun testRecordingFailureWaitsForTheManifestTransaction() {
        val context = instrumentation.targetContext
        val processor = ScanProcessor(context)
        val captureId = "failure-lock-${UUID.randomUUID()}"
        val capture = File(context.cacheDir, captureId).apply { mkdirs() }
        val product = File(processor.scanRoot(), captureId)
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            check(product.mkdirs())
            val manifest = File(product, "scan.json")
            manifest.writeText(JSONObject()
                .put("schema_version", "1.0.0")
                .put("scan_id", captureId)
                .put("state", "review")
                .put("acquisition_manifest", "capture-package:$captureId")
                .put("derivatives", JSONArray())
                .toString())
            val holder = Thread {
                ScanManifestStore.locked {
                    locked.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            holder.start()
            assertTrue(locked.await(5, TimeUnit.SECONDS))
            val finished = CountDownLatch(1)
            val failure = Thread {
                processor.markFailed(File(capture, "capture.json"), IllegalStateException("late failure"))
                finished.countDown()
            }
            failure.start()
            assertFalse("markFailed must wait for the manifest lock", finished.await(300, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            holder.join(5000)
            failure.join(5000)
            assertEquals("review", ScanManifestStore.read(manifest).getString("state"))
        } finally {
            release.countDown()
            capture.deleteRecursively()
            product.deleteRecursively()
        }
    }

    fun testMalformedCaptureOrientationFailsBeforeProcessing() {
        val context = instrumentation.targetContext
        val processor = ScanProcessor(context)
        for (value in listOf(-1, 4, 0.5, "1", JSONObject.NULL)) {
            val captureId = "orientation-test-${UUID.randomUUID()}"
            val capture = File(context.cacheDir, captureId).apply { mkdirs() }
            val product = File(processor.scanRoot(), captureId)
            try {
                val manifest = File(capture, "capture.json").apply {
                    writeText(JSONObject().put("capture_id", captureId).put("status", "accepted").put("mode", "yuv-420-888")
                        .put("camera", JSONObject().put("capture_output_rotation_quarter_turns", value)).toString())
                }
                try {
                    processor.process(manifest)
                    fail("Accepted malformed capture orientation: $value")
                } catch (error: IllegalArgumentException) {
                    assertTrue(error.message.orEmpty().contains("orientation"))
                }
                assertFalse(product.exists())
            } finally {
                capture.deleteRecursively()
                product.deleteRecursively()
            }
        }
    }

    fun testRejectedFirstViewsAreReplacedByOtherCapturedViews() {
        // Field sweeps on 2026-12-17 kept nine to fourteen views, but only the
        // five loaded first were ever registered. When three of those failed,
        // glare removal fell back to one photo although other views would
        // have registered.
        val context = instrumentation.targetContext
        val captureId = "capture-test-${UUID.randomUUID()}"
        val capture = File(context.cacheDir, captureId).apply { mkdirs() }
        val processor = ScanProcessor(context)
        val product = File(processor.scanRoot(), captureId)
        val random = java.util.Random(61)
        val texture = Mat(360, 360, CvType.CV_8UC3).also { image ->
            val pixels = ByteArray(360 * 360 * 3)
            for (offset in pixels.indices step 3) {
                val value = (40 + random.nextInt(170)).toByte()
                pixels[offset] = value
                pixels[offset + 1] = value
                pixels[offset + 2] = value
            }
            image.put(0, 0, pixels)
        }
        // Without sweep measurements, views 0, 2, 4, 6 and 8 are loaded first.
        // Views 2, 6 and 8 hold no detail; the others show the same print
        // from slightly different positions.
        val offsets = mapOf(0 to (20 to 20), 1 to (26 to 17), 3 to (15 to 24), 4 to (23 to 25), 5 to (16 to 14), 7 to (25 to 22))
        try {
            val records = JSONArray()
            for (index in 0 until 9) {
                val view = offsets[index]?.let { (x, y) -> texture.submat(y, y + 320, x, x + 320).clone() }
                    ?: Mat(320, 320, CvType.CV_8UC3, Scalar.all(128.0))
                val yuv = Mat()
                try {
                    Imgproc.cvtColor(view, yuv, Imgproc.COLOR_BGR2YUV_I420)
                    val bytes = ByteArray((yuv.total() * yuv.elemSize()).toInt())
                    yuv.get(0, 0, bytes)
                    val payload = File(capture, "frame-$index.i420").apply { writeBytes(bytes) }
                    records.put(JSONObject().put("frame_index", index).put("width", 320).put("height", 320)
                        .put("files", JSONArray().put(record(payload, "i420"))))
                } finally {
                    view.release()
                    yuv.release()
                }
            }
            val manifest = File(capture, "capture.json").apply {
                writeText(JSONObject().put("capture_id", captureId).put("status", "accepted").put("mode", "yuv-420-888")
                    .put("frames", records).toString())
            }

            val result = processor.process(manifest)

            assertTrue("Glare removal fell back to one photo", result.usedFusion)
            val report = JSONObject(File(product, "processing-report.json").readText())
            val attempts = report.getJSONArray("registration").let { array -> (0 until array.length()).map(array::getJSONObject) }
            val attempted = attempts.map { it.optInt("frame", -1) }
            assertEquals("A view was tried twice", attempted.distinct(), attempted)
            val registered = attempts.filter { !it.has("error") }.map { it.getInt("frame") }
            assertEquals(5, registered.size)
            assertTrue(registered.all { it in offsets })
            assertTrue(attempts.filter { it.optInt("frame", -1) in listOf(2, 6, 8) }.all { it.has("error") })
            assertTrue(attempts.filter { it.optBoolean("substitute") }.all { it.optInt("frame", -1) in listOf(1, 3, 5, 7) })
        } finally {
            texture.release()
            capture.deleteRecursively()
            product.deleteRecursively()
        }
    }

    fun testGuidedScanKeepsTheWholePrintWhenTheSideViewsClipItsEdges() {
        val context = instrumentation.targetContext
        val captureId = "guided-test-${UUID.randomUUID()}"
        val capture = File(context.cacheDir, captureId).apply { mkdirs() }
        val processor = ScanProcessor(context)
        val product = File(processor.scanRoot(), captureId)
        val records = JSONArray()
        val image = Mat(400, 600, CvType.CV_8UC3)
        val yuv = Mat()
        try {
            // The whole print is framed only in the first view. All views
            // have the same detail in the nine central sharpness patches.
            for ((index, dx) in listOf(0, -60, 60).withIndex()) {
                image.setTo(Scalar.all(75.0))
                Imgproc.rectangle(image, Point(40.0 + dx, 30.0), Point(560.0 + dx, 370.0), Scalar.all(215.0), -1)
                Imgproc.cvtColor(image, yuv, Imgproc.COLOR_BGR2YUV_I420)
                val bytes = ByteArray(yuv.total().toInt())
                yuv.get(0, 0, bytes)
                val payload = File(capture, "frame-$index.i420").apply { writeBytes(bytes) }
                records.put(JSONObject().put("frame_index", index).put("width", 600).put("height", 400)
                    .put("files", JSONArray().put(record(payload, "i420"))))
            }
            val manifest = File(capture, "capture.json").apply {
                writeText(JSONObject().put("capture_id", captureId).put("status", "accepted").put("mode", "yuv-420-888")
                    .put("extensions", JSONObject().put("sweep_outcome", JSONObject().put("guided_stops", true)))
                    .put("frames", records).toString())
            }
            val scan = ScanManifestStore.read(processor.process(manifest).manifest)
            assertTrue("The reference should show all four edges", scan.getBoolean("auto_crop_detected"))
            val corners = scan.getJSONObject("selected_quad").getJSONArray("normalized_points")
            assertEquals(40.0 / 599, corners.getJSONArray(0).getDouble(0), 0.01)
        } finally {
            yuv.release()
            image.release()
            product.deleteRecursively()
            capture.deleteRecursively()
        }
    }

    fun testSweepOutcomeBecomesCaptureAdviceInTheScan() {
        // Movement between shots is expected. A single view has no measured blur rejection.
        assertEquals(
            listOf("finish_sweep"),
            adviceFor(JSONObject().put("ended_early", true).put("motion_frames", 40).put("motion_frames_too_fast", 12)),
        )
        assertEquals(emptyList<String>(), adviceFor(null))
    }

    /** Processes a one-frame capture whose manifest records [sweepOutcome], and returns the scan's advice. */
    private fun adviceFor(sweepOutcome: JSONObject?): List<String> {
        val context = instrumentation.targetContext
        val captureId = "capture-test-${UUID.randomUUID()}"
        val capture = File(context.cacheDir, captureId).apply { mkdirs() }
        val processor = ScanProcessor(context)
        val product = File(processor.scanRoot(), captureId)
        val source = Mat(64, 96, CvType.CV_8UC3, Scalar(40.0, 100.0, 170.0))
        val yuv = Mat()
        try {
            Imgproc.cvtColor(source, yuv, Imgproc.COLOR_BGR2YUV_I420)
            val bytes = ByteArray((yuv.total() * yuv.elemSize()).toInt())
            yuv.get(0, 0, bytes)
            val payload = File(capture, "frame.i420").apply { writeBytes(bytes) }
            val manifest = File(capture, "capture.json").apply {
                writeText(JSONObject().put("capture_id", captureId).put("status", "accepted").put("mode", "yuv-420-888")
                    .put("extensions", JSONObject().put("sweep_outcome", sweepOutcome ?: JSONObject.NULL))
                    .put("frames", JSONArray().put(JSONObject().put("frame_index", 0).put("width", 96).put("height", 64)
                        .put("files", JSONArray().put(record(payload, "i420"))))).toString())
            }
            val result = processor.process(manifest)
            assertFalse(result.usedFusion)
            val scan = ScanManifestStore.read(result.manifest).getJSONArray("capture_advice")
            val report = JSONObject(File(product, "processing-report.json").readText()).getJSONArray("capture_advice")
            assertEquals(scan.toString(), report.toString())
            return (0 until scan.length()).map(scan::getString)
        } finally {
            source.release()
            yuv.release()
            capture.deleteRecursively()
            product.deleteRecursively()
        }
    }

    private fun assertSingleFramePipeline(captureQuarterTurns: Int?) {
        val context = instrumentation.targetContext
        val captureId = "capture-test-${UUID.randomUUID()}"
        val capture = File(context.cacheDir, captureId).apply { mkdirs() }
        val processor = ScanProcessor(context)
        val product = File(processor.scanRoot(), captureId)
        val source = Mat(64, 96, CvType.CV_8UC3, Scalar(40.0, 100.0, 170.0))
        val yuv = Mat()
        try {
            source.put(0, 0, byteArrayOf(80, 120, 160.toByte()))
            Imgproc.cvtColor(source, yuv, Imgproc.COLOR_BGR2YUV_I420)
            val bytes = ByteArray((yuv.total() * yuv.elemSize()).toInt())
            yuv.get(0, 0, bytes)
            val payload = File(capture, "frame.i420").apply { writeBytes(bytes) }
            val metadata = File(capture, "frame.json").apply {
                writeText(JSONObject().put("lens_focal_length_mm", 4.0)
                    .put("sensor_exposure_time_ns", 8_000_000).put("sensor_sensitivity_iso", 100).toString())
            }
            val characteristics = File(capture, "camera.json").apply {
                writeText(JSONObject().put("camera_id", "0")
                    .put("sensor_active_array", JSONObject().put("left", 0).put("top", 0).put("right", 4000).put("bottom", 3000))
                    .put("sensor_pixel_array", JSONObject().put("width", 4000).put("height", 3000))
                    .put("sensor_physical_size_mm", JSONObject().put("width", 6).put("height", 4.5)).toString())
            }
            val manifest = File(capture, "capture.json").apply {
                writeText(JSONObject().put("capture_id", captureId).put("status", "accepted").put("mode", "yuv-420-888")
                    .put("camera", JSONObject().put("characteristics_file", record(characteristics, "camera-characteristics"))
                        .put("capture_output_rotation_quarter_turns", captureQuarterTurns))
                    .put("frames", JSONArray().put(JSONObject().put("frame_index", 0).put("width", 96).put("height", 64)
                        .put("files", JSONArray().put(record(payload, "i420")).put(record(metadata, "capture-metadata"))))).toString())
            }
            val acquisitionHash = hash(manifest)
            val result = processor.process(manifest)
            assertFalse(result.usedFusion)
            val scan = ScanManifestStore.read(result.manifest)
            assertEquals("review", scan.getString("state"))
            assertFalse(scan.getBoolean("auto_crop_detected"))
            val camera = CameraIntrinsics.fromJson(scan.optJSONObject("working_intrinsics"))
            assertNotNull(camera)
            assertEquals(64.0, camera!!.focalX, 1e-6)
            val initialWidth = if (captureQuarterTurns == 1) 64 else 96
            val initialHeight = if (captureQuarterTurns == 1) 96 else 64
            val master = Imgcodecs.imread(result.preview.absolutePath)
            try {
                assertEquals(initialWidth, master.cols())
                assertEquals(initialHeight, master.rows())
            } finally { master.release() }
            if (captureQuarterTurns != null) {
                assertEquals(captureQuarterTurns, scan.getInt("output_rotation_quarter_turns"))
                val working = Imgcodecs.imread(File(product, scan.getString("working_image_path")).absolutePath)
                val expected = Mat()
                val tiff = Imgcodecs.imread(File(result.preview.parentFile, "acquisition-master.tif").absolutePath, Imgcodecs.IMREAD_UNCHANGED)
                val actual = Mat()
                try {
                    assertEquals(96, working.cols())
                    assertEquals(64, working.rows())
                    Core.rotate(working, expected, Core.ROTATE_90_CLOCKWISE)
                    tiff.convertTo(actual, CvType.CV_8UC3, 1.0 / 257.0)
                    assertEquals(0.0, Core.norm(expected, actual, Core.NORM_INF))
                    val derivatives = scan.getJSONArray("derivatives")
                    for (index in 0 until derivatives.length()) {
                        val derivative = derivatives.getJSONObject(index)
                        assertEquals(captureQuarterTurns, derivative.getInt("output_rotation_quarter_turns"))
                        val image = Imgcodecs.imread(File(product, derivative.getString("path")).absolutePath, Imgcodecs.IMREAD_UNCHANGED)
                        try {
                            assertEquals(initialWidth, image.cols())
                            assertEquals(initialHeight, image.rows())
                        } finally { image.release() }
                    }
                } finally {
                    working.release()
                    expected.release()
                    tiff.release()
                    actual.release()
                }
            }
            val corrected = DerivativeStore.createManualRectification(result.manifest, listOf(
                Point(0.0, 0.0), Point(1.0, 0.0), Point(1.0, 1.0), Point(0.0, 1.0),
            ))
            val reviewed = Imgcodecs.imread(corrected.file.absolutePath)
            try {
                assertEquals(initialWidth, reviewed.cols())
                assertEquals(initialHeight, reviewed.rows())
            } finally { reviewed.release() }
            assertEquals(acquisitionHash, hash(manifest))
            assertTrue(payload.isFile)
            assertEquals(corrected.file.name, File(ScanManifestStore.read(result.manifest).getString("preview_path")).name)
            ArchivalMetadataStore.record(result.manifest, 150.0, 100.0, ScaleAuthority.CONFIRMED_DIMENSIONS, null)
            val rotated = DerivativeStore.createRotation(result.manifest)
            val turned = Imgcodecs.imread(rotated.file.absolutePath)
            try {
                assertEquals(initialHeight, turned.cols())
                assertEquals(initialWidth, turned.rows())
            } finally { turned.release() }
            val afterTurn = DerivativeStore.createManualRectification(result.manifest, listOf(
                Point(0.0, 0.0), Point(1.0, 0.0), Point(1.0, 1.0), Point(0.0, 1.0),
            ))
            val croppedAfterTurn = Imgcodecs.imread(afterTurn.file.absolutePath)
            try {
                assertEquals(initialHeight, croppedAfterTurn.cols())
                assertEquals(initialWidth, croppedAfterTurn.rows())
            } finally { croppedAfterTurn.release() }
            val scale = ScanManifestStore.read(result.manifest).getJSONObject("archival_scale")
            assertEquals(100.0, scale.getDouble("physical_width_mm"))
            assertEquals(150.0, scale.getDouble("physical_height_mm"))
            assertEquals(initialHeight, scale.getInt("pixel_width"))
            assertEquals(initialWidth, scale.getInt("pixel_height"))
            val snapshot = hash(result.manifest)
            if (captureQuarterTurns == null) {
                DerivativeStore.accept(result.manifest)
            } else {
                DerivativeStore.accept(result.manifest, "content://oriented-master", "derivatives/acquisition-master.jpg")
                val accepted = ScanManifestStore.read(result.manifest)
                assertEquals(captureQuarterTurns, accepted.getInt("output_rotation_quarter_turns"))
                assertEquals(150.0, accepted.getJSONObject("archival_scale").getDouble("physical_width_mm"))
                assertEquals(100.0, accepted.getJSONObject("archival_scale").getDouble("physical_height_mm"))
                assertEquals(hash(result.manifest), hash(processor.process(manifest).manifest))
            }
            val acceptedHash = hash(result.manifest)
            assertFalse(snapshot == acceptedHash)
            try {
                DerivativeStore.createRotation(result.manifest)
                fail("Accepted scans must reject edits")
            } catch (_: IllegalArgumentException) {
                assertEquals(acceptedHash, hash(result.manifest))
            }
        } finally {
            source.release()
            yuv.release()
            capture.deleteRecursively()
            product.deleteRecursively()
        }
    }

    private fun record(file: File, role: String): JSONObject = JSONObject()
        .put("path", file.name).put("role", role).put("bytes", file.length()).put("sha256", hash(file))

    private fun hash(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
