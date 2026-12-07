package app.roomeq.android.core.analysis

import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Whether a harmonic is reported at one fundamental frequency. */
enum class HarmonicStatus {
    /** Above the noise floor by at least [Distortion.BELOW_NOISE_MARGIN_DB]: reported. */
    OK,
    /** Not clearly above the noise floor at k*f: shown as "below noise", never as a number. */
    BELOW_NOISE,
    /** k*f is above the mic calibration range, the sweep's top or Nyquist: not reported. */
    OUT_OF_RANGE,
}

/**
 * Per-harmonic distortion of one sweep (or the power mean of a spot's sweeps), Farina method.
 *
 * All arrays are on the FUNDAMENTAL grid [freqHz]. [fundamentalDb] is |H1(f)|, [harmonicDb] (index k-2) is |Hk(k*f)| and
 * [noiseDb] the noise floor of harmonic k's window at k*f, all 1/6-octave power-smoothed, power dB re the stimulus level, with the
 * mic calibration subtracted at the frequency each one actually is at (f for H1, k*f for Hk). NaN where k*f is out of range.
 * The level of harmonic k relative to the fundamental at f is harmonicDb[k-2] - fundamentalDb (dB; 20 log10 of the amplitude ratio).
 */
class DistortionResult(
    val freqHz: DoubleArray,
    val fundamentalDb: DoubleArray,
    val harmonicDb: List<DoubleArray>,
    val noiseDb: List<DoubleArray>,
) {
    init {
        require(harmonicDb.size == noiseDb.size && harmonicDb.isNotEmpty())
        for (a in harmonicDb + noiseDb + listOf(fundamentalDb)) require(a.size == freqHz.size) { "distortion arrays must share the grid" }
    }

    val maxHarmonic: Int get() = harmonicDb.size + 1
    val harmonics: IntRange get() = 2..maxHarmonic

    fun status(k: Int, i: Int): HarmonicStatus {
        val h = harmonicDb[k - 2][i]
        if (!h.isFinite()) return HarmonicStatus.OUT_OF_RANGE
        val n = noiseDb[k - 2][i]
        return if (n.isFinite() && h < n + Distortion.BELOW_NOISE_MARGIN_DB) HarmonicStatus.BELOW_NOISE else HarmonicStatus.OK
    }

    /**
     * v0.2.8: the fundamental the warnings are judged against: [fundamentalDb] power-smoothed over one octave. A room null drops the
     * fundamental at the mic but not the harmonic at 2f, so the raw ratio blows up there; a null narrower than an octave barely moves
     * the 1-octave average, a broad real change does.
     */
    val fundamentalRefDb: DoubleArray by lazy { UsableRange.smooth(freqHz, fundamentalDb, 1.0) }

    /** Harmonic k relative to the 1-octave smoothed fundamental (dB) where it is reported; NaN elsewhere. What is judged and warned about. */
    fun judgedRelativeDb(k: Int): DoubleArray {
        // v0.3.5.5: one array per harmonic, kept (4 x about 4 KB per spot). The Distortion tab asked for it once per frequency point and
        // spot, a fresh 540-point array each time: about 46 MB of garbage per draw with 5 spots. Callers only read it.
        val slot = k - 2
        judgedCache[slot]?.let { return it }
        val a = DoubleArray(freqHz.size) { i ->
            val h = harmonicDb[slot][i]; val n = noiseDb[slot][i]
            if (h.isFinite() && fundamentalRefDb[i].isFinite() && !(n.isFinite() && h < n + Distortion.JUDGED_NOISE_MARGIN_DB)) h - fundamentalRefDb[i] else Double.NaN
        }
        judgedCache[slot] = a
        return a
    }
    private val judgedCache = arrayOfNulls<DoubleArray>(harmonicDb.size)

    /** Harmonic k relative to the fundamental (dB) where it is reported ([HarmonicStatus.OK]); NaN elsewhere. */
    fun relativeDb(k: Int): DoubleArray = DoubleArray(freqHz.size) { i ->
        if (status(k, i) == HarmonicStatus.OK) harmonicDb[k - 2][i] - fundamentalDb[i] else Double.NaN
    }

    /**
     * THD (dB re fundamental) from the harmonics that are reported at that frequency; NaN where none is. Harmonics below noise
     * are left out, so where some are below noise this is a lower bound. Information only.
     */
    fun thdDb(): DoubleArray {
        val rel = harmonics.map { relativeDb(it) }
        return DoubleArray(freqHz.size) { i ->
            var s = 0.0; var any = false
            for (r in rel) if (r[i].isFinite()) { s += 10.0.pow(r[i] / 10.0); any = true }
            if (any) 10.0 * log10(s) else Double.NaN
        }
    }

    companion object {
        fun percent(db: Double): Double = 100.0 * 10.0.pow(db / 20.0)
        fun db(percent: Double): Double = 20.0 * log10(percent / 100.0)

        /** Power mean of several sweeps' results on the same grid (a spot); NaN stays NaN. */
        fun average(list: List<DistortionResult>): DistortionResult {
            require(list.isNotEmpty())
            val n = list[0].freqHz.size
            fun mean(get: (DistortionResult) -> DoubleArray) = DoubleArray(n) { i ->
                var s = 0.0
                for (d in list) { val v = get(d)[i]; if (!v.isFinite()) return@DoubleArray Double.NaN; s += 10.0.pow(v / 10.0) }
                10.0 * log10(s / list.size)
            }
            val kCount = list.minOf { it.harmonicDb.size }
            return DistortionResult(
                list[0].freqHz, mean { it.fundamentalDb },
                (0 until kCount).map { k -> mean { it.harmonicDb[k] } },
                (0 until kCount).map { k -> mean { it.noiseDb[k] } },
            )
        }
    }
}

