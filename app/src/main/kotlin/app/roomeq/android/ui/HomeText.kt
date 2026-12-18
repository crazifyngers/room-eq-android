package app.roomeq.android.ui

import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.ma.MaPlayer
import java.util.Calendar
import java.util.TimeZone

/** Main screen wording (host-testable, no Android views). */
object HomeText {
    const val DISABLED_IN_MA = "Disabled in Music Assistant"
    const val HIDDEN_IN_MA = "Hidden in Music Assistant"

    /**
     * The players a speaker list shows: with [showHidden] (Settings › Show hidden speakers) all of them, else only those Music Assistant lists
     * itself (not disabled, not hidden in the UI, not private).
     */
    fun listed(players: List<MaPlayer>, showHidden: Boolean): List<MaPlayer> = if (showHidden) players else players.filter { !it.hiddenInMa }

    /** The line of a listed player Music Assistant disables or hides: "Disabled in Music Assistant" or "Hidden in Music Assistant"; null otherwise. */
    fun hiddenNote(p: MaPlayer): String? = when {
        !p.enabled -> DISABLED_IN_MA
        p.hideInUi || p.isPrivate -> HIDDEN_IN_MA
        else -> null
    }

    /** "No speakers" when Music Assistant hides every one of its [count] players. */
    fun allHidden(count: Int): String =
        if (count == 1) "Music Assistant hides its one speaker. Turn on Settings \u203A Show hidden speakers to list it."
        else "Music Assistant hides all $count of its speakers. Turn on Settings \u203A Show hidden speakers to list them."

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

    /** A session row's title on the speaker page: "Today · 9:04 AM", "Yesterday · 7:40 PM", "Dec 6 · 6:16 PM" ("Dec 6, 2025 · 6:16 PM" in another year). */
    fun whenRow(ms: Long, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val w = whenText(ms, nowMs, zone)
        return when {
            w.startsWith("Today ") -> "Today · " + w.removePrefix("Today ")
            w.startsWith("Yesterday ") -> "Yesterday · " + w.removePrefix("Yesterday ")
            else -> w.substringBeforeLast(", ") + " · " + w.substringAfterLast(", ")
        }
    }

    /**
     * The sessions marked "On speaker": per speaker, the session whose Apply (by this phone's records, not undone) is the newest. Only what this
     * app did is known: a change made in Music Assistant itself is not seen here.
     */
    fun onSpeaker(list: List<SessionSummary>): Set<String> =
        list.filter { it.applied }.groupBy { it.playerId }.values.mapNotNull { g -> g.maxByOrNull { it.appliedAtMs ?: it.updatedAtMs }?.id }.toSet()

    /** [whenText] inside a sentence: "9:04 AM" today, "yesterday 7:40 PM", "Dec 1, 4:15 PM". */
    fun whenInline(ms: Long, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String = whenText(ms, nowMs, zone).let { w ->
        when { w.startsWith("Today ") -> w.removePrefix("Today "); w.startsWith("Yesterday ") -> "yesterday " + w.removePrefix("Yesterday "); else -> w }
    }

    /** "today", "yesterday", "Dec 6" (this year) or "Dec 6, 2025": the day of a measurement on the speakers list. */
    fun dayText(ms: Long, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val c = Calendar.getInstance(zone).apply { timeInMillis = ms }
        val n = Calendar.getInstance(zone).apply { timeInMillis = nowMs }
        fun day(x: Calendar) = x.get(Calendar.YEAR) * 1000 + x.get(Calendar.DAY_OF_YEAR)
        val y = Calendar.getInstance(zone).apply { timeInMillis = nowMs; add(Calendar.DAY_OF_YEAR, -1) }
        return when (day(c)) {
            day(n) -> "today"
            day(y) -> "yesterday"
            else -> java.text.SimpleDateFormat(if (c.get(Calendar.YEAR) == n.get(Calendar.YEAR)) "MMM d" else "MMM d, yyyy", java.util.Locale.US).apply { timeZone = zone }.format(java.util.Date(ms))
        }
    }

    /**
     * What Room EQ has on one speaker, from this phone's own records only (the sessions' Apply and Undo events and the undo entry's label;
     * nothing is read from the speaker for it): [state] is "Room EQ on · <curve> · N filters", "No Room EQ on the speaker" or "Not measured yet",
     * [measured] the line under it ("Applied 7:02 PM · measured Dec 6"), null when the speaker was never measured on this phone.
     */
    class SpeakerState(val state: String, val measured: String?, val applied: SessionSummary?, val onSpeaker: Boolean)

    /** The filter count in an applied label such as "Fewest filters, peaks within 1.5 dB (5 filters)", or null. */
    fun filterCount(appliedLabel: String?): Int? = appliedLabel?.let { Regex("""\((\d+)\s+filters?\)""").find(it.replace('\u00A0', ' '))?.groupValues?.get(1)?.toIntOrNull() }

    /** The curve name in an undo entry's label `apply <curve name> (<how>)` (see SessionActivity.writeApplyNow), or null. */
    fun appliedCurve(undoLabel: String?): String? = undoLabel?.takeIf { it.startsWith("apply ") && it.endsWith(")") && it.contains(" (") }?.let { it.removePrefix("apply ").substringBeforeLast(" (") }

    /** [stereoPair]: the speaker type the app remembers for it is a left and right pair. */
    fun speakerState(playerId: String, sessions: List<SessionSummary>, undoLabel: String?, nowMs: Long, stereoPair: Boolean = false, zone: TimeZone = TimeZone.getDefault()): SpeakerState {
        val mine = sessions.filter { it.playerId == playerId }
        if (mine.isEmpty()) return SpeakerState("Not measured yet", if (stereoPair) "Stereo pair" else null, null, false)
        val onId = onSpeaker(mine).firstOrNull()
        val applied = mine.firstOrNull { it.id == onId }
        val newest = mine.maxByOrNull { it.createdAtMs }!!
        val measured = "measured " + dayText(newest.createdAtMs, nowMs, zone)
        if (applied == null) return SpeakerState("No Room EQ on the speaker", listOfNotNull(if (stereoPair) "Stereo pair" else null, measured).joinToString(" · ").replaceFirstChar { it.uppercase() }, null, false)
        val curve = appliedCurve(undoLabel) ?: applied.targetName
        val n = filterCount(applied.appliedLabel)
        val state = listOfNotNull("Room EQ on", FitText.nbUnits(curve), n?.let { Fmt.count(it, "filter") }).joinToString(" · ")
        val at = applied.appliedAtMs?.let { "Applied " + whenInline(it, nowMs, zone) }
        return SpeakerState(state, listOfNotNull(at, if (stereoPair) "Stereo pair" else null, measured).joinToString(" · ").replaceFirstChar { it.uppercase() }, applied, true)
    }

    /** The Music Assistant row's value. */
    fun maValue(connected: Boolean, connecting: Boolean, hasToken: Boolean, version: String?, error: Boolean): Pair<String, Tone> = when {
        connecting -> "Connecting…" to Tone.NEUTRAL
        connected -> ("\u25CF Connected" + (version?.let { " · $it" } ?: "")) to Tone.OK
        !hasToken -> "Set up" to Tone.WARN
        error -> "Not connected" to Tone.ERROR
        else -> "Not connected" to Tone.WARN
    }
}
