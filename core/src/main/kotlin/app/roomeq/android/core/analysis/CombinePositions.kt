package app.roomeq.android.core.analysis

import app.roomeq.android.core.DisplayFmt
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

enum class CombineMode { SEAT, ROOM }

/** One measured position (a completed spot average or a moving-mic run). */
class PositionInput(val name: String, val response: FrequencyResponse, val isMlp: Boolean = false)

class CombineResult(
    val freqHz: DoubleArray,
    /** Combined response, power dB, at the average position level (see [offsetsDb]). */
    val levelDb: DoubleArray,
    /** Population standard deviation (dB) of the used positions' shapes at each frequency. */
    val spreadDb: DoubleArray,
    /** 0..1: SNR trust (0 at 10 dB, 1 at 25 dB) times spread trust (1 at 3 dB, 0 at 6 dB). */
    val confidence: DoubleArray,
    val usedPositions: List<String>,
    val outlierPositions: List<String>,
    /** True when the MLP must be measured again; [remeasureReasons] says why. The MLP is never dropped. */
    val remeasureMlp: Boolean,
    val remeasureReasons: List<String>,
    /** Level offset (dB) added to each input position, in input order, to align it at 500 Hz-2 kHz. */
    val offsetsDb: List<Double>,
    val weights: List<Double>,
    /** Number of per-frequency min+max trims applied (positions >= 5). */
    val trimmedFrequencies: Int,
    val warnings: List<String>,
    /**
     * Combined SNR per frequency (dB): the weighted signal power over the weighted noise power of the positions that were averaged
     * there (1/6-oct smoothed, after level alignment). Null when no position has an SNR. The fit skips points below
     * [CombinePositions.SNR_FLOOR_DB].
     */
    val snrDb: DoubleArray? = null,
)

/**
 * Combine the positions of one session into one room response.
 *
 * Rules are ported from Music Assistant's draft combine.py (PR #8358, commit b4f1f69, Apache-2.0), read from source:
 *  - shape = each position's 1/6-oct power-smoothed dB minus its 500 Hz-2 kHz mean;
 *  - outliers (needs >= 3 positions): per 1/3-oct band 100 Hz-5 kHz, deviation from the median shape; a position is an outlier if
 *    its median deviation > max(1.5 dB, 2 x median over positions of that) or > 25% of bands deviate by more than 4 dB;
 *  - level-align every position so its 500 Hz-2 kHz mean equals the average of the positions (distance must not act as a weight);
 *  - SNR gate: positions with SNR < 10 dB at a frequency are skipped there (unless none reaches it); the MLP is never gated but
 *    flagged for a re-measure when its SNR is < 10 dB over more than 10 % of [snrScopeHz] (v0.2.5: the whole fit range; it was 100 Hz-5 kHz);
 *  - from 5 positions: drop the lowest and the highest per frequency (never the MLP in SEAT mode);
 *  - weighted POWER mean, SEAT mode weights the MLP [mlpWeight] (default 2.0, MA's value; user range 1-3; 3 has no source), ROOM all 1.
 * Differences from MA: outlier/trim DECISIONS use the 1/6-oct smoothed shapes but the averaging uses the unsmoothed input power
 * (so the fitting's variable smoothing is not pre-empted); an outlier MLP is NOT dropped, it sets [CombineResult.remeasureMlp].
 */
object CombinePositions {
    const val SHAPE_LO = 500.0; const val SHAPE_HI = 2000.0
    const val OUTLIER_DB = 1.5; const val OUTLIER_MEDIAN_FACTOR = 2.0
    const val OUTLIER_BAND_OFF_DB = 4.0; const val OUTLIER_BAND_FRACTION = 0.25
    const val TRIM_MIN_POSITIONS = 5
    const val SNR_FLOOR_DB = 10.0; const val SNR_FULL_DB = 25.0
    const val SPREAD_FULL_DB = 3.0; const val SPREAD_ZERO_DB = 6.0
    const val DEFAULT_MLP_WEIGHT = 2.0
    const val MLP_LOW_SNR_FRACTION = 0.10
    val DEFAULT_SNR_SCOPE: ClosedFloatingPointRange<Double> = 20.0..20_000.0
    private val THIRD_OCT_HZ = (-16..12).map { 1000.0 * 2.0.pow(it / 3.0) }

