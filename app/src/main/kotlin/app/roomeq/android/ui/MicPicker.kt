package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.engine.CalNames
import app.roomeq.android.engine.InputDeviceId

/** The calibration state of one input, as the Setup screen shows it: [tone] green (OK), amber (WARN) or red (ERROR) and one plain [line]. */
class MicCalState(val tone: Tone, val line: String) {
    val calibrated: Boolean get() = tone == Tone.OK
}

/** One input offered by the level match's microphone step. [listLabel] is the name the mic check's list uses ("[USB] UMM-6 (USB_DEVICE, id 12)"). */
class PickerMic(val id: InputDeviceId, val listLabel: String, val cal: MicCalState)

/** Words and rules of the microphone step of the level match (no Android view here, so they are unit-testable). */
object MicPickerText {
    const val TITLE = "Microphone for the level match"
    const val USE = "Use this microphone"
    const val CONFIRM_TITLE = "Use a different microphone?"
    const val USE_SESSION = "Use the session mic"

    /** Green with a check mark when a valid file is stored, red with the reason when it cannot be read, amber when there is none (the same three states as Setup). */
    fun calState(storedText: String?, storedName: String?): MicCalState {
        if (storedText.isNullOrBlank()) return MicCalState(Tone.WARN, "No calibration file for this input: the levels are relative to the mic. Load the mic's file in the session's Microphone sheet for real levels.")
        val c = try { MicCal.parse(storedText) } catch (e: Exception) {
            return MicCalState(Tone.ERROR, "The stored calibration file cannot be used: ${e.message ?: e.javaClass.simpleName}. Load the mic's file again.")
        }
        return MicCalState(Tone.OK, "\u2713 Calibration file loaded: ${CalNames.shown(storedName, c.headerLines.firstOrNull())} (${Fmt.hzRange(c.minHz, c.maxHz)}). The levels are corrected for this mic.")
    }

    /** The index of the input to start on: the session's own (matched on name|type), else the first USB input, else the first. */
    fun defaultIndex(mics: List<PickerMic>, sessionKey: String?): Int {
        mics.indexOfFirst { it.id.key == sessionKey }.takeIf { it >= 0 }?.let { return it }
        return mics.indexOfFirst { it.id.usb }.takeIf { it >= 0 } ?: 0
    }

    fun isSession(m: PickerMic, sessionKey: String?) = m.id.key == sessionKey

    /** The plain warning for an input that is not the session's mic; its calibration state is the coloured line above it (amber or red when there is no usable file). */
    fun warnings(m: PickerMic, sessionKey: String?, sessionName: String?): List<String> = buildList {
        if (!isSession(m, sessionKey)) add(
            if (sessionName != null) "This is not the microphone the session was measured with ($sessionName). Levels from another microphone are not comparable with the session's sweeps."
            else "This is not the microphone the session was measured with. Levels from another microphone are not comparable with the session's sweeps.",
        )
    }

    fun confirmText(chosen: PickerMic, sessionName: String?, sessionAvailable: Boolean) = buildString {
        append("The session was measured with ${sessionName ?: "another microphone"}. You picked ${chosen.id.shortName}.")
        append(" Level-matching with a different microphone gives levels that cannot be compared with the session.")
        append(if (sessionAvailable) "\n\nUse the session mic, or go on with ${chosen.id.shortName}?" else "\n\nThe session's microphone is not connected right now. Plug it in, or go on with ${chosen.id.shortName}.")
    }
}

/**
 * The microphone step of the level match: the same list and names as the mic check, the session's microphone preselected, the calibration state of
 * the chosen input as one coloured line and a plain warning when it is not the session's. A different microphone needs a confirmation whose filled
 * button is "Use the session mic". The sheet closes by itself when done.
 */
class MicPicker(private val ui: Ui, private val act: Activity) {
    var sheet: Sheet? = null; private set
    var confirm: AlertDialog? = null; private set
    var selected = 0; private set
    private lateinit var mics: List<PickerMic>
    private var sessionKey: String? = null
    private var done = false

    fun show(list: List<PickerMic>, sessionKey: String?, onUse: (PickerMic, isSessionMic: Boolean) -> Unit, onCancel: () -> Unit = {}) {
        mics = list; this.sessionKey = sessionKey
        selected = MicPickerText.defaultIndex(list, sessionKey)
        val sh = ui.sheet().title(MicPickerText.TITLE)
        sh.root.tag = "sheet-mic-picker"
        done = false
        fun draw() {
            sh.body.removeAllViews()
            sh.note("Pick the input the level match listens with. The session's own microphone is chosen for you.", top = 0)
            if (mics.isEmpty()) sh.note("No audio input found. Plug in the USB mic.")
            mics.forEachIndexed { i, m ->
                val mark = if (MicPickerText.isSession(m, sessionKey)) " \u00B7 session mic" else ""
                sh.option(m.id.shortName + mark, m.listLabel, on = i == selected, tag = "mic-$i") { selected = i; draw() }
            }
            val m = mics.getOrNull(selected) ?: return
            sh.add(Callouts.callout(act, ui.pal, m.cal.tone, m.cal.line, plain = true).apply { tag = "cal-status" }, top = 10)
            MicPickerText.warnings(m, sessionKey, mics.firstOrNull { MicPickerText.isSession(it, sessionKey) }?.id?.shortName).forEachIndexed { n, w ->
                sh.add(Callouts.callout(act, ui.pal, Tone.WARN, w, plain = true).apply { tag = "mic-warning-$n" }, top = 8)
            }
        }
        draw()
        sh.primary(MicPickerText.USE, enabled = list.isNotEmpty()) {
            val m = mics.getOrNull(selected) ?: return@primary
            if (MicPickerText.isSession(m, sessionKey)) { done = true; sh.dismiss(); onUse(m, true) }
            else askConfirm(sh, m) { mic, isSession -> onUse(mic, isSession) }
        }
        sh.secondary("Cancel") { done = true; sh.dismiss(); onCancel() }
        sh.onDismiss = { if (!done) onCancel(); sheet = null }
        sheet = sh
        sh.show()
    }

    /** "Use a different microphone?": the filled button is the safe answer. */
    private fun askConfirm(sh: Sheet, chosen: PickerMic, go: (PickerMic, Boolean) -> Unit) {
        val session = mics.firstOrNull { MicPickerText.isSession(it, sessionKey) }
        val text = MicPickerText.confirmText(chosen, session?.id?.shortName, session != null)
        val body = listOf(ui.dialogText(text))
        confirm = if (session != null) ui.dialogOf(
            MicPickerText.CONFIRM_TITLE, body, ok = MicPickerText.USE_SESSION,
            onOk = { selected = mics.indexOf(session); done = true; sh.dismiss(); go(session, true) },
            cancel = "Use ${chosen.id.shortName}", okPrimary = true, onCancel = { done = true; sh.dismiss(); go(chosen, false) },
        ) else ui.dialogOf(
            MicPickerText.CONFIRM_TITLE, body, ok = "Back", onOk = {},
            cancel = "Use ${chosen.id.shortName}", okPrimary = true, onCancel = { done = true; sh.dismiss(); go(chosen, false) },
        )
    }
}
