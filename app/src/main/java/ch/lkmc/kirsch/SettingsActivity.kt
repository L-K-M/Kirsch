package ch.lkmc.kirsch

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.widget.ScrollView
import android.widget.TextView
import ch.lkmc.kirsch.capture.CapturePackageZipper
import ch.lkmc.kirsch.derivative.FeatureAvailability
import ch.lkmc.kirsch.derivative.FeatureCatalog
import ch.lkmc.kirsch.scan.ScanManifestStore
import ch.lkmc.kirsch.scan.ScanProcessor
import ch.lkmc.kirsch.scan.ScanStorage
import java.io.File
import org.json.JSONObject

/**
 * Debug, benchmark, and data controls, kept out of the scanning UI: capture
 * mode override, benchmark print ID, package export, the capability status
 * list, and the open-source licenses.
 */
class SettingsActivity : Activity() {
    companion object {
        private const val EXPORT_DOCUMENT_REQUEST = 101
        private const val STATE_PENDING_EXPORT = "pendingExport"

        fun intent(context: Context): Intent = Intent(context, SettingsActivity::class.java)
    }

    private lateinit var statusView: TextView
    private var pendingExport: List<File> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The SAF picker can outlive this Activity instance (rotation,
        // process death); the selected packages must survive recreation or
        // onActivityResult lands on an instance with nothing to export.
        pendingExport = savedInstanceState?.getStringArrayList(STATE_PENDING_EXPORT)
            ?.map(::File)
            ?: emptyList()
        SystemBars.optIn(this)
        buildUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(
            STATE_PENDING_EXPORT,
            ArrayList(pendingExport.map(File::getAbsolutePath)),
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != EXPORT_DOCUMENT_REQUEST) return
        val destination = data?.data
        val sources = pendingExport
        pendingExport = emptyList()
        if (resultCode != RESULT_OK || destination == null) return
        if (sources.isEmpty()) {
            status(getString(R.string.export_failed, "export selection was lost"))
            return
        }
        status(getString(R.string.export_running))
        Thread({
            val result = runCatching {
                contentResolver.openOutputStream(destination)?.use { output ->
                    val zipSources = ScanManifestStore.locked {
                        sources.map { directory ->
                            val prefix = if (directory.parentFile?.name == "product") "scans" else "acquisitions"
                            val manifest = File(directory, "scan.json")
                            val manifestBytes = manifest.takeIf(File::isFile)?.readBytes()
                            val files = if (manifestBytes != null) {
                                val record = JSONObject(manifestBytes.decodeToString())
                                buildSet {
                                    add("scan.json")
                                    listOf("working_image_path", "processing_report").forEach { field ->
                                        record.optString(field).takeIf(String::isNotBlank)?.let(::add)
                                    }
                                    val derivatives = record.optJSONArray("derivatives")
                                    if (derivatives != null) {
                                        for (index in 0 until derivatives.length()) {
                                            add(derivatives.getJSONObject(index).getString("path"))
                                        }
                                    }
                                }.map { relative -> File(directory, relative) }.filter(File::isFile)
                            } else {
                                directory.walkTopDown()
                                    .filter {
                                        it.isFile && !it.name.endsWith(".partial") && !it.name.contains(".partial.")
                                    }
                                    .toList()
                            }
                            CapturePackageZipper.Source(
                                "$prefix/${directory.name}",
                                directory,
                                includedFiles = files,
                                contentOverrides = if (manifestBytes != null) {
                                    mapOf("scan.json" to manifestBytes)
                                } else {
                                    emptyMap()
                                },
                            )
                        }
                    }
                    CapturePackageZipper.zipNamed(zipSources, output)
                } ?: error("Could not open the selected export destination")
            }
            runOnUiThread {
                // The export intentionally finishes even if the Activity is
                // recreated mid-write; only the status update is dropped.
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(
                    onSuccess = {
                        status(
                            getString(
                                R.string.export_done,
                                it.entryCount,
                                it.byteCount / (1024.0 * 1024.0),
                            ),
                        )
                    },
                    onFailure = {
                        status(getString(R.string.export_failed, it.message ?: it.javaClass.simpleName))
                    },
                )
            }
        }, "capture-export").start()
    }

    private fun exportablePackages(): List<File> {
        val root = getExternalFilesDir("captures") ?: File(filesDir, "captures")
        val captures = root.listFiles { file: File -> file.isDirectory && File(file, "capture.json").exists() }
            .orEmpty().toList()
        val scans = ScanProcessor(this).scanRoot()
            .listFiles { file: File ->
                if (!file.isDirectory || !File(file, "scan.json").exists()) return@listFiles false
                runCatching {
                    JSONObject(File(file, "scan.json").readText()).optString("state") in setOf("review", "accepted")
                }.getOrDefault(false)
            }
            .orEmpty().toList()
        return (captures + scans).sortedByDescending(File::getName)
    }

