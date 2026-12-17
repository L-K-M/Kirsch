package ch.lkmc.kirsch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import ch.lkmc.kirsch.capture.Camera2BurstController
import ch.lkmc.kirsch.capture.CaptureProfile
import ch.lkmc.kirsch.scan.ScanProcessor
import ch.lkmc.kirsch.scan.ScanQueue
import java.io.File
import org.json.JSONObject

class MainActivity : Activity(), Camera2BurstController.Listener, ScanQueue.Listener {
    companion object {
        private const val CAMERA_PERMISSION_REQUEST = 100
        private const val STATE_PENDING_REVIEW = "pendingReviewScanId"
        const val PREFS_NAME = "kirsch-settings"
        const val PREF_PROFILE = "capture_profile"
        const val PREF_PRINT_ID = "print_id"

        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun selectedProfile(preferences: SharedPreferences): CaptureProfile {
            val name = preferences.getString(PREF_PROFILE, CaptureProfile.SWEEP.name)
            return CaptureProfile.entries.firstOrNull { it.name == name } ?: CaptureProfile.SWEEP
        }
    }

    private lateinit var textureView: TextureView
    private lateinit var overlay: SweepOverlayView
    private lateinit var statusChip: TextView
    private lateinit var shutterButton: View
    private lateinit var libraryButton: TextView
    private lateinit var settingsButton: TextView
    private lateinit var controller: Camera2BurstController
    private var resumed = false
    private var capturing = false
    private var sweepTooFast = false
    private var sweeping = false
    private var previewWidth = 0
    private var previewHeight = 0
    private var pendingReviewScanId: String? = null
    private var libraryLoading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingReviewScanId = savedInstanceState?.getString(STATE_PENDING_REVIEW)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        SystemBars.optIn(this)
        buildUi()
        controller = Camera2BurstController(this, textureView, this)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                startCameraIfReady()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                configureTransform()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                controller.stop()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        shutterButton.setOnClickListener { startScan() }
        libraryButton.setOnClickListener { showLibraryDialog() }
        settingsButton.setOnClickListener {
            startActivity(SettingsActivity.intent(this))
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // A scan that finished while this screen was paused (Settings open,
        // app backgrounded) still deserves its automatic review hand-off.
        val pendingScanId = pendingReviewScanId
        if (pendingScanId != null) {
            val manifest = File(File(ScanProcessor(this).scanRoot(), pendingScanId), "scan.json")
            val ready = manifest.isFile && runCatching {
                JSONObject(manifest.readText()).optString("state") in setOf("review", "accepted")
            }.getOrDefault(false)
            if (ready) {
                pendingReviewScanId = null
                startActivity(ReviewActivity.intent(this, manifest))
                return
            }
        }
        startCameraIfReady()
        ScanQueue.resumePending(this, this)
    }

