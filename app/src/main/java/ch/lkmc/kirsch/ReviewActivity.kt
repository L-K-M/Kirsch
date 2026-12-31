package ch.lkmc.kirsch

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.method.DigitsKeyListener
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import ch.lkmc.kirsch.archival.ArchivalMetadataStore
import ch.lkmc.kirsch.archival.ScaleAuthority
import ch.lkmc.kirsch.archival.ScaleFormat
import ch.lkmc.kirsch.archival.ScaleMeasurement
import ch.lkmc.kirsch.derivative.DerivativeChain
import ch.lkmc.kirsch.derivative.DerivativeNode
import ch.lkmc.kirsch.derivative.DerivativeStore
import ch.lkmc.kirsch.derivative.DerivativeStore.Rotation
import ch.lkmc.kirsch.derivative.RestorationRecipe
import ch.lkmc.kirsch.scan.CaptureAdvice
import ch.lkmc.kirsch.scan.ScanGalleryExporter
import ch.lkmc.kirsch.scan.ScanManifestStore
import ch.lkmc.kirsch.scan.ScanShareExporter
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.opencv.core.Point

class ReviewActivity : Activity(), ReviewOperations.Listener {
    private lateinit var manifestFile: File
    private lateinit var cornerEditor: CornerEditorView
    private lateinit var scanPreview: ScanPreviewView
    private lateinit var previewDetails: TextView
    private lateinit var scaleSummary: TextView
    private lateinit var qualityAdvisory: TextView
    private lateinit var status: TextView
    private lateinit var activeOutput: TextView
    private lateinit var saveGuidance: TextView
    private lateinit var revertButton: Button
    private lateinit var saveButton: Button
    private lateinit var rotateButtons: List<Button>
    private lateinit var displayedPath: String
    private lateinit var heading: TextView
    private lateinit var editor: LinearLayout
    private lateinit var tools: LinearLayout
    private lateinit var cornerActions: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var zoomHelp: TextView
    private lateinit var saveNote: TextView
    private lateinit var progress: ProgressBar
    private lateinit var retry: Button
    private lateinit var shareButton: ImageButton
    private var sharing = false
    private var shareToken = 0
    private var correcting = false

