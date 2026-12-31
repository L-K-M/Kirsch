package ch.lkmc.kirsch.capture

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.media.Image
import android.os.PowerManager
import android.os.SystemClock
import android.util.Size
import java.io.File
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

class CapturePackageWriter(
    context: Context,
    val captureId: String,
    private val printId: String,
    private val mode: CaptureMode,
    requestedFrameCount: Int,
    private val characteristics: CameraCharacteristics,
    cameraJson: JSONObject,
    private val captureProfile: CaptureProfile,
) {
    private val created = Instant.now()
    private val createdElapsedMs = SystemClock.elapsedRealtime()
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val initialThermalStatus = powerManager?.currentThermalStatus
    private val root = File(
        context.getExternalFilesDir("captures") ?: File(context.filesDir, "captures"),
        captureId,
    )
    private val framesDirectory = File(root, "frames")
    private val frameRecords = Collections.synchronizedMap(mutableMapOf<Int, JSONObject>())
    private val errors = Collections.synchronizedList(mutableListOf<String>())
    private val warnings = Collections.synchronizedList(mutableListOf<String>())
    private val deliveredFrameCount = AtomicInteger()
    private val cameraRecord: JSONObject

    /**
     * Sweep captures decide their final frame count while running; the value
     * recorded in the manifest is fixed at the moment the sweep stops, before
     * finish() evaluates acceptance.
     */
    @Volatile
    var requestedFrameCount: Int = requestedFrameCount
        private set

    fun setRequestedFrameCount(count: Int) {
        require(count >= 1)
        requestedFrameCount = count
    }

    fun persistedFrameCount(): Int = frameRecords.size

    /** Frames already handed to the write path, including writes still in flight. */
    fun deliveredFrameCount(): Int = deliveredFrameCount.get()

    init {
        check(framesDirectory.mkdirs() || framesDirectory.isDirectory) {
            "Unable to create capture directory: $framesDirectory"
        }
        val characteristicsFile = File(root, "camera-characteristics.json")
        val characteristics = CaptureFiles.writeJsonAtomically(characteristicsFile, cameraJson)
        cameraRecord = JSONObject(cameraJson.toString())
            .put(
                "characteristics_file",
                fileRecord(
                    characteristics.file,
                    "camera-characteristics",
                    "application/json",
                    characteristics.sha256,
                    characteristics.bytes,
                ),
            )
    }

    fun outputDirectory(): File = root

    fun addError(message: String) {
        errors += message
    }

    @Volatile
    private var sweepOutcome: JSONObject? = null

    /** Records how the sweep moved and ended, for processing and review advice. */
    fun setSweepOutcome(outcome: JSONObject) {
        sweepOutcome = outcome
    }

    fun addWarning(message: String) {
        warnings += message
    }

    fun recordDeliveredFrame() {
        deliveredFrameCount.incrementAndGet()
    }

    fun writeFrame(image: Image, tagged: TaggedCaptureResult): Int {
        val tag = tagged.tag
        val stem = "frame-%02d".format(tag.frameIndex)
        val receivedElapsedNs = SystemClock.elapsedRealtimeNanos()
        var packed: Yuv420Packer.Packed? = null
        val imageWritten: CaptureFiles.Written
        val imageRole: String
        val mediaType: String
        val width: Int
        val height: Int
        val format: String
        if (mode == CaptureMode.RAW) {
            require(image.format == android.graphics.ImageFormat.RAW_SENSOR)
            val imageFile = File(framesDirectory, "$stem.dng")
            imageWritten = CaptureFiles.writeAtomically(imageFile) { output ->
                val creator = DngCreator(characteristics, tagged.result)
                try {
                    creator.writeImage(output, image)
                } finally {
                    creator.close()
                }
            }
            imageRole = "dng"
            mediaType = "image/x-adobe-dng"
            width = image.width
            height = image.height
            format = "RAW_SENSOR"
        } else {
            require(image.format == android.graphics.ImageFormat.YUV_420_888)
            packed = Yuv420Packer.pack(image)
            val imageFile = File(framesDirectory, "$stem.i420")
            imageWritten = CaptureFiles.writeBytesAtomically(imageFile, packed.bytes)
            imageRole = "i420"
            mediaType = "application/octet-stream"
            width = packed.width
            height = packed.height
            format = "I420"
        }
        val metadata = CaptureMetadata.resultJson(
            tagged.result,
            tag,
            image.timestamp,
            receivedElapsedNs,
            packed?.sourcePlanes,
            packed?.crop ?: image.cropRect,
        )
        val metadataWritten = CaptureFiles.writeJsonAtomically(File(framesDirectory, "$stem.json"), metadata)
        val record = JSONObject()
            .put("frame_index", tag.frameIndex)
            .put("sensor_timestamp_ns", tagged.result.get(android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP))
            .put("width", width)
            .put("height", height)
            .put("format", format)
            .put(
                "files",
                JSONArray(
                    listOf(
                        fileRecord(
                            imageWritten.file,
                            imageRole,
                            mediaType,
                            imageWritten.sha256,
                            imageWritten.bytes,
                        ),
                        fileRecord(
                            metadataWritten.file,
                            "capture-metadata",
                            "application/json",
                            metadataWritten.sha256,
                            metadataWritten.bytes,
                        ),
                    ),
                ),
            )
            .put(
                "extensions",
                JSONObject()
                    .put("image_timestamp_ns", image.timestamp)
                    .put("capture_result_frame_number", tagged.result.frameNumber)
                    .put("sweep_position", tag.sweepPosition?.let(CaptureMetadata::sweepPositionJson)),
            )
        frameRecords[tag.frameIndex] = record
        return frameRecords.size
    }

    @Synchronized
    fun finish(success: Boolean): File {
        val sortedFrames = synchronized(frameRecords) {
            frameRecords.toSortedMap().values.toList()
        }
        val errorSnapshot = synchronized(errors) { errors.toList() }
        val warningSnapshot = synchronized(warnings) { warnings.toList() }
        val receivedCount = deliveredFrameCount.get()
        val accepted = success &&
            receivedCount == requestedFrameCount &&
            sortedFrames.size == requestedFrameCount &&
            errorSnapshot.isEmpty()
        val manifest = JSONObject()
            .put("schema_version", "0.1.0")
            .put("capture_id", captureId)
            .put("print_id", printId)
            .put("created_utc", created.toString())
            .put("completed_utc", Instant.now().toString())
            .put("status", if (accepted) "accepted" else "failed")
            .put("mode", mode.manifestValue)
            .put("requested_frame_count", requestedFrameCount)
            .put("received_frame_count", receivedCount)
            .put("persisted_frame_count", sortedFrames.size)
            .put("camera", cameraRecord)
            .put("device", CaptureMetadata.deviceJson())
            .put("frames", JSONArray(sortedFrames))
            .put("errors", JSONArray(errorSnapshot))
            .put(
                "extensions",
                JSONObject()
                    .put("warnings", JSONArray(warningSnapshot))
                    .put("sweep_outcome", sweepOutcome ?: JSONObject.NULL)
                    .put("capture_profile", captureProfile.manifestValue)
                    .put("requested_frame_interval_ns", captureProfile.frameIntervalNs)
                    .put("capture_elapsed_ms", SystemClock.elapsedRealtime() - createdElapsedMs)
                    .put("java_heap_used_bytes", usedHeapBytes())
                    .put("thermal_status_start", initialThermalStatus)
                    .put("thermal_status_end", powerManager?.currentThermalStatus),
            )
        val output = File(root, "capture.json")
        CaptureFiles.writeJsonAtomically(output, manifest)
        return output
    }

    private fun fileRecord(
        file: File,
        role: String,
        mediaType: String,
        sha256: String,
        bytes: Long,
    ): JSONObject =
        JSONObject()
            .put("path", file.relativeTo(root).invariantSeparatorsPath)
            .put("role", role)
            .put("media_type", mediaType)
            .put("bytes", bytes)
            .put("sha256", sha256)

    private fun usedHeapBytes(): Long {
        val runtime = Runtime.getRuntime()
        return runtime.totalMemory() - runtime.freeMemory()
    }
}
