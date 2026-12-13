package app.roomeq.android.engine

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Keeps the stack trace of the last uncaught exception in app-private storage so the next launch can show it ("The app crashed
 * last time"). No secrets: random server paths and long token-like strings are blanked before anything is written.
 *
 * v0.3.5.2: on an OutOfMemoryError the report also carries [HeapReport.summary] (heap in use and the size of each big holder) and
 * the last [RECENT_LINES] lines of [recentLog] (the open session's log, with its heap line every 10 s), and then [onOutOfMemory]
 * runs (the app writes a heap dump there). A reserve of [RESERVE_BYTES] is let go first so there is room to build the report.
 */
class CrashStore(
    private val file: File,
    private val header: () -> String = { "" },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val recentLog: () -> List<String> = { emptyList() },
    private val onOutOfMemory: () -> String? = { null },
) {
    /** Allocated by [install] only (the store is also made just to read or dismiss the last report). */
    @Volatile private var reserve: ByteArray? = null
    /** True while the out-of-memory reserve is held (shown in the report). */
    val reserveHeld: Boolean get() = reserve != null

    /** Writes the crash (never throws). */
    fun write(thread: String, t: Throwable) {
        val oom = generateSequence(t) { it.cause }.any { it is OutOfMemoryError }
        val hadReserve = reserveHeld
        if (oom) reserve = null
        try {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(nowMs()))
            val text = StringBuilder()
            text.append("Crash at ").append(ts).append('\n')
            header().takeIf { it.isNotBlank() }?.let { text.append(it.trimEnd()).append('\n') }
            text.append("Thread: ").append(thread).append("\n\n")
            text.append(t.stackTraceToString())
            file.parentFile?.mkdirs()
            if (!oom) { file.writeText(redact(text.toString()).take(MAX_CHARS)); return }
            // the stack first (on its own it is already useful), then the heap and the log, then the dump
            text.setLength(minOf(text.length, MAX_CHARS / 2))
            file.writeText(redact(text.toString()))
            text.append("\n\nOut of memory").append(if (hadReserve) " (a 1\u00A0MB reserve was let go to write this)" else "").append(". What was in the heap:\n")
            runCatching { text.append(HeapReport.summary()) }
            runCatching {
                val lines = recentLog().takeLast(RECENT_LINES)
                if (lines.isNotEmpty()) { text.append("\nLast ").append(lines.size).append(" lines of the session log:\n"); lines.forEach { text.append(it).append('\n') } }
            }
            file.writeText(redact(text.toString()).take(MAX_CHARS_OOM))
            val dump = runCatching { onOutOfMemory() }.getOrElse { "heap dump failed: ${it.javaClass.simpleName}" }
            if (dump != null) file.appendText("\n" + dump + "\n")
        } catch (_: Throwable) { }
    }

    /** The last crash, or null when there is none (or it was dismissed). */
    fun last(): String? = try { if (file.isFile) file.readText().takeIf { it.isNotBlank() } else null } catch (_: Exception) { null }

    fun dismiss() { runCatching { file.delete() } }

    /** Installs this as the default uncaught-exception handler; the previous handler (the system's) still runs afterwards. */
    fun install() {
        reserve = ByteArray(RESERVE_BYTES)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e -> write(th.name, e); prev?.uncaughtException(th, e) }
    }

    companion object {
        const val MAX_CHARS = 20_000
        const val MAX_CHARS_OOM = 60_000
        const val RECENT_LINES = 150
        const val RESERVE_BYTES = 1 shl 20
        /** The per-run test-sound path (`/s/<token>`), shared with [ExportRedactor]. */
        internal val SERVER_PATH = Regex("/s/[0-9A-Za-z]+")
        private val tokenLike = Regex("[A-Za-z0-9_\\-]{32,}")
        private val bearer = Regex("(?i)(bearer|token|authorization)[=: ]+\\S+")
        fun redact(s: String): String = redactTokens(s.replace(SERVER_PATH, "/s/<redacted>"))
        /** The bearer and token-like rules of [redact] without the test-sound path (for text whose paths were already replaced). */
        internal fun redactTokens(s: String): String = s.replace(bearer) { it.groupValues[1] + " <redacted>" }.replace(tokenLike, "<redacted>")
    }
}