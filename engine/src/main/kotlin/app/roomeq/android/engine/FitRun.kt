package app.roomeq.android.engine

import app.roomeq.android.core.fit.FitControl
import app.roomeq.android.core.fit.FitProgress

/**
 * v0.2.7: one fit as the screen runs it. Holds the [control] the buttons use, remembers the latest progress, and writes the fit's
 * story into the session log in plain words: "fit started", the progress lines (at most one every [logEveryMs]), what the buttons
 * did, and "fit finished in 0:42". The screen calls [text] on a timer so the clock keeps moving between progress reports.
 */
class FitRun(
    private val log: EventLog,
    settings: SessionSettings,
    private val spots: Int,
    private val logEveryMs: Long = 5_000,
    clock: (() -> Long)? = null,
    /** Also told about the lines that are events of the session (not the progress lines): a saved session keeps them in its events. */
    private val persist: ((String) -> Unit)? = null,
) {
    private fun event(text: String) { log.add(text); persist?.invoke(text) }

    val control: FitControl = if (clock == null) FitControl(settings.fitTimeLimitSec?.let { it * 1000L }) else FitControl(settings.fitTimeLimitSec?.let { it * 1000L }, clock)
    private val limitSec = settings.fitTimeLimitSec
    private val maxFilters = settings.maxFilters
    @Volatile private var last: FitProgress? = null
    @Volatile private var lastLoggedMs = -1L
    @Volatile private var lastLoggedKey: String? = null
    @Volatile var finishRequested = false; private set
    /** v0.3.1: the scheduling of a thread the search ran on (read at its first progress report), for the "perf:" line. */
    @Volatile private var fitThread: String? = null

    /** The progress callback for [app.roomeq.android.core.fit.PeqFitter.search] (any thread). */
    val onProgress: (FitProgress) -> Unit = { p ->
        last = p
        if (fitThread == null) fitThread = ThreadInfo.current()
        val now = control.elapsedMs()
        // log the first report, every change of phase (searching -> widening) and then one line every few seconds
        val key = p.phase.name
        if (lastLoggedKey != key || now - lastLoggedMs >= logEveryMs) {
            lastLoggedKey = key; lastLoggedMs = now
            log.add("fit progress: " + p.text(now))
        }
    }

    fun started() {
        event("fit started: ${if (spots == 1) "1 spot" else "$spots spots"}, up to $maxFilters filters, " +
            (if (limitSec == null) "no time limit" else "time limit $limitSec${NB}s"))
    }

    /** v0.3.1, a two-side fit: which side runs now (1 = left, 2 = right) of [sideTotal]; 0 = one fit. Set by the screen from the side progress. */
    @Volatile var sideIndex: Int = 0
    @Volatile var sideTotal: Int = 0
    @Volatile var sideWord: String? = null

    /** The line the screen shows while the fit runs ("Left 1/2 · ..." for a two-side fit). */
    fun text(): String = (sideWord?.let { "$it $sideIndex/$sideTotal \u00B7 " } ?: "") + (last?.text(control.elapsedMs()) ?: "Fitting: starting · ${FitProgress.clock(control.elapsedMs())}")

    /** v0.3.1: how much of the whole fit is done, 0..1, for the progress bar (both sides of a two-side fit count); NaN while unknown. */
    fun fraction(): Double {
        val f = last?.fraction ?: return Double.NaN
        if (!f.isFinite()) return Double.NaN
        return if (sideTotal > 1 && sideIndex >= 1) ((sideIndex - 1) + f.coerceIn(0.0, 1.0)) / sideTotal else f.coerceIn(0.0, 1.0)
    }

    fun cancel() { event("fit canceled at ${FitProgress.clock(control.elapsedMs())}: Cancel pressed; the measurement is kept"); control.cancel() }

    fun useBestSoFar() {
        if (finishRequested) return
        finishRequested = true
        event("fit: Use the best fit so far pressed at ${FitProgress.clock(control.elapsedMs())}")
        control.finishNow()
    }

    /** The fit came back: "fit finished in 0:42" (and why, if it stopped early). */
    fun finished(o: FitOutcome) {
        val took = FitProgress.clock(control.elapsedMs())
        event("fit finished in $took (${o.durationMs}${NB}ms of search)" + (o.stoppedEarly?.let { ", " + it.replaceFirstChar { c -> c.lowercase() } } ?: ""))
        // v0.3.1: for comparing phone runs (the session log goes into the export)
        log.add("perf: fit ${o.durationMs}${NB}ms of search, ${ThreadInfo.cores()}, search thread ${fitThread ?: "unknown"}")
    }

    private companion object { const val NB = app.roomeq.android.core.DisplayFmt.NB }
}
