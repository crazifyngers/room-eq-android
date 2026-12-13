package app.roomeq.android.ui

import app.roomeq.android.engine.OtherEqRules
import app.roomeq.android.engine.OtherEqState
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqFilter
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ma.SetupPlan
import app.roomeq.android.ma.SwitchedOffFilter

/** v0.2.8: the texts and small rules of the "Other EQ" setting, the chain question and the re-enable action, free of Android so they are tested directly. */
object OtherEqText {
    const val ITEM_OFF = "Switch off (default)"
    const val ITEM_KEEP = "Keep"
    val ITEMS = listOf(ITEM_OFF, ITEM_KEEP)

    fun modeAt(position: Int): OtherEqMode = if (position == 1) OtherEqMode.KEEP else OtherEqMode.OFF
    fun positionOf(mode: OtherEqMode): Int = if (mode == OtherEqMode.KEEP) 1 else 0

    fun hp(h: HighPass): String = h.text().replace('\u00A0', ' ')

    /** The label of the adoption tick box. */
    fun adoptLabel(h: HighPass) = "Use this speaker's existing high-pass (${hp(h)}) as the app's high-pass"

    /** What the adoption control shows: [visible] only when the speaker has one adoptable high-pass; [enabled] when it can be ticked; [checked] its value; [note] a short line. */
    data class AdoptState(val visible: Boolean, val enabled: Boolean, val checked: Boolean, val note: String?)

    /**
     * [adoptable]: the speaker's single user high-pass; [current]: the app's high-pass setting now (null: Off); [wants]: the tick the user last gave;
     * [locked]: the setting is locked (a spot is kept or measuring).
     */
    fun adoptState(adoptable: HighPass?, current: HighPass?, wants: Boolean, locked: Boolean): AdoptState {
        if (adoptable == null) return AdoptState(false, false, false, null)
        if (current != adoptable) return AdoptState(true, false, false,
            "The app's high-pass is not the speaker's own (${hp(adoptable)}), so the speaker's one counts as other EQ and follows the setting above; the app adds its own.")
        if (locked) return AdoptState(true, false, wants, null)
        return AdoptState(true, true, wants, if (wants) "It stays where it is in the speaker's DSP list: no second high-pass is added." else "Not taken over: it counts as other EQ and follows the setting above; the app adds its own high-pass.")
    }

    /** True when the value of the tick box should be passed on as "adopt". */
    fun adopts(s: AdoptState) = s.visible && s.enabled && s.checked

    /**
     * The read-only line list under the setting while no spot is kept: what the speaker has now. [live] = every other-EQ filter (on or off),
     * [adoptedIndex] the filter that would be taken over (neither switched off nor kept), [gains] the reported config gains.
     */
    fun liveLines(mode: OtherEqMode, live: List<OtherEqFilter>?, gains: List<String>, adoptedIndex: Int?): List<String> {
        if (live == null) return emptyList()
        val on = live.filter { it.enabled && it.index != adoptedIndex }
        val out = ArrayList<String>()
        if (on.isEmpty()) out += "The speaker has no other EQ switched on."
        else out += (if (mode == OtherEqMode.OFF) "Would be switched off: " else "Would stay on: ") + on.joinToString("; ") { it.description } + "."
        val off = live.filter { !it.enabled }
        if (off.isNotEmpty()) out += "Already off: ${off.joinToString("; ") { it.description }}."
        if (gains.isNotEmpty()) out += "Gains in the DSP (reported, not changed): ${gains.joinToString("; ")}."
        return out
    }

    /** The filters the step checklist names: switched off in mode OFF (from the confirmed [plan] when there is one, else the live list), or kept. */
    fun checklistFilters(mode: OtherEqMode, plan: SetupPlan?, live: List<OtherEqFilter>?, adoptedIndex: Int?): List<String> {
        if (plan != null) return if (mode == OtherEqMode.OFF) plan.switchedOff else plan.keptOther
        return live.orEmpty().filter { it.enabled && it.index != adoptedIndex }.map { it.description }
    }

    /** The recorded other EQ as one line for a session (live details, saved session). */
    fun recordedLine(state: OtherEqState?, mode: OtherEqMode, recorded: Boolean = true): String {
        if (!recorded) return "${OtherEqRules.LABEL_KEEP} (not recorded)"
        val m = OtherEqRules.optionLabel(state?.mode ?: mode)
        return when {
            state == null -> m
            state.switchedOff.isNotEmpty() -> "$m: ${state.switchedOff.size} switched off"
            state.kept.isNotEmpty() -> "$m: ${state.kept.size} left running"
            else -> "$m: none on the speaker"
        }
    }

    /** Detail rows of a session: the line, the filters switched off, the kept ones, the gains. */
    fun recordedRows(state: OtherEqState?, mode: OtherEqMode, recorded: Boolean = true): List<Pair<String, String>> = buildList {
        add("Other EQ" to recordedLine(state, mode, recorded))
        if (state != null && recorded) {
            if (state.switchedOff.isNotEmpty()) add("Switched off" to state.switchedOff.joinToString("\n") { it.description })
            if (state.kept.isNotEmpty()) add("Left running" to state.kept.joinToString("\n") { it.description })
            if (state.gains.isNotEmpty()) add("DSP gains" to state.gains.joinToString("; "))
        }
    }

