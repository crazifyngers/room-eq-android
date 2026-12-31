package app.roomeq.android.core.fit

import app.roomeq.android.core.DisplayFmt
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Settings of the REW-like automatic PEQ fit. Sources for each default are noted on it;
 * values marked "our choice" have no published source.
 */
data class FitConfig(
    /** Rate the player's DSP runs at; MA builds its biquads at the stream rate (dsp.py:116). */
    val sampleRate: Double,
    /** Stop when every correctable point of the residual is within +-this (REW "flatness target"). */
    val flatnessDb: Double = 1.5,
    /** Upper limit on the number of filters created (REW-like; default 10 per the spec). */
    val maxFilters: Int = 10,
    /** Deepest cut of one filter (our choice; MA draft uses -12 dB below 300 Hz). */
    val maxCutDb: Double = 15.0,
    /** Largest gain of one boost filter (our choice, same as MA draft's +3 dB below 300 Hz). */
    val maxBoostDb: Double = 3.0,
    /** Widest peak filter (our choice; ~3.3 octaves). */
    val minQ: Double = 0.4,
    /** REW "vary max Q": max Q 10 up to 200 Hz, falling (log-f interpolation, our reading) to 3 at >= 10 kHz. */
    val maxQAt200Hz: Double = 10.0,
    val maxQAt10kHz: Double = 3.0,
    /** REW caps boost Q so the 60 dB decay stays below ~500 ms; we use T60 = 2.2*Q/f (resonator), so Q <= f*T60/2.2. */
    val maxBoostDecaySeconds: Double = 0.5,
    /** Shelf Q limits; 0.7071 (cookbook S = 1) is the steepest shelf with no overshoot. */
    val shelfMinQ: Double = 0.4,
    val shelfMaxQ: Double = 0.7071,
    /** Legacy greedy [PeqFitter.fit] only: cut shelf when an excess > 1 oct runs to a range edge. */
    val allowShelves: Boolean = true,
    /** Search ([PeqFitter.search]): REW "Allow low shelf" / "Allow high shelf" (shelf only if the residual stays on one side of the target >= [shelfMinOctaves] at that end). */
    val allowLowShelf: Boolean = true,
    val allowHighShelf: Boolean = true,
    val shelfMinOctaves: Double = 0.5,
    /** Shelf gain range; null = the peak limits [maxCutDb] / [maxBoostDb]. */
    val shelfMaxCutDb: Double? = null,
    val shelfMaxBoostDb: Double? = null,
    /** "Narrow filters below 200 Hz": on = Q up to [maxQAt200Hz] in the bass; off = every filter capped at [wideOnlyMaxQ]. */
    val narrowBass: Boolean = true,
    val wideOnlyMaxQ: Double = DEFAULT_WIDE_ONLY_MAX_Q,
    /** Selection: smallest N whose weighted RMS <= best + this (dB). */
    val rmsToleranceDb: Double = 0.3,
    /** ... and whose residual max <= best's max + this (dB), so a single big peak is never left uncorrected. */
    val maxWorseDb: Double = 1.0,
    /** The second leftover-peak allowance (default: the flatness goal), selected alongside [maxWorseDb]. */
    val maxWorseGoalDb: Double = 1.5,
    /** Fits at the chosen N within this weighted RMS (dB) count as tied; the lowest ringing score wins. */
    val tieDb: Double = 0.05,
    /** Random restarts per N in the search (deterministic seed). */
    val restarts: Int = 3,
    /** Broadest-Q pass: keep a lower Q while weighted RMS <= chosen + [broadQRmsDb] and residual max <= chosen + [broadQMaxDb]. */
    val broadQ: Boolean = true,
    val broadQRmsDb: Double = 0.1,
    val broadQMaxDb: Double = 0.3,
    val broadQStep: Double = 0.85,
    /** Error weight: [bassWeight] at or below [bassWeightToHz], falling log-linearly to [trebleWeight] at [trebleWeightFromHz] (our choice). */
    val bassWeight: Double = 1.0,
    val bassWeightToHz: Double = 300.0,
    val trebleWeight: Double = 0.35,
    val trebleWeightFromHz: Double = 3_000.0,
    val fitPointsPerOctave: Int = 48,
    /** the hard rule is verified on this grid (1/96 octave, 5 Hz to Nyquist, plus every band centre). */
    val verifyPointsPerOctave: Int = 96,
    /** The optimiser aims for summed EQ <= -margin so rounding to export precision cannot cross 0 dB. */
    val constraintMarginDb: Double = 0.01,
    val constraintPenalty: Double = 300.0,
    val maxIterations: Int = 150,
) {
    init {
        require(flatnessDb > 0 && maxFilters >= 0 && maxCutDb > 0 && maxBoostDb >= 0)
        require(rmsToleranceDb in 0.0..1.0) { "Bass-weighted-error allowance must be 0 to 1${DisplayFmt.NB}dB" }
    }

    val shelfCutDb get() = shelfMaxCutDb ?: maxCutDb
    val shelfBoostDb get() = shelfMaxBoostDb ?: maxBoostDb

    /**
     * Max Q of a peak at [frequency]: 10 at <= 200 Hz -> 3 at >= 10 kHz, log-f interpolated (capped at [wideOnlyMaxQ] when
     * [narrowBass] is off). A boost is further capped so its ringing T60 = 2.2*A*Q/f (A = 10^(gain/40), the RBJ pole Q
     * is A*Q) stays <= [maxBoostDecaySeconds]; [gainDb] null = assume the largest boost.
     */
    fun maxQ(frequency: Double, boost: Boolean, gainDb: Double? = null): Double {
        val law = when {
            frequency <= 200.0 -> maxQAt200Hz
            frequency >= 10_000.0 -> maxQAt10kHz
            else -> {
                val t = ln(frequency / 200.0) / ln(10_000.0 / 200.0)
                maxQAt200Hz * (maxQAt10kHz / maxQAt200Hz).pow(t)
            }
        }
        val base = if (narrowBass) law else min(law, wideOnlyMaxQ)
        if (!boost) return base
        val a = 10.0.pow(max(0.0, gainDb ?: maxBoostDb) / 40.0)
        return max(minQ, min(base, frequency * maxBoostDecaySeconds / (2.2 * a)))
    }

    fun weight(frequency: Double): Double = when {
        frequency <= bassWeightToHz -> bassWeight
        frequency >= trebleWeightFromHz -> trebleWeight
        else -> {
            val t = ln(frequency / bassWeightToHz) / ln(trebleWeightFromHz / bassWeightToHz)
            bassWeight * (trebleWeight / bassWeight).pow(t)
        }
    }
    companion object {
        /** The cap on every filter's Q when "narrow filters below 200 Hz" is off. */
        const val DEFAULT_WIDE_ONLY_MAX_Q = 5.0
    }
}

/**
 * Where the fit may act: the mic calibration range intersected with what the speaker plays
 * (null = no limit). Within it the fitter also skips everything below the first / above the last
 * point where the response reaches the target, so a natural roll-off is never boosted.
 */
