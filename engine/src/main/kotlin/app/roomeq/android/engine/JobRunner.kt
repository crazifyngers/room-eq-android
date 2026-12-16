package app.roomeq.android.engine

import java.util.concurrent.Executor

/**
 * Runs one job at a time off the UI thread and reports its result on the UI thread. This is the logic behind the app's
 * `Ui.run`, kept free of Android so the failure path can be tested on the host:
 *
 *  - a failure is written to [log] as "HH:mm:ss ERROR <label>: <ExceptionClass>: <message>" on the worker thread, BEFORE the
 *    UI is told, so it is in the session export even when the screen is gone;
 *  - a user stop ([MeasurementCancelled]) is logged as a plain event, not as an error;
 *  - nothing is swallowed: [onFailure] always runs, also when the success callback itself throws;
 *  - after [close] (the screen is gone) a job that was still running writes its log line but reports nothing to the UI thread, and
 *    a report that was already queued there is dropped when its turn comes: a finished job never touches a destroyed screen.
 */
class JobRunner(
    private val log: EventLog,
    private val worker: Executor,
    /** Counts lost Music Assistant sockets; a step during which one was lost is reported (log line, [lastDropNote]). */
    private val drops: ConnectionDrops? = null,
    private val postToMain: (() -> Unit) -> Unit,
) {
    /** The plain note about the last finished step, when its connection dropped (null: it did not). Read on the UI thread in the callbacks. */
    @Volatile var lastDropNote: String? = null
        private set

    @Volatile var busy = false
        private set

    @Volatile var closed = false
        private set

    /** The screen is gone: no job reports to the UI thread any more. The job already running is not stopped here (the owner interrupts its executor). */
    fun close() { closed = true }

    /** Returns false, and does nothing, while a job is still running or after [close]. Call from the UI thread. */
    fun <T> run(
        label: String,
        work: () -> T,
        onStart: () -> Unit = {},
        onSuccess: (T) -> Unit,
        onFailure: (Throwable) -> Unit,
    ): Boolean {
        if (busy || closed) return false
        busy = true
        onStart()
        val dropsBefore = drops?.count ?: 0
        worker.execute {
            val r = runCatching(work)
            lastDropNote = drops?.let { ConnectionDrops.note(label, it.count - dropsBefore, r.isSuccess)?.also { n -> log.add(n) } }
            r.exceptionOrNull()?.let { e ->
                if (e is MeasurementCancelled) log.add("$label: stopped by the user") else if (e is app.roomeq.android.core.fit.FitCancelled) Unit else log.error(label, e)
            }
            if (!closed) postToMain {
                if (!closed) {
                    busy = false
                    r.onSuccess { v ->
                        // the code that shows a result can fail too (a bad format string, a missing view): that is an error to log and
                        // show, not an uncaught exception on the UI thread
                        try { onSuccess(v) } catch (e: Exception) { log.error("$label (showing the result)", e); onFailure(e) }
                    }.onFailure(onFailure)
                }
            }
        }
        return true
    }
}
