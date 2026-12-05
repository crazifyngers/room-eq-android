package app.roomeq.android.ui

import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * Targeting SDK 35 the window is edge-to-edge on Android 15+: the system no longer insets it, so a screen that does nothing
 * draws its first lines under the status bar and its last under the navigation bar or the keyboard. [pad] keeps the content of
 * [v] clear of the status bar, the camera cut-out, the navigation bar and the keyboard, on top of the padding the view has
 * without insets ([left], [top], [right], [bottom]). On older Android, where the system already insets the window, the insets
 * it passes down are zero and nothing is added.
 */
object Insets {
    fun pad(v: View, left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) {
        v.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(left + b.left, top + b.top, right + b.right, bottom + b.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    left + insets.systemWindowInsetLeft, top + insets.systemWindowInsetTop,
                    right + insets.systemWindowInsetRight, bottom + insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        v.requestApplyInsets()
    }
}