    fun combine(
        positions: List<PositionInput>,
        mode: CombineMode = CombineMode.SEAT,
        mlpWeight: Double = DEFAULT_MLP_WEIGHT,
        /** Range the MLP's low-SNR re-measure check covers: the fit range (default 20 Hz-20 kHz). */
        snrScopeHz: ClosedFloatingPointRange<Double> = DEFAULT_SNR_SCOPE,
    ): CombineResult {
        require(positions.isNotEmpty()) { "no positions" }
        require(mlpWeight in 1.0..3.0) { "MLP weight must be 1-3" }
        require(positions.count { it.isMlp } <= 1) { "at most one MLP" }
        val f = positions[0].response.freqHz
        val n = f.size
        for (p in positions) require(p.response.freqHz.size == n) { "positions must share one grid" }
        val warnings = ArrayList<String>()
        if (mode == CombineMode.SEAT && mlpWeight > DEFAULT_MLP_WEIGHT) warnings.add("The main spot (MLP) counts ×$mlpWeight: no published source for that value (2 is Music Assistant's)")
        if (mode == CombineMode.SEAT && positions.none { it.isMlp }) warnings.add("No spot is marked as the main spot (MLP), so all spots count equally.")
        val m = positions.size
        val mlp = positions.indexOfFirst { it.isMlp }

        val rawPow = Array(m) { positions[it].response.power() }
        val smoothed = Array(m) { i -> VariableSmoothing.fixedOctave(f, positions[i].response.levelDb, 6.0).let { db -> DoubleArray(n) { 10.0.pow(db[it] / 10.0) } } }

        // outliers
        val outlierIdx = outliers(f, smoothed)
        val reasons = ArrayList<String>()
        var remeasure = false
        val dropped = outlierIdx.filter { it != mlp }
        if (mlp in outlierIdx) { remeasure = true; reasons.add("'${positions[mlp].name}' differs in shape from the other spots") }
        val used = (0 until m).filter { it !in dropped }
        if (used.isEmpty()) throw IllegalStateException("no usable spot")

        // level alignment to the mean 500-2000 Hz level of the used positions
        val band = f.indices.filter { f[it] in SHAPE_LO..SHAPE_HI }
        require(band.isNotEmpty()) { "grid has no points in 500\u00A0to\u00A02000\u00A0Hz" }
        val posDb = DoubleArray(m) { i -> 10.0 * log10(band.sumOf { smoothed[i][it] } / band.size) }
        val target = used.sumOf { posDb[it] } / used.size
        val offsets = DoubleArray(m) { target - posDb[it] }
        val aligned = Array(m) { i -> val g = 10.0.pow(offsets[i] / 10.0); DoubleArray(n) { rawPow[i][it] * g } }
        val alignedSm = Array(m) { i -> val g = 10.0.pow(offsets[i] / 10.0); DoubleArray(n) { smoothed[i][it] * g } }

        // SNR gate (MLP is never gated; flag it when its SNR is low over a noticeable part of the fit range)
        val anySnr = positions.any { it.response.snrDb != null }
        val snr = Array(m) { positions[it].response.snrDb ?: DoubleArray(n) { SNR_FULL_DB } }
        val heard = Array(m) { i -> BooleanArray(n) { snr[i][it] >= SNR_FLOOR_DB || (i == mlp) } }
        val inScope = f.indices.filter { f[it] in snrScopeHz }
        if (mlp >= 0 && inScope.isNotEmpty()) {
            val low = inScope.count { snr[mlp][it] < SNR_FLOOR_DB }.toDouble() / inScope.size
            if (low > MLP_LOW_SNR_FRACTION) {
                remeasure = true
                reasons.add("its SNR is under 10${DisplayFmt.NB}dB over ${(low * 100).toInt()}${DisplayFmt.NB}% of the fit range (${SnrCheck.span(snrScopeHz.start, snrScopeHz.endInclusive)})")
            }
        }
        val combinedSnr = if (anySnr) DoubleArray(n) else null
        val usedSet = used.toSet()
        for (k in 0 until n) {
            if (used.none { heard[it][k] }) for (i in used) heard[i][k] = true
        }
        val weights = DoubleArray(m) { if (mode == CombineMode.SEAT && it == mlp) mlpWeight else 1.0 }
        val keepRow = if (mode == CombineMode.SEAT) mlp else -1

        val out = DoubleArray(n); val spread = DoubleArray(n); val conf = DoubleArray(n)
        var trims = 0
        for (k in 0 until n) {
            val cand = used.filter { heard[it][k] }.toMutableList()
            if (cand.size >= TRIM_MIN_POSITIONS) {
                val trimmable = cand.filter { it != keepRow }
                if (trimmable.size >= 2) {
                    val lo = trimmable.minBy { alignedSm[it][k] }; val hi = trimmable.maxBy { alignedSm[it][k] }
                    cand.remove(lo); cand.remove(hi); trims++
                }
            }
            var sw = 0.0; var sp = 0.0
            for (i in cand) { sw += weights[i]; sp += weights[i] * aligned[i][k] }
            out[k] = 10.0 * log10(sp / sw)
            if (combinedSnr != null) {
                var ss = 0.0; var sn = 0.0
                for (i in cand) { ss += weights[i] * alignedSm[i][k]; sn += weights[i] * alignedSm[i][k] / 10.0.pow(snr[i][k] / 10.0) }
                combinedSnr[k] = 10.0 * log10(ss / sn)
            }
            // spread of 1/6-oct shapes among the heard (not trimmed) positions
            val heardList = used.filter { heard[it][k] }
            if (heardList.size > 1) {
                val shapes = heardList.map { 10.0 * log10(alignedSm[it][k]) }
                val mean = shapes.average()
                spread[k] = sqrt(shapes.sumOf { (it - mean) * (it - mean) } / shapes.size)
            }
            val minSnr = heardList.minOf { snr[it][k] }
            val cSnr = ((minSnr - SNR_FLOOR_DB) / (SNR_FULL_DB - SNR_FLOOR_DB)).coerceIn(0.0, 1.0)
            val cSp = ((SPREAD_ZERO_DB - spread[k]) / (SPREAD_ZERO_DB - SPREAD_FULL_DB)).coerceIn(0.0, 1.0)
            conf[k] = cSnr * cSp
        }
        if (dropped.isNotEmpty()) warnings.add("Left out because they differ from the others: ${dropped.joinToString { positions[it].name }}.")
        return CombineResult(
            f, out, spread, conf, used.map { positions[it].name }, dropped.map { positions[it].name },
            remeasure, reasons, offsets.toList(), weights.toList(), trims, warnings, combinedSnr,
        )
    }

