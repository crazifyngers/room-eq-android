package app.roomeq.android.ui

import app.roomeq.android.engine.SessionSummary
import java.util.Calendar
import java.util.TimeZone

/** v0.3.1 main screen wording (host-testable, no Android views). */
object HomeText {
    /** "Today 9:04 AM", "Yesterday 7:40 PM", "Dec 1, 4:15 PM" (12-hour, a non-breaking space before AM/PM). */
    fun whenText(ms: Long, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val c = Calendar.getInstance(zone).apply { timeInMillis = ms }
        val n = Calendar.getInstance(zone).apply { timeInMillis = nowMs }
        fun day(x: Calendar) = x.get(Calendar.YEAR) * 1000 + x.get(Calendar.DAY_OF_YEAR)
        val y = Calendar.getInstance(zone).apply { timeInMillis = nowMs; add(Calendar.DAY_OF_YEAR, -1) }
        val time = FitText.noWrapTime(Fmt.timeShort12(ms, zone))
        return when (day(c)) {
            day(n) -> "Today $time"
            day(y) -> "Yesterday $time"
            else -> {
                val sameYear = c.get(Calendar.YEAR) == n.get(Calendar.YEAR)
                java.text.SimpleDateFormat(if (sameYear) "MMM d" else "MMM d, yyyy", java.util.Locale.US).apply { timeZone = zone }.format(java.util.Date(ms)) + ", " + time
            }
        }
    }

    /** The grey line of a session row: "Today 9:04 AM · 2 curves" (spots instead when it has no curve yet; "stopped partway" when unfinished). */
    fun sessionLine(s: SessionSummary, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val what = when {
            (s.curves ?: 0) > 0 -> Fmt.count(s.curves!!, "curve")
            s.fits > 0 -> Fmt.count(s.fits, "fit")
            else -> Fmt.count(s.positions, "spot") + " · no curve yet"
        }
        return whenText(s.createdAtMs, nowMs, zone) + " · " + what
    }

    /**
     * The sessions marked "On speaker": per speaker, the session whose Apply (by this phone's records, not undone) is the newest. Only what this
     * app did is known: a change made in Music Assistant itself is not seen here.
     */
    fun onSpeaker(list: List<SessionSummary>): Set<String> =
        list.filter { it.applied }.groupBy { it.playerId }.values.mapNotNull { g -> g.maxByOrNull { it.appliedAtMs ?: it.updatedAtMs }?.id }.toSet()

    /** The Music Assistant row's value. */
    fun maValue(connected: Boolean, connecting: Boolean, hasToken: Boolean, version: String?, error: Boolean): Pair<String, Tone> = when {
        connecting -> "Connecting…" to Tone.NEUTRAL
        connected -> ("\u25CF Connected" + (version?.let { " · $it" } ?: "")) to Tone.OK
        !hasToken -> "Set up" to Tone.WARN
        error -> "Not connected" to Tone.ERROR
        else -> "Not connected" to Tone.WARN
    }
}
