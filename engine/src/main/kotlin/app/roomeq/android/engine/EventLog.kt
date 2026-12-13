package app.roomeq.android.engine

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The session's event list (what "Copy session export" puts under `events`). Every line starts with the local wall-clock
 * time "h:mm:ss AM" (12-hour) taken when the event was added, so a session that failed can be read like a log:
 *
 *     11:20:41 PM Reading player up_test1
 *     11:20:42 PM ERROR Reading Living Room: MaConnectionException: 'players/get' timed out after 10000 ms
 *
 * Thread-safe (worker thread, OkHttp threads and the UI thread all write to it). Never put a token in an event.
 */
class EventLog(
    private val now: () -> Long = System::currentTimeMillis,
    zone: TimeZone = TimeZone.getDefault(),
    private val maxEntries: Int = 5_000,
) {
    private val lock = Any()
    /** 12-hour clock (v0.2.6: the user does not want 24-hour time): "6:58:47 AM". */
    private val fmt = SimpleDateFormat("h:mm:ss a", Locale.US).apply { timeZone = zone }
    private val all = ArrayList<String>()
    private var lastErrorLine: String? = null
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    /** Appends "h:mm:ss AM text" and returns that line. Newlines in [text] are folded so one event stays one line. */
    fun add(text: String): String = append(stamp(oneLine(text)), isError = false)

    /** Appends "h:mm:ss AM ERROR <label>: <ExceptionClass>: <message>" and remembers it as [lastError]. */
    fun error(label: String, e: Throwable): String = append(stamp("ERROR ${oneLine(describe(label, e))}"), isError = true)

    /** Every line so far, oldest first. */
    val lines: List<String> get() = synchronized(lock) { all.toList() }

    /** Number of lines kept (no copy). */
    val size: Int get() = synchronized(lock) { all.size }

    /** The last [n] lines, oldest first (copies only those). */
    fun last(n: Int): List<String> = synchronized(lock) { all.subList(maxOf(0, all.size - n), all.size).toList() }

    /** The most recent ERROR line, or null when nothing failed. */
    val lastError: String? get() = synchronized(lock) { lastErrorLine }

    /** Called with every new line (on the thread that added it). */
    fun addListener(l: (String) -> Unit) { listeners += l }
    fun removeListener(l: (String) -> Unit) { listeners -= l }

    private fun stamp(text: String): String = synchronized(lock) { "${fmt.format(now())} $text" }

    private fun append(line: String, isError: Boolean): String {
        synchronized(lock) {
            all += line
            if (isError) lastErrorLine = line
            if (all.size > maxEntries) all.subList(0, all.size - maxEntries).clear()
        }
        listeners.forEach { l -> runCatching { l(line) } }
        return line
    }

    companion object {
        /** "<label>: <ExceptionClass>: <message>" (the part after "ERROR "). */
        fun describe(label: String, e: Throwable): String = "$label: ${className(e)}: ${e.message ?: "(no message)"}"

        fun className(e: Throwable): String = e.javaClass.simpleName.ifEmpty { e.javaClass.name }

        private val STAMP = Regex("^(\\d{1,2}:\\d{2}:\\d{2}) ([AP]M) (.*)$")
        private val SESSION_OPENED = Regex("^session opened: (.+?) \\([^)]*\\), (RAW|REFINE), app (\\S+)(?: \\(code \\d+\\))?, screen kept on$")
        private val FIT_LINE = Regex("^fit (?:t_\\w+)?: (.*)$")
        private val EXCEPTION_NAME = Regex("\\b[A-Z][A-Za-z]*(?:Exception|Error): ")
        private val WHOLE_HZ = Regex("\\b(\\d{4,6})[ \\u00A0]Hz\\b")
        private val NUMBER_UNIT = Regex("(\\d) (Hz|kHz|dBFS|dB|ms|s|%)(?![A-Za-z])")
        private val ONE_POSITION = Regex("\\b1 (?:position|spot)\\(s\\)")

        /**
         * The event as the screen shows it: the same facts without developer wording. The raw line (as stored and exported) is
         * unchanged; this only rewrites tokens such as "(code 8)", "RAW", "+-", "position(s)", "play_media", "fit :" and puts a
         * non-breaking space between a number and its unit (and between the clock time and AM/PM).
         */
        fun plain(line: String): String {
            val m = STAMP.matchEntire(line)
            val stamp = m?.let { "${it.groupValues[1]}\u00A0${it.groupValues[2]}" }
            var t = m?.groupValues?.get(3) ?: line
            SESSION_OPENED.matchEntire(t)?.let { o ->
                t = "Session opened: ${o.groupValues[1]}, ${if (o.groupValues[2] == "RAW") "new measurement" else "refine"}, app ${o.groupValues[3]}, screen kept on"
            }
            if (t.startsWith("ERROR ")) t = "Problem: " + t.removePrefix("ERROR ")
            FIT_LINE.matchEntire(t)?.let { f -> t = fitLines(f.groupValues[1]) }
            t = t.replace(Regex("^Reading player \\S+"), "Reading the speaker")
                .replace(Regex(" \\(code \\d+\\)"), "")
                .replace(EXCEPTION_NAME, "")
                .replace(ONE_POSITION, "1 spot").replace("position(s)", "spots").replace("spot(s)", "spots")
                .replace("positions", "spots").replace("position", "spot").replace("Positions", "Spots").replace("Position", "Spot")
                .replace("+-", "±")
                .replace("play_media", "play command").replace("player_updated event", "Music Assistant update")
                .replace(Regex("\\bRAW\\b"), "new measurement").replace(Regex("\\bREFINE\\b"), "refine")
            t = t.replace(WHOLE_HZ) { w -> app.roomeq.android.core.DisplayFmt.hz(w.groupValues[1].toDouble()) }
            t = t.replace(NUMBER_UNIT, "$1\u00A0$2")
            return if (stamp != null) "$stamp $t" else t
        }

        private val FIT_BODY = Regex("^(\\d+ filters?)(?: \\((.*?)\\))?(.*?), goal \\+-([^,]+), target level ([^,]+), (\\d+) (?:position|spot)(?:\\(s\\)|s)?$")
        private val CHOICE_SPLIT = Regex(", (?=Most accurate|Fewest filters)")

        /** The fit entry as label/value lines instead of one run-on: "Fit ready: 8 filters (3 peaks)", goal, target level, spots, other choices. */
        private fun fitLines(body: String): String {
            val m = FIT_BODY.matchEntire(body) ?: return "Fit ready: $body"
            val (count, structure, rest, goal, target, spots) = m.destructured
            val others = rest.removePrefix(", ").takeIf { it.isNotBlank() }?.split(CHOICE_SPLIT) ?: emptyList()
            return buildString {
                append("Fit ready: $count").append(if (structure.isNotEmpty()) " ($structure)" else "")
                append("\nFlatness goal: ±$goal")
                append("\nTarget level: $target")
                append("\nSpots used: $spots")
                if (others.isNotEmpty()) { append("\nOther choices:"); others.forEach { append("\n  ").append(it) } }
            }
        }

        private fun oneLine(s: String) = s.replace(Regex("\\s*[\\r\\n]+\\s*"), " | ")
    }
}
