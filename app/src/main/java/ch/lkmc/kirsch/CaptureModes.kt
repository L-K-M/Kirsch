package ch.lkmc.kirsch

import android.app.Activity
import android.app.AlertDialog
import android.widget.ScrollView
import ch.lkmc.kirsch.capture.CaptureProfile

internal val CaptureProfile.shortName: Int
    get() = when (this) {
        CaptureProfile.SWEEP -> R.string.mode_sweep
        CaptureProfile.QUALITY_YUV -> R.string.mode_burst
        CaptureProfile.QUALITY_RAW -> R.string.mode_raw
        CaptureProfile.QUICK_SINGLE -> R.string.mode_single
    }

internal val CaptureProfile.description: Int
    get() = when (this) {
        CaptureProfile.SWEEP -> R.string.settings_capture_caption
        CaptureProfile.QUALITY_YUV -> R.string.burst_help
        CaptureProfile.QUALITY_RAW -> R.string.raw_help
        CaptureProfile.QUICK_SINGLE -> R.string.single_help
    }

internal fun Activity.chooseCaptureMode(onChanged: () -> Unit) {
    val preferences = MainActivity.preferences(this)
    val current = MainActivity.selectedProfile(preferences)
    val choices = column().apply { setPadding(dp(12), dp(12), dp(12), 0) }
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.settings_capture_section)
        .setView(ScrollView(this).apply { addView(choices) })
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    CaptureProfile.entries.forEach { profile ->
        val selected = current == profile
        val item = option(
            profile.displayName, getString(profile.description),
            endIcon = if (selected) R.drawable.ic_check else null,
        ) {
            dialog.dismiss()
            if (!selected) {
                preferences.edit().putString(MainActivity.PREF_PROFILE, profile.name).apply()
                onChanged()
            }
        }
        item.isSelected = selected
        if (selected) item.background = pressable(R.color.tint)
        choices.append(item)
    }
    dialog.show()
}
