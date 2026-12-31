package ch.lkmc.kirsch.imaging

import ch.lkmc.kirsch.geometry.CameraIntrinsics
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

object CaptureFrameLoader {
    data class LoadedFrame(
        val index: Int,
        val bgr: Mat,
        val exposureProduct: Double?,
        val sourceBitDepth: Int,
        val intrinsics: CameraIntrinsics? = null,
    )

    /** Views loaded up front. Each is a full-resolution native image, so this bounds memory. */
    private const val MAXIMUM_LOADED_VIEWS = 5

    /** Rows copied per read while decoding I420, about 256 KB at 4000 px wide. */
    private const val I420_CHUNK_ROWS = 64

    internal fun expectedI420Bytes(width: Int, height: Int): Long {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        val pixels = width.toLong() * height
        require(pixels <= Int.MAX_VALUE / 3) { "I420 image dimensions exceed decoder limits" }
        return pixels * 3 / 2
    }

    /**
     * A verified acquisition whose frames are decoded on demand, so processing
     * can try further views without holding every frame in native memory.
     */
    class CapturePackage internal constructor(
        val manifest: JSONObject,
        private val directory: File,
        private val records: JSONArray,
        private val frameIndices: List<Int>,
        private val characteristics: JSONObject?,
        private val observations: List<CaptureFrameSelection.Observation>,
    ) {
        val frameCount: Int get() = records.length()

        /** The sweep's sharpest and most directionally distinct views, in capture order. */
        val selectedPositions: List<Int> =
            CaptureFrameSelection.positions(frameCount, maximum = MAXIMUM_LOADED_VIEWS, observations)

        private val positionsByFrameIndex: Map<Int, Int> =
            frameIndices.withIndex().associate { (position, frameIndex) -> frameIndex to position }

        /** Loads [selectedPositions]; releases what it loaded if any frame fails. */
        fun loadSelected(): List<LoadedFrame> {
            val frames = mutableListOf<LoadedFrame>()
            try {
                selectedPositions.forEach { frames += loadFrame(it) }
                require(frames.isNotEmpty()) { "Capture package has no frames" }
                return frames
            } catch (error: Throwable) {
                frames.forEach { it.bgr.release() }
                throw error
            }
        }

        /**
         * Supplies the views not yet loaded, one at a time, in the order
         * [CaptureFrameSelection.nextSubstitute] prefers given the views that
         * already registered. Each view is offered once; one that fails to load
         * is reported as [BurstRegistration.UnreadableViewException].
         */
        fun substitutes(): BurstRegistration.ViewSource {
            val tried = selectedPositions.toMutableSet()
            return BurstRegistration.ViewSource { accepted ->
                val acceptedPositions = accepted.mapNotNull { positionsByFrameIndex[it] }
                val position = CaptureFrameSelection.nextSubstitute(frameCount, tried, acceptedPositions, observations)
                    ?: return@ViewSource null
                tried += position
                try {
                    loadFrame(position)
                } catch (error: Exception) {
                    throw BurstRegistration.UnreadableViewException(frameIndices[position], error)
                }
            }
        }

        private fun loadFrame(position: Int): LoadedFrame {
            require(position in 0 until frameCount) { "Frame position $position is outside the capture" }
            val record = records.getJSONObject(position)
            val frameIndex = frameIndices[position]
            val files = record.getJSONArray("files")
            var payload: File? = null
            var payloadRecord: JSONObject? = null
            var role: String? = null
            var metadata: File? = null
            for (index in 0 until files.length()) {
                val file = files.getJSONObject(index)
                val resolved = resolveAsset(directory, file.getString("path"))
                val fileRole = file.getString("role")
                when (fileRole) {
                    "i420", "dng", "raw-sensor" -> {
                        // The last payload record is the one decoded; verify any
                        // earlier ones so every listed asset is still checked.
                        payloadRecord?.let { verifyFile(requireNotNull(payload), it) }
                        payload = resolved
                        payloadRecord = file
                        role = fileRole
                    }
                    "capture-metadata" -> {
                        verifyFile(resolved, file)
                        metadata = resolved
                    }
                    else -> verifyFile(resolved, file)
                }
            }
            val meta = metadata?.let { JSONObject(it.readText()) }
            val source = requireNotNull(payload) { "Frame $frameIndex has no payload" }
            val sourceRecord = requireNotNull(payloadRecord)
            val image = if (role == "i420") {
                loadI420(source, sourceRecord, record.getInt("width"), record.getInt("height"))
            } else {
                verifyFile(source, sourceRecord)
                Mat()
            }
            require(!image.empty()) { "Unable to decode ${source.name}; the acquisition is retained" }
            val bgr = toEightBitBgr(image)
            if (bgr !== image) image.release()
            try {
                val exposure = meta?.optionalPositiveLong("sensor_exposure_time_ns")
                val sensitivity = meta?.optionalPositiveLong("sensor_sensitivity_iso")
                return LoadedFrame(
                    index = frameIndex,
                    bgr = bgr,
                    exposureProduct = if (exposure != null && sensitivity != null) {
                        exposure.toDouble() * sensitivity.toDouble()
                    } else {
                        null
                    },
                    sourceBitDepth = 8,
                    intrinsics = if (characteristics != null && meta != null) {
                        CameraIntrinsics.fromCapture(characteristics, meta, bgr.cols(), bgr.rows())
                    } else null,
                )
            } catch (error: Throwable) {
                bgr.release()
                throw error
            }
        }
    }

