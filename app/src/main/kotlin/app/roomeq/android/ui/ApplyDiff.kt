package app.roomeq.android.ui

import app.roomeq.android.core.fit.Band
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.AppliedState
import app.roomeq.android.engine.Side
import kotlin.math.abs

/**
 * v0.3.1: what the Applied state of a curve / pass looks like to the screen. [state] is [AppliedState.compare] of the speaker's DSP as read
 * at [readAtMs] (null: the speaker could not be read yet, [readError] says why); [have] is this app's EQ found on the speaker (null: none);
 * [want] the EQ the selected choice writes.
 */
class AppliedView(val state: AppliedState?, val have: AppEq?, val want: AppEq, val readAtMs: Long? = null, val readError: String? = null) {
    val applied: Boolean get() = state?.applied == true
}

/** One line of the band list in the Apply sheet: [kind] '+' added, '-' removed, '~' changed, '=' the same. */
class DiffLine(val kind: Char, val side: Side?, val text: String)

/** v0.3.1: band by band, old against new, per side (the Apply sheet). Bands match by type and frequency (within 1 %). */
object ApplyDiff {
    private fun same(a: Band, b: Band) = a.type == b.type && abs(a.frequency - b.frequency) <= 0.01 * b.frequency
    private fun equal(a: Band, b: Band) = same(a, b) && abs(a.gain - b.gain) < 0.05 && abs(a.q - b.q) < 0.05

    fun band(b: Band): String = "${if (b.type == app.roomeq.android.core.fit.BandType.PEAK) "" else FitText.typeName(b.type) + " "}${Fmt.hzU(b.frequency)} ${Fmt.dbSignedU(b.gain)} Q${Fmt.NB}${Fmt.q(b.q)}"

    /** The lines of one side, low to high; unchanged bands are counted, not listed (their count is [sameCount]). */
    fun side(have: List<Band>, want: List<Band>, side: Side?): List<DiffLine> {
        val out = ArrayList<Pair<Double, DiffLine>>()
        val used = HashSet<Int>()
        for (w in want) {
            val k = have.indices.firstOrNull { it !in used && same(have[it], w) }
            if (k == null) { out += w.frequency to DiffLine('+', side, "+ added ${band(w)}"); continue }
            used += k
            val h = have[k]
            if (!equal(h, w)) out += w.frequency to DiffLine('~', side, "~ ${Fmt.hzU(w.frequency)}: ${Fmt.dbSignedU(h.gain)} Q${Fmt.NB}${Fmt.q(h.q)} \u2192 ${Fmt.dbSignedU(w.gain)} Q${Fmt.NB}${Fmt.q(w.q)}")
        }
        have.indices.filter { it !in used }.forEach { out += have[it].frequency to DiffLine('-', side, "\u2212 removed ${band(have[it])}") }
        return out.sortedBy { it.first }.map { it.second }
    }

    fun sameCount(have: List<Band>, want: List<Band>): Int { val used = HashSet<Int>(); return want.count { w -> have.indices.firstOrNull { it !in used && equal(have[it], w) }?.also { used += it } != null } }

    /** Every band line, left then right for a pair ([have] null: nothing of this app's is on the speaker, every band is added). */
    fun lines(have: AppEq?, want: AppEq): List<DiffLine> {
        if (want.stereo) return Side.entries.flatMap { s -> side(have?.takeIf { it.stereo }?.side(s) ?: emptyList(), want.side(s), s) }
        return side(have?.takeIf { !it.stereo }?.bands ?: emptyList(), want.bands, null)
    }
}
