package app.roomeq.android.engine

import app.roomeq.android.ma.OtherEq
import app.roomeq.android.ma.OtherEqFilter
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ma.SetupPlan
import app.roomeq.android.ma.SwitchedOffFilter

/**
 * v0.2.8: what a session recorded about the speaker's other EQ (the filters in its DSP list that change the frequency response and are not
 * this app's): the setting ([mode]), the filters this app switched off ([switchedOff], oldest first, no duplicates), the filters left running
 * ([kept], with their content hashes, for the stale-chain check), the chain that was active during the sweeps ([activeChain], one line per filter,
 * "(this app)" / "(other EQ, kept)" marked) and the config-level gains that were not 0 dB ([gains]).
 */
data class OtherEqState(
    val mode: OtherEqMode,
    val switchedOff: List<SwitchedOffFilter> = emptyList(),
    val activeChain: List<String> = emptyList(),
    val gains: List<String> = emptyList(),
    val kept: List<SwitchedOffFilter> = emptyList(),
) {
    /** The same session continued: filters switched off earlier stay in the list (a later prepare finds them off already and lists none). */
    fun mergedWith(previous: OtherEqState?): OtherEqState {
        if (previous == null) return this
        val all = (previous.switchedOff + switchedOff).distinctBy { it.type to it.hash }
        val keptAll = (previous.kept + kept).distinctBy { it.type to it.hash }
        return copy(switchedOff = all, kept = keptAll)
    }
}

/** The rules and texts of the "Other EQ on this speaker" setting on the session screen (v0.2.8), free of Android so they are tested directly. */
object OtherEqRules {
    const val LABEL_OFF = "Switch off"
    const val LABEL_KEEP = "Keep"
    const val TITLE = "Other EQ on this speaker"

    /** A session file saved before 0.2.8 has no record: it was measured with the other EQ left on. */
    const val OLD_FILE_NOTE = "Saved before 0.2.8: other EQ was left on (Keep)"

    fun optionLabel(mode: OtherEqMode) = if (mode == OtherEqMode.OFF) LABEL_OFF else LABEL_KEEP

    const val HELP = "Other EQ is any filter in the speaker's DSP list that changes the sound and is not this app's: parametric EQ, tone control, " +
        "high/low-pass and convolution (room correction). With \"Switch off\" (default) they are switched off for the measurement, so the app measures the speaker " +
        "and the room without them and the fit does not correct what they already correct. They stay in the DSP list, switched off, nothing is deleted, and you can " +
        "switch them back on from the session screen or with Undo. With \"Keep\" they keep running and the measurement (and the fit) contains them. " +
        "Limiters, compressors, gain, balance, stereo width, crossfeed and transpose are never touched. Gains set on the whole DSP (input/output gain) are listed but not changed. " +
        "Chosen before the first spot and then fixed for the session."

    /** Why the setting is locked now, or null when it can be changed. */
    fun fixedNote(spotsKept: Int, busy: Boolean): String? = when {
        busy -> "Cannot change while a spot is being measured."
        spotsKept > 0 -> "Fixed: the $spotsKept ${if (spotsKept == 1) "spot" else "spots"} measured so far were all taken with the other EQ set this way, and spots measured with a different chain do not combine. To change it, remove the spots or start a new session."
        else -> null
    }

    /** The preparation row of the step checklist: what happens to the speaker's other EQ ([list] = the filters concerned, described). Null when there are none. */
    fun checklistText(mode: OtherEqMode, list: List<String>): String? = when {
        list.isEmpty() -> null
        mode == OtherEqMode.OFF -> "Switch off other EQ on the speaker: ${list.joinToString("; ")} (they stay in the DSP list, switched off)"
        else -> "Keep other EQ: ${list.joinToString("; ")}"
    }

    /**
     * The lines the confirmation shows before anything is written: the exact chain that will run, then what is switched off (and where it stays),
     * what is left running, the gains that are only reported, an adoption or the reason none was made, the user's high-passes when there are several,
     * and the notes (a changed chain, ...). Empty when there is nothing to show.
     */
    fun confirmLines(plan: SetupPlan, speaker: String): List<String> {
        val out = ArrayList<String>()
        if (plan.dspWasOff && plan.others.isNotEmpty()) out += "DSP is switched off for $speaker. This switches it on, which also turns on: ${plan.others.joinToString("; ")}."
        out += "The chain that will run during the measurement: " + if (plan.chain.isEmpty()) "(nothing: DSP stays off)" else plan.chain.joinToString(" > ")
        if (plan.switchedOff.isNotEmpty()) out += "Switched off: ${plan.switchedOff.joinToString("; ")}. They stay in the speaker's DSP list, switched off, not deleted, " +
            "and can be switched back on from the session screen or by Undo."
        if (plan.keptOther.isNotEmpty()) out += "Left running (other EQ, kept): ${plan.keptOther.joinToString("; ")}."
        if (plan.gainsReported.isNotEmpty()) out += "Gains set in the speaker's DSP (reported, not changed): ${plan.gainsReported.joinToString("; ")}."
        plan.adopted?.let { out += "Taken over as this app's high-pass: $it. It stays where it is; no second high-pass is added." }
        if (plan.userHighPasses.isNotEmpty()) out += "High-passes of yours in the chain: ${plan.userHighPasses.joinToString("; ")}."
        out += plan.notes
        return out
    }

    /**
     * Refine / later spots: what changed in the speaker's other EQ since the session recorded it ([recorded]; [now] = the other-EQ filters of the live
     * chain). Empty when it is as recorded. Mode OFF: every recorded switched-off filter must still be off and no other EQ may be on; mode KEEP: the filters
     * that were running must still be there with the same content (hash) and no new one may be on.
     */
    fun staleNotes(recorded: OtherEqState, now: List<OtherEqFilter>): List<String> {
        val live = now.filter { it.enabled }
        val problems = ArrayList<String>()
        when (recorded.mode) {
            OtherEqMode.OFF -> {
                val known = recorded.switchedOff.map { it.type to it.hash }.toSet()
                val on = live.filter { it.type to it.hash in known }
                val fresh = live.filter { it.type to it.hash !in known }
                if (on.isNotEmpty()) problems += "switched on again: ${on.joinToString("; ") { it.description }}"
                if (fresh.isNotEmpty()) problems += "other EQ that was not there at the first spot is on: ${fresh.joinToString("; ") { it.description }}"
            }
            OtherEqMode.KEEP -> {
                val liveKeys = live.map { it.type to it.hash }
                val gone = recorded.kept.filter { it.type to it.hash !in liveKeys }
                val known = recorded.kept.map { it.type to it.hash }.toSet()
                val fresh = live.filter { it.type to it.hash !in known }
                if (gone.isNotEmpty()) problems += "changed or switched off: ${gone.joinToString("; ") { it.description }}"
                if (fresh.isNotEmpty()) problems += "other EQ that was not running at the first spot is on: ${fresh.joinToString("; ") { it.description }}"
            }
        }
        if (problems.isEmpty()) return emptyList()
        val tail = if (recorded.mode == OtherEqMode.OFF) " It is switched off again before measuring." else " Spots measured with a different chain do not combine well: check it, or start a new session."
        return listOf("The speaker's other EQ changed since the first spot: ${problems.joinToString("; ")}.$tail")
    }
}
