package app.roomeq.android.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Number and time formats for everything the screens show. Pure Kotlin, so it is unit-tested on the host.
 * Numbers always use a '.' decimal point (Locale.US) so a value reads the same on every phone; the unit goes in the column
 * header or after the number ([hzU], [dbU], ...). Times are 12-hour ("6:58:47 AM"): the user does not want 24-hour time.
 */
object Fmt {
    private val L = Locale.US

    private fun f(pattern: String, v: Double): String = String.format(L, pattern, v).let { if (it.matches(Regex("-0(\\.0+)?"))) it.substring(1) else it }

    /** Non-breaking space: goes between every number and its unit so a line wrap never splits them. */
    const val NB = "\u00A0"

    /** A stored spot name as shown: one saved before the rename ("Spot 1 (MLP)") reads "Spot 1 (main spot)", like a new one. */
    fun spot(name: String): String =
        if (app.roomeq.android.engine.SpotNames.isMain(name)) app.roomeq.android.engine.SpotNames.plain(name) + app.roomeq.android.engine.SpotNames.MAIN_SUFFIX else name

    /** Hz without the unit, plain numbers only (column cells): one decimal below 100, whole numbers from 100 ("45.3", "120", "2400"). "-" when not finite. */
    fun hz(v: Double): String = if (!v.isFinite()) "—" else if (abs(v) >= 99.95) f("%.0f", v) else f("%.1f", v)
    /** Hz with its unit: below 100 Hz one decimal ("45.3 Hz"), 100-999 whole ("120 Hz"), 1 kHz and up as kHz with 2 decimals ("2.35 kHz", "20 kHz"). */
    fun hzU(v: Double): String = if (!v.isFinite()) "—" else if (abs(v) >= 999.5) "${khz(v / 1000)}${NB}kHz" else "${hz(v)}${NB}Hz"
    /** [hz], but a whole number (20, 50) has no ".0": for axis ticks, which sit on round values. */
    private fun hzWhole(v: Double): String = if (abs(v) < 99.95 && abs(v - Math.rint(v)) < 0.05) f("%.0f", v) else hz(v)
    /** kHz number: 2 decimals, trailing zeros dropped ("2.35", "2.4", "20"). */
    private fun khz(k: Double): String = f("%.2f", k).trimEnd('0').trimEnd('.')
    /** Axis tick label: a plain number below 1 kHz ("20", "31.5", "100"), "2.35k" from 1 kHz. The axis title carries the unit. */
    fun hzTick(v: Double): String = if (!v.isFinite()) "—" else if (abs(v) >= 999.5) "${khz(v / 1000)}k" else hzWhole(v)
    /** [hzU], but a whole number below 100 Hz has no ".0" ("10 Hz", "20 Hz"; "28.3 Hz" stays): for ranges and settings text, not table cells. */
    fun hzUWhole(v: Double): String = if (v.isFinite() && abs(v) < 999.5) "${hzWhole(v)}${NB}Hz" else hzU(v)
    /** Table cell in a "Frequency (Hz)" column: a plain number below 1 kHz ("45.3", "120"), "2.35 kHz" from 1 kHz. */
    fun hzCell(v: Double): String = if (v.isFinite() && abs(v) >= 999.5) "${khz(v / 1000)}${NB}kHz" else hz(v)
    /** "10 Hz to 20 kHz" style range. */
    fun hzRange(a: Double, b: Double): String = "${hzUWhole(a)}${NB}to${NB}${hzUWhole(b)}"
    private val UNIT_GLUE = Regex("(\\d) (Hz|kHz|dB|dBFS|ms|ppm|%|s)(?![A-Za-z])")
    private val HEADER_UNIT = Regex(" (\\((?:Hz|kHz|dB|dBFS|ms|%|s)\\))")
    /** Table text: a non-breaking space between a number and its unit, and before a "(unit)" in a header, so a wrap never splits them. */
    fun glue(s: String): String = s.replace(UNIT_GLUE, "$1$NB$2").replace(HEADER_UNIT, "$NB$1")
    /** A number with its unit, joined by a non-breaking space ("48 kHz", "5 dB"). */
    fun withUnit(number: String, unit: String): String = "$number$NB$unit"

    /** dB with one decimal ("-3.2", "0.0"). */
    fun db(v: Double): String = if (!v.isFinite()) "—" else f("%.1f", v)
    /** dB with one decimal and a sign ("+2.0", "-3.5", "0.0"). */
    fun dbSigned(v: Double): String = if (!v.isFinite()) "—" else f("%.1f", v).let { if (v > 0 && it != "0.0") "+$it" else it }
    fun dbU(v: Double): String = if (!v.isFinite()) "—" else "${db(v)}${NB}dB"
    /**
     * dB like [dbU] for a value judged against [limits]: a value under a limit that one decimal would round up to it (19.97 next to
     * "limit 20 dB" would read "20.0 dB") is cut to the tenth below ("19.9 dB"), so it never reads as at the limit. Any other value as [dbU].
     */
    fun dbUnderU(v: Double, limits: List<Double>): String =
        if (v.isFinite() && limits.any { v < it && db(v) == db(it) }) dbU(kotlin.math.floor(v * 10.0) / 10.0) else dbU(v)
    fun dbSignedU(v: Double): String = if (!v.isFinite()) "—" else "${dbSigned(v)}${NB}dB"
    fun dbfsU(v: Double): String = if (!v.isFinite()) "—" else "${db(v)}${NB}dBFS"

