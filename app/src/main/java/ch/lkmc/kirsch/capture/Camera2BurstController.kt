package ch.lkmc.kirsch.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import ch.lkmc.kirsch.R
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

class Camera2BurstController(
    private val context: Context,
    private val textureView: TextureView,
    private val listener: Listener,
) {
    interface Listener {
        fun onStatus(message: String)
        fun onBusyChanged(busy: Boolean)
        fun onCaptureFinished(manifestPath: String)

        /** Reported on any thread, in display coordinates. */
        fun onSweepProgress(keptFrames: Int, guidance: SweepPolicy.Guidance) {}

        /** Reports the active preview buffer size so the view can correct its aspect ratio. */
        fun onPreviewConfigured(width: Int, height: Int) {}

        /** The camera can no longer be used until it is started again. */
        fun onCameraUnavailable(message: String) {}

        /** A queued capture request could not start and will produce no manifest. */
        fun onCaptureRejected(captureId: String) {}
    }

    private class SweepSession(
        val generation: Long,
        val captureId: String,
        val analyzer: SweepFrameAnalyzer,
        val policy: SweepPolicy,
    ) {
        // Accessed only by the camera handler, just like the timestamp pairer.
        val keptPositions = mutableMapOf<Long, SweepFramePosition>()

        // Accessed only by the image handler, like the analyzer.
        val motion = SweepMotion()

        // Written by the camera callback from each result, read by the image handler.
        @Volatile
        var exposureNs: Long? = null

        @Volatile
        var stopped = false

        @Volatile
        var lastAnalysisMs = SystemClock.elapsedRealtime()
    }

    private data class CameraConfig(
        val cameraId: String,
        val characteristics: CameraCharacteristics,
        val mode: CaptureMode,
        val previewSize: Size,
        val captureSize: Size,
        val imageFormat: Int,
        val minFrameDurationNs: Long,
        /** Minimum frame duration of the preview output, which shares every sweep request. */
        val previewMinFrameDurationNs: Long,
        val maxFrameDurationNs: Long,
        val stallDurationNs: Long,
        val capabilities: Set<Int>,
    ) {
        val supportsManualSensor: Boolean =
            capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val supportsManualPostProcessing: Boolean =
            capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
        val supportsBurst: Boolean =
            capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
        val adjustableFocus: Boolean =
            (characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f
        private val afModes: Set<Int> = characteristics.get(
            CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
        )?.toSet().orEmpty()
        val autoFocusLockAvailable: Boolean =
            adjustableFocus && afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)
        val continuousFocusAvailable: Boolean =
            adjustableFocus && afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        val focusLockAvailable: Boolean = autoFocusLockAvailable || continuousFocusAvailable
        val focusLockMode: Int = when {
            autoFocusLockAvailable -> CaptureRequest.CONTROL_AF_MODE_AUTO
            continuousFocusAvailable -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            else -> CaptureRequest.CONTROL_AF_MODE_OFF
        }
        val aeLockAvailable: Boolean =
            characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        val awbLockAvailable: Boolean =
            characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
    }

    private data class LockPlan(
        val generation: Long,
        val printId: String,
        val captureId: String,
        val outputQuarterTurns: Int?,
        val convergenceDeadlineElapsedNs: Long,
        val warnings: MutableList<String> = mutableListOf(),
        var lockStarted: Boolean = false,
        var lockDeadlineElapsedNs: Long = 0,
    )

    private data class PreviewTag(
        val generation: Long,
        val locking: Boolean,
        val captureId: String? = null,
    )

    private companion object {
        const val LOCK_TIMEOUT_MS = 2_000L
        const val BURST_TIMEOUT_MS = 30_000L
        const val PREVIEW_RESTORE_TIMEOUT_MS = 1_000L
        const val MAX_YUV_PIXELS = 12_000_000L
        const val MAX_RAW_PIXELS = 16_000_000L
        // Sweep frames are analyzed and mostly closed immediately, so the
        // reader needs far fewer full-resolution buffers than a fixed burst.
        const val SWEEP_READER_IMAGES = 6
        const val SWEEP_FINALIZE_RECHECK_MS = 5_000L
        const val SWEEP_STALL_MS = 10_000L
    }

    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val cameraThread = HandlerThread("kirsch-camera").apply { start() }
    private val imageThread = HandlerThread("kirsch-images").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val imageHandler = Handler(imageThread.looper)
    private val cameraExecutor = Executor { command -> cameraHandler.post(command) }
    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(2)

    private var generation = 0L
    private var requestedMode = CaptureMode.RAW
    private var requestedProfile = CaptureProfile.QUALITY_RAW
    private var config: CameraConfig? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private val retiredReaders = mutableListOf<ImageReader>()
    private var previewSurface: Surface? = null
    private var latestPreviewResult: TotalCaptureResult? = null
    private var lockPlan: LockPlan? = null
    private var activePairer: TimestampPairer<Image, TaggedCaptureResult>? = null
    private var activeWriter: CapturePackageWriter? = null
    private var activeWriterGeneration = -1L
    private var activeWrites = 0

    @Volatile
    private var sweepSession: SweepSession? = null
    private var sweepFrameIndex = 0
    private var sweepTargetCount = -1
    private var sweepDroppedFrames = 0
    private var finishRequested = false
    private var finishSuccess = true
    private var closed = false
    private var shutdownPending = false
    private val previewRestore = PreviewRestoreGate()

    fun start(mode: CaptureMode) {
        start(if (mode == CaptureMode.RAW) CaptureProfile.QUALITY_RAW else CaptureProfile.QUALITY_YUV)
    }

    fun start(profile: CaptureProfile) {
        cameraHandler.post {
            if (closed) return@post
            requestedProfile = profile
            requestedMode = profile.preferredMode
            generation += 1
            closeCameraResources(markActiveCaptureFailed = true)
            openCamera(generation)
        }
    }

    /** Reserves the request identity before queued camera work; failures still report through the listener. */
    fun capture(printId: String, displayRotation: Int): String {
        val captureId = CaptureIdentity.captureId(
            Instant.now(),
            UUID.randomUUID().toString().take(8),
        )
        cameraHandler.post {
            if (activeWriter != null || lockPlan != null) {
                status("A burst is already in progress")
                listener.onCaptureRejected(captureId)
                return@post
            }
            val session = captureSession
            val device = cameraDevice
            val currentConfig = config
            if (session == null || device == null || currentConfig == null) {
                status("Camera is not ready")
                listener.onCaptureRejected(captureId)
                return@post
            }
            val normalizedPrintId = CaptureIdentity.normalizePrintId(printId)
            val sensorOrientation = runCatching {
                cameraManager.getCameraCharacteristics(currentConfig.cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION)
            }.getOrNull() ?: currentConfig.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
            val outputQuarterTurns = CaptureOrientation.clockwiseQuarterTurns(sensorOrientation, displayRotation)
            val writer = try {
                CapturePackageWriter(
                    context,
                    captureId,
                    normalizedPrintId,
                    currentConfig.mode,
                    requestedProfile.frameCount,
                    currentConfig.characteristics,
                    cameraJson(currentConfig)
                        .put("capture_display_rotation_degrees", displayRotation * 90)
                        .put("capture_sensor_orientation_degrees", sensorOrientation)
                        .put("capture_output_rotation_quarter_turns", outputQuarterTurns),
                    requestedProfile,
                )
            } catch (error: Exception) {
                status("Unable to create capture package: ${error.message}")
                listener.onCaptureRejected(captureId)
                return@post
            }
            activeWriter = writer
            activeWriterGeneration = generation
            previewRestore.invalidate()
            activeWrites = 0
            finishRequested = false
            finishSuccess = true
            if (requestedMode != currentConfig.mode) {
                writer.addWarning(
                    "Requested ${requestedMode.manifestValue}; fell back to ${currentConfig.mode.manifestValue}",
                )
            }
            if (requestedProfile.frameIntervalNs > 0 && !currentConfig.supportsManualSensor) {
                writer.addWarning(
                    "Requested sweep pacing is advisory because this camera cannot set SENSOR_FRAME_DURATION; actual timestamps are authoritative",
                )
            }
            lockPlan = LockPlan(
                generation = generation,
                printId = normalizedPrintId,
                captureId = captureId,
                outputQuarterTurns = outputQuarterTurns,
                convergenceDeadlineElapsedNs =
                    SystemClock.elapsedRealtimeNanos() + LOCK_TIMEOUT_MS * 1_000_000,
            )
            listener.onBusyChanged(true)
            if (requestedProfile.sweep) {
                listener.onSweepProgress(0, SweepPolicy.Guidance.HOLD)
            } else {
                status("Focusing…")
            }
            latestPreviewResult?.let(::maybeBeginThreeALock)
            cameraHandler.postDelayed({
                val plan = lockPlan
                if (plan != null && plan.captureId == captureId && !plan.lockStarted) {
                    plan.warnings += "Preview 3A convergence timed out before lock"
                    beginThreeALock(plan, session, device, currentConfig)
                }
            }, LOCK_TIMEOUT_MS)
        }
        return captureId
    }

    fun stop() {
        cameraHandler.post {
            generation += 1
            closeCameraResources(markActiveCaptureFailed = true)
        }
    }

    fun shutdown() {
        cameraHandler.post {
            if (closed) return@post
            closed = true
            shutdownPending = true
            generation += 1
            closeCameraResources(markActiveCaptureFailed = true)
            if (activeWriter == null && activeWrites == 0) completeShutdown()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(openGeneration: Long) {
        if (!textureView.isAvailable) {
            status("Preview surface is not available")
            return
        }
        try {
            val selected = selectCamera(requestedMode)
            config = selected
            // Diagnostic detail belongs in the log; the UI chip shows only
            // product-relevant messages.
            Log.i("Kirsch", describeConfig(selected))
            val reader = ImageReader.newInstance(
                selected.captureSize.width,
                selected.captureSize.height,
                selected.imageFormat,
                if (requestedProfile.sweep) SWEEP_READER_IMAGES else requestedProfile.frameCount + 2,
            )
            reader.setOnImageAvailableListener({ source -> drainImages(source, openGeneration) }, imageHandler)
            imageReader = reader
            var callbacks: CameraOpenCallbackGate<CameraDevice>? = null
            callbacks = CameraOpenCallbackGate(
                isCurrent = { openGeneration == generation && !closed },
                open = { camera ->
                    cameraDevice = camera
                    try {
                        createSession(camera, selected, openGeneration)
                    } catch (error: Exception) {
                        Log.e("Kirsch", "Unable to create camera session", error)
                        callbacks!!.onFailure(camera, "Unable to start camera preview: ${error.message}")
                    }
                },
                close = { camera ->
                    if (cameraDevice !== camera) camera.close()
                },
                fail = { message -> handleCameraFailure(message) },
            )
            val gate = callbacks
            cameraManager.openCamera(
                selected.cameraId,
                cameraExecutor,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        gate.onOpened(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        gate.onFailure(camera, "Camera disconnected")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        gate.onFailure(camera, "Camera open error: $error")
                    }
                },
            )
        } catch (error: Exception) {
            Log.e("Kirsch", "Unable to open camera", error)
            handleCameraFailure("Unable to open camera: ${error.message}")
        }
    }

    private fun selectCamera(mode: CaptureMode): CameraConfig {
        val rearCameras = cameraManager.cameraIdList.mapNotNull { cameraId ->
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            if (characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                cameraId to characteristics
            } else {
                null
            }
        }
        check(rearCameras.isNotEmpty()) { "No rear camera found" }
        val rawCamera = rearCameras.firstOrNull { (_, characteristics) ->
            val capabilities = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
            ) ?: intArrayOf()
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                !map?.getOutputSizes(ImageFormat.RAW_SENSOR).isNullOrEmpty()
        }
        val (cameraId, characteristics) =
            if (mode == CaptureMode.RAW && rawCamera != null) rawCamera else rearCameras.first()
        val actualMode = if (mode == CaptureMode.RAW && rawCamera != null) CaptureMode.RAW else CaptureMode.YUV
        if (mode == CaptureMode.RAW && actualMode == CaptureMode.YUV) {
            status("RAW is unavailable on rear cameras; using YUV fallback")
        }
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error("Camera has no stream configuration map")
        val format = if (actualMode == CaptureMode.RAW) ImageFormat.RAW_SENSOR else ImageFormat.YUV_420_888
        val captureSizes = map.getOutputSizes(format)?.toList().orEmpty()
        check(captureSizes.isNotEmpty()) { "No ${actualMode.displayName} output sizes" }
        val captureSize = chooseCaptureSize(captureSizes, actualMode)
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        check(previewSizes.isNotEmpty()) { "No preview output sizes" }
        val previewSize = choosePreviewSize(previewSizes, captureSize)
        val capabilities = characteristics.get(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
        )?.toSet().orEmpty()
        return CameraConfig(
            cameraId = cameraId,
            characteristics = characteristics,
            mode = actualMode,
            previewSize = previewSize,
            captureSize = captureSize,
            imageFormat = format,
            minFrameDurationNs = map.getOutputMinFrameDuration(format, captureSize),
            previewMinFrameDurationNs = map.getOutputMinFrameDuration(SurfaceTexture::class.java, previewSize),
            maxFrameDurationNs = characteristics.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
                ?: Long.MAX_VALUE,
            stallDurationNs = map.getOutputStallDuration(format, captureSize),
            capabilities = capabilities,
        )
    }

    private fun chooseCaptureSize(sizes: List<Size>, mode: CaptureMode): Size {
        val ranked = sizes.sortedByDescending(::area)
        val pixelLimit = if (mode == CaptureMode.RAW) MAX_RAW_PIXELS else MAX_YUV_PIXELS
        return ranked.firstOrNull { area(it) <= pixelLimit } ?: ranked.last()
    }

    private fun choosePreviewSize(sizes: List<Size>, captureSize: Size): Size {
        val targetRatio = captureSize.width.toDouble() / captureSize.height
        return sizes
            .filter { area(it) <= 1920L * 1080L }
            .minWithOrNull(
                compareBy<Size> { abs(it.width.toDouble() / it.height - targetRatio) }
                    .thenByDescending(::area),
            ) ?: sizes.minBy { abs(area(it) - 1920L * 1080L) }
    }

    private fun area(size: Size): Long = size.width.toLong() * size.height

    private fun createSession(camera: CameraDevice, selected: CameraConfig, openGeneration: Long) {
        val texture = textureView.surfaceTexture ?: error("TextureView lost its SurfaceTexture")
        texture.setDefaultBufferSize(selected.previewSize.width, selected.previewSize.height)
        val surface = Surface(texture)
        previewSurface = surface
        val readerSurface = imageReader?.surface ?: error("ImageReader is unavailable")
        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(surface), OutputConfiguration(readerSurface)),
            cameraExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (openGeneration != generation || cameraDevice == null) {
                        session.close()
                        return
                    }
                    captureSession = session
                    try {
                        startAutomaticPreview(session, camera, selected, openGeneration)
                        listener.onPreviewConfigured(selected.previewSize.width, selected.previewSize.height)
                    } catch (error: Exception) {
                        Log.e("Kirsch", "Unable to start camera preview", error)
                        handleCameraFailure("Unable to start camera preview: ${error.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    if (openGeneration == generation) {
                        handleCameraFailure(
                            "Camera rejected preview + ${selected.mode.displayName} stream combination",
                        )
                    }
                }
            },
        )
        camera.createCaptureSession(sessionConfig)
    }

    private fun startAutomaticPreview(
        session: CameraCaptureSession,
        camera: CameraDevice,
        selected: CameraConfig,
        previewGeneration: Long,
    ) {
        val surface = previewSurface ?: return
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            disableRotateAndCrop(this, selected)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(
                CaptureRequest.CONTROL_AF_MODE,
                if (selected.continuousFocusAvailable) {
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                } else if (selected.autoFocusLockAvailable) {
                    CaptureRequest.CONTROL_AF_MODE_AUTO
                } else {
                    CaptureRequest.CONTROL_AF_MODE_OFF
                },
            )
            set(CaptureRequest.CONTROL_AE_LOCK, false)
            set(CaptureRequest.CONTROL_AWB_LOCK, false)
            capAutomaticShutter(this, selected)
            setTag(PreviewTag(previewGeneration, locking = false))
        }.build()
        session.setSingleRepeatingRequest(request, cameraExecutor, previewCallback)
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val tag = request.tag
            if (tag is PreviewTag && tag.generation == generation && !tag.locking) {
                latestPreviewResult = result
                maybeBeginThreeALock(result)
            }
        }
    }

    private fun maybeBeginThreeALock(result: TotalCaptureResult) {
        val plan = lockPlan ?: return
        if (plan.generation != generation || plan.lockStarted) return
        val converged = previewThreeAConverged(result, config ?: return)
        if (!converged) {
            if (SystemClock.elapsedRealtimeNanos() < plan.convergenceDeadlineElapsedNs) return
            plan.warnings += "Preview 3A convergence timed out before lock"
        }
        val session = captureSession ?: return
        val camera = cameraDevice ?: return
        val selected = config ?: return
        beginThreeALock(plan, session, camera, selected)
    }

    private fun previewThreeAConverged(
        result: TotalCaptureResult,
        selected: CameraConfig,
    ): Boolean = ThreeAStatePolicy.previewConverged(
        result.get(CaptureResult.CONTROL_AE_STATE),
        result.get(CaptureResult.CONTROL_AWB_STATE),
        result.get(CaptureResult.CONTROL_AF_STATE),
        selected.continuousFocusAvailable,
    )

    private fun beginThreeALock(
        plan: LockPlan,
        session: CameraCaptureSession,
        camera: CameraDevice,
        selected: CameraConfig,
    ) {
        if (plan.lockStarted || lockPlan?.captureId != plan.captureId) return
        plan.lockStarted = true
        plan.lockDeadlineElapsedNs = SystemClock.elapsedRealtimeNanos() + LOCK_TIMEOUT_MS * 1_000_000
        if (!requestedProfile.sweep) status("Locking exposure, white balance, and focus")
        try {
            val trigger = buildLockRequest(
                camera,
                selected,
                CaptureRequest.CONTROL_AF_TRIGGER_START,
                plan,
            )
            session.captureSingleRequest(
                trigger,
                cameraExecutor,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        callbackSession: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        if (!isCurrentPlan(plan) || callbackSession !== captureSession) return
                        latestPreviewResult = result
                        try {
                            val idle = buildLockRequest(
                                camera,
                                selected,
                                CaptureRequest.CONTROL_AF_TRIGGER_IDLE,
                                plan,
                            )
                            callbackSession.setSingleRepeatingRequest(idle, cameraExecutor, lockCallback)
                        } catch (error: Exception) {
                            failBeforeBurst("Unable to hold 3A lock: ${error.message}")
                        }
                    }

                    override fun onCaptureFailed(
                        callbackSession: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        if (!isCurrentPlan(plan) || callbackSession !== captureSession) return
                        plan.warnings += "3A trigger failed: reason=${failure.reason}"
                        latestPreviewResult?.let { submitBurst(it) } ?: failBeforeBurst("No preview result")
                    }
                },
            )
            cameraHandler.postDelayed({
                if (isCurrentPlan(plan) && plan.lockStarted) {
                    plan.warnings += "3A lock timed out; actual per-frame states are authoritative"
                    latestPreviewResult?.let(::submitBurst) ?: failBeforeBurst("No result after 3A timeout")
                }
            }, LOCK_TIMEOUT_MS)
        } catch (error: Exception) {
            failBeforeBurst("Unable to start 3A lock: ${error.message}")
        }
    }

    private fun buildLockRequest(
        camera: CameraDevice,
        selected: CameraConfig,
        afTrigger: Int,
        plan: LockPlan,
    ): CaptureRequest = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(previewSurface ?: error("Preview surface missing"))
        disableRotateAndCrop(this, selected)
        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        set(CaptureRequest.CONTROL_AE_LOCK, selected.aeLockAvailable)
        set(CaptureRequest.CONTROL_AWB_LOCK, selected.awbLockAvailable)
        capAutomaticShutter(this, selected)
        if (selected.focusLockAvailable) {
            set(CaptureRequest.CONTROL_AF_MODE, selected.focusLockMode)
            set(CaptureRequest.CONTROL_AF_TRIGGER, afTrigger)
        } else {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        }
        setTag(PreviewTag(plan.generation, locking = true, captureId = plan.captureId))
    }.build()

    private val lockCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val plan = lockPlan ?: return
            if (plan.generation != generation) return
            val tag = request.tag as? PreviewTag ?: return
            if (tag.captureId != plan.captureId) return
            latestPreviewResult = result
            val selected = config ?: return
            val timedOut = SystemClock.elapsedRealtimeNanos() >= plan.lockDeadlineElapsedNs
            if (threeAReady(result, selected) || timedOut) {
                if (timedOut) plan.warnings += "3A lock timed out; actual per-frame states are authoritative"
                submitBurst(result)
            }
        }
    }

    private fun isCurrentPlan(plan: LockPlan): Boolean =
        plan.generation == generation &&
            lockPlan?.captureId == plan.captureId &&
            activeWriter?.captureId == plan.captureId

    private fun threeAReady(result: TotalCaptureResult, selected: CameraConfig): Boolean {
        val manualSensorWillBeUsed = selected.supportsManualSensor &&
            (result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) > 0L &&
            (result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0) > 0
        return ThreeAStatePolicy.locked(
            result.get(CaptureResult.CONTROL_AE_STATE),
            result.get(CaptureResult.CONTROL_AWB_STATE),
            result.get(CaptureResult.CONTROL_AF_STATE),
            ThreeAStatePolicy.aeLockRequired(
                selected.aeLockAvailable,
                manualSensorWillBeUsed,
            ),
            selected.awbLockAvailable,
            selected.focusLockAvailable,
        )
    }

    private fun submitBurst(lockedResult: TotalCaptureResult) {
        val plan = lockPlan ?: return
        val selected = config ?: return failBeforeBurst("Camera configuration was lost before burst")
        val session = captureSession ?: return failBeforeBurst("Capture session was lost before burst")
        val camera = cameraDevice ?: return failBeforeBurst("Camera disconnected before burst")
        val reader = imageReader ?: return failBeforeBurst("Image reader was lost before burst")
        if (selected.focusLockAvailable &&
            lockedResult.get(CaptureResult.CONTROL_AF_STATE) != CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
        ) {
            failBeforeBurst("Autofocus did not lock", R.string.focus_failed)
            return
        }
        lockPlan = null
        val writer = activeWriter
        if (writer == null || writer.captureId != plan.captureId) {
            failBeforeBurst("Capture package is no longer active")
            return
        }
        plan.warnings.forEach(writer::addWarning)
        if (requestedProfile.sweep) {
            submitSweep(plan, selected, session, camera, reader, writer, lockedResult)
            return
        }
        activePairer = TimestampPairer(
            maxPendingImages = requestedProfile.frameCount + 1,
            onPair = { image, result -> dispatchFrameWrite(writer, image, result) },
            onDropImage = Image::close,
        )
        try {
            session.stopRepeating()
            val requests = (0 until requestedProfile.frameCount).map { frameIndex ->
                camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applyLockedValues(this, selected, lockedResult)
                    setTag(BurstFrameTag(plan.generation, plan.captureId, frameIndex))
                }.build()
            }
            status("Capturing ${requestedProfile.displayName} (${requestedProfile.frameCount} frames)")
            session.captureBurstRequests(requests, cameraExecutor, createBurstCallback(plan, writer))
            cameraHandler.postDelayed({
                if (activeWriter === writer) {
                    val pending = activePairer?.pendingCounts()
                    writer.addError("Burst timeout; pending images/results=$pending")
                    requestFinish(success = false)
                }
            }, BURST_TIMEOUT_MS)
        } catch (error: Exception) {
            writer.addError("Burst submission failed: ${error.message}")
            requestFinish(success = false)
        }
    }

    private fun submitSweep(
        plan: LockPlan,
        selected: CameraConfig,
        session: CameraCaptureSession,
        camera: CameraDevice,
        reader: ImageReader,
        writer: CapturePackageWriter,
        lockedResult: TotalCaptureResult,
    ) {
        sweepFrameIndex = 0
        sweepTargetCount = -1
        sweepDroppedFrames = 0
        val analyzer = SweepFrameAnalyzer()
        try {
            session.stopRepeating()
            var manualExposure = false
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                // The preview stays live during the sweep so the user can
                // keep the print framed while moving.
                addTarget(previewSurface ?: error("Preview surface missing"))
                addTarget(reader.surface)
                manualExposure = applyLockedValues(this, selected, lockedResult)
                setTag(BurstFrameTag(plan.generation, plan.captureId, -1))
            }.build()
            val exposureNs = request.get(CaptureRequest.SENSOR_EXPOSURE_TIME)
                ?.takeIf { manualExposure }
                ?: lockedResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val sweep = SweepSession(
                plan.generation,
                plan.captureId,
                analyzer,
                SweepPolicy(analyzer.analysisWidth, plan.outputQuarterTurns),
            )
            sweep.exposureNs = exposureNs
            activePairer = TimestampPairer(
                maxPendingImages = 4,
                onPair = { image, tagged ->
                    // Kept frames are indexed in pairing order, which is
                    // timestamp order because both callbacks run on the camera
                    // handler in monotonic order.
                    val indexed = TaggedCaptureResult(
                        tagged.tag.copy(
                            frameIndex = sweepFrameIndex++,
                            sweepPosition = sweep.keptPositions.remove(image.timestamp),
                        ),
                        tagged.result,
                    )
                    dispatchFrameWrite(writer, image, indexed)
                },
                onDropImage = { image ->
                    sweep.keptPositions.remove(image.timestamp)
                    image.close()
                    // A kept frame evicted before its CaptureResult arrived is a
                    // view the sweep will never persist. Left silent it would
                    // strand the target count above what can ever be written and
                    // fail the whole capture; the shortfall is recorded and the
                    // target follows it down.
                    cameraHandler.post { noteSweepImageDropped(writer, sweep) }
                },
            )
            val budgetNs = SweepExposurePolicy.motionExposureBudgetNs(lockedResult.get(CaptureResult.STATISTICS_SCENE_FLICKER))
            if (!manualExposure && exposureNs != null && exposureNs > budgetNs) {
                writer.addWarning(
                    "Automatic exposure locked at ${exposureNs / 1_000} us, longer than the " +
                        "${budgetNs / 1_000} us sweep target; hold still during each exposure",
                )
            }
            sweepSession = sweep
            session.setSingleRepeatingRequest(request, cameraExecutor, createSweepCallback(plan, writer, sweep))
            cameraHandler.postDelayed(
                object : Runnable {
                    override fun run() {
                        if (activeWriter !== writer || sweepSession !== sweep) return
                        // Only a stalled camera or analysis pipeline should time out.
                        // While frames keep arriving the user can take their time.
                        val idleMs = SystemClock.elapsedRealtime() - sweep.lastAnalysisMs
                        if (idleMs < SWEEP_STALL_MS) {
                            cameraHandler.postDelayed(this, SWEEP_STALL_MS - idleMs)
                            return
                        }
                        if (!sweep.stopped) {
                            sweep.stopped = true
                            writer.addError("No sweep frames could be analyzed")
                            requestFinish(success = false)
                            return
                        }
                        // Completed sweep still finalizing. In-flight writes
                        // finish on their own — keep waiting. But once no
                        // write is active and frames are still missing, the
                        // repeating session is stopped and the missing
                        // result can never arrive: fail rather than hang.
                        if (activeWrites > 0) {
                            cameraHandler.postDelayed(this, SWEEP_FINALIZE_RECHECK_MS)
                            return
                        }
                        if (sweepTargetCount < 0 || writer.persistedFrameCount() < sweepTargetCount) {
                            writer.addError("Sweep frames never finished persisting")
                            requestFinish(success = false)
                        }
                    }
                },
                SWEEP_STALL_MS,
            )
        } catch (error: Exception) {
            sweepSession = null
            imageHandler.post { analyzer.release() }
            writer.addError("Sweep submission failed: ${error.message}")
            requestFinish(success = false)
        }
    }

    private fun createSweepCallback(
        plan: LockPlan,
        writer: CapturePackageWriter,
        sweep: SweepSession,
    ) = object : CameraCaptureSession.CaptureCallback() {
        private fun isCurrent(session: CameraCaptureSession): Boolean =
            plan.generation == generation &&
                activeWriter === writer &&
                captureSession === session

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            // Results keep flowing even after the sweep stops: a kept image
            // from the final frames may still be waiting for its result.
            if (!isCurrent(session)) return
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0 }?.let { sweep.exposureNs = it }
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            activePairer?.addResult(
                timestamp,
                TaggedCaptureResult(BurstFrameTag(plan.generation, plan.captureId, -1), result),
            )
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            if (!isCurrent(session) || sweep.stopped) return
            // A sweep tolerates individual frame failures; the policy simply
            // never sees the frame. The watchdog handles a stalled stream.
            writer.addWarning("Sweep frame failed: reason=${failure.reason}")
        }
    }

    private fun analyzeSweepImage(sweep: SweepSession, image: Image, imageGeneration: Long) {
        val timestamp = image.timestamp
        val measurement = try {
            sweep.analyzer.measure(image)
        } catch (error: Exception) {
            image.close()
            return
        }
        sweep.lastAnalysisMs = SystemClock.elapsedRealtime()
        val exposureNs = sweep.exposureNs
        val decision = sweep.policy.observe(
            measurement.shiftX,
            measurement.shiftY,
            measurement.sharpness,
            timestamp,
            measurement.trackingResponse,
            exposureNs,
            measurement.capturePixelsPerAnalysisPixel,
        )
        sweep.motion.observe(
            measurement.shiftX * measurement.capturePixelsPerAnalysisPixel,
            measurement.shiftY * measurement.capturePixelsPerAnalysisPixel,
            timestamp,
            exposureNs,
            decision.validMotion,
        )
        if (decision.keep && !sweep.stopped) {
            cameraHandler.post {
                if (imageGeneration != generation || sweepSession !== sweep || activePairer == null) {
                    image.close()
                } else {
                    sweep.keptPositions[timestamp] = SweepFramePosition(
                        decision.positionX,
                        decision.positionY,
                        sweep.analyzer.analysisWidth,
                        measurement.sharpness,
                    )
                    activePairer?.addImage(timestamp, image)
                }
            }
        } else {
            image.close()
        }
        if (sweep.stopped) return
        listener.onSweepProgress(decision.keptCount, decision.guidance)
        if (decision.complete) stopSweep(sweep, endedEarly = false)
    }

    /** Serialize with frame selection so the last kept image is posted before finalization. */
    fun finishCurrentSweep() {
        val sweep = sweepSession ?: return
        imageHandler.post {
            if (sweepSession === sweep && !sweep.stopped && sweep.policy.keptCount > 0) {
                stopSweep(sweep, endedEarly = true)
            }
        }
    }

    private fun stopSweep(sweep: SweepSession, endedEarly: Boolean) {
        sweep.stopped = true
        val count = sweep.policy.keptCount
        val motion = sweep.motion.summary()
        cameraHandler.post { finishSweep(sweep, count, endedEarly, motion) }
    }

    /**
     * A kept sweep image was evicted from the pairer before its
     * CaptureResult arrived, so it can never be written. The sweep's target
     * follows the loss down instead of waiting for a frame that is not
     * coming: a slow-IO device then degrades to a shorter stack with a
     * recorded warning rather than discarding the user's whole sweep.
     */
    private fun noteSweepImageDropped(writer: CapturePackageWriter, sweep: SweepSession) {
        if (activeWriter !== writer || sweepSession !== sweep) return
        sweepDroppedFrames += 1
        writer.addWarning(
            "A kept sweep view was dropped before persistence; the stack is one view " +
                "shorter and glare rejection has that much less to work with",
        )
        if (sweepTargetCount <= 0) return
        sweepTargetCount -= 1
        if (sweepTargetCount == 0) {
            writer.addError("Every kept sweep view was dropped before persistence")
            requestFinish(success = false)
            return
        }
        writer.setRequestedFrameCount(sweepTargetCount)
        if (writer.persistedFrameCount() >= sweepTargetCount && activeWrites == 0) {
            requestFinish(success = finishSuccess)
        }
    }

    private fun finishSweep(sweep: SweepSession, keptCount: Int, endedEarly: Boolean, motion: SweepMotion.Summary) {
        if (sweepSession !== sweep || generation != sweep.generation) return
        val writer = activeWriter ?: return
        if (writer.captureId != sweep.captureId) return
        writer.setSweepOutcome(CaptureMetadata.sweepOutcomeJson(motion, endedEarly))
        try {
            captureSession?.stopRepeating()
        } catch (_: CameraAccessException) {
            // The session is torn down elsewhere; finalization proceeds.
        }
        if (endedEarly) {
            writer.addWarning(
                "Sweep finished by user before reaching directional " +
                    "coverage; expect residual glare where no view was unsaturated",
            )
        }
        // Drops recorded before the sweep stopped were counted while the
        // target was still unknown; they come off it here.
        val deliverable = keptCount - sweepDroppedFrames
        if (deliverable <= 0) {
            writer.addError(
                if (keptCount == 0) {
                    "Sweep kept no frames"
                } else {
                    "Every kept sweep view was dropped before persistence"
                },
            )
            requestFinish(success = false)
            return
        }
        writer.setRequestedFrameCount(deliverable)
        sweepTargetCount = deliverable
        status(context.getString(R.string.saving_shots))
        if (writer.persistedFrameCount() >= deliverable && activeWrites == 0) {
            requestFinish(success = finishSuccess)
        }
    }

    private fun clearSweep() {
        val sweep = sweepSession ?: return
        sweep.stopped = true
        sweepSession = null
        sweepTargetCount = -1
        imageHandler.post { sweep.analyzer.release() }
    }

    private fun disableRotateAndCrop(builder: CaptureRequest.Builder, selected: CameraConfig) {
        val modes = selected.characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)
        if (modes?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) == true) {
            // YUV must retain the sensor coordinate system used by calibration
            // and corners. Output orientation is applied after rectification.
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
        }
    }

    /**
     * Sweeps on cameras without manual sensor control keep the automatic
     * shutter, so its frame-rate range is the only limit on motion blur.
     * Preview, lock and sweep requests share the range so the locked
     * exposure is the one that converged under it. Every request carries the
     * preview output too, so the slower of the two outputs bounds the rate.
     */
    private fun capAutomaticShutter(builder: CaptureRequest.Builder, selected: CameraConfig) {
        if (!requestedProfile.sweep || selected.supportsManualSensor) return
        val ranges = selected.characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower..it.upper }
            .orEmpty()
        val sessionMinFrameDurationNs = maxOf(selected.minFrameDurationNs, selected.previewMinFrameDurationNs)
        val range = SweepExposurePolicy.shutterCappingFpsRange(ranges, sessionMinFrameDurationNs) ?: return
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(range.first, range.last))
    }

    /** Returns true when the request sets the exposure manually, false when auto exposure keeps it. */
    private fun applyLockedValues(
        builder: CaptureRequest.Builder,
        selected: CameraConfig,
        locked: TotalCaptureResult,
    ): Boolean {
        disableRotateAndCrop(builder, selected)
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        var exposure = locked.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        var sensitivity = locked.get(CaptureResult.SENSOR_SENSITIVITY)
        val frameDuration = locked.get(CaptureResult.SENSOR_FRAME_DURATION)
        var manualExposure = false
        if (selected.supportsManualSensor && exposure != null && exposure > 0 &&
            sensitivity != null && sensitivity > 0
        ) {
            manualExposure = true
            val exposureRange = selected.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val sensitivityRange = selected.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            if (requestedProfile.sweep && exposureRange != null && sensitivityRange != null) {
                val sceneFlicker = locked.get(CaptureResult.STATISTICS_SCENE_FLICKER)
                val motionExposure = SweepExposurePolicy.select(
                    exposure,
                    sensitivity,
                    exposureRange.lower..exposureRange.upper,
                    sensitivityRange.lower..sensitivityRange.upper,
                    sceneFlicker,
                )
                exposure = motionExposure.timeNs
                sensitivity = motionExposure.sensitivityIso
                if (exposure > SweepExposurePolicy.motionExposureBudgetNs(sceneFlicker)) {
                    activeWriter?.addWarning("Light is too low for a short sweep exposure; add light and hold still")
                }
            }
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, sensitivity)
            locked.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)?.let {
                builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it)
            }
            builder.set(
                CaptureRequest.SENSOR_FRAME_DURATION,
                maxOf(
                    frameDuration ?: 0L,
                    exposure,
                    selected.minFrameDurationNs,
                    requestedProfile.frameIntervalNs,
                ).coerceAtMost(selected.maxFrameDurationNs),
            )
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, selected.aeLockAvailable)
            capAutomaticShutter(builder, selected)
        }
        val focusDistance = locked.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val minimumFocusDistance = selected.characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        if (selected.adjustableFocus && focusDistance != null && focusDistance.isFinite() &&
            minimumFocusDistance != null && focusDistance in 0f..minimumFocusDistance
        ) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
        } else {
            // Retain the triggered AF lock when distance metadata is absent.
            // Setting AF_OFF without a distance would use the template's
            // default lens position and can throw a close print out of focus.
            builder.set(CaptureRequest.CONTROL_AF_MODE, selected.focusLockMode)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        }
        val gains = locked.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val transform = locked.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val gainsPlausible = gains != null && transform != null &&
            WhiteBalanceStrategy.gainsPlausible(
                gains.red,
                gains.greenEven,
                gains.greenOdd,
                gains.blue,
            )
        when (
            WhiteBalanceStrategy.select(
                selected.awbLockAvailable,
                selected.supportsManualPostProcessing,
                gainsPlausible,
            )
        ) {
            WhiteBalanceStrategy.Mode.LOCK -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            WhiteBalanceStrategy.Mode.MANUAL_REPLAY -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
                )
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
                builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, transform)
            }
            WhiteBalanceStrategy.Mode.AUTO -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, selected.awbLockAvailable)
            }
        }
        val shadingModes = selected.characteristics.get(
            CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES,
        ) ?: intArrayOf()
        if (shadingModes.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
            builder.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON,
            )
        }
        return manualExposure
    }

    private fun createBurstCallback(
        plan: LockPlan,
        writer: CapturePackageWriter,
    ) = object : CameraCaptureSession.CaptureCallback() {
        private fun isCurrent(session: CameraCaptureSession): Boolean =
            plan.generation == generation &&
                activeWriter === writer &&
                captureSession === session

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            if (!isCurrent(session)) return
            val tag = request.tag as? BurstFrameTag ?: return
            if (tag.captureId != writer.captureId) return
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (timestamp == null) {
                writer.addError("Frame ${tag.frameIndex} has no SENSOR_TIMESTAMP")
                requestFinish(success = false)
                return
            }
            activePairer?.addResult(timestamp, TaggedCaptureResult(tag, result))
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            if (!isCurrent(session)) return
            val tag = request.tag as? BurstFrameTag ?: return
            if (tag.captureId != writer.captureId) return
            writer.addError("Frame ${tag.frameIndex} failed: reason=${failure.reason}")
            requestFinish(success = false)
        }

        override fun onCaptureBufferLost(
            session: CameraCaptureSession,
            request: CaptureRequest,
            target: Surface,
            frameNumber: Long,
        ) {
            if (!isCurrent(session)) return
            val tag = request.tag as? BurstFrameTag ?: return
            if (tag.captureId != writer.captureId) return
            writer.addError("Frame ${tag.frameIndex} buffer lost at $frameNumber")
            requestFinish(success = false)
        }

        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            if (!isCurrent(session)) return
            writer.addError("Burst sequence aborted: $sequenceId")
            requestFinish(success = false)
        }
    }

    private fun drainImages(reader: ImageReader, imageGeneration: Long) {
        while (true) {
            val image = try {
                reader.acquireNextImage()
            } catch (_: IllegalStateException) {
                null
            } ?: break
            val sweep = sweepSession
            if (sweep != null && sweep.generation == imageGeneration) {
                if (sweep.stopped) image.close() else analyzeSweepImage(sweep, image, imageGeneration)
                continue
            }
            val posted = cameraHandler.post {
                if (imageGeneration != generation || activePairer == null) {
                    image.close()
                } else {
                    activePairer?.addImage(image.timestamp, image)
                }
            }
            if (!posted) image.close()
        }
    }

    private fun dispatchFrameWrite(
        writer: CapturePackageWriter,
        image: Image,
        result: TaggedCaptureResult,
    ) {
        writer.recordDeliveredFrame()
        activeWrites += 1
        ioExecutor.execute {
            var success = true
            var count = 0
            try {
                count = writer.writeFrame(image, result)
            } catch (error: Exception) {
                success = false
                writer.addError("Frame ${result.tag.frameIndex} write failed: ${error.message}")
            } finally {
                image.close()
            }
            cameraExecutor.execute {
                if (activeWriter !== writer) return@execute
                activeWrites -= 1
                if (!success) finishSuccess = false
                if (activeWrites == 0) closeRetiredReaders()
                val targetCount = if (requestedProfile.sweep) sweepTargetCount else requestedProfile.frameCount
                // A sweep's target can fall while a write is in flight (a
                // kept view was dropped), so the count can overshoot it by
                // the time this runs; >= keeps that from waiting out the
                // watchdog. A fixed burst's target never moves.
                if (targetCount > 0 && count >= targetCount) requestFinish(success = finishSuccess)
                else if (finishRequested && activeWrites == 0) finalizeActiveWriter()
            }
        }
    }

    private fun requestFinish(success: Boolean) {
        finishRequested = true
        finishSuccess = finishSuccess && success
        activePairer?.clear()
        activePairer = null
        if (activeWrites == 0) finalizeActiveWriter()
    }

    private fun finalizeActiveWriter() {
        val writer = activeWriter ?: return
        clearSweep()
        val shouldRestorePreview = activeWriterGeneration == generation
        val manifest = try {
            writer.finish(finishSuccess)
        } catch (error: Exception) {
            status("Unable to finalize capture: ${error.message}")
            null
        }
        activeWriter = null
        activeWriterGeneration = -1L
        finishRequested = false
        finishSuccess = true
        listener.onBusyChanged(false)
        if (manifest != null) {
            // The package path is diagnostic detail; the UI chip gets its
            // product-level message from onCaptureFinished handling.
            Log.i("Kirsch", "Capture package: ${writer.outputDirectory()}")
            listener.onCaptureFinished(manifest.absolutePath)
        }
        if (shutdownPending) completeShutdown()
        else if (shouldRestorePreview) restoreAutomaticPreview()
    }

    private fun restoreAutomaticPreview() {
        val session = captureSession ?: return
        val camera = cameraDevice ?: return
        val selected = config ?: return
        val surface = previewSurface ?: return
        val restoreGeneration = generation
        val request = previewRestore.begin()
        fun restoreNow() {
            val unchanged = restoreGeneration == generation &&
                captureSession === session &&
                cameraDevice === camera
            val idle = activeWriter == null && lockPlan == null
            if (!previewRestore.claim(request, idle = idle, unchanged = unchanged)) return
            try {
                startAutomaticPreview(session, camera, selected, restoreGeneration)
            } catch (error: Exception) {
                Log.e("Kirsch", "Unable to restore preview", error)
                handleCameraFailure("Unable to restore preview: ${error.message}")
            }
        }
        try {
            val cancel = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                disableRotateAndCrop(this, selected)
                set(CaptureRequest.CONTROL_AF_MODE, selected.focusLockMode)
                if (selected.focusLockAvailable) {
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                }
                set(CaptureRequest.CONTROL_AE_LOCK, false)
                set(CaptureRequest.CONTROL_AWB_LOCK, false)
                capAutomaticShutter(this, selected)
            }.build()
            session.captureSingleRequest(
                cancel,
                cameraExecutor,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        callbackSession: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        restoreNow()
                    }

                    override fun onCaptureFailed(
                        callbackSession: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        restoreNow()
                    }
                },
            )
            // A device that drops the cancel request must still return to a
            // live preview; claim() makes the later callback a no-op.
            cameraHandler.postDelayed({ restoreNow() }, PREVIEW_RESTORE_TIMEOUT_MS)
        } catch (error: Exception) {
            Log.e("Kirsch", "Unable to send preview restore request", error)
            restoreNow()
        }
    }

    private fun handleCameraFailure(message: String) {
        generation += 1
        status(message)
        closeCameraResources(markActiveCaptureFailed = true)
        listener.onCameraUnavailable(message)
    }

    private fun failBeforeBurst(message: String, guidance: Int? = null) {
        lockPlan = null
        activeWriter?.addError(message)
        // Before any writes, finalization reports the empty package
        // synchronously. Leave the recovery instruction visible afterward.
        requestFinish(success = false)
        if (guidance != null) status(context.getString(guidance))
    }

    private fun closeCameraResources(markActiveCaptureFailed: Boolean) {
        previewRestore.invalidate()
        lockPlan = null
        val writer = activeWriter
        // A fixed burst knows its count when the writer is created. A sweep
        // knows it only after finishSweep has accounted for kept and dropped
        // views; clearSweep() resets that marker, so snapshot it first.
        val targetCount = if (requestedProfile.sweep) sweepTargetCount else writer?.requestedFrameCount ?: -1
        clearSweep()
        if (markActiveCaptureFailed && writer != null) {
            val preserveAcquiredFrames = CaptureLifecyclePolicy.canPreserveAcquiredFrames(
                finalFrameCount = targetCount,
                deliveredFrameCount = writer.deliveredFrameCount(),
            )
            if (preserveAcquiredFrames) {
                writer.addWarning("Camera lifecycle ended after all acquired frames reached the write path")
                activeWriterGeneration = -1L
                requestFinish(success = true)
            } else {
                writer.addError("Camera lifecycle ended before burst completion")
                activeWriterGeneration = -1L
                requestFinish(success = false)
            }
        }
        activePairer?.clear()
        activePairer = null
        try {
            captureSession?.abortCaptures()
        } catch (_: CameraAccessException) {
            // Closing below is sufficient.
        }
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.let { reader ->
            if (activeWrites > 0) retiredReaders += reader else reader.close()
        }
        imageReader = null
        previewSurface?.release()
        previewSurface = null
        latestPreviewResult = null
        config = null
        if (activeWriter == null) listener.onBusyChanged(false)
    }

    private fun completeShutdown() {
        closeRetiredReaders()
        ioExecutor.shutdown()
        imageThread.quitSafely()
        cameraThread.quitSafely()
    }

    private fun closeRetiredReaders() {
        retiredReaders.forEach(ImageReader::close)
        retiredReaders.clear()
    }

    private fun describeConfig(selected: CameraConfig): String = buildString {
        append("camera=${selected.cameraId} mode=${selected.mode.displayName} ")
        append("preview=${selected.previewSize.width}x${selected.previewSize.height} ")
        append("capture=${selected.captureSize.width}x${selected.captureSize.height}\n")
        append("manualSensor=${selected.supportsManualSensor} ")
        append("manualPost=${selected.supportsManualPostProcessing} ")
        append("burst=${selected.supportsBurst} ")
        append("stall=${selected.stallDurationNs}ns minFrame=${selected.minFrameDurationNs}ns ")
        append("maxFrame=${selected.maxFrameDurationNs}ns")
    }

    private fun cameraJson(selected: CameraConfig) = CaptureMetadata.characteristicsJson(
        selected.cameraId,
        selected.characteristics,
        selected.previewSize,
        selected.captureSize,
        selected.mode,
        selected.minFrameDurationNs,
        selected.stallDurationNs,
    ).put("requested_capture_mode", requestedMode.manifestValue)
        .put("capture_profile", requestedProfile.manifestValue)
        .put("requested_frame_count", requestedProfile.frameCount)
        .put("requested_frame_interval_ns", requestedProfile.frameIntervalNs)
        .put(
            "effective_frame_interval_ns",
            requestedProfile.frameIntervalNs.coerceAtMost(selected.maxFrameDurationNs),
        )
        .put("burst_capability", selected.supportsBurst)
        .put("manual_sensor_capability", selected.supportsManualSensor)
        .put("manual_post_processing_capability", selected.supportsManualPostProcessing)

    private fun status(message: String) {
        listener.onStatus(message)
    }
}
