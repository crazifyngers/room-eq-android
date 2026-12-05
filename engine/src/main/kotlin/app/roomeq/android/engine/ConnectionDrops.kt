package app.roomeq.android.engine

import java.util.concurrent.atomic.AtomicInteger

/**
 * v0.3.1: counts the times Music Assistant's socket was lost ("MA socket lost: ..." events, for example Android's "Software caused
 * connection abort" while the app was in the background). [JobRunner] compares the count before and after a step, so a step that
 * had to reconnect says so in plain words instead of leaving the drop as a bare line in the log.
 */
class ConnectionDrops {
    private val n = AtomicInteger()
    val count: Int get() = n.get()

    /** Call with every connection event line; counts the lost-socket ones. */
    fun onEvent(message: String) { if (message.startsWith(LOST_PREFIX)) n.incrementAndGet() }

    companion object {
        const val LOST_PREFIX = "MA socket lost"

        /**
         * The plain sentence for [drops] lost connections during [label] and its [outcome]: "ok" (the step finished after the app
         * reconnected) or "failed". A step that wrote to the speaker says what the app did about it: the writes re-read the speaker's
         * filter chain after a drop and never repeat a save blindly (the DSP log lines tell which way it went).
         */
        fun note(label: String, drops: Int, ok: Boolean): String? {
            if (drops <= 0) return null
            val times = if (drops == 1) "once" else "$drops times"
            val tail = if (ok) "The app reconnected and the step finished." else "The step did not finish. Nothing is left half-written without a note in the log: a save to the speaker is re-read after a drop, and the log says whether it had been applied."
            return "Music Assistant dropped the connection $times during \"$label\". $tail"
        }
    }
}