/** Default distortion warning limits (the app's settings; see [Distortion]). Percent of the fundamental. */
data class DistortionLimits(val h2Pct: Double = 3.0, val h3Pct: Double = 1.0, val h45Pct: Double = 0.5) {
    init { require(h2Pct > 0 && h3Pct > 0 && h45Pct > 0) { "distortion limits must be above 0\u00A0%" } }
    fun pct(k: Int): Double = when (k) { 2 -> h2Pct; 3 -> h3Pct; else -> h45Pct }
    fun limitDb(k: Int): Double = DistortionResult.db(pct(k))
}

/** Harmonic [k] is above its limit over a noticeable part of the range: longest run [fromHz]-[toHz], peak [maxPct] at [atHz]. */
class DistortionWarning(
    val k: Int, val limitPct: Double, val fromHz: Double, val toHz: Double, val maxPct: Double, val atHz: Double,
    /** Share of the range's points above the limit. */
    val fraction: Double,
)

/**
 * Harmonic distortion from the same log sweep (Farina, "Simultaneous measurement of impulse response and distortion with a
 * swept-sine technique", AES 108th convention, 2000): deconvolving the recording with the inverse sweep puts harmonic k's impulse
 * response [SweepStimulus.harmonicLagSec] (k) BEFORE the direct sound. A log sweep passes k*f at the same relative rate as it passes
 * f, so the deconvolved |Hk| at k*f is the amplitude of the k-th harmonic produced when the sweep was at f, in the same units as
 * |H1(f)|. Each harmonic IR is cut from the midpoint towards harmonic k+1 to 80 % of the way to harmonic k-1 (so neither neighbour
 * leaks in) and analysed with the same frequency-dependent window rule as the fundamental, evaluated at k*f. The harmonic IRs come from
 * a deconvolution with [SweepStimulus.harmonicInverse] (tapered ends, see there), so they are reported up to f2 x 2^(-1/3) (19 kHz).
 *
 * Warning limits (settings, defaults H2 3 % = -30 dB, H3 1 % = -40 dB, H4/H5 0.5 % = -46 dB): Fielder & Benjamin, JAES 36(6) 1988,
 * as relayed by Audioholics and Linkwitz: 2nd harmonic audible above about 5 % at 20 Hz and 2.5 % at 100 Hz at 110 dB, 3rd from
 * about -36/-38 dB, higher harmonics below 1 %. 10 % THD is the maximum-output convention (CEA-2010 style), not a measurement goal.
 * A warning needs the harmonic above its limit over a run of at least 1/3 octave (points less than [RUN_GAP_OCTAVES] apart join) (v0.2.8: inside the speaker's usable range only).
 */
