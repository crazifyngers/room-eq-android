package app.roomeq.android.ui

import android.app.Activity
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.engine.CalNames
import app.roomeq.android.engine.InputDeviceId

/** The calibration state of one input, as the Setup screen shows it: [tone] green (OK), amber (WARN) or red (ERROR) and one plain [line]; [details] is the raw reason of an error, for a Details expander. */
class MicCalState(val tone: Tone, val line: String, val details: String? = null) {
    val calibrated: Boolean get() = tone == Tone.OK
}

/** One input offered by the level match's microphone step. [listLabel] is the name the mic check's list uses ("[USB] UMM-6 (USB_DEVICE, id 12)"). */
class PickerMic(val id: InputDeviceId, val listLabel: String, val cal: MicCalState)

/** Words and rules of the microphone step of the level match (no Android view here, so they are unit-testable). */
object MicPickerText {
    const val TITLE = "Microphone for the level match"
    const val USE = "Use this microphone"
    const val NOTE = "Pick the input the level match listens with. Every preset is measured with this one microphone in one run, so it need not be the microphone the session was measured with."

    /**
     * Input types that hear the room: the phone's microphones, USB and wired inputs. Not offered: REMOTE_SUBMIX (the phone's own audio output,
     * not a microphone), TELEPHONY, FM_TUNER, BUS, HDMI and Bluetooth SCO (8 or 16 kHz voice link).
     */
    val MEASURING_TYPES = setOf("BUILTIN_MIC", "USB_DEVICE", "USB_HEADSET", "USB_ACCESSORY", "WIRED_HEADSET", "LINE_ANALOG", "LINE_DIGITAL")

    /** The inputs the picker offers: those of [MEASURING_TYPES], in the order given. */
    fun offered(mics: List<PickerMic>): List<PickerMic> = mics.filter { it.id.type in MEASURING_TYPES }

    /** Green with a check mark when a valid file is stored, red with the reason when it cannot be read, amber when there is none (the same three states as Setup). */
    fun calState(storedText: String?, storedName: String?): MicCalState {
        if (storedText.isNullOrBlank()) return MicCalState(Tone.WARN, "No calibration file for this input: the levels are relative to the mic. Load the mic's file in the session's Microphone sheet for real levels.")
        val c = try { MicCal.parse(storedText) } catch (e: Exception) {
            return MicCalState(Tone.ERROR, "The stored calibration file cannot be used. Load the mic's file again.", details = PlainError.say(e).details)
        }
        return MicCalState(Tone.OK, "\u2713 Calibration file loaded: ${CalNames.shown(storedName, c.headerLines.firstOrNull())} (${Fmt.hzRange(c.minHz, c.maxHz)}). The levels are corrected for this mic.")
    }

    /** The index of the input to start on: the session's own (matched on name|type), else the first USB input, else the first. */
    fun defaultIndex(mics: List<PickerMic>, sessionKey: String?): Int {
        mics.indexOfFirst { it.id.key == sessionKey }.takeIf { it >= 0 }?.let { return it }
        return mics.indexOfFirst { it.id.usb }.takeIf { it >= 0 } ?: 0
    }

    fun isSession(m: PickerMic, sessionKey: String?) = m.id.key == sessionKey
}

/**
 * The microphone step of the level match: the inputs that hear the room ([MicPickerText.offered]), with the mic check's names, the session's
 * microphone preselected when it is connected (else the first USB input), and the calibration state of the chosen input as one coloured line.
 * Any input may be used: a level match measures every preset with the one microphone picked here, so it need not be the session's. The sheet
 * closes by itself when done.
 */
class MicPicker(private val ui: Ui, private val act: Activity) {
    var sheet: Sheet? = null; private set
    var selected = 0; private set
    private lateinit var mics: List<PickerMic>
    private var sessionKey: String? = null
    private var done = false

    fun show(all: List<PickerMic>, sessionKey: String?, onUse: (PickerMic) -> Unit, onCancel: () -> Unit = {}) {
        val list = MicPickerText.offered(all)
        mics = list; this.sessionKey = sessionKey
        selected = MicPickerText.defaultIndex(list, sessionKey)
        val sh = ui.sheet().title(MicPickerText.TITLE)
        sh.root.tag = "sheet-mic-picker"
        done = false
        fun draw() {
            sh.body.removeAllViews()
            sh.note(MicPickerText.NOTE, top = 0)
            if (mics.isEmpty()) sh.note("No audio input found. Plug in the USB mic.")
            mics.forEachIndexed { i, m ->
                val mark = if (MicPickerText.isSession(m, sessionKey)) " \u00B7 session mic" else ""
                sh.option(m.id.shortName + mark, m.listLabel, on = i == selected, tag = "mic-$i") { selected = i; draw() }
            }
            val m = mics.getOrNull(selected) ?: return
            sh.add(Callouts.callout(act, ui.pal, m.cal.tone, m.cal.line, plain = true).apply { tag = "cal-status" }, top = 10)
        }
        draw()
        sh.primary(MicPickerText.USE, enabled = list.isNotEmpty()) {
            val m = mics.getOrNull(selected) ?: return@primary
            done = true; sh.dismiss(); onUse(m)
        }
        sh.secondary("Cancel") { done = true; sh.dismiss(); onCancel() }
        sh.onDismiss = { if (!done) onCancel(); sheet = null }
        sheet = sh
        sh.show()
    }
}