data class FitRange(val lowHz: Double = 0.0, val highHz: Double = Double.MAX_VALUE) {
    fun intersect(other: FitRange) = FitRange(max(lowHz, other.lowHz), min(highHz, other.highHz))

    companion object {
        fun of(micCalLowHz: Double?, micCalHighHz: Double?, speakerLowHz: Double? = null, speakerHighHz: Double? = null) =
            FitRange(max(micCalLowHz ?: 0.0, speakerLowHz ?: 0.0), min(micCalHighHz ?: Double.MAX_VALUE, speakerHighHz ?: Double.MAX_VALUE))
    }
}

/** Fit output. All arrays are on [gridHz] (1/48 octave over the requested range). */
class FitResult(
    val bands: List<Band>,
    /** Max of the summed EQ on the dense verification grid; always <= 0.0. */
    val summedEqMaxDb: Double,
    /** Range actually corrected (after skipping roll-off below/above the target crossings); NaN if nothing to fit. */
    val fitLowHz: Double,
    val fitHighHz: Double,
    val gridHz: DoubleArray,
    /** Smoothed measurement minus target (refine: with the current EQ already removed). */
    val deviationDb: DoubleArray,
    val eqDb: DoubleArray,
    /** deviation + EQ: what the corrected response would be relative to the target. */
    val residualDb: DoubleArray,
    val residualMaxDb: Double,
    val residualMinDb: Double,
    val residualRmsDb: Double,
    val notes: List<String>,
    /** RMS of the residual with the fitter's frequency weight (what the search compares). */
    val weightedRmsDb: Double = residualRmsDb,
)

/** The fitter also checks the summed EQ on a grid this many times denser than [FitConfig.verifyPointsPerOctave], so a peak between grid points cannot exceed 0 dB. */
internal const val DENSE_CHECK_FACTOR = 4

/**
 * REW-like automatic parametric EQ fitter with the hard rule: the summed EQ is <= 0 dB at every
 * frequency (single boost filters are allowed only where they stay under the other filters' cuts).
 *
 * Method (REW help eqwindow.html / eqsettings.html): assign a filter at the
 * largest smoothed deviation, then jointly optimise all gains, Qs and frequencies (projected
 * Levenberg-Marquardt on a bass-weighted squared error plus a penalty on any summed EQ above -margin);
 * repeat until the residual is within the flatness target or the filter limit is reached; drop
 * filters smaller than half the flatness target; round to export precision; verify the rule on a
 * 1/96-octave grid and, if needed, scale boosts down until it holds. A set that breaks the rule is never returned.
 */