    /** The old-file note, or null when the session recorded its other EQ. */
    fun oldFileNote(recorded: Boolean): String? = if (recorded) null else OtherEqRules.OLD_FILE_NOTE

    // ---- chain question

    fun chainTitle(plan: SetupPlan, speaker: String): String = when {
        plan.dspWasOff && plan.others.isNotEmpty() -> "DSP is off for $speaker"
        plan.switchedOff.isNotEmpty() -> "Other EQ on $speaker"
        else -> "Check the chain on $speaker"
    }

    fun chainButton(plan: SetupPlan): String = when {
        plan.switchedOff.isNotEmpty() -> "Switch off and measure"
        plan.dspWasOff && plan.others.isNotEmpty() -> "Switch on and measure"
        else -> "Measure"
    }

    /** One titled group of the chain question: [note] is one short line under the title, each item names one filter. */
    class ChainGroup(val title: String, val note: String?, val items: List<String>, val numbered: Boolean = false)

    /** The chain question as data: [notes] are the lines to read first, [groups] the four lists, [closing] what the button does. */
    class ChainConfirm(val notes: List<String>, val groups: List<ChainGroup>, val closing: String)

    const val GROUP_WILL_RUN = "Will run"
    const val GROUP_SWITCHED_OFF = "Switched off"
    const val GROUP_TAKEN_OVER = "Taken over by this app"
    const val GROUP_UNCHANGED = "Unchanged"

    /**
     * The exact chain the measurement runs with, as four lists: will run, switched off, taken over by this app, unchanged (an empty list after
     * the first is left out). The closing line says what the button does, because the dialog sits above a button that writes to the speaker
     * and plays test sounds.
     */
    fun chainConfirm(plan: SetupPlan, speaker: String): ChainConfirm {
        val notes = ArrayList<String>()
        if (plan.dspWasOff && plan.others.isNotEmpty()) notes += "Confirming turns DSP on, which also turns on: ${plan.others.joinToString("; ")}."
        notes += plan.notes
        val groups = ArrayList<ChainGroup>()
        groups += if (plan.chain.isEmpty()) ChainGroup(GROUP_WILL_RUN, null, listOf("Nothing: DSP stays off"))
        else ChainGroup(GROUP_WILL_RUN, null, plan.chain, numbered = true)
        if (plan.switchedOff.isNotEmpty()) groups += ChainGroup(GROUP_SWITCHED_OFF, "Stay in the DSP list, not deleted. Undo switches them back on.", plan.switchedOff)
        plan.adopted?.let { groups += ChainGroup(GROUP_TAKEN_OVER, "Stays where it is. No second high-pass is added.", listOf(it)) }
        val unchanged = plan.keptOther.map { "$it (other EQ, kept)" } + plan.userHighPasses.map { "High-pass of yours: $it" } +
            plan.gainsReported.map { "$it (reported, not changed)" }
        if (unchanged.isNotEmpty()) groups += ChainGroup(GROUP_UNCHANGED, null, unchanged)
        val button = chainButton(plan)
        val closing = if (plan.changed) "$button writes this to $speaker's DSP, then plays test sounds. \"Undo this app's last change\" puts the chain back as it was."
        else "$button plays test sounds with this chain. Nothing in $speaker's DSP is changed."
        return ChainConfirm(notes, groups, closing)
    }

    /** The same question as plain text (event log and tests): notes, then each group's title and items, then the closing line. */
    fun chainBody(plan: SetupPlan, speaker: String): String {
        val c = chainConfirm(plan, speaker)
        return buildString {
            c.notes.forEach { append(it).append("\n\n") }
            for (g in c.groups) {
                append(g.title).append(if (g.note != null) " (${g.note})" else "").append(":\n")
                g.items.forEachIndexed { i, t -> append(if (g.numbered) "${i + 1}. " else "- ").append(t).append("\n") }
                append("\n")
            }
            append(c.closing)
        }
    }

    // ---- re-enable

    const val REENABLE_BUTTON = "Re-enable other EQ…"
    const val REENABLE_TITLE = "Switch other EQ back on?"

    fun reenableIntro(speaker: String) = "These filters in $speaker's DSP list were switched off by this app for the measurement. Tick the ones to switch back on. " +
        "The app's high-pass and fit stay as they are, and nothing else changes. A filter that was edited or removed in Music Assistant since is not found and is left alone. " +
        "\"Undo this app's last change\" can put it back."

    const val REENABLE_FOOTER = "Switching them back on changes the sound: measure again with the setting you want."

    fun reenableItems(f: List<SwitchedOffFilter>): List<String> = f.map { it.description }

    /** True when the button is offered. */
    fun reenableOffered(state: OtherEqState?): Boolean = state != null && state.switchedOff.isNotEmpty()

    fun reenableEventDetail(r: app.roomeq.android.ma.ReenableResult): String =
        "other EQ switched back on: " + r.summary()
}
