package app.roomeq.android.engine

import java.io.File

/**
 * v0.3.1: how the current thread is scheduled, for the session log's "perf:" lines (so a phone run can be compared with the host).
 * The Java priority, and on Linux and Android the kernel's nice value of this thread (field 19 of /proc/thread-self/stat; Android puts
 * nice 10 and above in the background group, on the small cores of a big.LITTLE phone).
 */
object ThreadInfo {
    /** "roomeq-analysis-3 (java priority 5, nice 0)"; the nice part is left out where /proc cannot be read. */
    fun current(): String {
        val t = Thread.currentThread()
        return "${t.name} (java priority ${t.priority}" + (nice()?.let { ", nice $it" } ?: "") + ")"
    }

    /** This thread's nice value, or null when it cannot be read. */
    fun nice(): Int? = try {
        val s = File("/proc/thread-self/stat").readText()
        // the command name (field 2) is in parentheses and may contain spaces: count fields after the last ')'
        val rest = s.substring(s.lastIndexOf(')') + 2).split(' ')
        rest.getOrNull(16)?.toIntOrNull()   // field 19 overall = index 16 after pid, comm (fields 3.. start at index 0)
    } catch (_: Exception) { null }

    /** "8 cores" (what the JVM or ART reports). */
    fun cores(): String = "${Runtime.getRuntime().availableProcessors()} cores"
}