    private fun showExportDialog() {
        val packages = exportablePackages()
        if (packages.isEmpty()) {
            status(getString(R.string.export_nothing))
            return
        }
        val labels = buildList {
            add(getString(R.string.export_all, packages.size))
            addAll(
                packages.map { packageDirectory ->
                    val kind = if (packageDirectory.parentFile?.name == "product") "scan" else "acquisition"
                    "$kind · ${packageDirectory.name}"
                },
            )
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.export_title)
            .setItems(labels.toTypedArray()) { _, index ->
                pendingExport = if (index == 0) {
                    packages
                } else {
                    val selected = packages[index - 1]
                    if (selected.parentFile?.name == "product") {
                        val acquisitionRoot = getExternalFilesDir("captures") ?: File(filesDir, "captures")
                        listOfNotNull(selected, File(acquisitionRoot, selected.name).takeIf(File::isDirectory))
                    } else {
                        listOf(selected)
                    }
                }
                val suggestedName = if (index == 0) {
                    "kirsch-captures-${packages.first().name}.zip"
                } else {
                    "${packages[index - 1].name}.zip"
                }
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, suggestedName)
                }
                startActivityForResult(intent, EXPORT_DOCUMENT_REQUEST)
            }
            .show()
    }

    private fun showFeatureStatus() {
        val list = column().apply { setPadding(dp(20), 0, dp(20), dp(12)) }
        FeatureAvailability.entries.forEach { availability ->
            val available = availability == FeatureAvailability.AVAILABLE
            val title = if (available) R.string.features_on else R.string.features_off
            list.append(label(Type.LABEL, getString(title), if (available) R.color.success else R.color.accent), 20)
            FeatureCatalog.features.filter { it.availability == availability }.forEach { feature ->
                list.append(label(Type.BODY, feature.label), 12)
                feature.reason?.let { list.append(label(Type.NOTE, it), 4) }
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.feature_status)
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton(R.string.scan_done, null)
            .show()
    }

    private fun status(message: String) {
        statusView.show(true)
        statusView.text = message
    }

    private fun buildUi() {
        val preferences = MainActivity.preferences(this)
        val content = column().apply { setPadding(dp(20), 0, dp(20), dp(28)) }
        fun section(title: Int) {
            content.append(label(Type.SECTION, getString(title)), 24, 12)
        }

        section(R.string.settings_data_section)
        content.append(option(getString(R.string.export_captures), getString(R.string.settings_export_caption), R.drawable.ic_export) {
            showExportDialog()
        })
        statusView = label(Type.NOTE, color = R.color.accent).apply {
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(12), dp(10), dp(12), dp(2))
            show(false)
        }
        content.append(statusView)
        val storageSummary = label(Type.NOTE, getString(R.string.settings_storage_measuring))
        content.append(storageSummary, 8)
        val appContext = applicationContext
        Thread({
            val usage = ScanStorage.usage(appContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                storageSummary.text = getString(
                    R.string.settings_storage_summary,
                    Formatter.formatShortFileSize(this, usage.captureBytes),
                    Formatter.formatShortFileSize(this, usage.scanBytes),
                )
            }
        }, "kirsch-storage-usage").start()
        content.append(option(getString(R.string.feature_status), getString(R.string.settings_capabilities_caption), R.drawable.ic_enhance) {
            showFeatureStatus()
        }, 6)

        val printIdField = field().apply {
            setText(preferences.getString(MainActivity.PREF_PRINT_ID, ""))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        printIdField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                preferences.edit()
                    .putString(MainActivity.PREF_PRINT_ID, s?.toString()?.trim().orEmpty())
                    .apply()
            }
        })
        section(R.string.settings_debug_section)
        val mode = column()
        fun renderMode() {
            val profile = MainActivity.selectedProfile(preferences)
            mode.removeAllViews()
            mode.append(option(getString(R.string.settings_capture_section), profile.displayName, R.drawable.ic_layers, R.drawable.ic_down) {
                chooseCaptureMode { renderMode() }
            })
        }
        renderMode()
        content.append(mode)
        content.append(label(Type.NOTE, getString(R.string.settings_print_id_caption)), 16)
        content.addField(R.string.settings_print_id_hint, printIdField)

        section(R.string.settings_about_section)
        content.append(option(getString(R.string.open_source_licenses), getString(R.string.settings_licenses_caption), R.drawable.ic_license) {
            startActivity(Intent(this, LicensesActivity::class.java))
        })
        content.append(label(Type.NOTE, getString(R.string.settings_privacy_note)), 16)
        page(R.string.settings_title, content)
    }
}
