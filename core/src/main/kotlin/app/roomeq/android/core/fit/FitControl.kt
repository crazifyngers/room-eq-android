package app.roomeq.android.core.fit

import java.util.Locale

/** Thrown out of [PeqFitter.search] when the fit was cancelled ([FitControl.cancel]); the measurement is untouched. */
class FitCancelled : RuntimeException("The fit was canceled") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * v0.2.7: how a running [PeqFitter.search] is steered from outside (any thread).
 *  - [cancel]: stop at once, throw [FitCancelled]; nothing is returned.
 *  - [finishNow] ("Use the best fit so far"): stop adding filters and widening; select from the fits already done.
 *  - [timeLimitMs] (optional, null = wait for the search): does the same as [finishNow] when it runs out.
 * [nowMs] is injectable so tests need no real waiting.
 */
class FitControl(val timeLimitMs: Long? = null, private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val startMs = nowMs()
    @Volatile var cancelled = false; private set
    @Volatile private var finishRequested = false
    /** True once the time limit ended the search (not the button). */
    @Volatile var timedOut = false; private set

    fun cancel() { cancelled = true }
    fun finishNow() { finishRequested = true }
    fun elapsedMs(): Long = nowMs() - startMs

    /** True when the search should stop looking and select from what it has (button pressed or time limit reached). */
    fun shouldStop(): Boolean {
        if (finishRequested) return true
        val limit = timeLimitMs
        if (limit != null && elapsedMs() >= limit) { timedOut = true; finishRequested = true; return true }
        return false
    }

    fun checkCancelled() { if (cancelled) throw FitCancelled() }
}

enum class FitPhase { SEARCH, WIDEN }

/** A progress report from [PeqFitter.search]; [text] is the line the screen and the session log show. */
data class FitProgress(
    val phase: FitPhase,
    val structure: FitStructure,
    /** SEARCH: the filter count being fitted. WIDEN: the filter count of the fit being widened. */
    val n: Int,
    val maxFilters: Int,
    /** WIDEN: which filter of [widenTotal] is being widened. */
    val widenStep: Int = 0,
    val widenTotal: Int = 0,
    /**
     * v0.3.1: an estimate of how much of the whole fit is done, 0..1 (NaN: unknown). The search's share is the slowest layout's filter
     * steps done, each step weighted by its filter count to the power 1.5 (fitted to the host's timing); widening is the
     * last [WIDEN_SHARE] of the bar. A search that stops early (no more filter helps) jumps ahead; it is an estimate, not a promise.
     */
    val fraction: Double = Double.NaN,
) {
    /** Estimated time left (ms) from the elapsed time and [fraction]; null until 5 % is done or when the fraction is unknown. */
    fun remainingMs(elapsedMs: Long): Long? {
        val f = fraction
        if (!f.isFinite() || f < 0.05 || elapsedMs <= 0) return null
        if (f >= 1.0) return 0
        return (elapsedMs * (1 - f) / f).toLong()
    }

    fun text(elapsedMs: Long): String {
        val layout = structure.label.replaceFirstChar { it.lowercase(Locale.ROOT) }
        val head = when (phase) {
            FitPhase.SEARCH -> "Fitting: $layout, $n of $maxFilters filters"
            FitPhase.WIDEN -> "Fitting: $layout, $n ${if (n == 1) "filter" else "filters"} · widening filter $widenStep of $widenTotal"
        }
        val left = remainingMs(elapsedMs)?.let { " · about ${clock(maxOf(it, 1000))} left" } ?: ""
        return "$head · ${clock(elapsedMs)}$left"
    }

    companion object {
        /** Share of the progress bar given to the widening pass (measured on the host: see the part-2 notes). */
        const val WIDEN_SHARE = 0.12

        /** 0:42, 12:05, 1:02:03. */
        fun clock(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
            else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
        }
    }
}
