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
        Thread {
            runCatching {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(Date())
                val text = buildString {
                    append("Java heap passed 80\u00A0% at ").append(ts).append(" (").append(BuildConfigCompat.version(ctx)).append(")\n")
                    append(summary)
                    log?.last(CrashStore.RECENT_LINES)?.let { l -> append("\nLast ${l.size} lines of the session log:\n"); l.forEach { append(it).append('\n') } }
                }
                highFile(ctx).writeText(CrashStore.redact(text).take(CrashStore.MAX_CHARS_OOM))
            }
        }.start()
    }

    /** The saved high-heap report, or null. */
    fun highReport(ctx: Context): String? = runCatching { highFile(ctx).takeIf { it.isFile }?.readText() }.getOrNull()

    /** Removes the heap dump and the high-heap report (when the crash report is dismissed). */
    fun clear(ctx: Context) { runCatching { dumpFile(ctx).delete() }; runCatching { highFile(ctx).delete() } }

    /** What a dump must not carry: the Music Assistant token and address. Built at save time; null-safe, tolerates a garbage URL. */
    internal fun secretsToScrub(): List<String> {
        val out = ArrayList<String>()
        runCatching { AppState.secure.token() }.getOrNull()?.let { out += it }
        val url = runCatching { AppState.maUrl }.getOrNull()?.trim().orEmpty()
        if (url.isNotEmpty()) {
            out += url
            runCatching {
                val u = java.net.URI(if (url.contains("://")) url else "ws://$url")
                u.host?.let { h -> out += h; if (u.port > 0) out += "$h:${u.port}" }
            }
        }
        return out
    }

    /**
     * Copies the heap dump, gzip-compressed, to Download/RoomEQ/ (Android 10+: MediaStore, no permission; older: the app's own Download
     * folder), then deletes it from the app's storage. Unless [includeSensitive], the copy is scrubbed on the way ([HeapScrubber]): the
     * Music Assistant token and address and network addresses are overwritten. Blocking: call off the UI thread. Returns where it went.
     */
    fun saveDump(ctx: Context, includeSensitive: Boolean = false): String {
        val src = dumpFile(ctx)
        require(src.isFile) { "no heap dump" }
        val name = "room-eq-heap-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(src.lastModified())) +
            (if (includeSensitive) "-FULL" else "-scrubbed") + ".hprof.gz"
        val secrets = if (includeSensitive) emptyList() else secretsToScrub()
        fun copy(dest: java.io.OutputStream) {
            GZIPOutputStream(dest, 64 * 1024).use { z ->
                src.inputStream().buffered(64 * 1024).use { i -> if (includeSensitive) i.copyTo(z, 64 * 1024) else HeapScrubber(secrets).scrub(i, z) }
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
        return where
    }
}