    /** Indexes of positions whose shape deviates from the median shape (MA rule); needs >= 3 positions. */
    internal fun outliers(f: DoubleArray, power: Array<DoubleArray>): List<Int> {
        val m = power.size
        if (m < 3) return emptyList()
        val n = f.size
        val band = f.indices.filter { f[it] in SHAPE_LO..SHAPE_HI }
        val shapes = Array(m) { i ->
            val db = DoubleArray(n) { 10.0 * log10(power[i][it]) }
            val ref = band.sumOf { db[it] } / band.size
            DoubleArray(n) { db[it] - ref }
        }
        val median = DoubleArray(n) { k -> median(DoubleArray(m) { shapes[it][k] }) }
        fun thirds(shape: DoubleArray): DoubleArray = DoubleArray(THIRD_OCT_HZ.size) { b ->
            val lo = THIRD_OCT_HZ[b] * 2.0.pow(-1.0 / 6); val hi = THIRD_OCT_HZ[b] * 2.0.pow(1.0 / 6)
            val idx = f.indices.filter { f[it] >= lo && f[it] < hi }
            if (idx.isEmpty()) Double.NaN else 10.0 * log10(idx.sumOf { 10.0.pow(shape[it] / 10.0) } / idx.size)
        }
        val medT = thirds(median)
        val bands = THIRD_OCT_HZ.indices.filter { THIRD_OCT_HZ[it] in 100.0..5000.0 && !medT[it].isNaN() }
        if (bands.isEmpty()) return emptyList()
        val dev = Array(m) { i -> val t = thirds(shapes[i]); DoubleArray(bands.size) { abs(t[bands[it]] - medT[bands[it]]) } }
        val typical = DoubleArray(m) { median(dev[it]) }
        val limit = max(OUTLIER_DB, OUTLIER_MEDIAN_FACTOR * median(typical))
        return (0 until m).filter { i ->
            typical[i] > limit || dev[i].count { it > OUTLIER_BAND_OFF_DB }.toDouble() / bands.size > OUTLIER_BAND_FRACTION
        }
    }

    private fun median(x: DoubleArray): Double {
        val s = x.sortedArray(); val n = s.size
        return if (n % 2 == 1) s[n / 2] else 0.5 * (s[n / 2 - 1] + s[n / 2])
    }
}