object Distortion {
    /** A harmonic is reported only where it is at least this far above the noise floor of its own window. */
    const val BELOW_NOISE_MARGIN_DB = 10.0
    /**
     * v0.2.8: the warnings count a harmonic where it is at least this far above its own noise floor (6 dB, twice the amplitude); the
     * table and graph of the older reading ([DistortionResult.relativeDb]) keep the 10 dB rule.
     */
    const val JUDGED_NOISE_MARGIN_DB = 6.0
    const val RUN_OCTAVES = 1.0 / 3
    /**
     * Over-limit points less than this far apart (octaves) are one run: a harmonic that ripples around its limit with the room's modes
     * is one problem, and a 1/6-octave smoothed curve cannot cross the limit twice in less than that.
     */
    const val RUN_GAP_OCTAVES = 0.25
    /** Share of the gap to harmonic k-1 that harmonic k's window may use (after its own position). */
    const val RIGHT_GAP_SHARE = 0.8
    /** Harmonics are computed on every 4th point of the 1/48-octave grid (1/12 octave) and interpolated: they are 1/6-oct smoothed anyway. */
    const val GRID_STRIDE = 4

    /** Left/right lengths (s) of harmonic [k]'s window around its position. */
    fun windowSec(sweep: SweepStimulus, k: Int, window: WindowSettings = WindowSettings()): Pair<Double, Double> {
        val lag = sweep.harmonicLagSec(k)
        val prev = if (k <= 2) 0.0 else sweep.harmonicLagSec(k - 1)
        val next = sweep.harmonicLagSec(k + 1)
        return min(window.leftSec, 0.5 * (next - lag)) to min(window.rightSec, RIGHT_GAP_SHARE * (lag - prev))
    }

    /**
     * Harmonics 2..[maxK] of one deconvolved sweep. [fundamentalRawDb] is |H1| on [grid] before smoothing and calibration (what
     * [Deconvolve.magnitudeDb] gave for the fundamental). [noise] is the deconvolved pre-roll ([Deconvolve.noiseDeconvolved]); without
     * it nothing can be called below noise. [cal] is applied at f for H1 and at k*f for Hk; k*f outside the cal range, above
     * [SweepStimulus.harmonicTopHz] or at/above 0.999 x Nyquist is out of range. [dec] must come from [SweepStimulus.harmonicInverse].
     */
    fun analyse(
        dec: Deconvolve.Deconvolved, sweep: SweepStimulus, fundamentalRawDb: DoubleArray, grid: DoubleArray,
        noise: Deconvolve.Deconvolved?, cal: MicCal?, window: WindowSettings = WindowSettings(), maxK: Int = Deconvolve.MAX_HARMONIC,
        /** Window positions averaged for the noise floor ([Deconvolve.noiseWindowOffsets]). */
        noiseOffsets: List<Int> = listOf(0),
    ): DistortionResult {
        require(maxK in 2..Deconvolve.MAX_HARMONIC)
        val fs = sweep.sampleRate
        val top = min(sweep.harmonicTopHz, fs / 2.0 * 0.999)
        val fund = smooth(grid, fundamentalRawDb)
        if (cal != null) for (i in grid.indices) fund[i] -= cal.dbAt(grid[i])
        val harm = ArrayList<DoubleArray>(); val noi = ArrayList<DoubleArray>()
        for (k in 2..maxK) {
            val (l, r) = windowSec(sweep, k, window)
            val w = window.copy(leftSec = l, rightSec = r)
            val lagS = (sweep.harmonicLagSec(k) * fs).roundToInt()
            val valid = grid.indices.filter { i ->
                val kf = k * grid[i]
                kf < top && (cal == null || (kf <= cal.maxHz && kf >= cal.minHz))
            }
            // computed on every [GRID_STRIDE]-th valid point (and the last), linearly interpolated between (1/6-oct smoothing follows)
            val calc = valid.filterIndexed { j, _ -> j % GRID_STRIDE == 0 || j == valid.size - 1 }
            val kf = DoubleArray(calc.size) { k * grid[calc[it]] }
            fun level(d: Deconvolve.Deconvolved, offsets: List<Int>): DoubleArray {
                val m = if (kf.isEmpty()) DoubleArray(0) else Deconvolve.powerMeanDb(offsets.map { o ->
                    Deconvolve.magnitudeDbFast(d.segment(d.direct + o - lagS, (l * fs).toInt(), (r * fs).toInt()), kf, w)
                })
                val full = DoubleArray(grid.size) { Double.NaN }
                for ((j, i) in calc.withIndex()) {
                    full[i] = m[j]
                    if (j > 0) { val i0 = calc[j - 1]; for (x in i0 + 1 until i) full[x] = m[j - 1] + (m[j] - m[j - 1]) * (x - i0).toDouble() / (i - i0) }
                }
                val sm = smoothValid(grid, full)
                if (cal != null) for (i in grid.indices) if (sm[i].isFinite()) sm[i] -= cal.dbAt(k * grid[i])
                return sm
            }
            harm += level(dec, listOf(0))
            noi += if (noise != null) level(noise, noiseOffsets) else DoubleArray(grid.size) { Double.NaN }
        }
        return DistortionResult(grid, fund, harm, noi)
    }

