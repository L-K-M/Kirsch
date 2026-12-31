package ch.lkmc.kirsch

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.test.InstrumentationTestCase
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import ch.lkmc.kirsch.scan.ScanManifestStore
import ch.lkmc.kirsch.scan.ScanShareExporter
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Deterministic share timing without launching the system share sheet. */
@Suppress("DEPRECATION")
class ReviewActivityShareTest : InstrumentationTestCase() {
    private var activity: Activity? = null
    private lateinit var directory: File

    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "review-share-test-${UUID.randomUUID()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
        instrumentation.waitForIdleSync()
        directory.deleteRecursively()
        super.tearDown()
    }

    fun testShareKeepsControlsBusyThroughANewerReloadAndIgnoresItsSupersededFailure() {
        val manifest = createScan()
        openScan(manifest)
        val review = requireNotNull(activity) as ReviewActivity
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        review.shareStager = { _, _ ->
            started.countDown()
            try {
                check(release.await(10, TimeUnit.SECONDS))
                throw IllegalStateException("open failed: /data/user/0/ch.lkmc.kirsch/cache/shares/.pending-x.jpg")
            } finally {
                finished.countDown()
            }
        }
        val shareButton = shareButton()
        instrumentation.runOnMainSync { requireNotNull(shareButton).performClick() }
        assertTrue("Share staging should start", started.await(5, TimeUnit.SECONDS))

        instrumentation.runOnMainSync {
            for (button in listOf(
                R.string.accept_scan, R.string.rotate_left, R.string.rotate_right,
                R.string.review_corners_section, R.string.review_enhance_section, R.string.archival_scale,
            )) {
                val control = reviewButton(button)
                assertFalse("$control must be disabled while sharing", control.isEnabled)
            }
            assertFalse("Share must be disabled while sharing", shareButton.isEnabled)
            assertFalse(findView(requireNotNull(activity).window.decorView, CornerEditorView::class.java)?.isEnabled ?: true)
            reviewButton(R.string.accept_scan).performClick()
        }
        assertEquals("review", JSONObject(manifest.readText()).getString("state"))

        // Start a newer reload while the share is still in flight, and hold
        // the manifest lock so the reload stays busy until we release it.
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val blocker = Thread {
            ScanManifestStore.locked {
                lockHeld.countDown()
                releaseLock.await(10, TimeUnit.SECONDS)
            }
        }
        blocker.start()
        assertTrue("Manifest lock should be held", lockHeld.await(5, TimeUnit.SECONDS))
        try {
            val load = ReviewActivity::class.java.getDeclaredMethod("loadCurrentScan", java.util.List::class.java)
            load.isAccessible = true
            instrumentation.runOnMainSync { load.invoke(review, null) }

            release.countDown()
            assertTrue("Share staging should finish", finished.await(5, TimeUnit.SECONDS))
            awaitCondition("Share callback should run") {
                var done = false
                instrumentation.runOnMainSync { done = field("sharing").get(review) == false }
                done
            }
            instrumentation.runOnMainSync {
                val status = statusText()
                assertFalse("Superseded share failure must not replace status: $status",
                    status.contains("Couldn’t share") || status.contains("/data"))
                assertFalse("A later reload must stay busy", reviewButton(R.string.accept_scan).isEnabled)
                assertFalse("A later reload must keep rotation disabled", reviewButton(R.string.rotate_right).isEnabled)
                assertFalse("A later reload must keep share disabled", shareButton().isEnabled)
            }
        } finally {
            releaseLock.countDown()
            blocker.join(5_000)
        }
        awaitCondition("Reload should finish") {
            var enabled = false
            instrumentation.runOnMainSync { enabled = reviewButton(R.string.accept_scan).isEnabled }
            enabled
        }
        instrumentation.runOnMainSync {
            assertEquals(instrumentation.targetContext.getString(R.string.review_output_single), statusText())
            assertTrue("Controls should return after the reload", reviewButton(R.string.accept_scan).isEnabled)
        }
    }

    fun testSupersededSuccessfulShareDeletesItsStagedFileAndKeepsReloadedStatus() {
        val manifest = createScan()
        openScan(manifest)
        val review = requireNotNull(activity) as ReviewActivity
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val staged = File(instrumentation.targetContext.cacheDir, "fake-share-${UUID.randomUUID()}.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        review.shareStager = { _, _ ->
            started.countDown()
            try {
                check(release.await(10, TimeUnit.SECONDS))
                ScanShareExporter.Staged(Uri.parse("content://example.invalid/share"), staged)
            } finally {
                finished.countDown()
            }
        }
        instrumentation.runOnMainSync { shareButton().performClick() }
        assertTrue("Share staging should start", started.await(5, TimeUnit.SECONDS))

        val load = ReviewActivity::class.java.getDeclaredMethod("loadCurrentScan", java.util.List::class.java)
        load.isAccessible = true
        instrumentation.runOnMainSync { load.invoke(review, null) }
        awaitCondition("Reload should finish while share is delayed") {
            var done = false
            instrumentation.runOnMainSync {
                done = statusText() == instrumentation.targetContext.getString(R.string.review_output_single)
            }
            done
        }
        instrumentation.runOnMainSync {
            assertFalse("Share must still lock editing after a reload", reviewButton(R.string.accept_scan).isEnabled)
        }

        release.countDown()
        assertTrue("Share staging should finish", finished.await(5, TimeUnit.SECONDS))
        awaitCondition("Share callback should run") {
            var done = false
            instrumentation.runOnMainSync { done = field("sharing").get(review) == false }
            done
        }
        instrumentation.runOnMainSync {
            assertFalse("A superseded staged file should be deleted", staged.exists())
            assertEquals(instrumentation.targetContext.getString(R.string.review_output_single), statusText())
            assertTrue("Controls should unlock when the share callback completes", reviewButton(R.string.accept_scan).isEnabled)
        }
    }

    fun testShareFailureDoesNotExposeStagingPathAndRestoresControls() {
        val manifest = createScan()
        openScan(manifest)
        val review = requireNotNull(activity) as ReviewActivity
        review.shareStager = { _, _ ->
            throw IllegalStateException("Failed to read /data/user/0/ch.lkmc.kirsch/cache/shares/.pending-abc.jpg")
        }
        instrumentation.runOnMainSync { shareButton().performClick() }
        awaitCondition("Share failure should be displayed") {
            var text = ""
            instrumentation.runOnMainSync { text = statusText() }
            text.contains("Couldn’t share")
        }
        instrumentation.runOnMainSync {
            val status = statusText()
            assertEquals(
                instrumentation.targetContext.getString(R.string.share_failed_generic),
                status,
            )
            assertFalse("Absolute staging paths must not appear: $status", status.contains("/data") || status.contains("cache"))
            assertTrue("Controls should return after a failed share", reviewButton(R.string.accept_scan).isEnabled)
            assertTrue("Share should be available again after failure", shareButton().isEnabled)
        }
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            assertTrue(message, System.nanoTime() < deadline)
            instrumentation.waitForIdleSync()
            Thread.sleep(25)
        }
    }

    private fun field(name: String): java.lang.reflect.Field =
        ReviewActivity::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else instrumentation.runOnMainSync(block)
    }

    private fun statusText(): String {
        val root = requireNotNull(activity).window.decorView
        return descendants(root).filterIsInstance<TextView>()
            .map { it.text.toString() }
            .firstOrNull { it == instrumentation.targetContext.getString(R.string.review_output_single) || it.contains("share") || it.contains("Couldn’t") }
            ?: ""
    }

    private fun shareButton(): ImageButton {
        var button: ImageButton? = null
        onMain {
            button = descendants(requireNotNull(activity).window.decorView).filterIsInstance<ImageButton>()
                .single { it.contentDescription == instrumentation.targetContext.getString(R.string.share_scan) }
        }
        return requireNotNull(button)
    }

    private fun reviewButton(text: Int): Button {
        var button: Button? = null
        onMain {
            button = descendants(requireNotNull(activity).window.decorView).filterIsInstance<Button>()
                .single { it.text == instrumentation.targetContext.getString(text) }
        }
        return requireNotNull(button)
    }

    private fun createScan(): File {
        writeImage("working.jpg", 0xFF0000FF.toInt())
        writeImage("active.jpg", 0xFFFF0000.toInt())
        val record = JSONObject()
            .put("scan_id", "test-share-scan")
            .put("state", "review")
            .put("created_utc", "2026-12-28T12:34:56Z")
            .put("working_image_path", "working.jpg")
            .put("preview_path", "active.jpg")
            .put("used_fusion", false)
            .put("selected_quad", JSONObject().put("normalized_points", JSONArray(listOf(
                JSONArray(listOf(0.05, 0.05)), JSONArray(listOf(0.95, 0.05)),
                JSONArray(listOf(0.95, 0.95)), JSONArray(listOf(0.05, 0.95)),
            ))))
            .put("derivatives", JSONArray(listOf(
                JSONObject().put("path", "active.jpg").put("kind", "acquisition-master").put("media_type", "image/jpeg"),
            )))
        return File(directory, "scan.json").apply { writeText(record.toString()) }
    }

    private fun writeImage(name: String, color: Int) {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        File(directory, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        bitmap.recycle()
    }

    private fun openScan(manifest: File) {
        activity = instrumentation.startActivitySync(
            ReviewActivity.intent(instrumentation.targetContext, manifest).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        awaitCondition("Finished scan should load") {
            var loaded = false
            instrumentation.runOnMainSync {
                val root = requireNotNull(activity).window.decorView
                loaded = descendants(root).filterIsInstance<TextView>().any {
                    it.text == instrumentation.targetContext.getString(R.string.review_preview_dimensions, 64, 48)
                }
            }
            loaded
        }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }

    private fun <T : View> findView(root: View, type: Class<T>): T? =
        descendants(root).firstOrNull(type::isInstance)?.let(type::cast)
}
