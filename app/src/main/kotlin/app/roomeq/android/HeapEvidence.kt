package app.roomeq.android

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.provider.MediaStore
import app.roomeq.android.core.analysis.Fft
import app.roomeq.android.engine.CrashStore
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.HeapReport
import app.roomeq.android.engine.HeapScrubber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * v0.3.5.2: evidence when the Java heap runs full on the phone.
 *  - Probes for [HeapReport]: Music Assistant traffic, test-sound files, FFT caches, logs (the session screen adds its own).
 *  - On an OutOfMemoryError the crash report gets the heap summary and the session log's last lines ([CrashStore]), and a heap dump
 *    (hprof) is written to the app's files folder; only the last one is kept. The start screen offers it ("Save heap dump").
 *  - Above 80 % of the heap limit the summary goes into the session log and into [highFile] (shown in Copy diagnostics).
 */
object HeapEvidence {
    fun dumpFile(ctx: Context) = File(ctx.applicationContext.filesDir, "oom-heap.hprof")
    fun highFile(ctx: Context) = File(ctx.applicationContext.filesDir, "heap-high.txt")

    /** Runs inside the crash handler after an OutOfMemoryError: drops any older dump, writes a new one. Returns a line for the report. */
    fun dumpNow(ctx: Context): String {
        val dir = ctx.applicationContext.filesDir
        dir.listFiles()?.filter { it.name.endsWith(".hprof") }?.forEach { it.delete() }
        val f = dumpFile(ctx)
        Debug.dumpHprofData(f.path)
        return "Heap dump written (${f.length() / 1_048_576}\u00A0MB). On the start screen, \"Save heap dump\" puts it in Downloads."
    }

    fun registerProbes() {
        HeapReport.register("Music Assistant socket") {
            (AppState.connection.stats()?.toString() ?: "not connected") + "; ${AppState.connection.eventListenerCount} listeners on the connection"
        }
        HeapReport.register("Test sounds") { AppState.stimulusHost.memoryText() }
        HeapReport.register("Test-sound signals for the analysis") { AppState.stimuliMemoryText() }
        HeapReport.register("FFT caches") { "${Fft.cachedBytes() / 1_048_576}\u00A0MB" }
        HeapReport.register("Logs") { "session log ${AppState.sessionLog?.size ?: 0} lines, connection log ${AppState.connLog.size} lines" }
    }

    /** The heap passed 80 %: the summary into the session log and into [highFile] (with the log's last lines). */
    fun recordHigh(ctx: Context, fraction: Double, log: EventLog?) {
        val summary = HeapReport.summary()
        log?.add("Java heap above 80\u00A0% (${(fraction * 100).toInt()}\u00A0%): " + summary.trim().replace("\n", "; "))
        AppState.background.execute {
            runCatching {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(Date())
                val text = buildString {
                    append("Java heap passed 80\u00A0% at ").append(ts).append(" (").append(BuildConfigCompat.version(ctx)).append(")\n")
                    append(summary)
                    log?.last(CrashStore.RECENT_LINES)?.let { l -> append("\nLast ${l.size} lines of the session log:\n"); l.forEach { append(it).append('\n') } }
                }
                highFile(ctx).writeText(CrashStore.redact(text).take(CrashStore.MAX_CHARS_OOM))
            }
        }
    }

    /** The saved high-heap report, or null. */
    fun highReport(ctx: Context): String? = runCatching { highFile(ctx).takeIf { it.isFile }?.readText() }.getOrNull()

    /** Removes the heap dump and the high-heap report (when the crash report is dismissed). */
    fun clear(ctx: Context) {
        runCatching { dumpFile(ctx).delete() }; runCatching { highFile(ctx).delete() }
        runCatching { File(dumpFile(ctx).path + ".tmp").delete() } // a half-cleaned copy left by a process that died during [scrubInPlace]
    }

    /** The saved Music Assistant token could not be read back, so a dump cannot be cleaned of it. Save the full dump or delete it. */
    class CannotCleanDump(message: String) : IllegalStateException(message)

    /**
     * What a dump must not carry: the Music Assistant token and address. Built at save time; tolerates a garbage URL. Fails closed: when a token is
     * stored but cannot be decrypted, the dump cannot be cleaned of it, so this throws [CannotCleanDump] instead of returning a list without it.
     */
    internal fun secretsToScrub(
        hasToken: () -> Boolean = { AppState.secure.hasToken() },
        token: () -> String? = { AppState.secure.token() },
        maUrl: () -> String? = { AppState.maUrl },
    ): List<String> {
        val out = ArrayList<String>()
        val tk = runCatching { token() }.getOrNull()
        if (!tk.isNullOrEmpty()) out += tk
        else if (runCatching { hasToken() }.getOrDefault(true)) {
            throw CannotCleanDump("The saved Music Assistant token could not be read, so the heap dump cannot be cleaned of it. Save the full dump only to debug your own setup, or dismiss the crash report to delete the dump.")
        }
        val url = runCatching { maUrl() }.getOrNull()?.trim().orEmpty()
        if (url.isNotEmpty()) {
            out += url
            runCatching {
                val u = java.net.URI(if (url.contains("://")) url else "ws://$url")
                u.host?.let { h -> out += h; if (u.port > 0) out += "$h:${u.port}" }
            }
        }
        return out
    }

