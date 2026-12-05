package app.roomeq.android.engine

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Keeps the stack trace of the last uncaught exception in app-private storage so the next launch can show it ("The app crashed
 * last time"). No secrets: random server paths and long token-like strings are blanked before anything is written.
 */
class CrashStore(private val file: File, private val header: () -> String = { "" }, private val nowMs: () -> Long = System::currentTimeMillis) {
    /** Writes the crash (never throws). */
    fun write(thread: String, t: Throwable) {
        try {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(nowMs()))
            val text = buildString {
                append("Crash at ").append(ts).append('\n')
                header().takeIf { it.isNotBlank() }?.let { append(it.trimEnd()).append('\n') }
                append("Thread: ").append(thread).append("\n\n")
                append(t.stackTraceToString())
            }
            file.parentFile?.mkdirs()
            file.writeText(redact(text).take(MAX_CHARS))
        } catch (_: Throwable) { }
    }

    /** The last crash, or null when there is none (or it was dismissed). */
    fun last(): String? = try { if (file.isFile) file.readText().takeIf { it.isNotBlank() } else null } catch (_: Exception) { null }

    fun dismiss() { runCatching { file.delete() } }

    /** Installs this as the default uncaught-exception handler; the previous handler (the system's) still runs afterwards. */
    fun install() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e -> write(th.name, e); prev?.uncaughtException(th, e) }
    }

    companion object {
        const val MAX_CHARS = 20_000
        private val serverPath = Regex("/s/[0-9A-Za-z]+")
        private val tokenLike = Regex("[A-Za-z0-9_\\-]{32,}")
        private val bearer = Regex("(?i)(bearer|token|authorization)[=: ]+\\S+")
        fun redact(s: String): String = s.replace(serverPath, "/s/<redacted>").replace(bearer) { it.groupValues[1] + " <redacted>" }.replace(tokenLike, "<redacted>")
    }
}
