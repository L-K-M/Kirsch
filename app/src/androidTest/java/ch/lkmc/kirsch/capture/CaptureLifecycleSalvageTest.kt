package ch.lkmc.kirsch.capture

import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.test.InstrumentationTestCase
import android.view.TextureView
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exercises camera-resource shutdown without opening a camera. Camera
 * characteristics are metadata only; frame counts are synthetic.
 */
@Suppress("DEPRECATION")
class CaptureLifecycleSalvageTest : InstrumentationTestCase() {
    private lateinit var controller: Camera2BurstController
    private val outputDirectories = mutableListOf<File>()

    override fun setUp() {
        super.setUp()
        val context = instrumentation.targetContext
        controller = Camera2BurstController(context, TextureView(context), object : Camera2BurstController.Listener {
            override fun onStatus(message: String) = Unit
            override fun onBusyChanged(busy: Boolean) = Unit
            override fun onCaptureFinished(manifestPath: String) = Unit
        })
    }

    override fun tearDown() {
        controller.shutdown()
        cameraThread().join(5000)
        imageThread().join(5000)
        outputDirectories.forEach(File::deleteRecursively)
        super.tearDown()
    }

    fun testFixedBurstShutdownPreservesFullyDeliveredWrites() {
        val writer = createWriter(requestedFrames = 5, profile = CaptureProfile.QUALITY_YUV)
        installWriter(writer, CaptureProfile.QUALITY_YUV, sweepTarget = -1, deliveredFrames = 5)

        closeResources()

        val manifest = JSONObject(File(writer.outputDirectory(), "capture.json").readText())
        assertEquals("accepted", manifest.getString("status"))
        assertEquals(emptyList<String>(), strings(manifest.getJSONArray("errors")))
        assertTrue(
            strings(manifest.getJSONObject("extensions").getJSONArray("warnings"))
                .any { it == "Camera lifecycle ended after all acquired frames reached the write path" },
        )
    }

    fun testFixedBurstShutdownFailsWhenAFrameNeverReachedWrites() {
        val writer = createWriter(requestedFrames = 5, profile = CaptureProfile.QUALITY_YUV)
        installWriter(writer, CaptureProfile.QUALITY_YUV, sweepTarget = -1, deliveredFrames = 4)

        closeResources()

        val manifest = JSONObject(File(writer.outputDirectory(), "capture.json").readText())
        assertEquals("failed", manifest.getString("status"))
        assertTrue(
            strings(manifest.getJSONArray("errors"))
                .any { it == "Camera lifecycle ended before burst completion" },
        )
    }

    fun testSweepShutdownPreservesWritesAfterFinalCountIsFixed() {
        val writer = createWriter(requestedFrames = 5, profile = CaptureProfile.SWEEP)
        writer.setRequestedFrameCount(4)
        installWriter(writer, CaptureProfile.SWEEP, sweepTarget = 4, deliveredFrames = 4)

        closeResources()

        val manifest = JSONObject(File(writer.outputDirectory(), "capture.json").readText())
        assertEquals("accepted", manifest.getString("status"))
        assertEquals(emptyList<String>(), strings(manifest.getJSONArray("errors")))
        assertTrue(
            strings(manifest.getJSONObject("extensions").getJSONArray("warnings"))
                .any { it == "Camera lifecycle ended after all acquired frames reached the write path" },
        )
    }

    fun testSweepShutdownFailsBeforeFinalCountIsFixed() {
        val writer = createWriter(requestedFrames = 5, profile = CaptureProfile.SWEEP)
        installWriter(writer, CaptureProfile.SWEEP, sweepTarget = -1, deliveredFrames = 5)

        closeResources()

        val manifest = JSONObject(File(writer.outputDirectory(), "capture.json").readText())
        assertEquals("failed", manifest.getString("status"))
        assertTrue(
            strings(manifest.getJSONArray("errors"))
                .any { it == "Camera lifecycle ended before burst completion" },
        )
    }

    private fun createWriter(requestedFrames: Int, profile: CaptureProfile): CapturePackageWriter {
        val context = instrumentation.targetContext
        val manager = context.getSystemService(CameraManager::class.java)
        val cameraId = manager.cameraIdList.first()
        val writer = CapturePackageWriter(
            context,
            "lifecycle-test-${UUID.randomUUID()}",
            "fixture-print",
            CaptureMode.YUV,
            requestedFrames,
            manager.getCameraCharacteristics(cameraId),
            JSONObject(),
            profile,
        )
        outputDirectories += writer.outputDirectory()
        return writer
    }

    private fun installWriter(
        writer: CapturePackageWriter,
        profile: CaptureProfile,
        sweepTarget: Int,
        deliveredFrames: Int,
    ) {
        field("activeWriter").set(controller, writer)
        field("requestedProfile").set(controller, profile)
        field("sweepTargetCount").setInt(controller, sweepTarget)
        val delivered = CapturePackageWriter::class.java.getDeclaredField("deliveredFrameCount")
            .apply { isAccessible = true }
            .get(writer) as AtomicInteger
        delivered.set(deliveredFrames)
        markFramesPersisted(writer, deliveredFrames)
    }

    /**
     * Lifecycle acceptance depends on writer counts, not image bytes. These
     * skeletal records stand in for writes that real camera frames would have
     * completed before the lifecycle interruption.
     */
    @Suppress("UNCHECKED_CAST")
    private fun markFramesPersisted(writer: CapturePackageWriter, count: Int) {
        val records = CapturePackageWriter::class.java.getDeclaredField("frameRecords")
            .apply { isAccessible = true }
            .get(writer) as MutableMap<Int, JSONObject>
        repeat(count) { index ->
            records[index] = JSONObject()
                .put("frame_index", index)
                .put("files", JSONArray())
        }
    }

    private fun closeResources() {
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        cameraHandler().post {
            try {
                Camera2BurstController::class.java
                    .getDeclaredMethod("closeCameraResources", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                    .invoke(controller, true)
            } catch (error: Throwable) {
                failure = error
            } finally {
                done.countDown()
            }
        }
        check(done.await(5, TimeUnit.SECONDS))
        failure?.let { throw it }
    }

    private fun field(name: String) = Camera2BurstController::class.java.getDeclaredField(name)
        .apply { isAccessible = true }

    private fun cameraHandler(): Handler = field("cameraHandler").get(controller) as Handler

    private fun cameraThread(): HandlerThread = field("cameraThread").get(controller) as HandlerThread

    private fun imageThread(): HandlerThread = field("imageThread").get(controller) as HandlerThread

    private fun strings(array: JSONArray): List<String> = (0 until array.length()).map(array::getString)
}
