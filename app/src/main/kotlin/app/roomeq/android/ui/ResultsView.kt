package app.roomeq.android.ui

import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.fit.BandType

/** Wording helpers shared by the Results screens (the drawing lives in ResultsScreen). */
object ResultsView {
    /** "Spot 2", "Spots 1 (MLP) and 2", "Spots 1 to 3" (consecutive numbers), "Spots 1, 3 and 4". */
    fun groupName(raw: List<String>): String {
        val names = raw.map { Fmt.spot(it) }
        if (names.size == 1) return names[0]
        if (!names.all { it.startsWith("Spot ") }) return names.joinToString()
        val nums = names.map { it.removePrefix("Spot ") }
        val ints = nums.map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() }
        if (nums.size >= 3 && ints.all { it != null } && ints.zipWithNext().all { (a, b) -> b!! == a!! + 1 }) return "Spots ${ints.first()} to ${ints.last()}"
        return "Spots " + nums.dropLast(1).joinToString(", ") + " and " + nums.last()
    }

    /** "H2 limit 3.0 % (-30.5 dB)": the axis is in dB, so the limit shows both. */
    fun limitLabel(name: String, pct: Double) = "$name ${Fmt.pctU(pct)} (${Fmt.dbU(DistortionResult.db(pct))})"

    fun typeName(t: BandType) = when (t) {
        BandType.PEAK -> "Peak"; BandType.LOW_SHELF -> "Low shelf"; BandType.HIGH_SHELF -> "High shelf"
        BandType.HIGH_PASS -> "High-pass"; BandType.LOW_PASS -> "Low-pass"; BandType.NOTCH -> "Notch"
    }
}

/** The table cell for a harmonic's highest level: its percent, with " !" when it is over [limitPct] (the caption says what "!" means). */
object ResultsViewMarks {
    fun marked(v: Double?, limitPct: Double): String = if (v == null) "—" else Fmt.pct(v) + if (v > limitPct) " !" else ""

    /** H2 (rule 2): "!" only when it is a warning; "note" when it is over its limit but only a note; bass H2 under 10 % is not a fault. */
    fun markedH2(v: Double?, limitPct: Double, warns: Boolean, note: Boolean): String =
        if (v == null) "—" else Fmt.pct(v) + if (warns) " !" else if (note) " note" else ""
}
