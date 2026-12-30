package ch.lkmc.kirsch

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import ch.lkmc.kirsch.derivative.DerivativeStore
import ch.lkmc.kirsch.scan.ScanGalleryExporter
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.Point

/** Exercises the actual decoded preview, not only the manifest selection rule. */
@Suppress("DEPRECATION")
class ReviewActivityTest : InstrumentationTestCase() {
    private var activity: Activity? = null
    private lateinit var directory: File

    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "review-test-${System.nanoTime()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
        instrumentation.waitForIdleSync()
        directory.deleteRecursively()
        super.tearDown()
    }

    fun testDisplaysFinishedScanRatherThanCornerEditingSource() {
        val manifest = createScan("review")
        openScan(manifest)

        assertPreviewColor(Color.RED)
        editCorners()
        instrumentation.runOnMainSync {
            val editor = requireNotNull(findView(requireNotNull(activity).window.decorView, CornerEditorView::class.java))
            assertTrue(editor.isEnabled)
            val image = Bitmap.createBitmap(editor.width, editor.height, Bitmap.Config.ARGB_8888)
            editor.draw(Canvas(image))
            assertEquals(Color.BLUE, image.getPixel(editor.width / 2, editor.height / 2))
            image.recycle()
        }
    }

    fun testAcceptedScanDisplaysTheVersionActuallySaved() {
        val manifest = createScan("accepted")
        openScan(manifest)

        assertPreviewColor(Color.GREEN)
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            assertFalse(editor.isEnabled)
            val save = descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
            assertFalse(save.isEnabled)
        }
    }

    fun testUncertainCropAndFusionAreExplainedBeforeSaving() {
        val manifest = createScan("review")
        val record = JSONObject(manifest.readText())
            .put("auto_crop_detected", false)
            .put("fusion_failure", "insufficient-registration")
        manifest.writeText(record.toString())
        openScan(manifest)

        instrumentation.runOnMainSync {
            val texts = descendants(requireNotNull(activity).window.decorView).filterIsInstance<TextView>()
                .map { it.text.toString() }
            assertTrue(texts.any { it.contains(instrumentation.targetContext.getString(R.string.review_uncropped_warning)) })
            assertTrue(texts.any { it.contains(instrumentation.targetContext.getString(R.string.review_fusion_warning)) })
        }
    }

    fun testCaptureAdviceExplainsHowToGetABetterScan() {
        val manifest = createScan("review")
        val record = JSONObject(manifest.readText())
            .put("fusion_failure", "Fewer than three frames passed registration")
            .put("capture_advice", org.json.JSONArray(listOf("move_slower", "finish_sweep", "unknown_future_value")))
        manifest.writeText(record.toString())
        openScan(manifest)

        instrumentation.runOnMainSync {
            val texts = descendants(requireNotNull(activity).window.decorView).filterIsInstance<TextView>()
                .map { it.text.toString() }
            val context = instrumentation.targetContext
            assertTrue(texts.any { it.contains(context.getString(R.string.review_fusion_warning)) })
            assertTrue(texts.any { it.contains(context.getString(R.string.review_advice_blurred)) })
            assertTrue(texts.any { it.contains(context.getString(R.string.review_advice_finish_sweep)) })
        }
    }

    fun testUnappliedCornerChangesBlockSavingAndSurviveRecreation() {
        openScan(createScan("review"))
        editCorners()
        var draftX = 0.0
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            val render = Bitmap.createBitmap(editor.width, editor.height, Bitmap.Config.ARGB_8888)
            editor.draw(Canvas(render))
            render.recycle()
            val x = editor.width * 0.05f
            val y = editor.height * 0.05f
            val start = SystemClock.uptimeMillis()
            listOf(
                Triple(MotionEvent.ACTION_DOWN, x, y),
                Triple(MotionEvent.ACTION_MOVE, x + 40f, y + 20f),
                Triple(MotionEvent.ACTION_UP, x + 40f, y + 20f),
            ).forEach { (action, touchX, touchY) ->
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, touchX, touchY, 0)
                editor.onTouchEvent(event)
                event.recycle()
            }
            draftX = editor.normalizedPoints().first().x
            assertTrue(draftX > 0.05)
            val save = descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
            assertFalse(save.isEnabled)
        }

        val monitor = instrumentation.addMonitor(ReviewActivity::class.java.name, null, false)
        instrumentation.runOnMainSync { requireNotNull(activity).recreate() }
        activity = requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5000))
        instrumentation.removeMonitor(monitor)
        awaitLoaded()
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            assertEquals(draftX, editor.normalizedPoints().first().x, 0.000001)
            val save = descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
            assertFalse(save.isEnabled)
        }
    }

    fun testCornerDragFollowsRotatedPhotoAndHandlesFitAtImageEdges() {
        val manifest = createScan("review", 480, 480)
        manifest.writeText(JSONObject(manifest.readText()).put("output_rotation_quarter_turns", 1).toString())
        openScan(manifest, 480, 480)
        editCorners()
        instrumentation.runOnMainSync {
            val editor = requireNotNull(findView(requireNotNull(activity).window.decorView, CornerEditorView::class.java))
            editor.setNormalizedPoints(listOf(Point(0.0, 0.0), Point(1.0, 0.0), Point(1.0, 1.0), Point(0.0, 1.0)))
            val render = Bitmap.createBitmap(editor.width, editor.height, Bitmap.Config.ARGB_8888)
            editor.draw(Canvas(render))
            val d = editor.resources.displayMetrics.density
            val left = (editor.width - minOf(editor.width, editor.height)) / 2f
            val top = (editor.height - minOf(editor.width, editor.height)) / 2f
            val right = editor.width - left
            val start = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val y = top + (if (action == MotionEvent.ACTION_DOWN) 16 else 56) * d
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, right - 16 * d, y, 0)
                editor.onTouchEvent(event)
                event.recycle()
            }
            val moved = editor.normalizedPoints().first()
            assertTrue("Dragging down on the right moves the source top left to the right", moved.x > 0)
            assertEquals(0.0, moved.y, 0.00001)
            assertEquals("Leave space for the handle", Color.TRANSPARENT, render.getPixel(0, 0))
            render.recycle()
        }
    }

    fun testCornerEditorSupportsKeyboardAndAccessibilityMovement() {
        openScan(createScan("review"))
        editCorners()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val editor = requireNotNull(findView(requireNotNull(activity).window.decorView, CornerEditorView::class.java))
            assertTrue(editor.isFocusable)
            assertTrue(editor.defaultFocusHighlightEnabled)
            assertTrue(editor.requestFocus())
            assertTrue(editor.isFocused)

            val initialBitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
            initialBitmap.eraseColor(Color.BLUE)
            editor.setImage(initialBitmap, 0)
            editor.setNormalizedPoints(listOf(
                Point(0.5, 0.5), Point(0.8, 0.8), Point(0.2, 0.8), Point(0.2, 0.2),
            ))
            val info = requireNotNull(editor.createAccessibilityNodeInfo())
            val actionIds = info.actionList.map { it.id }.toSet()
            assertTrue(actionIds.containsAll(setOf(
                R.id.corner_edit_next,
                R.id.corner_edit_previous,
                R.id.corner_edit_left,
                R.id.corner_edit_right,
                R.id.corner_edit_up,
                R.id.corner_edit_down,
            )))

            assertTrue(editor.performAccessibilityAction(R.id.corner_edit_next, null))
            assertTrue(editor.stateDescription.toString().startsWith("Corner 2:"))
            assertTrue(editor.performAccessibilityAction(R.id.corner_edit_previous, null))
            assertTrue(editor.stateDescription.toString().startsWith("Corner 1:"))

            val rightVectors = listOf(1.0 to 0.0, 0.0 to -1.0, -1.0 to 0.0, 0.0 to 1.0)
            val downVectors = listOf(0.0 to 1.0, 1.0 to 0.0, 0.0 to -1.0, -1.0 to 0.0)
            val rightEdgePoints = listOf(1.0 to 0.5, 0.5 to 0.0, 0.0 to 0.5, 0.5 to 1.0)
            val bottomEdgePoints = listOf(0.5 to 1.0, 1.0 to 0.5, 0.5 to 0.0, 0.0 to 0.5)
            val time = SystemClock.uptimeMillis()
            for (turns in 0..3) {
                val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.BLUE)
                editor.setImage(bitmap, turns)
                editor.setNormalizedPoints(listOf(
                    Point(0.5, 0.5), Point(0.8, 0.8), Point(0.2, 0.8), Point(0.2, 0.2),
                ))

                assertTrue(editor.performAccessibilityAction(R.id.corner_edit_right, null))
                val rightStep = editor.normalizedPoints().first()
                assertEquals(0.5 + rightVectors[turns].first * CornerAdjustment.STEP, rightStep.x, 0.00001)
                assertEquals(0.5 + rightVectors[turns].second * CornerAdjustment.STEP, rightStep.y, 0.00001)
                assertEquals(context.getString(R.string.corner_position, 1, 50.5, 50.0), editor.stateDescription)

                assertTrue(editor.performAccessibilityAction(R.id.corner_edit_right, null))
                assertEquals(context.getString(R.string.corner_position, 1, 51.0, 50.0), editor.stateDescription)

                editor.setNormalizedPoints(listOf(
                    Point(0.5, 0.5), Point(0.8, 0.8), Point(0.2, 0.8), Point(0.2, 0.2),
                ))
                val downKey = KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 0)
                assertTrue(editor.onKeyDown(KeyEvent.KEYCODE_DPAD_DOWN, downKey))
                val downStep = editor.normalizedPoints().first()
                assertEquals(0.5 + downVectors[turns].first * CornerAdjustment.STEP, downStep.x, 0.00001)
                assertEquals(0.5 + downVectors[turns].second * CornerAdjustment.STEP, downStep.y, 0.00001)
                assertEquals(context.getString(R.string.corner_position, 1, 50.0, 50.5), editor.stateDescription)

                val (edgeX, edgeY) = rightEdgePoints[turns]
                editor.setNormalizedPoints(listOf(
                    Point(edgeX, edgeY), Point(0.1, 0.1), Point(0.9, 0.1), Point(0.9, 0.9),
                ))
                assertTrue(editor.performAccessibilityAction(R.id.corner_edit_right, null))
                val clampedRight = editor.normalizedPoints().first()
                assertEquals(edgeX, clampedRight.x, 0.000001)
                assertEquals(edgeY, clampedRight.y, 0.000001)
                assertEquals(context.getString(R.string.corner_position, 1, 100.0, 50.0), editor.stateDescription)

                val (bottomX, bottomY) = bottomEdgePoints[turns]
                editor.setNormalizedPoints(listOf(
                    Point(bottomX, bottomY), Point(0.1, 0.1), Point(0.9, 0.1), Point(0.9, 0.9),
                ))
                assertTrue(editor.performAccessibilityAction(R.id.corner_edit_down, null))
                val clampedDown = editor.normalizedPoints().first()
                assertEquals(bottomX, clampedDown.x, 0.000001)
                assertEquals(bottomY, clampedDown.y, 0.000001)
                assertEquals(context.getString(R.string.corner_position, 1, 50.0, 100.0), editor.stateDescription)
            }

            editor.releaseImage()
            val touch = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
            assertFalse(editor.onTouchEvent(touch))
            touch.recycle()
        }
    }

    fun testMissingScanFileShowsFriendlyFailureWithoutAPath() {
        val manifest = createScan("review")
        File(directory, "working.jpg").delete()
        activity = instrumentation.startActivitySync(
            ReviewActivity.intent(instrumentation.targetContext, manifest).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val context = instrumentation.targetContext
        val expected = context.getString(R.string.review_load_failed, context.getString(R.string.review_load_missing_file))
        val deadline = System.nanoTime() + 10_000_000_000L
        var message = ""
        while (message.isEmpty() && System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val root = activity?.window?.decorView ?: return@runOnMainSync
                message = descendants(root).filterIsInstance<TextView>()
                    .map { it.text.toString() }
                    .firstOrNull { it.contains(context.getString(R.string.review_load_failed, "")) } ?: ""
            }
            if (message.isEmpty()) Thread.sleep(50)
        }
        assertEquals(expected, message)
        assertFalse("Failure must not expose a storage path", message.contains(directory.absolutePath))
        assertFalse(message.contains("Required value was null"))
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val retry = descendants(root).filterIsInstance<Button>()
                .single { it.text == context.getString(R.string.retry) }
            assertTrue(retry.isShown)
            assertTrue(retry.isEnabled)
        }
    }

    fun testStartingAnOperationScrollsToTheRunningStatus() {
        openScan(createScan("review"))
        instrumentation.runOnMainSync {
            val current = requireNotNull(activity)
            val density = current.resources.displayMetrics.density
            current.window.setLayout((320 * density).toInt(), (640 * density).toInt())
        }
        instrumentation.waitForIdleSync()
        var scrollY = 0
        instrumentation.runOnMainSync {
            val scroll = requireNotNull(findView(requireNotNull(activity).window.decorView, ScrollView::class.java))
            scroll.scrollTo(0, 100000)
            scrollY = scroll.scrollY
        }
        assertTrue("Content should be taller than the phone viewport", scrollY > 0)
        val started = CountDownLatch(1)
        val allowCompletion = CountDownLatch(1)
        val completed = CountDownLatch(1)
        try {
            startDelayedOperation(started, allowCompletion, completed) { manifestFile() }
            assertTrue("The operation should start", started.await(5, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            var status: TextView? = null
            instrumentation.runOnMainSync {
                val root = requireNotNull(activity).window.decorView
                val scroll = requireNotNull(findView(root, ScrollView::class.java))
                scrollY = scroll.scrollY
                status = descendants(root).filterIsInstance<TextView>()
                    .singleOrNull { it.text.toString() == "Running delayed review operation" }
            }
            assertEquals(0, scrollY)
            assertVisibleView(requireNotNull(status), "The running operation message should stay visible")
        } finally {
            allowCompletion.countDown()
            assertTrue("The delayed operation should finish", completed.await(10, TimeUnit.SECONDS))
        }
        awaitMessage(instrumentation.targetContext.getString(R.string.derivative_created))
    }

    private fun manifestFile(): File = File(directory, "scan.json")

    fun testRotateUpdatesTheVisibleDeliverable() {
        openScan(createScan("review"))
        instrumentation.runOnMainSync {
            val rotate = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.rotate_right) }
            rotate.performClick()
            assertFalse(rotate.isEnabled)
        }

        awaitLoaded(480, 640)
        val record = JSONObject(File(directory, "scan.json").readText())
        assertEquals(1, record.getInt("output_rotation_quarter_turns"))
        assertEquals("review", record.getString("state"))
        assertTrue(File(directory, record.getString("preview_path")).isFile)
    }

    fun testRotateLeftWrapsAndRightReturnsToOriginalOrientation() {
        val manifest = createScan("review")
        openScan(manifest)
        val left = reviewButton(R.string.rotate_left)
        val right = reviewButton(R.string.rotate_right)
        instrumentation.runOnMainSync {
            left.performClick()
            assertFalse(left.isEnabled)
            assertFalse(right.isEnabled)
        }
        awaitLoaded(480, 640)
        val record = JSONObject(manifest.readText())
        assertEquals(3, record.getInt("output_rotation_quarter_turns"))
        val graph = record.getJSONArray("derivatives")
        assertEquals("rotate-counterclockwise", graph.getJSONObject(graph.length() - 1).getString("recipe"))
        instrumentation.runOnMainSync { right.performClick() }
        awaitLoaded()
        assertEquals(0, JSONObject(manifest.readText()).getInt("output_rotation_quarter_turns"))
    }

    fun testRotationInFlightSurvivesRecreationAndReloadsCommittedPreview() {
        val manifest = createScan("review")
        openScan(manifest)
        val started = CountDownLatch(1)
        val allowCompletion = CountDownLatch(1)
        val completed = CountDownLatch(1)
        try {
            startDelayedOperation(started, allowCompletion, completed) {
                DerivativeStore.createRotation(manifest).file
            }
            assertTrue("The operation should start", started.await(5, TimeUnit.SECONDS))
            recreateReview()
            var editsDisabled = false
            instrumentation.runOnMainSync {
                val buttons = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                editsDisabled = buttons.all { !it.isEnabled }
            }
            assertTrue("Recreation must keep edits and saving disabled while rotation is running", editsDisabled)
            allowCompletion.countDown()
            awaitLoaded(480, 640)
            instrumentation.runOnMainSync {
                val save = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                    .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
                assertTrue("The committed rotated preview should return to review", save.isEnabled)
            }
            assertEquals(1, JSONObject(manifest.readText()).getInt("output_rotation_quarter_turns"))
        } finally {
            allowCompletion.countDown()
            assertTrue("The delayed operation should finish", completed.await(10, TimeUnit.SECONDS))
        }
    }

    fun testFailedCorrectionInFlightKeepsDraftAcrossRecreation() {
        val manifest = createScan("review")
        openScan(manifest)
        editCorners()
        val draft = listOf(Point(0.1, 0.1), Point(0.1, 0.1), Point(0.9, 0.9), Point(0.1, 0.9))
        instrumentation.runOnMainSync {
            val editor = requireNotNull(findView(requireNotNull(activity).window.decorView, CornerEditorView::class.java))
            editor.setNormalizedPoints(draft)
            editor.onCornersChanged?.invoke()
        }
        val started = CountDownLatch(1)
        val allowCompletion = CountDownLatch(1)
        val completed = CountDownLatch(1)
        try {
            startDelayedOperation(started, allowCompletion, completed) {
                DerivativeStore.createManualRectification(manifest, draft).file
            }
            assertTrue("The operation should start", started.await(5, TimeUnit.SECONDS))
            recreateReview()
            var editsDisabled = false
            instrumentation.runOnMainSync {
                editsDisabled = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                    .all { !it.isEnabled }
            }
            assertTrue("Recreation must retain the running correction", editsDisabled)
            allowCompletion.countDown()
            awaitMessage("Print corners must be distinct")
            instrumentation.runOnMainSync {
                val root = requireNotNull(activity).window.decorView
                val editor = requireNotNull(findView(root, CornerEditorView::class.java))
                assertEquals(draft, editor.normalizedPoints())
                assertTrue(editor.isEnabled)
                val save = descendants(root).filterIsInstance<Button>()
                    .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
                assertFalse("Failed correction must preserve the unsaved draft", save.isEnabled)
            }
            assertFalse(JSONObject(manifest.readText()).has("manual_quad"))
        } finally {
            allowCompletion.countDown()
            assertTrue("The delayed operation should finish", completed.await(10, TimeUnit.SECONDS))
        }
    }

    fun testAcceptedOperationInFlightReloadsTheSavedVersionAfterRecreation() {
        val manifest = createScan("review")
        openScan(manifest)
        val started = CountDownLatch(1)
        val allowCompletion = CountDownLatch(1)
        val completed = CountDownLatch(1)
        try {
            startDelayedOperation(started, allowCompletion, completed) {
                // Exercise the actual acceptance commit and selected export
                // source without depending on MediaStore transfer timing.
                DerivativeStore.accept(manifest, "content://media/external/images/media/1", "saved.jpg")
                manifest
            }
            assertTrue("The operation should start", started.await(5, TimeUnit.SECONDS))
            recreateReview()
            allowCompletion.countDown()
            awaitMessage(instrumentation.targetContext.getString(R.string.scan_accepted))
            assertPreviewColor(Color.GREEN)
            instrumentation.runOnMainSync {
                val root = requireNotNull(activity).window.decorView
                assertTrue("Accepted scans must stay immutable", descendants(root).filterIsInstance<Button>()
                    .all { !it.isEnabled })
                assertFalse(requireNotNull(findView(root, CornerEditorView::class.java)).isEnabled)
            }
            assertEquals("accepted", JSONObject(manifest.readText()).getString("state"))
        } finally {
            allowCompletion.countDown()
            assertTrue("The delayed operation should finish", completed.await(10, TimeUnit.SECONDS))
        }
    }

    fun testGalleryExportAcceptsTheSelectedVersionWithoutChangingItsSource() {
        val manifest = createScan("review")
        val source = File(directory, "saved.jpg")
        val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.GREEN)
        source.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 96, it)) }
        image.recycle()
        val original = source.readBytes()
        val context = instrumentation.targetContext.applicationContext
        var galleryUri: Uri? = null
        try {
            ScanGalleryExporter(context).save(manifest, "saved.jpg")
            val record = JSONObject(manifest.readText())
            galleryUri = Uri.parse(record.getJSONObject("extensions").getString("gallery_uri"))
            assertEquals("accepted", record.getString("state"))
            assertEquals("saved.jpg", record.getString("preview_path"))
            assertEquals("saved.jpg", record.getJSONObject("extensions").getString("gallery_source_path"))
            assertTrue("Gallery metadata must not change the retained derivative", original.contentEquals(source.readBytes()))
            val exported = requireNotNull(context.contentResolver.openInputStream(galleryUri)).use { it.readBytes() }
            assertTrue(exported.isNotEmpty())
            val exif = ExifInterface(ByteArrayInputStream(exported))
            assertEquals("test-scan", exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION))
        } finally {
            galleryUri?.let { context.contentResolver.delete(it, null, null) }
        }
    }

    fun testReturningToExistingReviewReloadsTheVersionSavedByAnotherInstance() {
        val manifest = createScan("review")
        openScan(manifest)
        val previous = requireNotNull(activity)
        val monitor = instrumentation.addMonitor(ReviewActivity::class.java.name, null, false)
        instrumentation.runOnMainSync { previous.startActivity(ReviewActivity.intent(previous, manifest)) }
        activity = requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5000))
        instrumentation.removeMonitor(monitor)
        val current = requireNotNull(activity)
        var galleryUri: Uri? = null
        try {
            awaitLoaded()
            instrumentation.runOnMainSync {
                descendants(current.window.decorView).filterIsInstance<Button>()
                    .single { it.text == instrumentation.targetContext.getString(R.string.rotate_right) }
                    .performClick()
            }
            awaitLoaded(480, 640)
            val selected = JSONObject(manifest.readText()).getString("preview_path")
            ScanGalleryExporter(instrumentation.targetContext.applicationContext).save(manifest, selected)
            galleryUri = Uri.parse(JSONObject(manifest.readText()).getJSONObject("extensions").getString("gallery_uri"))
            instrumentation.runOnMainSync { current.finish() }
            activity = previous
            awaitLoaded(480, 640)
            var locked = false
            instrumentation.runOnMainSync {
                locked = descendants(previous.window.decorView).filterIsInstance<Button>().all { !it.isEnabled } &&
                    !requireNotNull(findView(previous.window.decorView, CornerEditorView::class.java)).isEnabled
            }
            assertTrue("Returning to an existing screen must show the accepted state", locked)
        } finally {
            instrumentation.runOnMainSync { current.finish() }
            activity = previous
            galleryUri?.let { instrumentation.targetContext.contentResolver.delete(it, null, null) }
        }
    }

    fun testPreviewZoomActionsUpdateHelpAndKeepZoomAcrossResize() {
        openScan(createScan("review"))
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val root = requireNotNull(activity).window.decorView
            val preview = requireNotNull(findView(root, ScanPreviewView::class.java))
            val info = requireNotNull(preview.createAccessibilityNodeInfo())
            val labels = info.actionList.mapNotNull { it.label?.toString() }
            assertTrue(labels.contains(context.getString(R.string.preview_action_zoom_in)))

            assertTrue(preview.performAccessibilityAction(R.id.accessibility_zoom_in, null))
            val zoomedState = context.getString(R.string.scan_preview_zoom_state, 2.0f)
            val zoomedHelp = context.getString(R.string.review_preview_help_zoomed, 2.0f)
            assertEquals(zoomedState, preview.stateDescription)
            assertTrue(descendants(root).filterIsInstance<TextView>().any { it.text.toString() == zoomedHelp })

            assertTrue(preview.width > 40 && preview.height > 40)
            val newWidth = preview.width - 20
            val newHeight = preview.height - 10
            preview.measure(
                View.MeasureSpec.makeMeasureSpec(newWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(newHeight, View.MeasureSpec.EXACTLY),
            )
            preview.layout(preview.left, preview.top, preview.left + newWidth, preview.top + newHeight)
            assertEquals(zoomedState, preview.stateDescription)

            val zoomedInfo = requireNotNull(preview.createAccessibilityNodeInfo())
            val zoomedLabels = zoomedInfo.actionList.mapNotNull { it.label?.toString() }
            assertTrue(zoomedLabels.contains(context.getString(R.string.preview_action_reset_zoom)))

            assertTrue(preview.performAccessibilityAction(R.id.accessibility_reset_zoom, null))
            assertEquals(context.getString(R.string.scan_preview_state_fit), preview.stateDescription)
            assertTrue(descendants(root).filterIsInstance<TextView>().any {
                it.text.toString() == context.getString(R.string.review_preview_help)
            })
            assertFalse(preview.performAccessibilityAction(R.id.accessibility_zoom_out, null))
        }
    }

    fun testSavePublishesOnlyTheDisplayedPhotoAndDisablesConcurrentEdits() {
        val manifest = createScan("review")
        openScan(manifest)
        try {
            val save = reviewButton(R.string.accept_scan)
            instrumentation.runOnMainSync {
                save.performClick()
                assertFalse(save.isEnabled)
                val controls = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                assertTrue(controls.none { it.isEnabled })
                save.performClick()
            }
            awaitMessage(instrumentation.targetContext.getString(R.string.scan_accepted))
            val record = JSONObject(manifest.readText())
            assertEquals("active.jpg", record.getJSONObject("extensions").getString("gallery_source_path"))
            assertPreviewColor(Color.RED)
            assertTrue(File(directory, "saved.jpg").isFile)
        } finally {
            JSONObject(manifest.readText()).optJSONObject("extensions")?.optString("gallery_uri")
                ?.takeIf(String::isNotBlank)?.let { instrumentation.targetContext.contentResolver.delete(Uri.parse(it), null, null) }
        }
    }

    fun testApplyingReorderedCornersClearsTheDraftAndEnablesSaving() {
        openScan(createScan("review"))
        editCorners()
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            // Handles can exchange identities during correction. The processor
            // orders their boundary before it stores the applied result.
            editor.setNormalizedPoints(listOf(
                Point(0.95, 0.05), Point(0.05, 0.05), Point(0.95, 0.95), Point(0.05, 0.95),
            ))
            editor.onCornersChanged?.invoke()
            val save = descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
            assertFalse(save.isEnabled)
            descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.apply_manual_corners) }
                .performClick()
        }
        val deadline = System.nanoTime() + 10_000_000_000L
        var applied = false
        while (!applied && System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val apply = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                    .single { it.text == instrumentation.targetContext.getString(R.string.apply_manual_corners) }
                applied = apply.isEnabled && JSONObject(File(directory, "scan.json").readText()).has("manual_quad")
            }
            if (!applied) Thread.sleep(50)
        }
        assertTrue("Corner correction should finish", applied)
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val save = descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
            assertTrue("Successfully applied corners should enable saving", save.isEnabled)
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            assertEquals(0.05, editor.normalizedPoints().first().x, 0.000001)
        }
    }

    fun testCorrectedScanCanBeSavedFromTheCornerEditorOnPhoneSizedScreen() {
        val sourceWidth = 640
        val sourceHeight = 697
        val manifest = createScan("review", sourceWidth, sourceHeight)
        openScan(manifest, sourceWidth, sourceHeight)
        editCorners()
        instrumentation.runOnMainSync {
            val current = requireNotNull(activity)
            val density = current.resources.displayMetrics.density
            current.window.setLayout((320 * density).toInt(), (640 * density).toInt())
            val root = current.window.decorView
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            editor.setNormalizedPoints(listOf(
                Point(0.35, 0.22), Point(0.84, 0.22), Point(0.84, 0.9), Point(0.35, 0.9),
            ))
            editor.onCornersChanged?.invoke()
        }
        instrumentation.waitForIdleSync()
        val apply = reviewButton(R.string.apply_manual_corners)
        instrumentation.runOnMainSync {
            val bars = requireNotNull(apply.rootWindowInsets).getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            apply.requestRectangleOnScreen(Rect(0, 0, apply.width, apply.height + bars.bottom), true)
        }
        instrumentation.waitForIdleSync()
        logReviewViewport("Before applying corners")
        assertVisibleView(reviewText(R.string.review_apply_before_save), "The disabled Save action should explain the pending crop")
        tapVisibleButton(apply, "Apply Corners should be reachable while editing")
        logReviewViewport("Immediately after applying corners")

        val deadline = System.nanoTime() + 10_000_000_000L
        var corrected = false
        while (!corrected && System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val root = requireNotNull(activity).window.decorView
                corrected = requireNotNull(findView(root, CornerEditorView::class.java)).isEnabled &&
                    JSONObject(manifest.readText()).has("manual_quad")
            }
            if (!corrected) Thread.sleep(50)
        }
        assertTrue("The manual crop should finish", corrected)
        logReviewViewport("After corrected preview reload")
        assertVisibleView(reviewText(R.string.active_output_corrected), "Save should identify the corrected version")
        val correctedRecord = JSONObject(manifest.readText())
        val correctedPath = correctedRecord.getString("preview_path")
        assertFalse("The correction must create a new deliverable", correctedPath == "active.jpg")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(File(directory, correctedPath).absolutePath, bounds)
        assertTrue(bounds.outWidth in 1 until sourceWidth)
        assertTrue(bounds.outHeight in 1 until sourceHeight)

        var galleryUri: Uri? = null
        try {
            // Do not scroll back to the former Save location: the user is
            // still at Apply Corners when the corrected preview arrives.
            tapVisibleButton(reviewButton(R.string.accept_scan), "Save should stay visible after applying corners")
            awaitMessage(instrumentation.targetContext.getString(R.string.scan_accepted))
            val accepted = JSONObject(manifest.readText())
            galleryUri = Uri.parse(accepted.getJSONObject("extensions").getString("gallery_uri"))
            assertEquals("accepted", accepted.getString("state"))
            assertEquals("Save should publish the corrected preview", correctedPath,
                accepted.getJSONObject("extensions").getString("gallery_source_path"))
            val exported = requireNotNull(instrumentation.targetContext.contentResolver.openInputStream(galleryUri)).use {
                requireNotNull(BitmapFactory.decodeStream(it))
            }
            try {
                assertEquals(bounds.outWidth, exported.width)
                assertEquals(bounds.outHeight, exported.height)
            } finally {
                exported.recycle()
            }
        } finally {
            val savedUri = galleryUri ?: JSONObject(manifest.readText()).optJSONObject("extensions")
                ?.optString("gallery_uri")?.takeIf(String::isNotBlank)?.let(Uri::parse)
            savedUri?.let { instrumentation.targetContext.contentResolver.delete(it, null, null) }
        }
    }

    fun testFailedCornerApplicationKeepsTheDraftForCorrection() {
        openScan(createScan("review"))
        editCorners()
        val draft = listOf(Point(0.1, 0.1), Point(0.1, 0.1), Point(0.9, 0.9), Point(0.1, 0.9))
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            editor.setNormalizedPoints(draft)
            editor.onCornersChanged?.invoke()
            descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.apply_manual_corners) }
                .performClick()
        }
        val deadline = System.nanoTime() + 10_000_000_000L
        var completed = false
        while (!completed && System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                completed = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                    .single { it.text == instrumentation.targetContext.getString(R.string.apply_manual_corners) }.isEnabled
            }
            if (!completed) Thread.sleep(50)
        }
        assertTrue("Rejected correction should return to review", completed)
        var messages = emptyList<String>()
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            val editor = requireNotNull(findView(root, CornerEditorView::class.java))
            assertEquals(draft, editor.normalizedPoints())
            val save = descendants(root).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(R.string.accept_scan) }
            assertFalse(save.isEnabled)
            messages = descendants(root).filterIsInstance<TextView>().map { it.text.toString() }
        }
        assertTrue("The rejected corner reason should remain visible", messages.any { it.contains("Print corners must be distinct") })
        assertTrue("The draft should explain how to apply a correction", messages.any {
            it.contains(instrumentation.targetContext.getString(R.string.unapplied_corners))
        })
        assertFalse(JSONObject(File(directory, "scan.json").readText()).has("manual_quad"))
    }

    private fun createScan(state: String, width: Int = 640, height: Int = 480): File {
        writeImage("working.jpg", Color.BLUE, width, height)
        writeImage("active.jpg", Color.RED, width, height)
        writeImage("saved.jpg", Color.GREEN, width, height)
        val record = JSONObject()
            .put("scan_id", "test-scan")
            .put("state", state)
            .put("working_image_path", "working.jpg")
            .put("preview_path", "active.jpg")
            .put("selected_quad", JSONObject().put("normalized_points", JSONArray(listOf(
                JSONArray(listOf(0.05, 0.05)), JSONArray(listOf(0.95, 0.05)),
                JSONArray(listOf(0.95, 0.95)), JSONArray(listOf(0.05, 0.95)),
            ))))
            .put("derivatives", JSONArray(listOf(
                JSONObject().put("path", "active.jpg").put("kind", "acquisition-master").put("media_type", "image/jpeg"),
                JSONObject().put("path", "saved.jpg").put("kind", "acquisition-master").put("media_type", "image/jpeg"),
            )))
        if (state == "accepted") record.put("extensions", JSONObject()
            .put("gallery_uri", "content://media/external/images/media/1")
            .put("gallery_source_path", "saved.jpg"))
        return File(directory, "scan.json").apply { writeText(record.toString()) }
    }

    private fun editCorners() {
        val corners = reviewButton(R.string.review_corners_section)
        instrumentation.runOnMainSync {
            assertTrue(corners.isShown)
            assertTrue(corners.performClick())
        }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            val root = requireNotNull(activity).window.decorView
            assertFalse(requireNotNull(findView(root, ScanPreviewView::class.java)).isShown)
            assertTrue(requireNotNull(findView(root, CornerEditorView::class.java)).isShown)
        }
    }

    private fun reviewButton(text: Int): Button {
        return reviewText(text) as Button
    }

    private fun reviewText(text: Int): TextView {
        var label: TextView? = null
        instrumentation.runOnMainSync {
            label = descendants(requireNotNull(activity).window.decorView).filterIsInstance<TextView>()
                .single { it.text == instrumentation.targetContext.getString(text) }
        }
        return requireNotNull(label)
    }

    private fun tapVisibleButton(button: Button, message: String) {
        assertVisibleView(button, message)
        val location = IntArray(2)
        var enabled = false
        instrumentation.runOnMainSync {
            enabled = button.isEnabled
            button.getLocationOnScreen(location)
            location[0] += button.width / 2
            location[1] += button.height / 2
        }
        assertTrue("$message: button is disabled", enabled)
        val start = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEach { action ->
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                location[0].toFloat(), location[1].toFloat(), 0)
            instrumentation.sendPointerSync(event)
            event.recycle()
        }
    }

    private fun assertVisibleView(view: View, message: String) {
        val visible = Rect()
        val location = IntArray(2)
        val safeWindow = Rect()
        var fullyVisible = false
        instrumentation.runOnMainSync {
            fullyVisible = view.getGlobalVisibleRect(visible) &&
                visible.width() == view.width && visible.height() == view.height
            view.getLocationOnScreen(location)
            val root = view.rootView
            val rootLocation = IntArray(2)
            root.getLocationOnScreen(rootLocation)
            val bars = requireNotNull(root.rootWindowInsets).getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            safeWindow.set(rootLocation[0] + bars.left, rootLocation[1] + bars.top,
                rootLocation[0] + root.width - bars.right, rootLocation[1] + root.height - bars.bottom)
            fullyVisible = fullyVisible && safeWindow.contains(Rect(location[0], location[1],
                location[0] + view.width, location[1] + view.height))
        }
        assertTrue("$message: visible bounds are $visible, safe window is $safeWindow", fullyVisible)
    }

    private fun logReviewViewport(stage: String) {
        var details = ""
        instrumentation.runOnMainSync {
            val current = requireNotNull(activity)
            val root = current.window.decorView
            val scroll = requireNotNull(findView(root, ScrollView::class.java))
            val bars = root.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val actions = descendants(root).filterIsInstance<Button>().filter {
                it.text == current.getString(R.string.accept_scan) || it.text == current.getString(R.string.apply_manual_corners)
            }.map { button ->
                val visible = Rect()
                val shown = button.getGlobalVisibleRect(visible)
                "${button.text} enabled=${button.isEnabled} visible=$shown bounds=$visible size=${button.width}x${button.height}"
            }
            details = "$stage fontScale=${current.resources.configuration.fontScale} bars=$bars scrollY=${scroll.scrollY} " +
                "viewport=${scroll.width}x${scroll.height} actions=$actions"
        }
        Log.i("KirschSaveVisibilityTest", details)
    }

    private fun writeImage(name: String, color: Int, width: Int = 640, height: Int = 480) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        File(directory, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun openScan(manifest: File, pixelWidth: Int = 640, pixelHeight: Int = 480) {
        activity = instrumentation.startActivitySync(
            ReviewActivity.intent(instrumentation.targetContext, manifest).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        awaitLoaded(pixelWidth, pixelHeight)
    }

    private fun recreateReview() {
        val monitor = instrumentation.addMonitor(ReviewActivity::class.java.name, null, false)
        instrumentation.runOnMainSync { requireNotNull(activity).recreate() }
        activity = requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5000))
        instrumentation.removeMonitor(monitor)
        awaitLoaded()
    }

    private fun awaitMessage(message: String) {
        val deadline = System.nanoTime() + 10_000_000_000L
        var visible = false
        while (!visible && System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                visible = descendants(requireNotNull(activity).window.decorView).filterIsInstance<TextView>()
                    .any { it.text.toString().contains(message) }
            }
            if (!visible) Thread.sleep(50)
        }
        assertTrue("Review should display the completed operation: $message", visible)
    }

    private fun startDelayedOperation(
        started: CountDownLatch,
        allowCompletion: CountDownLatch,
        completed: CountDownLatch,
        operation: () -> File,
    ) {
        instrumentation.runOnMainSync {
            // Pause the real derivative operation before its manifest commit,
            // making the recreation ordering deterministic without slowing it
            // by image size or adding a production test hook.
            val task = ReviewActivity::class.java.declaredMethods.single { it.name == "runTask" }
            task.isAccessible = true
            val reset = task.parameterTypes[1].enumConstants!!.single { it.toString() == "RESET" }
            val delayed = {
                started.countDown()
                try {
                    check(allowCompletion.await(10, TimeUnit.SECONDS))
                    operation()
                } finally {
                    completed.countDown()
                }
            }
            task.invoke(requireNotNull(activity), "Running delayed review operation", reset, delayed)
        }
    }

    private fun awaitLoaded(pixelWidth: Int = 640, pixelHeight: Int = 480) {
        val deadline = System.nanoTime() + 10_000_000_000L
        var loaded = false
        while (!loaded && System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                loaded = descendants(requireNotNull(activity).window.decorView).filterIsInstance<TextView>()
                    .any { it.text == instrumentation.targetContext.getString(R.string.review_preview_dimensions, pixelWidth, pixelHeight) }
            }
            if (!loaded) Thread.sleep(50)
        }
        assertTrue("The finished scan should load", loaded)
    }

    private fun assertPreviewColor(expected: Int) {
        instrumentation.runOnMainSync {
            val preview = requireNotNull(findView(requireNotNull(activity).window.decorView, ScanPreviewView::class.java))
            val image = Bitmap.createBitmap(preview.width, preview.height, Bitmap.Config.ARGB_8888)
            preview.draw(Canvas(image))
            assertEquals(expected, image.getPixel(preview.width / 2, preview.height / 2))
            image.recycle()
        }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }

    private fun <T : View> findView(root: View, type: Class<T>): T? =
        descendants(root).firstOrNull(type::isInstance)?.let(type::cast)
}