    /** Staging hook so tests can observe a delayed share without a real share target. */
    internal var shareStager: (File, String) -> ScanShareExporter.Staged = { manifest, path ->
        ScanShareExporter(applicationContext).stage(manifest, path)
    }
    private var loaded = false
    private var failed = false
    private val editingControls = mutableListOf<View>()
    private var loadGeneration = 0
    private var operationInProgress = true
    private var editable = false
    private var restoredActive = false
    private var appliedPoints = emptyList<Point>()
    private var readyStatus = ""
    private var resumedBefore = false
    private enum class DraftPolicy { PRESERVE, RESET }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SystemBars.optIn(this)
        manifestFile = File(requireNotNull(intent.getStringExtra(EXTRA_MANIFEST)))
        correcting = savedInstanceState?.getBoolean(STATE_CORRECTING) == true
        buildUi()
        val draft = savedInstanceState?.getDoubleArray(STATE_DRAFT_CORNERS)
            ?.takeIf { it.size == 8 }
            ?.toList()?.chunked(2)?.map { Point(it[0], it[1]) }
        ReviewOperations.bind(manifestFile, this)
        loadCurrentScan(draft)
    }

    override fun onReviewOperationChanged() {
        if (!isFinishing && !isDestroyed) loadCurrentScan()
    }

    override fun onResume() {
        super.onResume()
        ReviewOperations.bind(manifestFile, this)
        // onCreate already loaded the restored draft. Later resumes may follow
        // another review instance editing or saving this same scan.
        if (resumedBefore) {
            val draft = cornerEditor.normalizedPoints().takeIf { editable && hasUnappliedCorners() }
            loadCurrentScan(draft)
        }
        resumedBefore = true
    }

    override fun onPause() {
        ReviewOperations.unbind(manifestFile, this)
        super.onPause()
    }

    private fun loadCurrentScan(fallbackDraft: List<Point>? = null) {
        val operation = ReviewOperations.snapshot(manifestFile)
        if (operation == null) {
            loadScan(pointsOverride = fallbackDraft)
            return
        }
        val result = operation.result
        if (result == null) {
            loadScan(operation.message, operation.draft)
            return
        }
        val message = result.fold(
            onSuccess = {
                if (operation.kind == ReviewOperations.Kind.SAVE) getString(R.string.scan_accepted)
                else getString(R.string.derivative_created)
            },
            onFailure = { getString(R.string.processing_failed, it.message ?: it.javaClass.simpleName) },
        )
        val draft = operation.draft.takeIf {
            result.isFailure || operation.draftPolicy == ReviewOperations.DraftPolicy.PRESERVE
        }
        loadScan(message, draft, operation.id)
    }

    private class LoadedScan(
        val bitmap: Bitmap,
        val previewBitmap: Bitmap,
        val outputPath: String,
        val pixelWidth: Int,
        val pixelHeight: Int,
        val points: List<Point>,
        val statusText: String,
        val editable: Boolean,
        val restoredLabel: String?,
        val outputLabel: String,
        val advisory: String,
        val scaleLabel: String?,
        val rotation: Int,
    )

    /**
     * Loads the manifest and the multi-megapixel working bitmap off the main
     * thread — decoding inline froze the screen on open and after every
     * task. [statusOverride] replaces the state-derived status line so task
     * results survive the reload. Must be called from the main thread.
     */
    private fun loadScan(
        statusOverride: String? = null,
        pointsOverride: List<Point>? = null,
        completedOperationId: Long? = null,
    ) {
        val generation = ++loadGeneration
        failed = false
        // Publish the result with the new image and enabled controls. A
        // correction error shown earlier would point at a disabled editor.
        if (completedOperationId == null && statusOverride != null) status.text = statusOverride
        setBusy(true)
        Thread({
            val result = runCatching(::readScan)
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != loadGeneration) {
                    // A superseded or abandoned load frees its bitmap right
                    // away instead of waiting for the GC to notice it.
                    result.getOrNull()?.bitmap?.recycle()
                    result.getOrNull()?.previewBitmap?.recycle()
                    return@runOnUiThread
                }
                result.fold(
                    onSuccess = { scan ->
                        cornerEditor.setImage(scan.bitmap, scan.rotation)
                        scanPreview.setImage(scan.previewBitmap)
                        displayedPath = scan.outputPath
                        previewDetails.text = getString(R.string.review_preview_dimensions, scan.pixelWidth, scan.pixelHeight)
                        scaleSummary.text = scan.scaleLabel.orEmpty()
                        scaleSummary.show(scan.scaleLabel != null)
                        qualityAdvisory.text = scan.advisory
                        appliedPoints = scan.points
                        cornerEditor.setNormalizedPoints(pointsOverride ?: scan.points)
                        status.text = if (scan.editable) statusOverride ?: scan.statusText else scan.statusText
                        readyStatus = scan.statusText
                        loaded = true
                        correcting = scan.editable && (hasUnappliedCorners() ||
                            (correcting && (completedOperationId == null || pointsOverride != null)))
                        editable = scan.editable
                        restoredActive = scan.restoredLabel != null
                        completedOperationId?.let { ReviewOperations.acknowledge(manifestFile, it) }
                        setBusy(ReviewOperations.snapshot(manifestFile) != null)
                        if (editable && hasUnappliedCorners()) {
                            val guidance = getString(R.string.unapplied_corners)
                            status.text = if (statusOverride == null) guidance else "$statusOverride\n$guidance"
                        }
                        activeOutput.text = scan.outputLabel
                        if (!editable) heading.text = scan.outputLabel
                    },
                    onFailure = {
                        failed = true
                        scanPreview.releaseImage()
                        cornerEditor.releaseImage()
                        scaleSummary.text = ""
                        scaleSummary.show(false)
                        setBusy(false)
                        val failure = getString(R.string.review_load_failed, loadFailureDetail(it))
                        status.text = if (statusOverride == null) failure else "$statusOverride\n$failure"
                    },
                )
                if (failed || completedOperationId != null) scroll.scrollTo(0, 0)
            }
        }, "kirsch-scan-load").start()
    }

    private fun loadFailureDetail(error: Throwable): String = when (ReviewLoadErrors.classify(error)) {
        ReviewLoadFailure.MISSING_FILE -> getString(R.string.review_load_missing_file)
        ReviewLoadFailure.DAMAGED_DATA -> getString(R.string.review_load_damaged_data)
        ReviewLoadFailure.UNREADABLE_IMAGE -> getString(R.string.review_load_unreadable_image)
        ReviewLoadFailure.UNREADABLE_FILE -> getString(R.string.review_load_unreadable_file)
        ReviewLoadFailure.INVALID_CORNERS -> getString(R.string.review_load_invalid_corners)
        ReviewLoadFailure.OUT_OF_MEMORY -> getString(R.string.review_load_out_of_memory)
        ReviewLoadFailure.UNKNOWN -> getString(R.string.review_load_unknown)
    }

    private fun readScan(): LoadedScan {
        try {
            return readScanFiles()
        } catch (error: ReviewLoadException) {
            throw error
        } catch (error: OutOfMemoryError) {
            throw ReviewLoadException(ReviewLoadFailure.OUT_OF_MEMORY, error)
        } catch (error: FileNotFoundException) {
            throw ReviewLoadException(ReviewLoadFailure.MISSING_FILE, error)
        } catch (error: IOException) {
            throw ReviewLoadException(ReviewLoadFailure.UNREADABLE_FILE, error)
        } catch (error: JSONException) {
            throw ReviewLoadException(ReviewLoadFailure.DAMAGED_DATA, error)
        } catch (error: IllegalArgumentException) {
            throw ReviewLoadException(ReviewLoadFailure.DAMAGED_DATA, error)
        }
    }

    private fun readScanFiles(): LoadedScan {
        val manifest = ScanManifestStore.read(manifestFile)
        val root = manifestFile.parentFile ?: throw ReviewLoadException(ReviewLoadFailure.MISSING_FILE)
        val workingRelative = manifest.optString("working_image_path").takeIf(String::isNotBlank)
            ?: throw ReviewLoadException(ReviewLoadFailure.DAMAGED_DATA)
        val working = File(root, workingRelative)
        if (!working.isFile) throw ReviewLoadException(ReviewLoadFailure.MISSING_FILE)
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(working, 1800) }
        val bitmap = BitmapFactory.decodeFile(working.absolutePath, options)
            ?: throw ReviewLoadException(ReviewLoadFailure.UNREADABLE_IMAGE)
        var previewBitmap: Bitmap? = null
        try {
            val accepted = manifest.optString("state") == "accepted"
            val extensions = manifest.optJSONObject("extensions")
            val manifestPreview = manifest.optString("preview_path").takeIf(String::isNotBlank)
            val outputPath = (if (accepted) {
                extensions?.optString("gallery_source_path")?.takeIf(String::isNotBlank)
            } else {
                null
            }) ?: manifestPreview ?: throw ReviewLoadException(ReviewLoadFailure.DAMAGED_DATA)
            val output = File(root, outputPath)
            if (!output.isFile) throw ReviewLoadException(ReviewLoadFailure.MISSING_FILE)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(output.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw ReviewLoadException(ReviewLoadFailure.UNREADABLE_IMAGE)
            }
            val previewOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize(output, 3000) }
            val decodedPreview = BitmapFactory.decodeFile(output.absolutePath, previewOptions)
                ?: throw ReviewLoadException(ReviewLoadFailure.UNREADABLE_IMAGE)
            previewBitmap = decodedPreview
            val quadRecord = manifest.optJSONObject(if (manifest.has("manual_quad")) "manual_quad" else "selected_quad")
                ?: throw ReviewLoadException(ReviewLoadFailure.DAMAGED_DATA)
            val selected = quadRecord.optJSONArray("normalized_points")
                ?: throw ReviewLoadException(ReviewLoadFailure.DAMAGED_DATA)
            val points = (0 until selected.length()).map { index ->
                val point = selected.optJSONArray(index)
                    ?: throw ReviewLoadException(ReviewLoadFailure.INVALID_CORNERS)
                if (point.length() < 2) throw ReviewLoadException(ReviewLoadFailure.INVALID_CORNERS)
                Point(point.optDouble(0, Double.NaN), point.optDouble(1, Double.NaN))
            }
            if (points.size != 4 || points.any {
                    !it.x.isFinite() || !it.y.isFinite() || it.x !in 0.0..1.0 || it.y !in 0.0..1.0
                }) {
                throw ReviewLoadException(ReviewLoadFailure.INVALID_CORNERS)
            }
            val exported = manifest.optJSONObject("extensions")?.has("gallery_uri") == true
            val restoredLabel = activeRecipe(manifest, outputPath)
            val statusText = if (accepted && exported) {
                getString(R.string.scan_accepted)
            } else if (accepted) {
                // Accepted before the photo-library export existed: locked, but
                // never claimed to be in the gallery.
                getString(R.string.scan_locked)
            } else {
                getString(if (manifest.optBoolean("used_fusion")) R.string.review_output_fused else R.string.review_output_single)
            }
            return LoadedScan(
                bitmap,
                decodedPreview,
                outputPath,
                bounds.outWidth,
                bounds.outHeight,
                points,
                statusText,
                manifest.optString("state") == "review",
                restoredLabel,
                activeOutputLabel(manifest, outputPath, restoredLabel),
                buildList {
                    if (manifest.has("auto_crop_detected") && !manifest.optBoolean("auto_crop_detected") && !manifest.has("manual_quad")) {
                        add(getString(if (accepted) R.string.review_uncropped_saved_warning else R.string.review_uncropped_warning))
                    }
                    if (!manifest.optBoolean("used_fusion") && manifest.optString("fusion_failure").isNotBlank()) {
                        add(getString(if (accepted) R.string.review_fusion_saved_warning else R.string.review_fusion_warning))
                    }
                    val advice = manifest.optJSONArray("capture_advice") ?: JSONArray()
                    (0 until advice.length()).mapNotNull { CaptureAdvice.fromManifest(advice.optString(it)) }.forEach {
                        add(getString(when (it) {
                            CaptureAdvice.BLURRED -> R.string.review_advice_blurred
                            CaptureAdvice.FINISH_SWEEP -> R.string.review_advice_finish_sweep
                        }))
                    }
                }.joinToString("\n\n"),
                archivalScaleLabel(manifest),
                manifest.optInt("output_rotation_quarter_turns"),
            )
        } catch (error: Throwable) {
            bitmap.recycle()
            previewBitmap?.recycle()
            throw error
        }
    }

    private fun archivalScaleLabel(manifest: JSONObject): String? {
        val scale = manifest.optJSONObject("archival_scale") ?: return null
        if (ArchivalMetadataStore.recordedAuthority(scale) == null) return null
        val width = scale.optDouble("physical_width_mm", Double.NaN)
        val height = scale.optDouble("physical_height_mm", Double.NaN)
        val ppiX = scale.optDouble("sampling_frequency_ppi_x", Double.NaN)
        val ppiY = scale.optDouble("sampling_frequency_ppi_y", Double.NaN)
        if (!width.isFinite() || width <= 0 || !height.isFinite() || height <= 0) return null
        if (!ppiX.isFinite() || ppiX <= 0 || !ppiY.isFinite() || ppiY <= 0) return null
        return getString(
            R.string.review_scale_summary,
            ScaleFormat.millimetres(width),
            ScaleFormat.millimetres(height),
            ScaleFormat.ppi(ppiX, ppiY),
        )
    }

    /** The restoration chain label of the active output, or null when it is unrestored. */
    private fun activeRecipe(manifest: JSONObject, preview: String): String? {
        val derivatives = manifest.optJSONArray("derivatives") ?: return null
        val nodes = (0 until derivatives.length()).mapNotNull { index ->
            val entry = derivatives.optJSONObject(index) ?: return@mapNotNull null
            val path = entry.optString("path")
            if (path.isBlank()) return@mapNotNull null
            DerivativeNode(
                path,
                entry.optString("kind"),
                entry.optString("recipe"),
                entry.optString("parent_path").takeIf(String::isNotBlank),
            )
        }
        val recipes = DerivativeChain.restorationRecipes(nodes, preview)
        if (recipes.isEmpty()) return null
        return recipes.map(::restorationLabel).distinct().joinToString(" · ")
    }

    private fun activeOutputLabel(manifest: JSONObject, preview: String, restoredLabel: String?): String {
        if (restoredLabel != null) return getString(R.string.active_output_restored, restoredLabel)
        val derivatives = manifest.optJSONArray("derivatives")
        if (derivatives != null) {
            for (index in derivatives.length() - 1 downTo 0) {
                val entry = derivatives.optJSONObject(index) ?: continue
                if (entry.optString("path") != preview) continue
                if (Rotation.entries.any { it.recipe == entry.optString("recipe") }) return getString(R.string.rotated_copy)
                if (entry.optString("recipe") == "manual-rectification") {
                    return getString(R.string.active_output_corrected)
                }
                break
            }
        }
        return getString(R.string.active_output_master)
    }

    private fun buildUi() {
        val content = column().apply { setPadding(dp(16), 0, dp(16), dp(16)) }
        status = label(Type.NOTE, getString(R.string.loading_scan)).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        retry = action(R.string.retry).apply { setOnClickListener { loadCurrentScan() } }
        scanPreview = ScanPreviewView(this).apply {
            background = rounded(R.color.camera, 16)
            clipToOutline = true
        }
        content.append(scanPreview)
        previewDetails = label(Type.NOTE).apply { gravity = Gravity.END }
        val metadata = if (resources.configuration.screenWidthDp / resources.configuration.fontScale >= 340) {
            row().apply {
                fill(status)
                addView(previewDetails)
            }
        } else {
            column().apply {
                append(status)
                previewDetails.gravity = Gravity.START
                append(previewDetails, 4)
            }
        }
        content.append(metadata, 10)
        scaleSummary = label(Type.NOTE).apply {
            setCompoundDrawablesRelative(symbol(R.drawable.ic_ruler, R.color.muted, 18), null, null, null)
            compoundDrawablePadding = dp(8)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            show(false)
        }
        content.append(scaleSummary, 8)
        content.append(retry, 16)
        qualityAdvisory = label(Type.NOTE, color = R.color.accent).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(R.color.tint, 16)
            setCompoundDrawablesRelative(symbol(R.drawable.ic_alert, R.color.accent, 20), null, null, null)
            compoundDrawablePadding = dp(12)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.append(qualityAdvisory, 12)
        tools = column()
        fun rotateTool(title: Int, icon: Int, rotation: Rotation) = tool(title, icon) {
            if (hasUnappliedCorners()) return@tool
            val scanManifest = manifestFile
            runTask(getString(R.string.rotating_scan), DraftPolicy.RESET) {
                DerivativeStore.createRotation(scanManifest, rotation).file
            }
        }
        rotateButtons = listOf(
            rotateTool(R.string.rotate_left, R.drawable.ic_rotate_left, Rotation.LEFT),
            rotateTool(R.string.rotate_right, R.drawable.ic_rotate, Rotation.RIGHT),
        )
        val buttons = listOf(
            tool(R.string.review_corners_section, R.drawable.ic_corners) { changeEditor(true) },
            tool(R.string.review_enhance_section, R.drawable.ic_enhance) { showEnhancements() },
            tool(R.string.archival_scale, R.drawable.ic_ruler) { showArchivalScaleDialog() },
        )
        val labelSpace = resources.configuration.screenWidthDp / resources.configuration.fontScale
        val rows = when {
            labelSpace >= 510 -> listOf(rotateButtons + buttons)
            labelSpace >= 285 -> listOf(rotateButtons, buttons)
            labelSpace >= 200 -> listOf(rotateButtons) + buttons.chunked(2)
            else -> (rotateButtons + buttons).chunked(1)
        }
        rows.forEach { group ->
            tools.append(row().apply {
                group.forEachIndexed { index, button ->
                    if (index != 0) addView(View(context), dp(4), 1)
                    fill(button)
                }
            }, 4)
        }
        revertButton = action(R.string.revert_to_unrestored).apply {
            setOnClickListener {
                val scanManifest = manifestFile
                runTask(getString(R.string.reverting_to_unrestored)) {
                    DerivativeStore.revertToUnrestored(scanManifest).file
                }
            }
        }
        tools.append(revertButton, 8)
        content.append(tools, 12)
        zoomHelp = label(Type.NOTE, getString(R.string.review_preview_help)).apply { gravity = Gravity.CENTER }
        scanPreview.onZoomChanged = { zoom ->
            zoomHelp.text = if (zoom <= 1f) {
                getString(R.string.review_preview_help)
            } else {
                getString(R.string.review_preview_help_zoomed, zoom)
            }
        }
        content.append(zoomHelp, 8)

        cornerEditor = CornerEditorView(this).apply {
            onCornersChanged = {
                setBusy(operationInProgress)
                // Moving the instructions above a handle during a drag changes
                // its screen coordinates. Keep draft feedback in the footer.
                if (status.text != readyStatus) status.text = readyStatus
            }
        }
        editor = column().apply {
            append(label(Type.BODY, getString(R.string.corner_editor_help)), bottom = 16)
            append(cornerEditor)
        }
        content.append(editor, 12)

        val footer = column().apply { setPadding(dp(20), dp(8), dp(20), dp(12)) }
        activeOutput = label(Type.LABEL).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        footer.append(activeOutput, bottom = 8)
        saveGuidance = label(Type.NOTE, getString(R.string.review_apply_before_save), R.color.accent).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        footer.append(saveGuidance, bottom = 8)
        cornerActions = row().apply {
            val cancel = action(R.string.cancel_corners).apply { setOnClickListener { leaveEditor() } }
            val apply = action(R.string.apply_manual_corners, primary = true).apply {
                setOnClickListener {
                    val points = cornerEditor.normalizedPoints()
                    val scanManifest = manifestFile
                    runTask(getString(R.string.applying_manual_corners), DraftPolicy.RESET) {
                        DerivativeStore.createManualRectification(scanManifest, points).file
                    }
                }
            }
            editingControls.addAll(listOf(cancel, apply))
            fill(cancel)
            addView(View(context), dp(8), 1)
            fill(apply)
        }
        footer.append(cornerActions)
        saveButton = action(R.string.accept_scan, primary = true).apply { setOnClickListener { saveScan() } }
        footer.append(saveButton)
        saveNote = label(Type.NOTE, getString(R.string.review_save_caption)).apply { gravity = Gravity.CENTER }
        if (resources.configuration.screenHeightDp / resources.configuration.fontScale > 650) {
            footer.append(saveNote, 8)
        } else {
            content.append(saveNote, 12)
        }
        scroll = ScrollView(this).apply { addView(readingWidth(content)) }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        val root = column()
        heading = label(Type.TITLE, getString(R.string.review_title))
        shareButton = ImageButton(this).apply {
            setImageDrawable(symbol(R.drawable.ic_share))
            background = pressable(android.R.color.transparent, 24)
            contentDescription = getString(R.string.share_scan)
            setOnClickListener { shareScan() }
        }
        val bar = topBar(R.string.review_title, heading) { leaveEditor() }
        bar.addView(shareButton, dp(48), dp(48))
        root.append(readingWidth(bar))
        root.addView(progress, ViewGroup.LayoutParams.MATCH_PARENT, dp(4))
        root.fill(scroll)
        root.append(readingWidth(footer))
        SystemBars.pad(root, left = true, top = true, right = true, bottom = true, includeIme = true)
        setContentView(root)
    }

    private fun tool(title: Int, icon: Int, click: () -> Unit) = action(title).apply {
        style(Type.NOTE, R.color.ink)
        setPadding(dp(4), dp(12), dp(4), dp(12))
        background = pressable(R.color.surface, 18)
        setCompoundDrawables(null, symbol(icon), null, null)
        compoundDrawablePadding = dp(6)
        setOnClickListener { click() }
        editingControls.add(this)
    }

    private fun showEnhancements() {
        val list = column().apply { setPadding(dp(12), dp(8), dp(12), 0) }
        list.append(label(Type.NOTE, getString(R.string.review_enhance_caption)).apply {
            setPadding(dp(16), 0, dp(16), dp(12))
        })
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.review_enhance_section)
            .setView(ScrollView(this).apply { addView(list) })
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        RestorationRecipe.entries.forEach { recipe ->
            val description = when (recipe) {
                RestorationRecipe.DESCREEN -> R.string.enhance_descreen
                RestorationRecipe.DUST_SCRATCH -> R.string.enhance_dust
                RestorationRecipe.FADE -> R.string.enhance_fade
                RestorationRecipe.CLASSICAL_UPSCALE -> R.string.enhance_upscale
            }
            list.append(option(recipe.label, getString(description)) {
                dialog.dismiss()
                val scanManifest = manifestFile
                runTask(getString(R.string.processing_recipe, recipe.label)) {
                    DerivativeStore.createRestoration(scanManifest, recipe).file
                }
            })
        }
        dialog.show()
    }

    private fun changeEditor(open: Boolean) {
        correcting = open
        setBusy(operationInProgress)
        scroll.scrollTo(0, 0)
        scroll.alpha = 0.65f
        scroll.animate().alpha(1f).setDuration(160).start()
    }

    private fun leaveEditor() {
        if (!correcting || operationInProgress || failed) {
            finish()
            return
        }
        fun cancel() {
            cornerEditor.setNormalizedPoints(appliedPoints)
            status.text = readyStatus
            changeEditor(false)
        }
        if (!hasUnappliedCorners()) {
            cancel()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.discard_title)
            .setPositiveButton(R.string.discard) { _, _ -> cancel() }
            .setNegativeButton(R.string.keep_editing, null)
            .show()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (correcting) leaveEditor() else super.onBackPressed()
    }

    private fun runTask(message: String, draftPolicy: DraftPolicy = DraftPolicy.PRESERVE, operation: () -> File) {
        if (operationInProgress || sharing || !editable || failed) return
        val draft = cornerEditor.normalizedPoints()
        status.text = message
        setBusy(true)
        scroll.scrollTo(0, 0)
        ReviewOperations.start(
            manifestFile, message, draft,
            if (draftPolicy == DraftPolicy.RESET) ReviewOperations.DraftPolicy.RESET else ReviewOperations.DraftPolicy.PRESERVE,
            ReviewOperations.Kind.DERIVATIVE, operation,
        )
    }

    private fun restorationLabel(recipe: String): String =
        RestorationRecipe.entries.firstOrNull { it.id == recipe }?.label
            ?: if (Rotation.entries.any { it.recipe == recipe }) getString(R.string.rotated_copy) else recipe

    private fun saveScan() {
        if (operationInProgress || sharing || !editable || failed || correcting || hasUnappliedCorners()) return
        // Pin the immutable JPEG that was decoded for this preview. A later
        // manifest read could pick up another review window's edit.
        val path = displayedPath
        val message = getString(R.string.saving_scan)
        status.text = message
        setBusy(true)
        scroll.scrollTo(0, 0)
        val scanManifest = manifestFile
        val exporter = ScanGalleryExporter(applicationContext)
        ReviewOperations.start(
            scanManifest, message, cornerEditor.normalizedPoints(), ReviewOperations.DraftPolicy.PRESERVE,
            ReviewOperations.Kind.SAVE,
        ) { exporter.save(scanManifest, path) }
    }

    private fun shareScan() {
        if (sharing || operationInProgress || failed || !loaded || correcting) return
        val path = displayedPath
        val scanManifest = manifestFile
        val generation = ++shareToken
        val loadAtStart = loadGeneration
        sharing = true
        setBusy(operationInProgress)
        status.text = getString(R.string.preparing_share)
        Thread({
            val result = runCatching { shareStager(scanManifest, path) }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    result.getOrNull()?.file?.delete()
                    return@runOnUiThread
                }
                if (generation != shareToken || loadAtStart != loadGeneration) {
                    result.getOrNull()?.file?.delete()
                    sharing = false
                    setBusy(operationInProgress)
                    return@runOnUiThread
                }
                sharing = false
                setBusy(operationInProgress)
                result.fold(
                    onSuccess = { staged ->
                        status.text = readyStatus
                        launchShare(staged.uri)
                    },
                    onFailure = { error ->
                        status.text = shareFailureMessage(error)
                    },
                )
            }
        }, "kirsch-share-export").start()
    }

    private fun shareFailureMessage(error: Throwable): String {
        val message = error.message?.trim().orEmpty()
        val safe = message.isNotEmpty() && !message.contains('/') && !message.contains('\\')
        return if (safe) getString(R.string.share_failed, message) else getString(R.string.share_failed_generic)
    }

    private fun launchShare(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(getString(R.string.share_scan), uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, getString(R.string.share_scan_title)).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(chooser) }.onFailure { error ->
            status.text = shareFailureMessage(error)
        }
    }

    private fun showArchivalScaleDialog() {
        createArchivalScaleDialog()
    }

    internal fun createArchivalScaleDialog(): AlertDialog {
        val existing = runCatching {
            ScanManifestStore.read(manifestFile).optJSONObject("archival_scale")
        }.getOrNull()
        val form = column().apply { setPadding(dp(20), dp(8), dp(20), dp(12)) }
        form.append(label(Type.NOTE, getString(R.string.review_scale_caption)))
        fun dimension(title: Int) = field().apply {
            // The default numeric listener can silently strip a pasted comma
            // before millimetres() gets a chance to normalize it.
            keyListener = DigitsKeyListener.getInstance("0123456789.,")
            setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
            form.addField(title, this)
        }
        val width = dimension(R.string.width_mm)
        val height = dimension(R.string.height_mm)
        val authority = CheckBox(this).apply {
            style(Type.BODY)
            minHeight = dp(48)
            setText(R.string.coplanar_target)
        }
        form.append(authority, 12)
        val target = field()
        val targetRow = column().apply {
            addField(R.string.target_id_optional, target)
            show(false)
        }
        form.append(targetRow)
        if (existing != null) {
            val existingWidth = existing.optDouble("physical_width_mm", Double.NaN)
            if (existingWidth.isFinite() && existingWidth > 0) width.setText(ScaleFormat.editableMillimetres(existingWidth))
            val existingHeight = existing.optDouble("physical_height_mm", Double.NaN)
            if (existingHeight.isFinite() && existingHeight > 0) height.setText(ScaleFormat.editableMillimetres(existingHeight))
            val coplanar = existing.optString("authority") == ScaleAuthority.COPLANAR_TARGET.manifestValue
            authority.isChecked = coplanar
            targetRow.show(coplanar)
            target.setText(existing.optString("target_id"))
        }
        authority.setOnCheckedChangeListener { _, checked -> targetRow.show(checked) }
        val failure = label(Type.NOTE, color = R.color.problem).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            show(false)
        }
        form.append(failure, 8)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.archival_scale)
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton(if (existing != null) R.string.update_scale else R.string.record_scale, null)
            .setNeutralButton(R.string.remove_scale, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).show(existing != null)
        if (existing != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                confirmRemoveScale(dialog, failure)
            }
        }
        fun EditText.millimetres(): Double? {
            val value = text.toString().trim().replace(',', '.').toDoubleOrNull()
            if (value != null && value.isFinite() && value > 0) return value
            requestFocus()
            error = getString(R.string.invalid_dimensions)
            return null
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val w = width.millimetres() ?: return@setOnClickListener
            val h = height.millimetres() ?: return@setOnClickListener
            val id = target.text.toString().trim().takeIf { authority.isChecked }
            if (id != null && id.isBlank()) {
                target.requestFocus()
                target.error = getString(R.string.target_required)
                return@setOnClickListener
            }
            val source = if (id == null) ScaleAuthority.CONFIRMED_DIMENSIONS else ScaleAuthority.COPLANAR_TARGET
            runCatching { ArchivalMetadataStore.record(manifestFile, w, h, source, id) }.fold(
                onSuccess = { measurement ->
                    dialog.dismiss()
                    status.text = getString(R.string.scale_recorded, measurement.ppiX, measurement.ppiY)
                    updateScaleSummary(measurement)
                    scroll.scrollTo(0, 0)
                },
                onFailure = { error ->
                    failure.show(true)
                    failure.text = getString(R.string.processing_failed, error.message ?: getString(R.string.invalid_dimensions))
                },
            )
        }
        return dialog
    }

    private fun updateScaleSummary(measurement: ScaleMeasurement?) {
        scaleSummary.text = measurement?.let {
            getString(
                R.string.review_scale_summary,
                ScaleFormat.millimetres(it.physicalWidthMm),
                ScaleFormat.millimetres(it.physicalHeightMm),
                ScaleFormat.ppi(it.ppiX, it.ppiY),
            )
        }.orEmpty()
        scaleSummary.show(measurement != null)
    }

    private fun confirmRemoveScale(formDialog: AlertDialog, failure: TextView) {
        AlertDialog.Builder(this)
            .setTitle(R.string.remove_scale_title)
            .setMessage(R.string.remove_scale_message)
            .setPositiveButton(R.string.remove_scale) { _, _ ->
                runCatching { ArchivalMetadataStore.clear(manifestFile) }.fold(
                    onSuccess = {
                        formDialog.dismiss()
                        updateScaleSummary(null)
                        status.text = getString(R.string.scale_removed)
                        scroll.scrollTo(0, 0)
                    },
                    onFailure = { error ->
                        failure.show(true)
                        failure.text = getString(R.string.processing_failed, error.message ?: getString(R.string.invalid_dimensions))
                    },
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun sampleSize(file: File, maximumDimension: Int): Int {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maximumDimension) sample *= 2
        return sample
    }

    private fun setBusy(busy: Boolean) {
        operationInProgress = busy
        val working = busy || sharing
        val ready = loaded && !failed
        val canEdit = ready && editable
        val draft = hasUnappliedCorners()
        val editing = canEdit && correcting
        progress.visibility = if (working) View.VISIBLE else View.INVISIBLE
        retry.isEnabled = failed && !working
        retry.show(failed)
        scanPreview.show(ready && !editing)
        previewDetails.show(ready && !editing)
        zoomHelp.show(ready && !editing)
        qualityAdvisory.show(ready && !editing && qualityAdvisory.text.isNotEmpty())
        tools.show(canEdit && !editing)
        editor.show(editing)
        cornerActions.show(editing)
        saveGuidance.show(editing && draft)
        saveNote.show(canEdit && !editing)
        activeOutput.show(canEdit && !editing)
        if (canEdit) {
            val title = getString(if (editing) R.string.adjust_corners else R.string.review_title)
            if (heading.text != title) heading.text = title
        }
        revertButton.show(canEdit && restoredActive)
        shareButton.show(ready && !editing)
        shareButton.isEnabled = !working && ready && !editing
        shareButton.alpha = if (shareButton.isEnabled) 1f else 0.4f
        saveButton.show(canEdit && !editing)
        editingControls.forEach {
            it.isEnabled = !working && canEdit
            it.alpha = if (working) 0.55f else 1f
        }
        status.setTextColor(getColor(when {
            failed -> R.color.problem
            ready && !editable -> R.color.success
            else -> R.color.muted
        }))
        cornerEditor.isEnabled = !working && canEdit
        revertButton.isEnabled = !working && canEdit && restoredActive
        saveButton.isEnabled = !working && canEdit && !draft && !editing
        rotateButtons.forEach { it.isEnabled = !working && canEdit && !draft }
    }

    private fun hasUnappliedCorners(): Boolean {
        val current = cornerEditor.normalizedPoints()
        if (appliedPoints.size != current.size) return false
        return current.zip(appliedPoints).any { (first, second) -> abs(first.x - second.x) > 0.000001 || abs(first.y - second.y) > 0.000001 }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CORRECTING, correcting)
        if (editable) outState.putDoubleArray(STATE_DRAFT_CORNERS, cornerEditor.normalizedPoints().flatMap { listOf(it.x, it.y) }.toDoubleArray())
    }

    override fun onDestroy() {
        ++loadGeneration
        ReviewOperations.unbind(manifestFile, this)
        scanPreview.releaseImage()
        cornerEditor.releaseImage()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_MANIFEST = "scanManifest"
        private const val STATE_CORRECTING = "correcting"
        private const val STATE_DRAFT_CORNERS = "draftCorners"
        fun intent(context: Context, manifest: File): Intent =
            Intent(context, ReviewActivity::class.java).putExtra(EXTRA_MANIFEST, manifest.absolutePath)
    }
}
