package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.sortedByFrequency
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.JsonCanon
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** v0.3.1: one thing an Apply would change on the speaker, in words for the Apply sheet. */
class ApplyChange(val kind: Kind, val side: Side?, val text: String) {
    enum class Kind { NOT_ON_SPEAKER, BANDS, GAIN, EQ_OFF, DSP_OFF, HIGH_PASS, OTHER_EQ }
}

/**
 * v0.3.1: is the selected curve / pass (and choice) the one on the speaker? [applied] when this app's filter read back from
 * Music Assistant holds exactly the bands (per side) and gains of that choice, is on, DSP is on, the app's high-pass is the session's and (other EQ
 * off sessions) no other EQ is running. Then Apply is greyed out and reads "Applied · 10:42 AM" ([atMs] from the session's Apply event; null when the
 * speaker holds it but this session has no record of when). Otherwise [changes] lists exactly what an Apply changes. Nothing here calls an applied
 * pass "new".
 */
class AppliedState(val applied: Boolean, val atMs: Long?, val changes: List<ApplyChange>) {
    /** The Apply button: "Applied · 10:42 AM" (greyed) or "Apply". */
    fun buttonText(zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String =
        if (!applied) "Apply" else atMs?.let { "Applied \u00B7 " + java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).apply { timeZone = zone }.format(it) } ?: "Applied"

    /** True when an Apply must also set the high-pass or the other EQ ([ApplyConditions]). */
    val needsConditions: Boolean get() = changes.any { it.kind == ApplyChange.Kind.HIGH_PASS || it.kind == ApplyChange.Kind.OTHER_EQ }

    companion object {
        /**
         * Compares [live] (a config just read from the speaker) with [wanted]. [highPass]/[otherEq] are the session's conditions; [appliedAtMs]
         * the time of the session's Apply of this node ([SavedSession.appliedEventOf]). Uses [editor] to find this app's filters (settles a
         * pending save, as every fresh read does).
         */
        fun compare(editor: DspEditor, playerId: String, live: JsonObject, wanted: AppEq, highPass: HighPass?, otherEq: OtherEqMode, appliedAtMs: Long?): AppliedState {
            val out = ArrayList<ApplyChange>()
            val fl = editor.filters(live)
            val idx = editor.locate(playerId, live)
            val ours = idx?.let { fl[it] as? JsonObject }
            val have = ours?.let { AppEq.fromFilter(it) }
            if (ours == null || have == null) {
                out += ApplyChange(ApplyChange.Kind.NOT_ON_SPEAKER, null, "This app's EQ is not on the speaker: Apply adds ${describe(wanted)}.")
            } else {
                out += bandChanges(have, wanted)
                if ((ours["enabled"] as? JsonPrimitive)?.booleanOrNull == false) out += ApplyChange(ApplyChange.Kind.EQ_OFF, null, "This app's EQ is switched off on the speaker: Apply switches it on.")
            }
            if ((live["enabled"] as? JsonPrimitive)?.booleanOrNull != true) out += ApplyChange(ApplyChange.Kind.DSP_OFF, null, "The speaker's DSP is off: Apply switches it on.")
            val hpNow = editor.ourHighPass(playerId, live)
            val hpOn = editor.ourHighPassEnabled(playerId, live) != false
            if (hpNow != highPass || (highPass != null && !hpOn)) out += ApplyChange(ApplyChange.Kind.HIGH_PASS, null,
                "High-pass: ${if (hpNow == null) "none" else if (!hpOn) "${hpNow.text()} (switched off)" else hpNow.text()} \u2192 ${highPass?.text() ?: "none"} (as measured).")
            if (otherEq == OtherEqMode.OFF) {
                val on = editor.otherEqFilters(playerId, live).count { it.enabled }
                if (on > 0) out += ApplyChange(ApplyChange.Kind.OTHER_EQ, null, "Other EQ: ${if (on == 1) "1 filter is" else "$on filters are"} on \u2192 switched off (as measured).")
            }
            return AppliedState(out.isEmpty(), if (out.isEmpty()) appliedAtMs else null, out)
        }

        private fun count(n: Int) = "$n ${if (n == 1) "filter" else "filters"}"

        private fun describe(e: AppEq): String = if (!e.stereo) count(e.bands.size) else "left ${count(e.bands.size)}, right ${count(e.right!!.size)}"

        /** Per side (or for both sides of a mono filter): how many bands stay, are added, are removed; gain changes. */
        internal fun bandChanges(have: AppEq, want: AppEq): List<ApplyChange> {
            val out = ArrayList<ApplyChange>()
            if (have.stereo != want.stereo) {
                out += ApplyChange(ApplyChange.Kind.BANDS, null,
                    if (want.stereo) "Now one correction for both sides (${count(have.bands.size)}) \u2192 left ${count(want.bands.size)}, right ${count(want.right!!.size)}."
                    else "Now left ${count(have.bands.size)}, right ${count(have.right!!.size)} \u2192 one correction for both sides (${count(want.bands.size)}).")
                return out
            }
            val sides: List<Side?> = if (want.stereo) Side.entries else listOf(null)
            for (s in sides) {
                val h = if (s == null) have.bands else have.side(s); val w = if (s == null) want.bands else want.side(s)
                if (bandsEquivalent(h, w)) continue
                val same = w.count { b -> h.any { bandsEquivalent(listOf(it), listOf(b)) } }
                val added = w.size - same; val removed = h.size - h.count { b -> w.any { bandsEquivalent(listOf(it), listOf(b)) } }
                val who = s?.word ?: "Filters"
                out += ApplyChange(ApplyChange.Kind.BANDS, s, "$who: ${count(h.size)} \u2192 ${count(w.size)} ($added new or changed, $removed removed, $same the same).")
            }
            if (want.stereo) for (s in Side.entries) if (!JsonCanon.numbersEqual(have.gain(s), want.gain(s)))
                out += ApplyChange(ApplyChange.Kind.GAIN, s, "${s.word} level: ${DisplayFmt.dbSigned(have.gain(s))} \u2192 ${DisplayFmt.dbSigned(want.gain(s))}.")
            return out
        }
    }
}

/** v0.3.1: the bands of a list in the order every view shows them: low to high (one side), left then right for a pair. */
fun AppEq.sortedBands(): List<Pair<Side?, Band>> =
    if (!stereo) bands.sortedByFrequency().map { null to it } else bands.sortedByFrequency().map { Side.L to it } + right!!.sortedByFrequency().map { Side.R to it }
