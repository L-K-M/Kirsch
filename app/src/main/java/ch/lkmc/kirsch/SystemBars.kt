package ch.lkmc.kirsch

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * Edge-to-edge window handling.
 *
 * An app targeting API 35 is drawn edge to edge on Android 15 whether it asks
 * or not: `windowDrawsSystemBarBackgrounds` is forced on, and the theme's
 * `statusBarColor`/`navigationBarColor` are ignored. Without explicit inset
 * handling, content lands under the status bar, the display cutout, and the
 * gesture bar.
 *
 * [optIn] enables the same behavior on older releases. Each view receives
 * the full insets before any padding has been applied by the decor.
 */
object SystemBars {
    fun optIn(activity: Activity) {
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            activity.window.setDecorFitsSystemWindows(false)
        }
    }

    /**
     * Adds the system-bar and display-cutout insets to [view]'s existing
     * padding on the requested edges. Insets are passed on unconsumed, so
     * descendant views still receive them in full.
     *
     * Call once per view, before insets have been dispatched to it —
     * typically while building the layout. The view's padding at call time
     * becomes the baseline the insets are added to, so calling this again
     * after a dispatch would take already-inset padding as the new baseline
     * and double it. For the same reason, do not nest padded views: because
     * insets are passed on unconsumed, a descendant that also calls this
     * applies them a second time.
     */
    fun pad(
        view: View,
        left: Boolean = false,
        top: Boolean = false,
        right: Boolean = false,
        bottom: Boolean = false,
        includeIme: Boolean = false,
    ) {
        val startLeft = view.paddingLeft
        val startTop = view.paddingTop
        val startRight = view.paddingRight
        val startBottom = view.paddingBottom
        // Fixed for the life of the listener, which fires on every IME
        // animation frame, rotation, and multi-window change.
        val types = WindowInsets.Type.systemBars() or
            WindowInsets.Type.displayCutout() or
            if (includeIme) WindowInsets.Type.ime() else 0
        view.setOnApplyWindowInsetsListener { target, insets ->
            val bars = insets.getInsets(types)
            target.setPadding(
                startLeft + if (left) bars.left else 0,
                startTop + if (top) bars.top else 0,
                startRight + if (right) bars.right else 0,
                startBottom + if (bottom) bars.bottom else 0,
            )
            insets
        }
        view.requestApplyInsets()
    }
}
