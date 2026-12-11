package app.roomeq.android.core.analysis

import kotlin.math.log10
import kotlin.math.pow

enum class SweepFlag { CLIPPED, NOISY, LEVEL_OUTLIER }

/**
 * Result of averaging the sweeps of one spot. [response] is the equal-weight power mean of the used sweeps;
 * [usable] is false when every sweep was flagged (the average is then over all of them, so the caller can show it but should ask for a re-measure).
 */
class SpotResult(
    val response: FrequencyResponse,
    val usedIndices: List<Int>,
    val flags: List<Set<SweepFlag>>,
    val usable: Boolean,
    val warnings: List<String>,
)

/**
 * Within-spot averaging (the measuring method): 3-5 sweeps with the
 * mic nudged a few inches are averaged as the equal-weight POWER mean of |H|^2. Each sweep's IR has already been aligned to its
 * own direct sound and windowed by [Deconvolve.measure], so timing differences between sweeps cannot cancel anything.
 * Never complex-average moved sweeps.
 */
object SpotAverage {
    /** Median of an ascending, non-empty list: the mean of the two middle values for an even count. */
    private fun medianOfSorted(v: List<Double>): Double =
        if (v.size % 2 == 1) v[v.size / 2] else (v[v.size / 2 - 1] + v[v.size / 2]) / 2

    const val NOISY_SNR_DB = 10.0
    const val LEVEL_OUTLIER_DB = 3.0

    fun average(
        sweeps: List<SweepResult>,
        excludeFlagged: Boolean = true,
        noisyBelowDb: Double = NOISY_SNR_DB,
        levelOutlierDb: Double = LEVEL_OUTLIER_DB,
    ): SpotResult {
        require(sweeps.isNotEmpty()) { "no sweeps" }
        val grid = sweeps[0].response.freqHz
        for (s in sweeps) require(s.response.freqHz.size == grid.size) { "sweeps must share one grid" }
        val warnings = ArrayList<String>()
        val flags = sweeps.map { mutableSetOf<SweepFlag>() }
        for ((i, s) in sweeps.withIndex()) {
            if (s.clippedSamples > 0) flags[i].add(SweepFlag.CLIPPED)
            val snr = s.response.snrDb
            if (snr != null) {
                val inBand = grid.indices.filter { grid[it] in 100.0..5000.0 }.map { snr[it] }.sorted()
                if (inBand.isNotEmpty() && medianOfSorted(inBand) < noisyBelowDb) flags[i].add(SweepFlag.NOISY)
            }
        }
        if (sweeps.size >= 3) {
            val lv = sweeps.map { bandLevelDb(it.response) }
            for (i in sweeps.indices) {
                val others = lv.filterIndexed { j, _ -> j != i }.sorted()
                val med = medianOfSorted(others)
                if (kotlin.math.abs(lv[i] - med) > levelOutlierDb) flags[i].add(SweepFlag.LEVEL_OUTLIER)
            }
        }
        var used = sweeps.indices.filter { !excludeFlagged || flags[it].isEmpty() }
        val usable = used.isNotEmpty()
        if (!usable) { used = sweeps.indices.toList(); warnings.add("every sweep is flagged; averaged all, re-measure this spot") }
        for ((i, f) in flags.withIndex()) if (f.isNotEmpty()) warnings.add("sweep ${i + 1}: ${f.joinToString()}")
        if (used.size < 3) warnings.add("only ${used.size} sweep(s) averaged (3-5 recommended)")
        val n = grid.size
        val pow = DoubleArray(n); val noise = DoubleArray(n)
        var haveSnr = true
        for (i in used) {
            val r = sweeps[i].response
            val p = r.power()
            val snr = r.snrDb
            if (snr == null) haveSnr = false
            for (k in 0 until n) { pow[k] += p[k] / used.size; if (snr != null) noise[k] += p[k] / 10.0.pow(snr[k] / 10.0) / used.size }
        }
        val snrOut = if (haveSnr) DoubleArray(n) { 10.0 * log10(pow[it] / noise[it]) } else null
        return SpotResult(FrequencyResponse.fromPower(grid, pow, snrOut), used, flags, usable, warnings)
    }

    /** Mean power level over 500 Hz-2 kHz in dB (used for level-outlier detection and position alignment). */
    fun bandLevelDb(r: FrequencyResponse, lo: Double = 500.0, hi: Double = 2000.0): Double {
        var s = 0.0; var c = 0
        for (i in r.freqHz.indices) if (r.freqHz[i] in lo..hi) { s += 10.0.pow(r.levelDb[i] / 10.0); c++ }
        require(c > 0) { "no grid points in $lo-$hi Hz" }
        return 10.0 * log10(s / c)
    }
}