class PeqFitter(
    private val config: FitConfig,
    private val smoother: ResponseSmoother = ResponseSmoother.NONE,
) {
    /**
     * Fresh fit. [frequencies] ascending (Hz), [measuredDb] the averaged response (smoothed by [smoother]),
     * [targetDb] the target on the same grid, already level-aligned (see target.TargetLevel).
     */
    fun fit(frequencies: DoubleArray, measuredDb: DoubleArray, targetDb: DoubleArray, range: FitRange = FitRange(), excluded: BooleanArray? = null): FitResult {
        val dev = deviation(frequencies, smoother.smooth(frequencies, measuredDb), targetDb)
        val p = Problem(frequencies, dev, range, excluded)
        val notes = mutableListOf<String>()
        if (p.empty) return finish(p, emptyList(), notes + "Response never reaches the target inside the range: nothing to correct.")
        val slots = mutableListOf<Slot>()
        greedyAdd(p, slots, config.maxFilters, notes)
        dropSmall(p, slots, notes)
        return finish(p, slots, notes)
    }

    /**
     * Refine mode. [measuredWithEqDb] was measured WITH [current] applied (and the rest of the player's DSP as usual).
     * The raw response is estimated as measured - EQ(current); the existing filters are re-optimised (each centre
     * within +-10 % of its start, gains/Qs within the limits, the rule enforced). Up to [maxNewFilters] filters may be
     * added. Filters are not dropped, so the band list keeps its order; bands of types the fitter does not tune
     * (pass/notch) or disabled bands are kept unchanged.
     */
    fun refine(
        frequencies: DoubleArray,
        measuredWithEqDb: DoubleArray,
        targetDb: DoubleArray,
        current: List<Band>,
        maxNewFilters: Int = 0,
        range: FitRange = FitRange(),
        excluded: BooleanArray? = null,
    ): FitResult {
        val eqIn = EqCurve.sumDb(current, frequencies, config.sampleRate)
        val smoothed = smoother.smooth(frequencies, measuredWithEqDb)
        val raw = DoubleArray(frequencies.size) { smoothed[it] - eqIn[it] }
        val p = Problem(frequencies, deviation(frequencies, raw, targetDb), range, excluded)
        val notes = mutableListOf<String>()
        val slots = current.map { b ->
            if (b.enabled && b.type.hasGain) {
                Slot(b.type, b.frequency, b.q, b.gain, b.frequency * 0.9, b.frequency * 1.1).also { clamp(it) }
            } else Slot(b.type, b.frequency, b.q, b.gain, b.frequency, b.frequency, fixed = b)
        }.toMutableList()
        if (!p.empty) {
            optimise(p, slots)
            if (maxNewFilters > 0) greedyAdd(p, slots, current.size + maxNewFilters, notes)
        } else notes += "Response never reaches the target inside the range; filters left as they were."
        slots.filter { it.fixed == null && abs(it.g) < config.flatnessDb / 2 }.forEach {
            notes += "The filter at ${DisplayFmt.hz(it.f)} is now ${DisplayFmt.db(it.g)}, under half the flatness goal; it is kept because a refine does not remove filters."
        }
        return finish(p, slots, notes)
    }

    /**
     * Fit: structure and count search with REW's shelf rule, fewest-filters selection and a broadest-Q pass.
     *
     * 1. Structures: peaks only, + low shelf, + high shelf, + both. A shelf is tried only if it is allowed and the
     *    residual (no EQ) stays on one side of the target for >= [FitConfig.shelfMinOctaves] at that end of the fit
     *    range (REW eqwindow.html). the summed-EQ <= 0 dB rule governs every fit.
     * 2. For each structure, N = shelves..maxFilters: the N-1 solution plus one peak at the largest correctable
     *    deviation, joint optimisation, plus [FitConfig.restarts] random restarts around it (fixed seed).
     * 3. Best = lowest weighted RMS of all fits (N = 0, no EQ, included). Chosen = smallest N with weighted RMS
     *    <= best + tolerance and residual max <= best max + [FitConfig.maxWorseDb]; ties within [FitConfig.tieDb]
     *    go to the lowest ringing score ([Ringing.score]).
     * 4. Broadest Q: on the chosen fit, each peak's Q is lowered step by step (the others re-optimised) while weighted
     *    RMS stays within +[FitConfig.broadQRmsDb] and the residual max within +[FitConfig.broadQMaxDb] of that fit.
     *
     * [excluded] (on [frequencies]; null = none): points the fit ignores (combined SNR below 10 dB). They carry no weight,
     * never set the fit range ends or a residual figure, and a peak filter is never centred on one: each peak's centre is held
     * inside the run of included points it was placed in.
     */
    fun search(
        frequencies: DoubleArray, measuredDb: DoubleArray, targetDb: DoubleArray, range: FitRange = FitRange(), excluded: BooleanArray? = null,
        control: FitControl? = null, progress: ((FitProgress) -> Unit)? = null,
    ): FitSearchResult {
        val t0 = System.nanoTime()
        val dev = deviation(frequencies, smoother.smooth(frequencies, measuredDb), targetDb)
        val p = Problem(frequencies, dev, range, excluded)
        p.ctl = control
        val notes = mutableListOf<String>()
        if (p.empty) {
            val o = FitOption(FitStructure.PEAKS, 0, finish(p, emptyList(), listOf("Response never reaches the target inside the range: nothing to correct.")))
            return FitSearchResult(o, o, o, listOf(o), listOf(FitStructure.PEAKS), notes, o, o)
        }
        val lowSpan = if (config.allowLowShelf) shelfSpan(p, low = true) else null
        val highSpan = if (config.allowHighShelf) shelfSpan(p, low = false) else null
        val structures = FitStructure.entries.filter {
            (!it.lowShelf || lowSpan != null) && (!it.highShelf || highSpan != null) && it.shelves <= config.maxFilters
        }
        val slotsOf = HashMap<FitOption, List<Slot>>()
        val none = FitOption(FitStructure.PEAKS, 0, finish(p, emptyList(), emptyList()))
        slotsOf[none] = emptyList()
        val all = mutableListOf(none)
        val cores = Runtime.getRuntime().availableProcessors()
        // Structures are independent (Problem is read-only, each has its own seed): fit them on parallel threads. Their restarts and the
        // finished (rounded, verified) fit of every N run on a second pool; results are the same as one thread, only sooner.
        val outerThreads = max(1, min(structures.size, cores))
        val outer = java.util.concurrent.Executors.newFixedThreadPool(outerThreads, daemonThreads)
        val inner = java.util.concurrent.Executors.newFixedThreadPool(max(2, cores), daemonThreads)
        val tracker = Tracker(structures, progress, control, parallel = outerThreads >= structures.size)
        try {
            val runs = try {
                structures.mapIndexed { i, st -> outer.submit(java.util.concurrent.Callable { fitStructure(p, st, lowSpan, highSpan, inner, tracker, i) }) }.map { it.get() }
            } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            for (run in runs) {
                for ((n, slots, option) in run.fits) { slotsOf[option] = slots; all += option }
            }
            val best = all.minBy { it.weightedRmsDb }
            val eps = 1e-9
            // the same selection twice, with two leftover-peak allowances (maxWorseDb, then maxWorseGoalDb).
            fun select(allowDb: Double): FitOption {
                val ok = all.filter {
                    it.weightedRmsDb <= best.weightedRmsDb + config.rmsToleranceDb + eps &&
                        it.result.residualMaxDb <= best.result.residualMaxDb + allowDb + eps
                }
                val nMin = ok.minOf { it.n }
                val atN = ok.filter { it.n == nMin }
                val lowest = atN.minOf { it.weightedRmsDb }
                return atN.filter { it.weightedRmsDb <= lowest + config.tieDb + eps }.minBy { it.ringingScore }
            }
            class Broad(val option: FitOption, val note: String?, val truncated: Boolean)
            // widening must also stay inside the choice's own limits (error and peak against the most accurate fit),
            // not only within the small widening margins of the unwidened fit.
            fun broadest(picked: FitOption, allowDb: Double, report: ((Int, Int) -> Unit)?): Broad {
                if (!config.broadQ || picked.n == 0) return Broad(picked, null, false)
                val rmsCap = best.weightedRmsDb + config.rmsToleranceDb
                val maxCap = best.result.residualMaxDb + allowDb
                val b = broaden(p, slotsOf.getValue(picked), report, rmsCap, maxCap)
                val w = FitOption(picked.structure, picked.n, finish(p, b.slots, emptyList()))
                return if (w.weightedRmsDb <= picked.weightedRmsDb + config.broadQRmsDb + eps &&
                    w.result.residualMaxDb <= picked.result.residualMaxDb + config.broadQMaxDb + eps &&
                    w.weightedRmsDb <= rmsCap + eps && w.result.residualMaxDb <= maxCap + eps
                ) Broad(w, null, b.truncated) else Broad(picked, "The step that widens filters was skipped: rounding pushed it past its limits.", b.truncated)
            }
            val picked = select(config.maxWorseDb)
            val pickedGoal = if (config.maxWorseGoalDb == config.maxWorseDb) picked else select(config.maxWorseGoalDb)
            // The two widening passes start from different fits and are independent: run them side by side. Only the first reports progress.
            val report = { step: Int, total: Int -> tracker.widening(picked, step, total) }
            val goalFuture = if (pickedGoal !== picked) inner.submit(java.util.concurrent.Callable { broadest(pickedGoal, config.maxWorseGoalDb, null) }) else null
            val tight = broadest(picked, config.maxWorseDb, report)
            val goal = if (goalFuture == null) tight else try { goalFuture.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            tight.note?.let { notes += it }
            val chosen = tight.option
            val chosenGoal = goal.option
            if (structures.size < FitStructure.entries.size) {
                val skipped = FitStructure.entries - structures.toSet()
                notes += "Filter layouts that were left out: " + skipped.joinToString { it.label } + ". A shelf is switched off in Advanced, or the response does not stay on one side of the target for half an octave at that end."
            }
            val truncatedSearch = runs.any { it.truncated }
            val stop = if (truncatedSearch || tight.truncated || goal.truncated) {
                val unfinished = runs.filter { !it.finished }
                val upTo = if (unfinished.isEmpty()) runs.maxOf { it.maxN } else unfinished.minOf { it.maxN }
                FitStop(control?.timedOut == true, upTo, tracker.widenStarted)
            } else null
            return FitSearchResult(chosen, picked, best, all, structures, notes, chosenGoal, pickedGoal, (System.nanoTime() - t0) / 1_000_000, stop)
        } finally {
            outer.shutdownNow(); inner.shutdownNow()
        }
    }

    private val daemonThreads = java.util.concurrent.ThreadFactory { r -> Thread(r, "peq-fit").also { it.isDaemon = true } }

    /** Per-layout progress: reports the layout that is furthest behind (the one the search is waiting for). */
    private inner class Tracker(val structures: List<FitStructure>, val progress: ((FitProgress) -> Unit)?, val control: FitControl?, val parallel: Boolean = true) {
        private val n = IntArray(structures.size) { max(1, structures[it].shelves) }
        private val done = BooleanArray(structures.size)
        @Volatile var widenStarted = false
        @Synchronized fun searching(i: Int, nNow: Int, finished: Boolean = false) {
            n[i] = nNow; done[i] = finished
            val cb = progress ?: return
            val laggard = structures.indices.filter { !done[it] }.minByOrNull { n[it] } ?: return
            cb(FitProgress(FitPhase.SEARCH, structures[laggard], n[laggard], config.maxFilters, fraction = (1 - FitProgress.WIDEN_SHARE) * searchFraction()))
        }
        /**
         * The share of the search done. Each layout's share is its filter steps done, step N weighted by N^1.5 (fitted to the
         * host's timing of the real sessions); layouts that run side by side are waited for, so the slowest one counts; layouts that run
         * one after another (fewer threads than layouts) add up.
         */
        private fun searchFraction(): Double {
            val each = structures.indices.map { i ->
                if (done[i]) 1.0 else {
                    val start = max(1, structures[i].shelves)
                    var all = 0.0; var past = 0.0
                    for (k in start..max(start, config.maxFilters)) { val w = k * sqrt(k.toDouble()); all += w; if (k < n[i]) past += w }
                    if (all > 0) past / all else 1.0
                }
            }
            return if (parallel) each.min() else each.average()
        }
        @Synchronized fun widening(o: FitOption, step: Int, total: Int) {
            widenStarted = true
            val f = (1 - FitProgress.WIDEN_SHARE) + FitProgress.WIDEN_SHARE * (step - 1).toDouble() / max(1, total)
            progress?.invoke(FitProgress(FitPhase.WIDEN, o.structure, o.n, config.maxFilters, step, total, fraction = f))
        }
    }

    // ---------------------------------------------------------------- internals

    /** One-sided run of the residual at one end of the fit range (REW shelf rule). */
    private class ShelfSpan(val endIndex: Int, val meanDb: Double)

    private fun shelfSpan(p: Problem, low: Boolean): ShelfSpan? {
        val edge = if (low) p.lo else p.hi
        val step = if (low) 1 else -1
        var i = edge
        // A point exactly on the target (the roll-off crossing) does not decide the side.
        while (i in p.lo..p.hi && (p.excl[i] || p.dev[i] == 0.0)) i += step
        if (i !in p.lo..p.hi) return null
        val sign = if (p.dev[i] > 0) 1.0 else -1.0
        var end = i
        var sum = 0.0
        var count = 0
        var j = edge
        while (j in p.lo..p.hi && (p.excl[j] || p.dev[j] * sign >= 0.0)) {
            if (!p.excl[j]) { sum += p.dev[j]; count++; end = j }
            j += step
        }
        val octaves = abs(log2(p.gridHz[end] / p.gridHz[edge]))
        return if (octaves >= config.shelfMinOctaves) ShelfSpan(end, sum / count) else null
    }

    /** One layout's fits N = shelves..maxFilters, each already finished (rounded, verified). */
    private class StructureRun(
        val fits: List<Triple<Int, List<Slot>, FitOption>>,
        /** The search of this layout ran to its natural end (no more peak helps, or the filter limit). */
        val finished: Boolean,
        /** It was cut short by "Use the best fit so far" or the time limit. */
        val truncated: Boolean,
        val maxN: Int,
    )

    private fun fitStructure(
        p: Problem, st: FitStructure, lowSpan: ShelfSpan?, highSpan: ShelfSpan?,
        inner: java.util.concurrent.ExecutorService, tracker: Tracker, index: Int,
    ): StructureRun {
        val ctl = p.ctl
        val fLo = p.gridHz[p.lo]
        val fHi = p.gridHz[p.hi]
        val slots = mutableListOf<Slot>()
        if (st.lowShelf) slots += Slot(BandType.LOW_SHELF, p.gridHz[lowSpan!!.endIndex], config.shelfMaxQ, -lowSpan.meanDb, fLo, fHi).also { clamp(it) }
        if (st.highShelf) slots += Slot(BandType.HIGH_SHELF, p.gridHz[highSpan!!.endIndex], config.shelfMaxQ, -highSpan.meanDb, fLo, fHi).also { clamp(it) }
        val out = mutableListOf<Triple<Int, List<Slot>, FitOption>>()
        fun record() {
            ctl?.checkCancelled()
            val copy = slots.map { it.copy() }
            out += Triple(slots.size, copy, FitOption(st, slots.size, finish(p, copy, emptyList())))
        }
        tracker.searching(index, max(1, slots.size))
        if (slots.isNotEmpty()) {
            optimise(p, slots)
            record()
        }
        val rng = java.util.Random(0x5EED_0000L + st.ordinal)
        var truncated = false
        while (slots.size < config.maxFilters) {
            ctl?.checkCancelled()
            if (ctl?.shouldStop() == true) { truncated = true; break }
            tracker.searching(index, slots.size + 1)
            val next = addPeak(p, slots) ?: break
            var best: List<Slot> = next
            var bestCost = p.cost(next)
            // Draw every restart's start first (the random numbers come in the same order as ever), then optimise them side by side.
            val starts = (0 until config.restarts).map {
                next.map { s -> s.copy() }.toMutableList().also { t ->
                    for (s in t) if (s.fixed == null) {
                        s.f *= 2.0.pow(rng.nextGaussian() * 0.15)
                        s.q *= exp(rng.nextGaussian() * 0.35)
                        s.g *= 1 + rng.nextGaussian() * 0.15
                        clamp(s)
                    }
                }
            }
            val futures = starts.map { t -> inner.submit(java.util.concurrent.Callable<Double?> {
                if (ctl?.shouldStop() == true) null else { optimise(p, t); p.cost(t) }
            }) }
            for ((t, fu) in starts.zip(futures)) {
                val c = try { fu.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                if (c == null) { truncated = true; continue }
                if (c < bestCost) { best = t; bestCost = c }
            }
            slots.clear(); slots.addAll(best.map { it.copy() })
            record()
        }
        tracker.searching(index, slots.size, finished = !truncated)
        return StructureRun(out, !truncated, truncated, slots.size)
    }

    /** The N-1 solution plus one peak at the largest correctable deviation, jointly optimised; null if no peak helps. */
    private fun addPeak(p: Problem, slots: List<Slot>): List<Slot>? {
        val blocked = mutableListOf<Double>()
        val before = p.cost(slots)
        repeat(6) {
            val cand = candidate(p, slots, blocked, allowShelf = false)?.first ?: return null
            val trial = slots.map { it.copy() }.toMutableList()
            trial += cand
            optimise(p, trial)
            if (p.cost(trial) < before * (1 - 1e-4)) return trial
            blocked += cand.f
        }
        return null
    }

    /** Weighted RMS and max of the residual inside the fit range. */
    private fun metrics(p: Problem, slots: List<Slot>): Pair<Double, Double> {
        val total = p.total(slots)
        val r = DoubleArray(p.nFit) { p.dev[it] + total[it] }
        var mx = Double.NEGATIVE_INFINITY
        for (i in p.lo..p.hi) if (!p.excl[i]) mx = max(mx, r[i])
        return weightedRms(p, r) to mx
    }

    private fun weightedRms(p: Problem, residual: DoubleArray): Double {
        if (p.empty) return 0.0
        var s = 0.0
        var ws = 0.0
        for (i in p.lo..p.hi) { s += p.w[i] * residual[i] * residual[i]; ws += p.w[i] }
        return if (ws > 0) sqrt(s / ws) else 0.0
    }

    private class Broadened(val slots: List<Slot>, val truncated: Boolean)

    /**
     * Broadest-Q pass (see [search]): narrowest peak first, each Q lowered while the fit stays within limits, then held.
     * [report] gets (peak number, peaks in all) as each peak starts. A stop request ends the pass after the trial in progress;
     * what was widened so far is kept. [rmsCap] / [maxCap]: absolute limits of the choice (most accurate + its allowance).
     */
    private fun broaden(
        p: Problem, start: List<Slot>, report: ((Int, Int) -> Unit)? = null,
        rmsCap: Double = Double.POSITIVE_INFINITY, maxCap: Double = Double.POSITIVE_INFINITY,
    ): Broadened {
        val ctl = p.ctl
        var slots = start.map { it.copy() }.toMutableList()
        val (rms0, max0) = metrics(p, slots)
        // Small margins so rounding to export precision does not push the finished fit past the limits.
        // and never past the choice's own limits ([rmsCap], [maxCap]); a step that would cross them is not taken.
        val rmsLimit = min(rms0 + config.broadQRmsDb - 0.01, rmsCap - 0.01)
        val maxLimit = min(max0 + config.broadQMaxDb - 0.03, maxCap - 0.03)
        val order = slots.indices.filter { slots[it].fixed == null && !slots[it].isShelf() }.sortedByDescending { slots[it].q }
        var truncated = false
        for ((k, i) in order.withIndex()) {
            ctl?.checkCancelled()
            if (ctl?.shouldStop() == true) { truncated = true; break }
            report?.invoke(k + 1, order.size)
            while (slots[i].q > config.minQ * 1.001) {
                ctl?.checkCancelled()
                if (ctl?.shouldStop() == true) { truncated = true; break }
                val trial = slots.map { it.copy() }.toMutableList()
                trial[i].q = max(config.minQ, slots[i].q * config.broadQStep)
                trial[i].qLocked = true
                optimise(p, trial)
                val (rms, mx) = metrics(p, trial)
                if (rms <= rmsLimit && mx <= maxLimit) slots = trial else break
            }
            slots[i].qLocked = true
            if (truncated) break
        }
        slots.forEach { it.qLocked = false }
        return Broadened(slots, truncated)
    }

    private class Slot(
        val type: BandType,
        var f: Double,
        var q: Double,
        var g: Double,
        val fLo: Double,
        val fHi: Double,
        val fixed: Band? = null,
        /** Broadest-Q pass: Q held where it was set. */
        var qLocked: Boolean = false,
    ) {
        fun band() = fixed ?: Band(type, f, g, q)
        /** The curve of this slot on [grid] into [out] without making a Band (free slots only; the same numbers as `grid.bandDb(band(), out)`). */
        fun curve(grid: EqGrid, out: DoubleArray): DoubleArray = if (fixed == null) grid.bandDb(type, f, g, q, out) else grid.bandDb(fixed, out)
        fun isBoost() = fixed == null && type.hasGain && g > 0
        fun isShelf() = type == BandType.LOW_SHELF || type == BandType.HIGH_SHELF
        fun copy() = Slot(type, f, q, g, fLo, fHi, fixed, qLocked)
    }

    private fun deviation(f: DoubleArray, measured: DoubleArray, target: DoubleArray): DoubleArray {
        require(f.size == measured.size && f.size == target.size && f.size >= 2) { "arrays must match and have >= 2 points" }
        for (i in 1 until f.size) require(f[i] > f[i - 1]) { "frequencies must be ascending" }
        return DoubleArray(f.size) { measured[it] - target[it] }
    }

    private inner class Problem(freqs: DoubleArray, devIn: DoubleArray, range: FitRange, excludedIn: BooleanArray? = null) {
        val gridHz: DoubleArray
        val dev: DoubleArray
        /** Fit-grid points the fit ignores (low SNR); all false without an exclusion mask. */
        val excl: BooleanArray
        val w: DoubleArray
        val lo: Int
        val hi: Int
        val empty: Boolean
        val nFit: Int
        val grid: EqGrid
        private val sqrtWCache: DoubleArray
        /** Cancel / finish-now / time limit of a running search (null = none). */
        var ctl: FitControl? = null

        init {
            val fMin = max(freqs.first(), max(range.lowHz, 1.0))
            val fMax = min(min(freqs.last(), range.highHz), config.sampleRate / 2 * 0.999)
            require(fMax > fMin) { "empty frequency range" }
            gridHz = LogGrid.create(fMin, fMax, config.fitPointsPerOctave)
            dev = LogGrid.interpolate(freqs, devIn, gridHz)
            excl = if (excludedIn == null) BooleanArray(gridHz.size) else {
                require(excludedIn.size == freqs.size) { "exclusion mask must match the frequencies" }
                val e = LogGrid.interpolate(freqs, DoubleArray(freqs.size) { if (excludedIn[it]) 1.0 else 0.0 }, gridHz)
                BooleanArray(gridHz.size) { e[it] >= 0.5 }
            }
            // No filters below the first / above the last target crossing (no boosting of roll-off); excluded points do not count.
            val first = dev.indices.firstOrNull { !excl[it] && dev[it] >= 0.0 } ?: -1
            val last = dev.indices.lastOrNull { !excl[it] && dev[it] >= 0.0 } ?: -1
            empty = first < 0 || last <= first
            lo = if (empty) 0 else first
            hi = if (empty) -1 else last
            w = DoubleArray(gridHz.size) { if (it in lo..hi && !excl[it]) config.weight(gridHz[it]) else 0.0 }
            sqrtWCache = DoubleArray(gridHz.size) { sqrt(w[it]) }
            nFit = gridHz.size
            val constraint = LogGrid.create(5.0, config.sampleRate / 2 * 0.999, config.fitPointsPerOctave)
            grid = EqGrid(gridHz + constraint, config.sampleRate)
        }

        /**
         * Weighted fit error, then two penalty blocks on the constraint grid: summed EQ above -margin (the rule) and
         * stacked boost filters above the single-filter boost limit (so two boosts cannot add up to more than one may).
         */
        fun residuals(total: DoubleArray, boost: DoubleArray, out: DoubleArray) {
            var k = 0
            for (i in lo..hi) out[k++] = sqrtW[i] * (dev[i] + total[i])
            val sp = sqrtPenalty
            for (j in nFit until grid.size) out[k++] = sp * max(0.0, total[j] + config.constraintMarginDb)
            for (j in nFit until grid.size) out[k++] = sp * max(0.0, boost[j] - config.maxBoostDb)
        }

        private val sqrtPenalty = sqrt(config.constraintPenalty)
        val sqrtW: DoubleArray get() = sqrtWCache

        val nResiduals get() = (hi - lo + 1) + 2 * (grid.size - nFit)

        fun total(slots: List<Slot>): DoubleArray = grid.sumDb(slots.map { it.band() })
        fun boostTotal(slots: List<Slot>): DoubleArray = grid.sumDb(slots.filter { it.isBoost() }.map { it.band() })

        /** First and last index of the run of included points around [i], inside lo..hi. */
        fun runAround(i: Int): Pair<Int, Int> {
            var a = i; while (a > lo && !excl[a - 1]) a--
            var b = i; while (b < hi && !excl[b + 1]) b++
            return a to b
        }

        fun cost(slots: List<Slot>): Double {
            val r = DoubleArray(nResiduals)
            residuals(total(slots), boostTotal(slots), r)
            return r.sumOf { it * it }
        }
    }

    private fun clamp(s: Slot) {
        if (s.fixed != null) return
        s.f = s.f.coerceIn(s.fLo, s.fHi)
        s.g = if (s.isShelf() && s.fixed == null) s.g.coerceIn(-config.shelfCutDb, config.shelfBoostDb) else s.g.coerceIn(-config.maxCutDb, config.maxBoostDb)
        val shelf = s.type == BandType.LOW_SHELF || s.type == BandType.HIGH_SHELF
        val qLo = if (shelf) config.shelfMinQ else config.minQ
        val qHi = if (shelf) config.shelfMaxQ else config.maxQ(s.f, s.g > 0)
        s.q = s.q.coerceIn(qLo, max(qLo, qHi))
    }

    /**
     * Projected Levenberg-Marquardt over (ln f, ln Q, gain) of every free slot.
     *
     * The arithmetic runs in a fixed order (the bands of a fit are the same to the last bit: RealSessionFitGoldenTest),
     * with no per-iteration garbage: the per-slot curves sit in an array indexed like [slots] (so every sum runs over the slots in
     * that order), and the trial slots, trial curves, sums, normal matrix and damped system are allocated once per call and reused.
     */
    private fun optimise(p: Problem, slots: MutableList<Slot>) {
        val freeIdx = slots.indices.filter { slots[it].fixed == null }.toIntArray()
        if (freeIdx.isEmpty() || p.empty) return
        val free = freeIdx.map { slots[it] }
        val scratch = scratches.poll() ?: Scratch()
        try { optimiseWith(p, slots, scratch, freeIdx, free) } finally { scratches.add(scratch) }
    }

    /**
     * Scratch rows of [optimise], kept between calls so a fit makes no new Jacobian or curve arrays per call (every row is written before it is read,
     * so old contents never matter). One per running call (at most one per thread of the search), freed with the fitter.
     */
    private class Scratch {
        private var rows = ArrayList<DoubleArray>()
        fun row(i: Int, len: Int): DoubleArray {
            while (rows.size <= i) rows.add(DoubleArray(0))
            var r = rows[i]
            if (r.size < len) { r = DoubleArray(len); rows[i] = r }
            return r
        }
    }
    private val scratches = java.util.concurrent.ConcurrentLinkedQueue<Scratch>()

    private fun optimiseWith(p: Problem, slots: MutableList<Slot>, scratch: Scratch, freeIdx: IntArray, free: List<Slot>) {
        val nFree = free.size
        val n = nFree * 3
        val m = p.nResiduals
        val gs = p.grid.size
        val rowLen = max(m, gs)
        val dbs = Array(slots.size) { slots[it].curve(p.grid, scratch.row(n + it, rowLen)) }
        fun get(s: Slot, k: Int) = when (k) { 0 -> ln(s.f); 1 -> ln(s.q); else -> s.g }
        fun set(s: Slot, k: Int, v: Double) { when (k) { 0 -> s.f = exp(v); 1 -> s.q = exp(v); else -> s.g = v } }
        val steps = doubleArrayOf(1e-4, 1e-4, 1e-3)

        var total = DoubleArray(gs)
        for (a in dbs) for (i in 0 until gs) total[i] += a[i]
        var boost = DoubleArray(gs)
        for ((j, a) in dbs.withIndex()) if (slots[j].isBoost()) for (i in 0 until gs) boost[i] += a[i]
        val r = DoubleArray(m)
        p.residuals(total, boost, r)
        var cost = sumSq(r)
        var lambda = 1e-2
        val jac = Array(n) { scratch.row(it, rowLen) }
        val rTmp = DoubleArray(m)
        val act = IntArray(m)
        val tmpDb = DoubleArray(gs)
        val tTmp = DoubleArray(gs)
        val bTmp = DoubleArray(gs)
        // reused across iterations (every entry is written before it is read)
        val a = Array(n) { DoubleArray(n) }
        val gv = DoubleArray(n)
        val lhs = Array(n) { DoubleArray(n) }
        val rhs = DoubleArray(n)
        val delta = DoubleArray(n)
        val trial = free.map { it.copy() }
        val trialDb = Array(nFree) { scratch.row(n + slots.size + it, rowLen) }
        var tNew = DoubleArray(gs)
        var bNew = DoubleArray(gs)
        val slotFree = IntArray(slots.size) { -1 }.also { for ((si, j) in freeIdx.withIndex()) it[j] = si }

        for (iter in 0 until config.maxIterations) {
            p.ctl?.checkCancelled()
            // Jacobian by forward differences, one slot at a time (only that slot's curve changes).
            for ((si, s) in free.withIndex()) {
                val base = dbs[freeIdx[si]]
                val wasBoost = s.isBoost()
                for (k in 0 until 3) {
                    val col = si * 3 + k
                    if (k == 1 && s.qLocked) { jac[col].fill(0.0); continue }
                    val kf = s.f; val kq = s.q; val kg = s.g
                    val x0 = get(s, k)
                    set(s, k, x0 + steps[k]); clamp(s)
                    var h = get(s, k) - x0
                    if (abs(h) < 1e-12) { s.f = kf; s.q = kq; s.g = kg; set(s, k, x0 - steps[k]); clamp(s); h = get(s, k) - x0 }
                    if (abs(h) < 1e-12) { jac[col].fill(0.0); s.f = kf; s.q = kq; s.g = kg; continue }
                    s.curve(p.grid, tmpDb)
                    val nowBoost = s.isBoost()
                    for (i in 0 until gs) {
                        tTmp[i] = total[i] - base[i] + tmpDb[i]
                        bTmp[i] = boost[i] - (if (wasBoost) base[i] else 0.0) + (if (nowBoost) tmpDb[i] else 0.0)
                    }
                    p.residuals(tTmp, bTmp, rTmp)
                    val jc = jac[col]
                    for (i in 0 until m) jc[i] = (rTmp[i] - r[i]) / h
                    s.f = kf; s.q = kq; s.g = kg
                }
            }
            // Rows where no column has a derivative add exactly 0.0 to every sum below: leave them out (same sums, same order, far fewer terms).
            var nAct = 0
            for (t in 0 until m) {
                var any = false
                for (c in 0 until n) if (jac[c][t] != 0.0) { any = true; break }
                if (any) act[nAct++] = t
            }
            for (i in 0 until n) {
                val ji = jac[i]
                var g = 0.0
                for (k in 0 until nAct) { val t = act[k]; g += ji[t] * r[t] }
                gv[i] = g
                for (j in i until n) {
                    val jj = jac[j]
                    var s = 0.0
                    for (k in 0 until nAct) { val t = act[k]; s += ji[t] * jj[t] }
                    a[i][j] = s; a[j][i] = s
                }
            }
            var improved = false
            while (lambda < 1e10) {
                // keep this expression exact (the off-diagonal "+ 0.0" included: it turns -0.0 into +0.0, so it stays)
                for (i in 0 until n) { val li = lhs[i]; val ai = a[i]; for (j in 0 until n) li[j] = ai[j] + if (i == j) lambda * ai[i] + 1e-9 else 0.0 }
                for (i in 0 until n) rhs[i] = -gv[i]
                if (!solve(lhs, rhs, delta)) { lambda *= 10; continue }
                for ((si, s) in trial.withIndex()) {
                    val f = free[si]
                    s.f = f.f; s.q = f.q; s.g = f.g
                    for (k in 0 until 3) set(s, k, get(s, k) + delta[si * 3 + k])
                    clamp(s)
                }
                for (si in 0 until nFree) trial[si].curve(p.grid, trialDb[si])
                java.util.Arrays.fill(tNew, 0.0); java.util.Arrays.fill(bNew, 0.0)
                for (j in slots.indices) {
                    val si = slotFree[j]
                    val arr = if (si >= 0) trialDb[si] else dbs[j]
                    val isB = (if (si >= 0) trial[si] else slots[j]).isBoost()
                    for (i in 0 until gs) { tNew[i] += arr[i]; if (isB) bNew[i] += arr[i] }
                }
                p.residuals(tNew, bNew, rTmp)
                val cNew = sumSq(rTmp)
                if (cNew < cost) {
                    for ((si, s) in free.withIndex()) { s.f = trial[si].f; s.q = trial[si].q; s.g = trial[si].g }
                    // the trial curves become the slots' curves; their old arrays are the next trial's buffers
                    for (si in 0 until nFree) { val j = freeIdx[si]; val old = dbs[j]; dbs[j] = trialDb[si]; trialDb[si] = old }
                    val t0 = total; total = tNew; tNew = t0
                    val b0 = boost; boost = bNew; bNew = b0
                    rTmp.copyInto(r)
                    val rel = (cost - cNew) / max(cost, 1e-12)
                    cost = cNew
                    lambda = max(lambda * 0.3, 1e-7)
                    improved = rel > 1e-7
                    break
                } else lambda *= 5
            }
            if (!improved) break
        }
    }

    /** Sum of squares in index order (the same as `sumOf { it * it }`). */
    private fun sumSq(x: DoubleArray): Double { var s = 0.0; for (v in x) s += v * v; return s }

    /** Gaussian elimination with partial pivoting; null if singular. */
    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? = DoubleArray(b.size).let { if (solve(a, b, it)) it else null }

    /** [solve] into [x] (b.size long); false if singular. */
    private fun solve(a: Array<DoubleArray>, b: DoubleArray, x: DoubleArray): Boolean {
        val n = b.size
        for (c in 0 until n) {
            var piv = c
            for (r in c + 1 until n) if (abs(a[r][c]) > abs(a[piv][c])) piv = r
            if (abs(a[piv][c]) < 1e-15) return false
            val tr = a[c]; a[c] = a[piv]; a[piv] = tr
            val tb = b[c]; b[c] = b[piv]; b[piv] = tb
            for (r in c + 1 until n) {
                val f = a[r][c] / a[c][c]
                if (f == 0.0) continue
                for (k in c until n) a[r][k] -= f * a[c][k]
                b[r] -= f * b[c]
            }
        }
        for (r in n - 1 downTo 0) {
            var s = b[r]
            for (k in r + 1 until n) s -= a[r][k] * x[k]
            x[r] = s / a[r][r]
        }
        return true
    }

    /** Add filters one at a time at the largest deviation, re-optimising all after each, until flat or [limit] filters. */
    private fun greedyAdd(p: Problem, slots: MutableList<Slot>, limit: Int, notes: MutableList<String>) {
        if (p.empty) return
        val blocked = mutableListOf<Double>()
        var cost = p.cost(slots)
        while (slots.size < limit) {
            val (cand, atHz) = candidate(p, slots, blocked) ?: break
            val snapshot = slots.map { it.copy() }
            val localBefore = localMaxAbs(p, slots, cand.f)
            slots += cand
            optimise(p, slots)
            val newCost = p.cost(slots)
            // Keep the filter only if it lowered the total error AND clearly lowered the error where it was placed
            // (a relative total-cost test would reject small peaks next to large uncorrectable dips).
            val localAfter = localMaxAbs(p, slots, cand.f)
            if (newCost >= cost || localAfter > localBefore - 0.2 * (localBefore - config.flatnessDb)) {
                slots.clear(); slots.addAll(snapshot)
                blocked += cand.f
                // The optimiser may have moved the filter, and a shelf's corner is not at the point that asked for it. If that point is
                // still open, the same rejected filter is built again for ever (likely when a small cut limit makes a filter useless).
                if (abs(log2(atHz / cand.f)) >= 1.0 / 6) blocked += atHz
                continue
            }
            cost = newCost
        }
        if (slots.size >= limit && candidate(p, slots, blocked) != null) {
            notes += "Stopped at the filter limit ($limit) with deviations still above the flatness target."
        }
    }

    /** Max |residual| within 1/6 octave of [f] inside the fit range. */
    private fun localMaxAbs(p: Problem, slots: List<Slot>, f: Double): Double {
        val total = p.total(slots)
        var m = 0.0
        for (i in p.lo..p.hi) if (!p.excl[i] && abs(log2(p.gridHz[i] / f)) <= 1.0 / 6) m = max(m, abs(p.dev[i] + total[i]))
        return m
    }

    /** Next filter to add: at the largest |residual| above the flatness target that a filter can still reduce, and the frequency of that point. */
    private fun candidate(p: Problem, slots: List<Slot>, blocked: List<Double>, allowShelf: Boolean = config.allowShelves): Pair<Slot, Double>? {
        val total = p.total(slots)
        val boost = p.boostTotal(slots)
        val r = DoubleArray(p.nFit) { p.dev[it] + total[it] }
        val order = (p.lo..p.hi).filter { !p.excl[it] && abs(r[it]) > config.flatnessDb }.sortedByDescending { abs(r[it]) }
        val fLo = p.gridHz[p.lo]
        val fHi = p.gridHz[p.hi]
        for (i in order) {
            val f = p.gridHz[i]
            if (blocked.any { abs(log2(it / f)) < 1.0 / 6 }) continue
            val ri = r[i]
            val gain = if (ri > 0) -ri else {
                val headroom = min(-total[i] - config.constraintMarginDb, config.maxBoostDb - boost[i])
                min(min(-ri, config.maxBoostDb), headroom)
            }
            if (ri < 0 && gain < config.flatnessDb / 2) continue
            // Width from the half-deviation points.
            var l = i
            while (l > p.lo && r[l - 1] * ri > 0 && abs(r[l - 1]) > abs(ri) / 2) l--
            var h = i
            while (h < p.hi && r[h + 1] * ri > 0 && abs(r[h + 1]) > abs(ri) / 2) h++
            val octaves = max(log2(p.gridHz[h] / p.gridHz[l]), 2.0 / config.fitPointsPerOctave)
            val toHighEdge = h == p.hi
            val toLowEdge = l == p.lo
            val s = when {
                allowShelf && config.allowHighShelf && ri > 0 && octaves > 1.0 && toHighEdge && !toLowEdge ->
                    Slot(BandType.HIGH_SHELF, p.gridHz[l], config.shelfMaxQ, gain, fLo, fHi)
                allowShelf && config.allowLowShelf && ri > 0 && octaves > 1.0 && toLowEdge && !toHighEdge ->
                    Slot(BandType.LOW_SHELF, p.gridHz[h], config.shelfMaxQ, gain, fLo, fHi)
                else -> {
                    val bw = 2.0.pow(octaves)
                    // the centre stays inside the run of included points it was placed in (no filter centred on excluded points)
                    val (ra, rb) = p.runAround(i)
                    Slot(BandType.PEAK, f, sqrt(bw) / (bw - 1), gain, p.gridHz[ra], p.gridHz[rb])
                }
            }
            clamp(s)
            return s to f
        }
        return null
    }

    /** Drop filters whose gain is below half the flatness target (REW), smallest first, re-optimising after each. */
    private fun dropSmall(p: Problem, slots: MutableList<Slot>, notes: MutableList<String>) {
        while (true) {
            val small = slots.filter { it.fixed == null && abs(it.g) < config.flatnessDb / 2 }.minByOrNull { abs(it.g) } ?: return
            slots.remove(small)
            notes += "Removed a ${DisplayFmt.db(small.g)} filter at ${DisplayFmt.hz(small.f)}: under half the flatness goal."
            optimise(p, slots)
        }
    }

    private fun quantise(s: Slot, boostScale: Double): Band {
        s.fixed?.let { return it }
        // rounded DOWN (can only lower the sum), but never past the slot's deepest cut: -1.1 * 100 floors to -111, not -110.
        // The slot's own gain is already inside that limit, so stopping there stays at or below what was optimised.
        val deepest = if (s.isShelf()) config.shelfCutDb else config.maxCutDb
        val g = max(floor((if (s.g > 0) s.g * boostScale else s.g) * 100) / 100, -deepest)
        val f = round(s.f * 10) / 10
        val qCap = when (s.type) {
            BandType.LOW_SHELF, BandType.HIGH_SHELF -> config.shelfMaxQ
            else -> config.maxQ(f, g > 0)
        }
        return Band(s.type, f, g, (floor(min(s.q, qCap) * 1000) / 1000).coerceAtLeast(0.01))
    }

    /** Max of the boost filters' own summed curve (how far stacked boosts lift any frequency before the cuts). */
    private fun boostStackDb(bands: List<Band>): Double {
        val boosts = bands.filter { it.enabled && it.type.hasGain && it.gain > 0 }
        if (boosts.isEmpty()) return 0.0
        return EqCurve.maxSummedDb(boosts, config.sampleRate, config.verifyPointsPerOctave)
    }

    private fun finish(p: Problem, slots: List<Slot>, notesIn: List<String>): FitResult {
        val notes = notesIn.toMutableList()
        val fs = config.sampleRate
        fun bandsAt(scale: Double) = slots.map { quantise(it, scale) }
        // The regular check grid plus a denser one: the summed EQ is at or below 0 dB on both (the denser grid holds every regular point).
        fun worst(b: List<Band>) = EqCurve.maxSummedDb(b, fs, config.verifyPointsPerOctave * DENSE_CHECK_FACTOR)
        fun ok(b: List<Band>) = worst(b) <= 0.0 && boostStackDb(b) <= config.maxBoostDb + 0.01
        var bands = bandsAt(1.0)
        var peak = EqCurve.maxSummedDb(bands, fs, config.verifyPointsPerOctave)
        if (!ok(bands)) {
            // Projection: scale every boost down until the summed EQ is back under 0 dB.
            var lo = 0.0
            var hi = 1.0
            if (!ok(bandsAt(0.0))) {
                bands = slots.filter { it.fixed != null || it.g <= 0 }.map { quantise(it, 1.0) }
                notes += "Removed all boost filters so the total boost stays at or below 0${DisplayFmt.NB}dB."
            } else {
                repeat(40) {
                    val mid = (lo + hi) / 2
                    if (ok(bandsAt(mid))) lo = mid else hi = mid
                }
                bands = bandsAt(lo)
                notes += "Scaled the boost filters by ${"%.3f".format(java.util.Locale.ROOT, lo)} so the total boost stays at or below 0${DisplayFmt.NB}dB and stacked boosts stay within the limit."
            }
            peak = EqCurve.maxSummedDb(bands, fs, config.verifyPointsPerOctave)
        }
        val dense = worst(bands)
        check(!(peak > 0.0) && !(dense > 0.0) && !peak.isNaN() && !dense.isNaN()) { "The total EQ boost is above 0${DisplayFmt.NB}dB (${"%.4f".format(java.util.Locale.ROOT, maxOf(peak, dense))}${DisplayFmt.NB}dB); refusing to return it" }
        bands = bands.sortedByFrequency() // the one place a fit's order is decided (low to high)
        val eqGrid = EqCurve.sumDb(bands, p.gridHz, fs)
        val residual = DoubleArray(p.nFit) { p.dev[it] + eqGrid[it] }
        val inRange = if (p.empty) DoubleArray(0) else (p.lo..p.hi).filter { !p.excl[it] }.map { residual[it] }.toDoubleArray()
        return FitResult(
            bands = bands,
            summedEqMaxDb = peak,
            fitLowHz = if (p.empty) Double.NaN else p.gridHz[p.lo],
            fitHighHz = if (p.empty) Double.NaN else p.gridHz[p.hi],
            gridHz = p.gridHz,
            deviationDb = p.dev,
            eqDb = eqGrid,
            residualDb = residual,
            residualMaxDb = inRange.maxOrNull() ?: 0.0,
            residualMinDb = inRange.minOrNull() ?: 0.0,
            residualRmsDb = if (inRange.isEmpty()) 0.0 else sqrt(inRange.sumOf { it * it } / inRange.size),
            notes = notes,
            weightedRmsDb = weightedRms(p, residual),
        )
    }
}