    /** Q: two decimals below 10, one decimal from 10 ("0.71", "4.30", "12.5"). */
    fun q(v: Double): String = if (!v.isFinite()) "—" else if (abs(v) >= 10) f("%.1f", v) else f("%.2f", v)

    /** Milliseconds as a whole number, from seconds ("412"). */
    fun msFromSec(sec: Double): String = if (!sec.isFinite()) "—" else f("%.0f", sec * 1000)
    fun msU(ms: Double): String = if (!ms.isFinite()) "—" else "${f("%.0f", ms)}${NB}ms"

    /** Percent: one decimal from 1 %, two below ("3.0", "0.50"). */
    fun pct(v: Double): String = if (!v.isFinite()) "—" else if (abs(v) >= 1) f("%.1f", v) else f("%.2f", v)
    fun pctU(v: Double): String = if (!v.isFinite()) "—" else "${pct(v)}${NB}%"

    /** A setting value as typed: whole numbers without decimals ("3", "1.5"). */
    /** "1.0" / "1.5": one decimal, for the names of the choices. */
    fun plainDb(v: Double): String = f("%.1f", v)

    fun plain(v: Double): String = if (v == Math.floor(v) && abs(v) < 1e9) v.toLong().toString() else v.toString()

    /** 12-hour clock with seconds: "6:58:47 AM". */
    fun time12(ms: Long, zone: TimeZone = TimeZone.getDefault()): String = fmt("h:mm:ss a", zone).format(Date(ms))
    /** 12-hour clock without seconds: "6:58 AM". */
    fun timeShort12(ms: Long, zone: TimeZone = TimeZone.getDefault()): String = fmt("h:mm a", zone).format(Date(ms))
    /** Date and 12-hour time: "Dec 3, 2026, 6:58 AM". */
    fun dateTime12(ms: Long, zone: TimeZone = TimeZone.getDefault()): String = fmt("MMM d, yyyy, h:mm a", zone).format(Date(ms))

    private fun fmt(p: String, zone: TimeZone) = SimpleDateFormat(p, L).apply { timeZone = zone }

    /** "1 spot" / "3 spots". */
    fun count(n: Int, one: String, many: String = one + "s"): String = "$n ${if (n == 1) one else many}"
}

/**
 * The one instruction the hands need while a spot is measured, made from the engine's progress messages: "Hold the mic still" while a
 * sweep plays or is recorded, "Move the mic a few inches" in the pause between sweeps. Said once, by the spot card; the spot's name,
 * the sweep number and the time left are the card's own lines. Returns null for a message that is not an instruction.
 */
class MeasureInstruction {
    /** What the card said last: it stays up while the sound plays and is heard (the timing reference and "sound detected" messages repeat it). */
    private var current: String? = null

    fun reset() { current = null }

    fun from(msg: String): String? {
        if (HOLD.containsMatchIn(msg) || HOLD_SWEEP.containsMatchIn(msg) || SWEEP.containsMatchIn(msg)) { current = HOLD_STILL; return current }
        // the sound is playing and heard: the card says what to do now, not "starting the test sound"
        if (msg.startsWith("Sound detected ") || msg.startsWith("Waiting for the timing reference") || msg.startsWith("Timing reference ")) return current
        if (NUDGE.containsMatchIn(msg)) { current = NUDGE_TEXT; return current }
        // the next sweep waits while the analysis is more than two sweeps behind
        if (WAIT.containsMatchIn(msg)) { current = null; return "Leave the mic where it is" }
        if (MOVING.containsMatchIn(msg)) { current = MOVE_TEXT; return current }
        if (INTEGRATED.containsMatchIn(msg)) { current = MOVE_TEXT; return current }
        if (msg.startsWith("Mic started") && "room noise" in msg) return "Quiet please"
        if (msg.startsWith("Waiting for Music Assistant to report")) return "Starting the test sound"
        if (msg.startsWith("Level check:")) return "Listening to the room, no sound plays"
        return null
    }

    internal companion object {
        val SWEEP = Regex("^(.+?): sweep (\\d+) of (\\d+)$")
        val NUDGE = Regex("^(.+?): nudge the mic a few inches now \\(next sweep in (\\d+) s\\)")
        val HOLD = Regex("^(.+?): hold the mic still for the next 3 sweeps \\(about (\\d+) s\\)")
        val HOLD_SWEEP = Regex("^(.+?): sweep 1([bc]) - ")
        val MOVING = Regex("^(.+?): test sound heard - move the mic slowly")
        val WAIT = Regex("^(.+?): waiting for the analysis to catch up")
        val INTEGRATED = Regex("^(.+?): (\\d+) of (\\d+) s integrated$")
        val SPOT = Regex("^(Spot|Moving mic) \\d+")
        const val HOLD_STILL = "Hold the mic still"
        const val NUDGE_TEXT = "Move the mic a few inches"
        /** Before a sweep that is repeated after all the others: the mic may have left the spot. */
        const val BACK_TEXT = "Move the mic back"
        const val MOVE_TEXT = "Move the mic slowly"
    }
}
