package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.ma.HighPass

/**
 * The rules of the high-pass setting on the session screen (v0.2.8), free of Android so they are tested directly.
 *
 * The high-pass changes what the amplifier is asked for and what the speaker plays, so the SNR, distortion and compression of every
 * spot are measured with it in place: it is chosen BEFORE the first spot and then fixed for the session (like the volume). To use another
 * one, start a new session.
 */
object HighPassRules {
    const val OFF = "Off"

    /** The two choices besides Off, in the order the screen lists them. */
    val SLOPES = HighPass.SLOPES

    fun slopeLabel(slopeDb: Int) = HighPass.label(slopeDb)

    /** "Off", "12 dB/oct Butterworth", "24 dB/oct Butterworth". */
    fun optionLabel(slopeDb: Int?) = if (slopeDb == null) OFF else slopeLabel(slopeDb)

    /** Why the setting is locked now, or null when it can be changed. */
    fun fixedNote(spotsKept: Int, busy: Boolean): String? = when {
        busy -> "Cannot change while a spot is being measured."
        spotsKept > 0 -> "Fixed: the $spotsKept ${if (spotsKept == 1) "spot" else "spots"} measured so far were all taken with this high-pass on, and spots with different high-passes do not combine. To use another one, remove the spots or start a new session."
        else -> null
    }

    /** The typed cutoff as Hz, or null when it is not a number from 20 to 20000 (what Music Assistant accepts). */
    fun parseFrequency(text: String): Double? =
        text.trim().removeSuffix("Hz").removeSuffix("hz").trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in HighPass.MIN_HZ..HighPass.MAX_HZ }

    /** The setting from the screen's two inputs: null with slope null (Off); throws with a sentence when the cutoff is missing or out of range. */
    fun build(slopeDb: Int?, frequencyText: String): HighPass? {
        if (slopeDb == null) return null
        val f = parseFrequency(frequencyText) ?: throw IllegalArgumentException("Enter the high-pass frequency in Hz, from 20 to 20000.")
        return HighPass(slopeDb, f)
    }

    /** The help under the setting. */
    const val HELP = "Protects the amplifier and the speaker below the frequency you enter: 12\u00A0dB/oct is one Butterworth section, 24\u00A0dB/oct two. " +
        "It is switched on from the first test sound, so the SNR, distortion and compression of every spot are measured with it, and the fit " +
        "treats its roll-off as part of the target (nothing is boosted or cut to undo it). It stays in the speaker's DSP when the EQ is fitted again."

    /**
     * When the speaker's measured low-frequency -6 dB point ([lfMinus6Hz]) is where the app's high-pass puts it rather than the speaker's own
     * roll-off: the sentence for the result, else null. A 12 dB/oct Butterworth is -6 dB at 0.71 x its cutoff and a 24 dB/oct one at 0.84 x
     * (|H|^2 = 1 / (1 + (fc/f)^2n)); a measured point at or above 0.65 x the cutoff is read as the filter's.
     */
    fun limitNote(hp: HighPass?, lfMinus6Hz: Double): String? {
        if (hp == null || !lfMinus6Hz.isFinite()) return null
        return if (lfMinus6Hz >= 0.65 * hp.frequencyHz) "limit set by the high-pass at ${hp.frequencyText()}" else null
    }
}
