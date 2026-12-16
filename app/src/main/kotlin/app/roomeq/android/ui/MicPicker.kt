package app.roomeq.android.ui

import android.app.Activity
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.engine.CalNames
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.Tokens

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
 * The microphone choice of the level match: the inputs that hear the room ([MicPickerText.offered]), with the mic check's names, the session's
 * microphone preselected when it is connected (else the first USB input), and the calibration state of the chosen input as one line.
 * Any input may be used: a level match measures every preset with the one microphone picked here, so it need not be the session's.
 *
 * The choice is content for a [BottomSheetView]: [addTo] puts it into the body of the 'Level match' sheet of the Compare hub; [show] makes a
 * sheet of its own (title [MicPickerText.TITLE], Cancel and [MicPickerText.USE]) over [host].
 */
class MicPicker(private val act: Activity) {
    /** The sheet the choice sits in (null before [addTo] or [show], and after the own sheet closed). */
    var sheet: BottomSheetView? = null; private set
    var selected = 0; private set
    private var mics: List<PickerMic> = emptyList()
    private var sessionKey: String? = null
    private var done = false
    private val s = Tokens.of(act)
    private val holder = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; tag = "mic-choice" }

    /** The input chosen now (null when no input is offered). */
    val chosen: PickerMic? get() = mics.getOrNull(selected)

    /** At least one input is offered. */
    val hasChoice: Boolean get() = mics.isNotEmpty()

    /** Adds the note, one option card per offered input and the calibration line of the chosen one to the body of [into]. */
    fun addTo(into: BottomSheetView, all: List<PickerMic>, sessionKey: String?, topDp: Int = 0) {
        val list = MicPickerText.offered(all)
        mics = list; this.sessionKey = sessionKey
        selected = MicPickerText.defaultIndex(list, sessionKey)
        sheet = into
        (holder.parent as? ViewGroup)?.removeView(holder)
        into.add(holder, topDp)
        draw()
    }

    /** A sheet of its own over [host]: the same choice, then "Use this microphone" (filled) or Cancel. [onCancel] also runs when the sheet is closed another way. */
    fun show(host: FrameLayout, all: List<PickerMic>, sessionKey: String?, onUse: (PickerMic) -> Unit, onCancel: () -> Unit = {}) {
        val sh = BottomSheetView(act, MicPickerText.TITLE)
        sh.tag = "sheet-mic-picker"
        done = false
        addTo(sh, all, sessionKey, topDp = 4)
        sh.bar.button("Cancel", KitButton.Kind.TEXT) { done = true; sh.dismiss(); onCancel() }.tag = "mic-cancel"
        val use = sh.bar.primary(MicPickerText.USE) {
            val m = chosen ?: return@primary
            done = true; sh.dismiss(); onUse(m)
        }
        use.tag = "mic-use"; use.isEnabled = hasChoice
        sh.showIn(host) { if (!done) onCancel(); sheet = null }
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(top) }

    private fun draw() {
        holder.removeAllViews()
        holder.addView(Kit.text(act, MicPickerText.NOTE, Tokens.Type.VALUE, s.muted), lp(0))
        if (mics.isEmpty()) holder.addView(Kit.text(act, "No audio input found. Plug in the USB mic.", Tokens.Type.BODY, s.ink).apply { tag = "mic-none" }, lp(10))
        mics.forEachIndexed { i, m ->
            val mark = if (MicPickerText.isSession(m, sessionKey)) " \u00B7 session mic" else ""
            holder.addView(OptionCard(act, m.id.shortName + mark, m.listLabel, i == selected) { selected = i; draw() }.apply { tag = "mic-$i" }, lp(8))
        }
        mics.getOrNull(selected)?.let { holder.addView(calLine(it.cal), lp(10)) }
    }

    /** The calibration state of the chosen input: an icon in its tone and one plain line (tagged "cal-status"). */
    private fun calLine(cal: MicCalState): LinearLayout {
        val color = when (cal.tone) { Tone.OK -> s.ok; Tone.WARN -> s.warn; else -> s.danger }
        val icon = if (cal.tone == Tone.OK) Icon.CHECK else Icon.WARN
        return LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP; tag = "cal-line"
            background = Kit.shape(s.surface2, act.dpF(12))
            setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10))
            addView(Kit.icon(act, icon, color, Tokens.Size.ICON_SMALL), LinearLayout.LayoutParams(act.dp(18), act.dp(18)).apply { topMargin = act.dp(1); marginEnd = act.dp(10) })
            addView(Kit.text(act, cal.line.removePrefix("\u2713 "), Tokens.Type.BODY, s.ink).apply { tag = "cal-status" }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }
}