    /** Only one of [saveDump] and [credentialsChanged] works on the pending dump at a time. */
    private val dumpLock = Any()

    /**
     * Save and connect is about to replace the token or address: the pending dump holds the OLD ones, which [saveDump] can no longer name.
     * [oldSecrets] (from [secretsToScrub], read before the change) are scrubbed out of it in place on a background thread; when that is not
     * possible or fails, the dump is deleted. Either way the old token and address do not stay in a file later called "-scrubbed".
     */
    fun credentialsChanged(ctx: Context, oldSecrets: List<String>?): Thread? {
        val f = dumpFile(ctx)
        if (!f.isFile) return null
        if (oldSecrets == null) { synchronized(dumpLock) { runCatching { f.delete() } }; return null }
        return Thread {
            synchronized(dumpLock) {
                if (!f.isFile) return@Thread
                val ok = runCatching { scrubInPlace(f, oldSecrets) }.isSuccess
                if (!ok) runCatching { f.delete() }
            }
        }.also { it.start() }
    }

    /**
     * The one place Save and connect stores a new address or token. The pending dump holds the OLD secrets, so they are read BEFORE anything
     * is written ([readSecrets] would name the new ones afterwards); when something changed and a dump is pending, [credentialsChanged] cleans
     * or deletes it. An empty [newToken] keeps the stored one. Returns the cleaning thread (null when there was nothing to clean).
     */
    internal fun replaceCredentials(
        ctx: Context, newUrl: String, newToken: String,
        currentUrl: () -> String = { AppState.maUrl },
        readSecrets: () -> List<String> = { secretsToScrub() },
        storeUrl: (String) -> Unit = { AppState.maUrl = it },
        storeToken: (String) -> Unit = { AppState.secure.putToken(it) },
    ): Thread? {
        val changed = newToken.isNotEmpty() || newUrl != currentUrl().trim()
        val old = if (changed && dumpFile(ctx).isFile) runCatching { readSecrets() }.getOrNull() else null
        storeUrl(newUrl)
        if (newToken.isNotEmpty()) storeToken(newToken)
        return if (changed) credentialsChanged(ctx, old) else null
    }

    /** Overwrites [secrets] in [f] through a temporary file next to it. */
    internal fun scrubInPlace(f: File, secrets: List<String>) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        try {
            f.inputStream().buffered(64 * 1024).use { i -> tmp.outputStream().buffered(64 * 1024).use { o -> HeapScrubber(secrets).scrub(i, o) } }
            if (tmp.length() != f.length()) throw java.io.IOException("the cleaned dump has another size")
            if (!tmp.renameTo(f)) throw java.io.IOException("could not replace the dump")
        } finally { runCatching { tmp.delete() } }
    }

    /**
     * Copies the heap dump, gzip-compressed, to Download/RoomEQ/ (Android 10+: MediaStore, no permission; older: the app's own Download
     * folder), then deletes it from the app's storage. Unless [includeSensitive], the copy is scrubbed on the way ([HeapScrubber]): the
     * Music Assistant token and address and network addresses are overwritten. Blocking: call off the UI thread. Returns where it went.
     */
    fun saveDump(ctx: Context, includeSensitive: Boolean = false): String = saveDump(ctx, includeSensitive) { secretsToScrub() }

    /** [saveDump] with the secrets to remove given by [secrets] (read before anything is created: when it throws, no file is written and the dump stays). */
    internal fun saveDump(ctx: Context, includeSensitive: Boolean, secrets: () -> List<String>): String = synchronized(dumpLock) {
        val src = dumpFile(ctx)
        require(src.isFile) { "no heap dump" }
        val name = "room-eq-heap-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(src.lastModified())) +
            (if (includeSensitive) "-FULL" else "-scrubbed") + ".hprof.gz"
        val toScrub = if (includeSensitive) emptyList() else secrets()
        fun copy(dest: java.io.OutputStream) {
            GZIPOutputStream(dest, 64 * 1024).use { z ->
                src.inputStream().buffered(64 * 1024).use { i -> if (includeSensitive) i.copyTo(z, 64 * 1024) else HeapScrubber(toScrub).scrub(i, z) }
            }
        }
        val where: String
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val r = ctx.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/gzip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, app.roomeq.android.engine.ExportNaming.RELATIVE_DIR)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw java.io.IOException("Downloads would not take the file")
            try {
                copy(r.openOutputStream(uri) ?: throw java.io.IOException("could not open the new file in Downloads"))
                r.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) { runCatching { r.delete(uri, null, null) }; throw e }
            where = app.roomeq.android.engine.ExportNaming.RELATIVE_DIR.trimEnd('/') + "/" + name
        } else {
            val base = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "Download")
            val f = ExportSaver.uniqueFile(File(base, "RoomEQ").apply { mkdirs() }, name)
            try { copy(f.outputStream()) } catch (e: Exception) { runCatching { f.delete() }; throw e }
            where = "Android/data/${ctx.packageName}/files/Download/RoomEQ/${f.name}"
        }
        src.delete()
        where
    }
}
