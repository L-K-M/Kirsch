package ch.lkmc.kirsch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.style.ImageSpan
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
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
    private var hintText = 0
    private var previewWidth = 0
    private var previewHeight = 0
    private var pendingReviewScanId: String? = null
    private lateinit var modeButton: TextView
    private lateinit var hint: TextView
    private lateinit var permissionView: View
    private lateinit var allowButton: TextView
    private var cameraReady = false
    private var permissionRequested = false
    private var library: AlertDialog? = null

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
        libraryButton.setOnClickListener {
            library = showLibrary(onDismiss = { library = null }) { scan ->
                if (scan.failed) showRetryDialog(scan)
                else startActivity(ReviewActivity.intent(this, scan.manifest))
            }
        }
        modeButton.setOnClickListener {
            chooseCaptureMode { startCameraIfReady() }
        }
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
                library?.dismiss()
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
        library?.dismiss()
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
            showPermission()
        }
    }

    private fun startScan() {
        val printId = preferences(this).getString(PREF_PRINT_ID, null)
            ?.takeIf(String::isNotBlank)
            ?: getString(R.string.unassigned_print_id)
        statusChip.show(false)
        shutterButton.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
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
            refreshControls()
        }
    }

    override fun onSweepProgress(progress: Float, keptFrames: Int, directions: FloatArray) {
        runOnUiThread {
            if (isFinishing || isDestroyed || !capturing) return@runOnUiThread
            if (keptFrames == 0) {
                showStatus(getString(R.string.sweep_hold_still))
                return@runOnUiThread
            }
            if (statusChip.text == getString(R.string.sweep_hold_still)) statusChip.show(false)
            overlay.showSweeping()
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
            // Before the first view is kept the screen asks to hold still;
            // the prompt appears, and is spoken, with the ring.
            if (sweeping) showSweepHint()
        }
    }

    private fun showSweepHint() {
        setHint(if (sweepTooFast) R.string.sweep_slow_down else R.string.sweep_hint, warning = sweepTooFast)
        hint.show(statusChip.visibility != View.VISIBLE)
    }

    /**
     * Sets the instruction under the viewfinder only when it changes, because
     * the hint is a polite live region and screen readers speak each change.
     * [warning] marks a prompt that needs action with the alert symbol as well
     * as colour.
     */
    private fun setHint(text: Int, warning: Boolean = false) {
        if (hintText == text) return
        hintText = text
        hint.text = SpannableStringBuilder().apply {
            if (warning) {
                append(" ", ImageSpan(symbol(R.drawable.ic_alert, R.color.gold, 20), ImageSpan.ALIGN_CENTER), 0)
                append("  ")
            }
            append(getString(text))
        }
        hint.setTextColor(getColor(if (warning) R.color.gold else R.color.paper))
    }

    override fun onPreviewConfigured(width: Int, height: Int) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (!resumed) return@runOnUiThread
            cameraReady = true
            if (statusChip.text == getString(R.string.camera_starting)) statusChip.show(false)
            refreshControls()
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
            if (!capturing) showStatus(getString(R.string.scan_ready))
            if (resumed && !capturing && scanId != null && scanId == pendingReviewScanId) {
                pendingReviewScanId = null
                library?.dismiss()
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
            hint.show(false)
            statusChip.text = message
            statusChip.visibility = View.VISIBLE
        }
    }

    private fun refreshControls() {
        shutterButton.isEnabled = cameraReady && !capturing
        shutterButton.alpha = if (shutterButton.isEnabled) 1f else 0.38f
        listOf(libraryButton, settingsButton, modeButton).forEach {
            it.isEnabled = !capturing
            it.alpha = if (capturing) 0.45f else 1f
        }
        if (cameraReady && !capturing) overlay.showFraming() else overlay.hide()
        setHint(R.string.framing_hint)
        hint.show(cameraReady && !capturing && statusChip.visibility != View.VISIBLE)
    }

    private fun showPermission() {
        val canAsk = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        permissionView.show(true)
        allowButton.setText(if (canAsk) R.string.camera_allow else R.string.camera_settings)
        allowButton.setOnClickListener {
            if (canAsk) requestCamera() else {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
    }

    private fun requestCamera() {
        permissionRequested = true
        requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
    }

    private fun startCameraIfReady() {
        if (!resumed || !textureView.isAvailable) return
        val profile = selectedProfile(preferences(this))
        modeButton.setText(profile.shortName)
        cameraReady = false
        statusChip.show(false)
        refreshControls()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (permissionRequested) showPermission() else requestCamera()
            return
        }
        permissionView.show(false)
        showStatus(getString(R.string.camera_starting))
        controller.start(profile)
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
        val root = column().apply { setBackgroundColor(getColor(R.color.camera)) }
        val compact = resources.configuration.screenHeightDp < 600
        val header = row().apply {
            setPadding(dp(20), dp(if (compact) 0 else 8), dp(16), dp(if (compact) 0 else 8))
        }
        val brand = label(Type.TITLE, getString(R.string.app_name), R.color.paper)
        brand.compoundDrawablePadding = dp(10)
        brand.setCompoundDrawablesRelative(symbol(R.drawable.ic_frame, R.color.gold, 26), null, null, null)
        modeButton = label(Type.ACTION, color = R.color.gold).apply {
            background = pressable(R.color.camera_surface, 28, R.color.paper)
            minHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(12), dp(8))
            compoundDrawablePadding = dp(6)
            setCompoundDrawablesRelative(null, null, symbol(R.drawable.ic_down, R.color.gold, 18), null)
            isFocusable = true
        }
        if (resources.configuration.screenWidthDp / resources.configuration.fontScale < 310) {
            brand.setCompoundDrawables(null, null, null, null)
            brand.textSize = 20f
            modeButton.textSize = 13f
        }
        header.addView(brand)
        header.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
        header.addView(modeButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(12) })
        root.append(header)

        textureView = TextureView(this)
        overlay = SweepOverlayView(this)
        val finder = FrameLayout(this).apply {
            background = rounded(R.color.camera_surface, 28)
            clipToOutline = true
            addView(textureView)
            addView(this@MainActivity.overlay)
        }
        val permission = column().apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        permission.append(label(Type.SECTION, getString(R.string.camera_permission_needed), R.color.paper).apply {
            gravity = Gravity.CENTER
        }, bottom = 16)
        allowButton = action(R.string.camera_allow, primary = true)
        permission.addView(allowButton, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        permissionView = ScrollView(this).apply {
            addView(permission)
            isFillViewport = true
            show(false)
        }
        finder.addView(permissionView)
        root.fill(finder)

        fun instruction(color: Int) = label(Type.ACTION, color = color).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            show(false)
        }
        hint = instruction(R.color.paper)
        statusChip = instruction(R.color.gold)
        val messages = FrameLayout(this).apply {
            minimumHeight = dp(if (compact) 36 else 56)
            listOf(hint, statusChip).forEach {
                addView(it, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
                ))
            }
        }
        root.append(object : ScrollView(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(
                    dp(if (compact) 76 else 120), MeasureSpec.AT_MOST,
                ))
            }
        }.apply { addView(messages) })
        val controls = row().apply {
            setPadding(dp(8), 0, dp(8), dp(if (compact) 4 else 20))
        }
        libraryButton = shortcut(R.string.library_button, R.drawable.ic_library)
        settingsButton = shortcut(R.string.settings_button, R.drawable.ic_settings)
        shutterButton = ImageView(this).apply {
            background = shutterDrawable()
            contentDescription = getString(R.string.shutter_description)
            isClickable = true
            isFocusable = true
        }
        controls.fill(libraryButton)
        val diameter = dp(if (compact) 68 else 84)
        controls.addView(shutterButton, diameter, diameter)
        controls.fill(settingsButton)
        root.append(readingWidth(controls, 480))
        SystemBars.pad(root, left = true, top = true, right = true, bottom = true)
        refreshControls()
        setContentView(root)
    }

    private fun shortcut(title: Int, icon: Int) = label(Type.NOTE, getString(title), R.color.paper).apply {
        gravity = Gravity.CENTER
        isFocusable = true
        setPadding(dp(4), dp(8), dp(4), dp(8))
        setCompoundDrawables(null, symbol(icon, R.color.paper, 26), null, null)
        compoundDrawablePadding = dp(6)
        background = pressable(android.R.color.transparent, 36, R.color.paper)
    }

    private fun shutterDrawable(): RippleDrawable {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(3), getColor(R.color.gold))
        }
        val core = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(getColor(R.color.gold))
        }
        val disc = LayerDrawable(arrayOf(ring, core)).apply {
            val inset = dp(8)
            setLayerInset(1, inset, inset, inset, inset)
        }
        return RippleDrawable(android.content.res.ColorStateList.valueOf(0x48000000), disc, null)
    }
}
