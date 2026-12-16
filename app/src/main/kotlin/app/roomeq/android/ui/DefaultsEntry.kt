package app.roomeq.android.ui

import android.app.Activity

/**
 * Settings, "New curves start with": the user's own fit defaults and distortion limits for new curves. The rows exist (redesign 2026-12);
 * what they open is built later, here and nowhere else. Until then each row says that it is not available yet.
 */
object DefaultsEntry {
    const val NOT_AVAILABLE = "Not available yet"

    /** Settings › New curves start with › Fit defaults. */
    fun openFitDefaults(a: Activity, ui: Ui) { ui.toast(NOT_AVAILABLE) }

    /** Settings › New curves start with › Distortion limits. */
    fun openDistortionLimits(a: Activity, ui: Ui) { ui.toast(NOT_AVAILABLE) }

    /** The rows' second lines: the built-in values new curves start from today. */
    const val FIT_DEFAULTS_LINE = "The built-in values"
    const val DISTORTION_LIMITS_LINE = "The built-in values"
}
