package ch.lkmc.kirsch

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import ch.lkmc.kirsch.scan.ScanManifestStore
import ch.lkmc.kirsch.scan.ScanProcessor
import java.io.File
import java.time.Instant
import java.util.Date
import java.util.concurrent.Executors
import org.json.JSONObject

internal data class LibraryScan(
    val manifest: File,
    val created: Date,
    val state: Int,
    val preview: File?,
    val error: String,
) {
    val failed get() = state == R.string.scan_state_failed
    val openable get() = state != R.string.scan_state_processing && state != R.string.scan_state_waiting
}

internal fun readLibrary(root: File, captureRoot: File): List<LibraryScan> {
    val scans = if (!root.exists()) {
        emptyList()
    } else {
        checkNotNull(root.listFiles()) { "Scan storage unavailable" }
            .mapNotNull { directory ->
                val manifest = File(directory, "scan.json")
                if (!manifest.isFile) return@mapNotNull null
                val record = runCatching { ScanManifestStore.read(manifest) }.getOrNull() ?: return@mapNotNull null
                val extensions = record.optJSONObject("extensions")
                val state = when (record.optString("state")) {
                    "accepted" -> if (extensions?.has("gallery_uri") == true) R.string.scan_state_saved else R.string.scan_state_accepted
                    "review" -> R.string.scan_state_review
                    "failed" -> R.string.scan_state_failed
                    "processing" -> R.string.scan_state_processing
                    else -> return@mapNotNull null
                }
                val date = runCatching { Date.from(Instant.parse(record.getString("created_utc"))) }
                    .getOrElse { Date(manifest.lastModified()) }
                val saved = extensions?.optString("gallery_source_path")?.takeIf { record.optString("state") == "accepted" }
                val path = saved?.takeIf(String::isNotBlank) ?: record.optString("preview_path")
                LibraryScan(manifest, date, state, path.takeIf(String::isNotBlank)?.let { File(directory, it) }, record.optString("error"))
            }
    }
    val represented = scans.mapNotNull { it.manifest.parentFile?.name }.toSet()
    val waiting = if (!captureRoot.exists()) {
        emptyList()
    } else {
        checkNotNull(captureRoot.listFiles()) { "Capture storage unavailable" }
            .mapNotNull waiting@{ directory ->
                if (!directory.isDirectory || directory.name in represented) return@waiting null
                val manifest = File(directory, "capture.json")
                if (!manifest.isFile) return@waiting null
                val record = runCatching { JSONObject(manifest.readText()) }.getOrNull() ?: return@waiting null
                val accepted = record.optString("status") == "accepted" && record.optString("mode") == "yuv-420-888"
                if (!accepted) return@waiting null
                val date = runCatching { Date.from(Instant.parse(record.getString("created_utc"))) }
                    .getOrElse { Date(manifest.lastModified()) }
                LibraryScan(File(File(root, directory.name), "scan.json"), date, R.string.scan_state_waiting, null, "")
            }
    }
    return (scans + waiting).sortedByDescending(LibraryScan::created)
}

internal fun Activity.showLibrary(onDismiss: () -> Unit, open: (LibraryScan) -> Unit): AlertDialog {
    val worker = Executors.newSingleThreadExecutor()
    val content = column()
    val progress = label(Type.NOTE, getString(R.string.loading_library)).apply {
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(28), dp(20), dp(28))
    }
    content.append(progress)
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.library_title)
        .setView(content)
        .setNegativeButton(android.R.string.cancel, null)
        .setOnDismissListener {
            worker.shutdownNow()
            onDismiss()
        }
        .show()
    val root = ScanProcessor(this).scanRoot()
    val captureRoot = getExternalFilesDir("captures") ?: File(filesDir, "captures")
    worker.execute {
        val result = runCatching { readLibrary(root, captureRoot) }
        runOnUiThread {
            if (!dialog.isShowing || isFinishing || isDestroyed) return@runOnUiThread
            val scans = result.getOrElse {
                progress.text = getString(R.string.library_failed, it.message)
                return@runOnUiThread
            }
            content.removeAllViews()
            if (scans.isEmpty()) {
                val empty = column().apply {
                    setPadding(dp(24), dp(16), dp(24), 0)
                    append(label(Type.SECTION, getString(R.string.no_scans)).apply {
                        gravity = Gravity.CENTER
                        setCompoundDrawables(null, symbol(R.drawable.ic_library, R.color.accent, 40), null, null)
                        compoundDrawablePadding = dp(16)
                    })
                    append(label(Type.NOTE, getString(R.string.first_scan)).apply { gravity = Gravity.CENTER }, 8, 20)
                    append(action(R.string.new_scan, true).apply { setOnClickListener { dialog.dismiss() } })
                }
                content.append(ScrollView(this).apply { addView(empty) })
                return@runOnUiThread
            }

            val date = android.text.format.DateFormat.getMediumDateFormat(this)
            val time = android.text.format.DateFormat.getTimeFormat(this)
            val cache = object : LruCache<File, Bitmap>(4 * 1024 * 1024) {
                override fun sizeOf(key: File, value: Bitmap) = value.byteCount
            }
            fun listThumbnail(image: ImageView, preview: File) {
                image.post {
                    if (!image.isAttachedToWindow || worker.isShutdown) return@post
                    worker.execute decode@{
                        val bitmap = cache.get(preview) ?: thumbnail(preview, dp(64)) ?: return@decode
                        cache.put(preview, bitmap)
                        runOnUiThread {
                            if (image.isAttachedToWindow) {
                                image.scaleType = ImageView.ScaleType.CENTER_CROP
                                image.setImageBitmap(bitmap)
                            }
                        }
                    }
                }
            }
            val list = ListView(this).apply {
                divider = null
                setPadding(dp(8), dp(8), dp(8), 0)
                adapter = object : ArrayAdapter<LibraryScan>(context, 0, scans) {
                    override fun isEnabled(position: Int): Boolean = scans[position].openable

                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val scan = scans[position]
                        val title = date.format(scan.created) + " · " + time.format(scan.created)
                        val row = option(title, getString(scan.state))
                        row.alpha = if (scan.openable) 1f else 0.58f
                        val image = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            background = rounded(if (scan.failed) R.color.tint else R.color.soft, 12)
                            clipToOutline = true
                        }
                        row.addView(image, 0, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(12) })
                        val preview = scan.preview
                        val cached = preview?.let(cache::get)
                        if (cached != null) image.setImageBitmap(cached) else {
                            image.scaleType = ImageView.ScaleType.CENTER
                            image.setImageDrawable(
                                symbol(
                                    when {
                                        scan.failed -> R.drawable.ic_alert
                                        scan.openable -> R.drawable.ic_photo
                                        else -> R.drawable.ic_layers
                                    },
                                ),
                            )
                            // ListView measures offscreen rows. Only enqueue
                            // decoding for the rows that make it onto screen.
                            if (preview != null) listThumbnail(image, preview)
                        }
                        return row
                    }
                }
                setOnItemClickListener { _, _, index, _ ->
                    dialog.dismiss()
                    open(scans[index])
                }
            }
            content.append(list)
        }
    }
    return dialog
}

private fun thumbnail(file: File, size: Int): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outHeight, options.outWidth) / options.inSampleSize > size * 2) {
        options.inSampleSize *= 2
    }
    return BitmapFactory.decodeFile(file.absolutePath, options)
}
