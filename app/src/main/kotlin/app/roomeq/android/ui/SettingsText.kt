package app.roomeq.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Tokens

/**
 * The words of Settings and its sheets (no Android views here, so they are unit-tested on the host): what each row's second line says.
 * Nothing is invented: every value comes from what the screen already knows (the connection, the stored token, the stored calibration
 * file, the test-sound check).
 */
object SettingsText {
    /** A microphone as the user knows it: "Phone microphone", "UMM-6 (USB)"; the input's technical name stays in the mic sheet and the mic check. */
    fun micName(d: android.media.AudioDeviceInfo): String = when {
        d.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone microphone"
        app.roomeq.android.capture.AudioInputs.isUsb(d) -> "${d.productName} (USB)"
        else -> "${d.productName} (${app.roomeq.android.capture.AudioInputs.typeName(d).lowercase().replace('_', ' ')})"
    }

    /** The Music Assistant row: "Connected · version 2.7.0 · token stored", "Not connected · token stored", "Not set up", "Connecting…". */
    fun maValue(connected: Boolean, connecting: Boolean, hasToken: Boolean, version: String?): String = when {
        connecting -> "Connecting\u2026"
        !hasToken -> "Not set up"
        connected -> "Connected" + (version?.let { " \u00B7 version $it" } ?: "") + " \u00B7 token stored"
        else -> "Not connected \u00B7 token stored"
    }

    /** A microphone row: "Calibration mic.txt · 10 Hz to 20 kHz · dB SPL calibrated", "No calibration file" or "The stored calibration file cannot be read". */
    fun micValue(fileName: String?, range: String?, unreadable: Boolean, splCalibrated: Boolean): String {
        val file = when {
            fileName != null -> "Calibration $fileName" + (range?.let { " \u00B7 $it" } ?: "")
            unreadable -> "The stored calibration file cannot be read"
            else -> "No calibration file"
        }
        return file + if (splCalibrated) " \u00B7 dB\u00A0SPL calibrated" else ""
    }

    /** The Source row of Test sounds. */
    fun soundsSource(hosted: Boolean, base: String): String =
        if (!hosted) "Served by this phone over HTTPS"
        else "Hosted https folder fallback" + base.trim().removePrefix("https://").takeIf { it.isNotEmpty() }?.let { " \u00B7 $it" }.orEmpty()

    /** The Check test sounds row: "Not checked yet", or "Last check 6:12 PM · passed" ([time] already reads 12-hour). */
    fun soundsCheck(ok: Boolean?, time: String?, running: Boolean = false): String = when {
        running -> "Checking\u2026"
        ok == null || time == null -> "Not checked yet"
        else -> "Last check $time \u00B7 " + if (ok) "passed" else "failed"
    }

    /**
     * A failed test-sound check in plain words ([PlainError.Say]). The check reports "Check failed while <step>: <exception class>: <message>
     * (caused by …)": the card names the step in plain words, and the whole report goes under Details. A report without that form (no private
     * network address) is already plain and has no details.
     */
    fun soundsFailure(report: String): PlainError.Say {
        val m = FAILED_WHILE.find(report) ?: return PlainError.Say(report, null)
        val raw = m.groupValues[1]
        val step = when {
            raw.startsWith("TLS handshake") -> "connecting to this phone's https server"
            raw.startsWith("fetching") -> "fetching a test sound from this phone"
            else -> raw
        }
        return PlainError.Say("The check stopped while $step, so Music Assistant may not be able to fetch the test sounds. Nothing was played.", report)
    }
    private val FAILED_WHILE = Regex("""^Check failed while (.+?): """)

    /** The connection log as the screen shows it: the last [n] lines, newest first, in plain words. */
    fun events(lines: List<String>, n: Int): String {
        val l = lines.takeLast(n).reversed()
        return if (l.isEmpty()) "No events yet." else l.joinToString("\n") { app.roomeq.android.engine.EventLog.plain(it) }
    }
}

/** A text field in the kit's look: 16 sp ink text, a muted hint, a 1 dp outline with 12 dp corners, a muted label above. */
object KitField {
    /** The muted label above a field. */
    fun label(ctx: Context, text: String): TextView =
        Kit.text(ctx, text, Tokens.Type.CAPTION, Tokens.of(ctx).muted, medium = true).apply { setPadding(0, ctx.dp(14), 0, ctx.dp(6)) }

    fun edit(ctx: Context, value: String, hint: String, password: Boolean = false, number: Boolean = false, tag: String? = null): EditText {
        val s = Tokens.of(ctx)
        return EditText(ctx).apply {
            this.hint = hint; setText(value); isSingleLine = true
            textSize = Tokens.Type.LEAD
            setTextColor(s.ink); setHintTextColor(s.muted)
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            typeface = Typeface.DEFAULT   // a password field switches to monospace; the kit's look is one face
            background = Kit.shape(s.surface, ctx.dpF(12), s.border, ctx.dp(1))
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
            minHeight = ctx.dp(Tokens.Size.TOUCH); minimumHeight = ctx.dp(Tokens.Size.TOUCH)
            this.tag = tag
        }
    }
}

/**
 * The microphone permission was refused: an amber card with the reason in plain words, and a way forward ("Open app settings" to
 * allow it there, "Try again" to ask once more). Used by the mic check and by the dB SPL calibration.
 */
object MicPermission {
    const val TITLE = "The microphone is not allowed"
    const val BODY = "The microphone permission is needed to measure. Allow it in the phone's app settings, or try again."

    /** The card with its two buttons under it; [onTryAgain] asks for the permission (or starts) again. */
    fun card(a: Activity, onTryAgain: () -> Unit): View {
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; tag = "mic-denied" }
        box.addView(AttentionCard(a, TITLE, BODY), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(KitButton(a, "Open app settings", KitButton.Kind.OUTLINE, small = true).apply { tag = "mic-open-settings"; setOnClickListener { openSettings(a) } })
        row.addView(KitButton(a, "Try again", KitButton.Kind.TEXT, small = true).apply { tag = "mic-try-again"; setOnClickListener { onTryAgain() } },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = a.dp(8) })
        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(4) })
        return box
    }

    /** The phone's own settings page of this app, where the permission can be allowed. */
    fun openSettings(a: Activity) {
        runCatching {
            a.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", a.packageName, null)))
        }
    }
}