    override fun onPause() {
        resumed = false
        controller.stop()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_REVIEW, pendingReviewScanId)
    }

    override fun onDestroy() {
        controller.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_REQUEST &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) {
            startCameraIfReady()
        } else if (requestCode == CAMERA_PERMISSION_REQUEST) {
            showStatus(getString(R.string.camera_permission_needed))
        }
    }

    private fun startScan() {
        val printId = preferences(this).getString(PREF_PRINT_ID, null)
            ?.takeIf(String::isNotBlank)
            ?: getString(R.string.unassigned_print_id)
        statusChip.visibility = View.GONE
        pendingReviewScanId = controller.capture(printId, textureView.display?.rotation ?: Surface.ROTATION_0)
    }

    // Camera2BurstController.Listener

    override fun onStatus(message: String) {
        showStatus(message)
    }

    override fun onBusyChanged(busy: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            capturing = busy
            sweepTooFast = false
            sweeping = false
            shutterButton.isEnabled = !busy
            shutterButton.alpha = if (busy) 0.4f else 1f
            libraryButton.isEnabled = !busy
            settingsButton.isEnabled = !busy
            if (busy) overlay.hide() else overlay.showFraming(getString(R.string.framing_hint))
        }
    }

    override fun onSweepProgress(progress: Float, keptFrames: Int, directions: FloatArray) {
        runOnUiThread {
            if (isFinishing || isDestroyed || !capturing) return@runOnUiThread
            if (keptFrames == 0) {
                showStatus(getString(R.string.sweep_hold_still))
                return@runOnUiThread
            }
            if (statusChip.text == getString(R.string.sweep_hold_still)) statusChip.visibility = View.GONE
            sweeping = true
            showSweepHint()
            overlay.setSweepProgress(progress, directions)
        }
    }

    override fun onSweepMotion(tooFast: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed || !capturing) return@runOnUiThread
            if (tooFast == sweepTooFast) return@runOnUiThread
            sweepTooFast = tooFast
            if (!sweeping) return@runOnUiThread
            showSweepHint()
            // The hint is drawn on the overlay canvas, so speak the prompt.
            if (tooFast) overlay.announceForAccessibility(getString(R.string.sweep_slow_down).replace('\n', ' '))
        }
    }

    private fun showSweepHint() {
        overlay.showSweeping(
            getString(if (sweepTooFast) R.string.sweep_slow_down else R.string.sweep_hint),
            warning = sweepTooFast,
        )
    }

    override fun onPreviewConfigured(width: Int, height: Int) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            previewWidth = width
            previewHeight = height
            configureTransform()
        }
    }

    override fun onCaptureFinished(manifestPath: String) {
        val manifest = File(manifestPath)
        val record = runCatching { JSONObject(manifest.readText()) }.getOrNull()
        val status = record?.optString("status")
        val mode = record?.optString("mode")
        if (status == "accepted" && mode == "yuv-420-888") {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ScanQueue.enqueue(this, manifest, this)
            }
        } else if (status == "accepted") {
            showStatus(getString(R.string.raw_acquisition_saved))
        } else {
            showStatus(getString(R.string.capture_not_processed, status ?: "invalid"))
        }
    }

    // ScanQueue.Listener

    override fun onScanQueued(captureId: String) {
        showStatus(getString(R.string.scan_queued))
    }

    override fun onScanReady(result: ScanProcessor.Result) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val scanId = result.manifest.parentFile?.name
            statusChip.text = getString(R.string.scan_ready)
            statusChip.visibility = View.VISIBLE
            statusChip.announceForAccessibility(statusChip.text)
            if (resumed && !capturing && scanId != null && scanId == pendingReviewScanId) {
                pendingReviewScanId = null
                startActivity(ReviewActivity.intent(this, result.manifest))
            }
        }
    }

    override fun onScanFailed(captureId: String, error: Throwable) {
        showStatus(getString(R.string.scan_failed, error.message ?: error.javaClass.simpleName))
    }

    private fun showStatus(message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            statusChip.text = message
            statusChip.visibility = View.VISIBLE
        }
    }

    private fun startCameraIfReady() {
        if (!resumed || !textureView.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
            return
        }
        overlay.showFraming(getString(R.string.framing_hint))
        controller.start(selectedProfile(preferences(this)))
    }

    /**
     * The HAL pre-rotates preview buffers for the natural (portrait) display
     * orientation, so at ROTATION_0 only the aspect ratio needs correcting:
     * scale the stretched content back to its true aspect and center-crop.
     *
     * The manifest locks the activity to portrait, but Android ignores that
     * lock in multi-window/split-screen mode and on many large screens, so
     * the window can be at any rotation. For rotated windows this applies
     * the standard Camera2 TextureView transform: restore the buffer's true
     * aspect, center-crop to fill, and counter-rotate the content.
     */
    private fun configureTransform() {
        if (previewWidth == 0 || previewHeight == 0) return
        val viewWidth = textureView.width.toFloat()
        val viewHeight = textureView.height.toFloat()
        if (viewWidth == 0f || viewHeight == 0f) return
        val rotation = textureView.display?.rotation ?: Surface.ROTATION_0
        val bufferLong = maxOf(previewWidth, previewHeight).toFloat()
        val bufferShort = minOf(previewWidth, previewHeight).toFloat()
        val matrix = Matrix()
        val centerX = viewWidth / 2f
        val centerY = viewHeight / 2f
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val bufferRect = RectF(0f, 0f, bufferShort, bufferLong)
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(RectF(0f, 0f, viewWidth, viewHeight), bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(viewHeight / bufferShort, viewWidth / bufferLong)
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate(90f * (rotation - 2), centerX, centerY)
        } else {
            val scale = maxOf(viewWidth / bufferShort, viewHeight / bufferLong)
            matrix.setScale(
                bufferShort * scale / viewWidth,
                bufferLong * scale / viewHeight,
                centerX,
                centerY,
            )
            if (rotation == Surface.ROTATION_180) matrix.postRotate(180f, centerX, centerY)
        }
        textureView.setTransform(matrix)
    }

    private fun showLibraryDialog() {
        // Both the flag flips and the click that reads it run on the main
        // thread; without the guard a double-tap would stack two dialogs.
        if (libraryLoading) return
        libraryLoading = true
        val root = ScanProcessor(this).scanRoot()
        // Listing every scan directory and parsing each manifest is file
        // I/O that stalls the main thread once a library accumulates.
        Thread({
            // The whole body is guarded so an I/O failure still clears
            // libraryLoading — otherwise the button would be dead until the
            // app restarts.
            val scans = runCatching {
                root.listFiles { directory -> directory.isDirectory && File(directory, "scan.json").isFile }
                    ?.mapNotNull { directory ->
                        val manifest = File(directory, "scan.json")
                        runCatching {
                            val record = JSONObject(manifest.readText())
                            val state = when (record.optString("state")) {
                                "accepted" -> getString(R.string.scan_state_accepted)
                                "review" -> getString(R.string.scan_state_review)
                                "failed" -> getString(R.string.scan_state_failed)
                                else -> return@runCatching null
                            }
                            LibraryScan(
                                manifest,
                                "${record.getString("scan_id")} · $state",
                                record.optString("state") == "failed",
                                record.optString("error"),
                            )
                        }.getOrNull()
                    }
                    ?.sortedByDescending { it.manifest.parentFile?.name }
                    .orEmpty()
            }
            runOnUiThread {
                libraryLoading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                scans.fold(
                    onSuccess = { list ->
                        if (list.isEmpty()) {
                            showStatus(getString(R.string.no_scans))
                        } else {
                            AlertDialog.Builder(this)
                                .setTitle(R.string.library_title)
                                .setItems(list.map { it.label }.toTypedArray()) { _, index ->
                                    val scan = list[index]
                                    if (scan.failed) showRetryDialog(scan) else {
                                        startActivity(ReviewActivity.intent(this, scan.manifest))
                                    }
                                }
                                .show()
                        }
                    },
                    onFailure = { showStatus(getString(R.string.library_failed, it.message ?: it.javaClass.simpleName)) },
                )
            }
        }, "kirsch-library").start()
    }

    private data class LibraryScan(val manifest: File, val label: String, val failed: Boolean, val error: String)

    private fun showRetryDialog(scan: LibraryScan) {
        AlertDialog.Builder(this)
            .setTitle(R.string.retry_scan_title)
            .setMessage(getString(R.string.retry_scan_message, scan.error))
            .setPositiveButton(R.string.retry_scan_confirm) { _, _ ->
                pendingReviewScanId = scan.manifest.parentFile?.name
                runCatching { ScanQueue.retry(this, scan.manifest, this) }
                    .onFailure { showStatus(getString(R.string.scan_failed, it.message ?: it.javaClass.simpleName)) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        textureView = TextureView(this)
        root.addView(
            textureView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        overlay = SweepOverlayView(this)
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        statusChip = TextView(this).apply {
            setTextColor(0xFFF3EDE2.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            background = pill(0xB3151412.toInt())
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(
            statusChip,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = dp(56) },
        )

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(20), dp(24), dp(36))
        }
        libraryButton = pillButton(getString(R.string.library_button))
        settingsButton = pillButton(getString(R.string.settings_button))
        shutterButton = View(this).apply {
            background = shutterDrawable()
            contentDescription = getString(R.string.shutter_description)
            isClickable = true
            isFocusable = true
        }
        controls.addView(
            libraryButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        controls.addView(shutterButton, LinearLayout.LayoutParams(dp(80), dp(80)))
        controls.addView(
            settingsButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(
            controls,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )

        val title = TextView(this).apply {
            setText(R.string.app_name)
            setTextColor(0xCCF3EDE2.toInt())
            textSize = 15f
            letterSpacing = 0.25f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        root.addView(
            title,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                topMargin = dp(18)
                leftMargin = dp(20)
            },
        )
        setContentView(root)

        // The preview fills the window; only the chrome drawn over it moves
        // out from under the status bar, the cutout, and the gesture bar.
        SystemBars.pad(title, left = true, top = true)
        SystemBars.offsetTopMargin(statusChip)
        SystemBars.pad(controls, left = true, right = true, bottom = true)
    }

    private fun pillButton(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(0xFFF3EDE2.toInt())
        textSize = 14f
        gravity = Gravity.CENTER
        background = pill(0xB3151412.toInt())
        setPadding(dp(18), dp(10), dp(18), dp(10))
        isClickable = true
        isFocusable = true
    }

    private fun pill(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(22).toFloat()
        setColor(color)
    }

    private fun shutterDrawable(): LayerDrawable {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x00000000)
            setStroke(dp(4), 0xFFF3EDE2.toInt())
        }
        val core = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFFF3EDE2.toInt())
        }
        return LayerDrawable(arrayOf(ring, core)).apply {
            val inset = dp(10)
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