    fun open(captureDirectory: File): CapturePackage {
        val manifest = JSONObject(File(captureDirectory, "capture.json").readText())
        require(manifest.getString("status") == "accepted") { "Capture package is not accepted" }
        require(manifest.getString("mode") == "yuv-420-888") {
            "RAW acquisition retained without derivative: validated DNG demosaic/color processing is not available; capture a YUV quality sweep for processing"
        }
        val allFrameRecords = manifest.getJSONArray("frames")
        // Registration and substitution identify views by frame index.
        val frameIndices = (0 until allFrameRecords.length()).map { allFrameRecords.getJSONObject(it).getInt("frame_index") }
        require(frameIndices.toSet().size == frameIndices.size) { "Capture frame indices must be unique" }
        val characteristics = manifest.optJSONObject("camera")?.optJSONObject("characteristics_file")?.let { record ->
            val file = resolveAsset(captureDirectory, record.getString("path"))
            verifyFile(file, record)
            JSONObject(file.readText())
        }
        val observations = (0 until allFrameRecords.length()).map { position ->
            val record = allFrameRecords.getJSONObject(position)
            val observation = record.optJSONObject("extensions")?.optJSONObject("sweep_position")
            CaptureFrameSelection.Observation(
                observation?.optDouble("x", Double.NaN) ?: Double.NaN,
                observation?.optDouble("y", Double.NaN) ?: Double.NaN,
                observation?.optDouble("sharpness", Double.NaN) ?: Double.NaN,
            )
        }
        return CapturePackage(manifest, captureDirectory, allFrameRecords, frameIndices, characteristics, observations)
    }

    fun load(captureDirectory: File): Pair<JSONObject, List<LoadedFrame>> =
        open(captureDirectory).let { capture -> capture.manifest to capture.loadSelected() }

    /**
     * Reads [file] once: validates its byte count against the declared dimensions
     * before allocating, fills the native I420 Mat in row bands while hashing,
     * and decodes only after the recorded SHA-256 matches. The previous version
     * read the whole payload through SHA-256, then copied it again into a heap
     * ByteArray before checking its size.
     */
    private fun loadI420(file: File, record: JSONObject, width: Int, height: Int): Mat {
        require(file.isFile) { "Missing acquisition asset: ${record.getString("path")}" }
        val expectedBytes = expectedI420Bytes(width, height)
        require(file.length() == record.getLong("bytes")) {
            "Acquisition asset size mismatch: ${record.getString("path")}"
        }
        require(file.length() == expectedBytes) { "Invalid I420 byte count for ${file.name}" }
        val rows = height * 3 / 2
        val yuv = Mat(rows, width, CvType.CV_8UC1)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            file.inputStream().use { input ->
                var row = 0
                while (row < rows) {
                    val chunkRows = minOf(I420_CHUNK_ROWS, rows - row)
                    val chunk = ByteArray(chunkRows * width)
                    var offset = 0
                    while (offset < chunk.size) {
                        val count = input.read(chunk, offset, chunk.size - offset)
                        require(count >= 0) { "Invalid I420 byte count for ${file.name}" }
                        offset += count
                    }
                    digest.update(chunk)
                    yuv.put(row, 0, chunk)
                    row += chunkRows
                }
                require(input.read() < 0) { "Invalid I420 byte count for ${file.name}" }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            require(hash == record.getString("sha256")) {
                "Acquisition asset hash mismatch: ${record.getString("path")}"
            }
            val bgr = Mat()
            try {
                Imgproc.cvtColor(yuv, bgr, Imgproc.COLOR_YUV2BGR_I420)
                return bgr
            } catch (error: Throwable) {
                bgr.release()
                throw error
            }
        } finally {
            yuv.release()
        }
    }

    private fun toEightBitBgr(source: Mat): Mat {
        var image = source
        if (source.depth() != CvType.CV_8U) {
            image = Mat()
            source.convertTo(image, CvType.CV_8U, 1.0 / 256.0)
        }
        if (image.channels() == 3) return image
        val bgr = Mat()
        Imgproc.cvtColor(image, bgr, Imgproc.COLOR_GRAY2BGR)
        if (image !== source) image.release()
        return bgr
    }

    private fun JSONObject.optionalPositiveLong(name: String): Long? =
        if (!has(name) || isNull(name)) null else optLong(name).takeIf { it > 0 }

    private fun resolveAsset(directory: File, path: String): File {
        require(path.isNotBlank() && !File(path).isAbsolute && !path.contains('\\') &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid acquisition asset path" }
        val file = File(directory, path)
        require(file.canonicalFile.toPath().startsWith(directory.canonicalFile.toPath())) {
            "Acquisition asset escapes its package"
        }
        return file
    }

    private fun verifyFile(file: File, record: JSONObject) {
        require(file.isFile) { "Missing acquisition asset: ${record.getString("path")}" }
        require(file.length() == record.getLong("bytes")) { "Acquisition asset size mismatch: ${record.getString("path")}" }
        require(sha256(file) == record.getString("sha256")) { "Acquisition asset hash mismatch: ${record.getString("path")}" }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