    /** 1/6-octave power smoothing (same as the SNR). */
    private fun smooth(f: DoubleArray, db: DoubleArray): DoubleArray = VariableSmoothing.fixedOctave(f, db, 6.0)

    /** 1/6-octave smoothing over the finite part only (the valid harmonic range is one contiguous block from the bottom). */
    private fun smoothValid(f: DoubleArray, db: DoubleArray): DoubleArray {
        val idx = f.indices.filter { db[it].isFinite() }
        val out = DoubleArray(f.size) { Double.NaN }
        if (idx.size < 2) { for (i in idx) out[i] = db[i]; return out }
        val a = idx.first(); val b = idx.last()
        val sm = smooth(f.copyOfRange(a, b + 1), db.copyOfRange(a, b + 1))
        for (i in a..b) out[i] = sm[i - a]
        return out
    }

    /**
     * Warnings for harmonics above [limits] (judged against the 1-octave smoothed fundamental, see [DistortionResult.fundamentalRefDb])
     * inside [lowHz]-[highHz] (the speaker's usable range intersected with the fit range, by fundamental frequency): a harmonic is
     * flagged only over a contiguous run of at least [RUN_OCTAVES]. Only reported points count (>= [BELOW_NOISE_MARGIN_DB] above noise).
     */
    fun warnings(d: DistortionResult, limits: DistortionLimits, lowHz: Double, highHz: Double): List<DistortionWarning> {
        val idx = d.freqHz.indices.filter { d.freqHz[it] in lowHz..highHz }
        if (idx.isEmpty()) return emptyList()
        val out = ArrayList<DistortionWarning>()
        for (k in d.harmonics) {
            val rel = d.judgedRelativeDb(k)
            val lim = limits.limitDb(k)
            val over = idx.filter { rel[it].isFinite() && rel[it] > lim }
            if (over.isEmpty()) continue
            // longest run, over-limit points joined across gaps under RUN_GAP_OCTAVES
            var bestA = over[0]; var bestB = over[0]; var a = over[0]; var prev = over[0]
            for (i in over.drop(1)) {
                if (log2(d.freqHz[i] / d.freqHz[prev]) >= RUN_GAP_OCTAVES) a = i
                prev = i
                if (log2(d.freqHz[i] / d.freqHz[a]) > log2(d.freqHz[bestB] / d.freqHz[bestA])) { bestA = a; bestB = i }
            }
            val frac = over.size.toDouble() / idx.size
            if (log2(d.freqHz[bestB] / d.freqHz[bestA]) >= RUN_OCTAVES - 1e-9) {
                val peak = over.maxBy { rel[it] }
                out += DistortionWarning(k, limits.pct(k), d.freqHz[bestA], d.freqHz[bestB], DistortionResult.percent(rel[peak]), d.freqHz[peak], frac)
            }
        }
        return out
    }

    /**
     * Volume headroom (dB) before any harmonic reaches its limit, from the highest reported level of each harmonic in the range,
     * assuming harmonic k grows (k-1) dB per dB of level (weakly non-linear speaker; an approximation). Negative = already over.
     * Null when no harmonic is reported in the range.
     */
    fun headroomDb(d: DistortionResult, limits: DistortionLimits, lowHz: Double, highHz: Double): Pair<Double, Int>? {
        var best: Pair<Double, Int>? = null
        for (k in d.harmonics) {
            val rel = d.judgedRelativeDb(k)
            val mx = d.freqHz.indices.filter { d.freqHz[it] in lowHz..highHz && rel[it].isFinite() }.maxOfOrNull { rel[it] } ?: continue
            val h = (limits.limitDb(k) - mx) / (k - 1)
            if (best == null || h < best.first) best = h to k
        }
        return best
    }

    /** sqrt of the summed power ratios as percent (for text). */
    fun thdPercent(dbRe: Double): Double = 100.0 * sqrt(10.0.pow(dbRe / 10.0))
}
