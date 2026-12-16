package app.roomeq.android.ui

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.AppliedState
import kotlin.math.abs

/**
 * What the Applied state of a curve / pass looks like to the screen. [state] is [AppliedState.compare] of the speaker's DSP as read
 * at [readAtMs] (null: the speaker could not be read yet, [readError] says why); [have] is this app's EQ found on the speaker (null: none);
 * [want] the EQ the selected choice writes.
 */
class AppliedView(val state: AppliedState?, val have: AppEq?, val want: AppEq, val readAtMs: Long? = null, val readError: String? = null) {
    val applied: Boolean get() = state?.applied == true
}

/** The Apply sheet's table: the filters on the speaker now against after, row by row. */
object ApplyDiff {
    /** Two filters are the same: same type, frequency within 1 %, gain and Q within 0.05. */
    private fun equal(a: Band, b: Band) = a.type == b.type && abs(a.frequency - b.frequency) <= 0.01 * b.frequency && abs(a.gain - b.gain) < 0.05 && abs(a.q - b.q) < 0.05

    /**
     * The Apply sheet's table (redesign 2026-12): the filters on the speaker now and after, each list low to high, row by row (row i holds
     * the i-th lowest of each; the shorter list leaves its cells empty). [same] marks a row whose two filters are equal.
     */
    class Row(val now: Band?, val after: Band?) { val same: Boolean get() = now != null && after != null && equal(now, after) }

    fun rows(have: List<Band>, want: List<Band>): List<Row> {
        val h = have.sortedBy { it.frequency }; val w = want.sortedBy { it.frequency }
        return (0 until maxOf(h.size, w.size)).map { i -> Row(h.getOrNull(i), w.getOrNull(i)) }
    }

    /** One filter in a table cell: "61 Hz · −5.9 · Q 2.82" (a shelf or pass names its type first). */
    fun cell(b: Band?): String = if (b == null) "—" else
        (if (b.type == BandType.PEAK) "" else "${FitText.typeName(b.type)} ") + "${Fmt.hzU(b.frequency)} · ${Fmt.dbSigned(b.gain)} · Q${Fmt.NB}${Fmt.q(b.q)}"
}
