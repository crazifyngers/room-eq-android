package app.roomeq.android.core.fit

import kotlin.math.pow

/** Filter layouts the search tries (REW "Allow low shelf" / "Allow high shelf"). */
enum class FitStructure(val label: String, val lowShelf: Boolean, val highShelf: Boolean) {
    PEAKS("Peaks only", false, false),
    LOW_SHELF("Low shelf + peaks", true, false),
    HIGH_SHELF("High shelf + peaks", false, true),
    BOTH_SHELVES("Low + high shelf + peaks", true, true);

    val shelves get() = (if (lowShelf) 1 else 0) + (if (highShelf) 1 else 0)
}

/**
 * Ringing of one filter. The RBJ peaking biquad's poles have Q = A*Q (A = 10^(gain/40)), so a resonator with that
 * pole Q at f0 decays 60 dB in about T60 = 2.2*A*Q/f0 seconds. A boost (A > 1) adds that ringing to the sound; a cut
 * (A < 1) has short-lived poles, and a cut centred on a measured room mode shortens the mode's own ringing.
 * Shelves: pole Q is the shelf Q (cookbook), so T60 ~ 2.2*Q/f0 (small).
 */
object Ringing {
    fun t60Seconds(b: Band): Double {
        if (!b.enabled || !b.type.hasGain || b.frequency <= 0) return 0.0
        val poleQ = when (b.type) {
            BandType.LOW_SHELF, BandType.HIGH_SHELF -> b.q
            else -> 10.0.pow(b.gain / 40.0) * b.q
        }
        return 2.2 * poleQ / b.frequency
    }

    /** Tie-break score: boosts count 3x (they add ringing), cuts 1x. */
    fun score(bands: List<Band>): Double =
        bands.sumOf { val t = t60Seconds(it); if (it.gain > 0) 3 * t else t }
}

/** One fit from the search: a structure, its filter count and the finished (rounded, verified) result. */
class FitOption(
    val structure: FitStructure,
    val n: Int,
    val result: FitResult,
) {
    val bands get() = result.bands
    val weightedRmsDb get() = result.weightedRmsDb
    val t60Seconds: List<Double> get() = result.bands.map { Ringing.t60Seconds(it) }
    val ringingScore: Double get() = Ringing.score(result.bands)
}

/**
 * Search output. [chosen] is the default (fewest filters within tolerance of [best], then broadest Q);
 * [chosenBeforeBroadQ] is the same fit before the broadest-Q pass; [all] holds every fit tried, N = 0 (no EQ) included.
 */
class FitSearchResult(
    val chosen: FitOption,
    val chosenBeforeBroadQ: FitOption,
    val best: FitOption,
    val all: List<FitOption>,
    val structuresTried: List<FitStructure>,
    val notes: List<String>,
    /** v0.2.7: the same selection with the second leftover-peak allowance ([FitConfig.maxWorseGoalDb]), and before its broadest-Q pass. */
    val chosenGoal: FitOption = chosen,
    val chosenGoalBeforeBroadQ: FitOption = chosenBeforeBroadQ,
    /** v0.2.7: how long the search took (ms), and how it ended when it did not run to the end. */
    val durationMs: Long = 0,
    val stop: FitStop? = null,
) {
    /** v0.2.7: one fit per filter count (N = 0 included): the lowest weighted RMS of every structure tried at that count. */
    fun tableAllStructures(): List<FitOption> = all.groupBy { it.n }.map { (_, v) -> v.minBy { it.weightedRmsDb } }.sortedBy { it.n }

    /** N vs fit for one structure, ascending N (the chosen structure by default). */
    fun table(structure: FitStructure = chosen.structure): List<FitOption> =
        all.filter { it.structure == structure || (it.n == 0 && it.structure == FitStructure.PEAKS) }
            .distinctBy { it.n }.sortedBy { it.n }
}


/** v0.2.7: the search was ended early ("Use the best fit so far" or the time limit). */
class FitStop(
    val byTimeLimit: Boolean,
    /** Every layout that was still searching had finished fits up to this many filters. */
    val searchedUpToN: Int,
    /** The widening pass: false = not started, true = started but not finished. */
    val wideningPartial: Boolean,
) {
    /** "Stopped early: searched up to 6 filters; widening partly done" */
    fun text(): String = "Stopped early" + (if (byTimeLimit) " (time limit)" else "") +
        ": searched up to $searchedUpToN ${if (searchedUpToN == 1) "filter" else "filters"}; " +
        (if (wideningPartial) "widening partly done" else "widening not done")
}
