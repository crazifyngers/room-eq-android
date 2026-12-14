package app.roomeq.android.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * v0.3.5.2: what is in the Java heap, in a few lines, for the crash report, the high-heap report and the session log. The app
 * registers a probe per big holder (Music Assistant traffic, test-sound files, FFT caches, the session's data, the logs); each probe
 * returns one short line and must not allocate much, because it also runs when the heap is full.
 */
object HeapReport {
    private val probes = ConcurrentHashMap<String, () -> String>()

    fun register(name: String, probe: () -> String) { probes[name] = probe }
    fun unregister(name: String) { probes.remove(name) }

    /** Bytes in use (live objects and garbage not yet collected) and the limit. */
    fun usedBytes(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    fun maxBytes(): Long = Runtime.getRuntime().maxMemory()
    fun usedFraction(): Double = usedBytes().toDouble() / maxBytes()

    /** "Java heap 112 of 256 MB in use (44 %)". */
    fun heapLine(): String {
        val used = usedBytes(); val max = maxBytes()
        return "Java heap ${used / 1_048_576} of ${max / 1_048_576}\u00A0MB in use (${used * 100 / max}\u00A0%)"
    }

    /** The heap line, then one line per probe (sorted by name); a probe that fails says so instead. */
    fun summary(): String {
        val sb = StringBuilder(2_048)
        sb.append(heapLine()).append('\n')
        sb.append("Threads: ").append(Thread.activeCount()).append(", analysis threads: ").append(analysisThreads()).append('\n')
        for (name in probes.keys.sorted()) {
            val p = probes[name] ?: continue
            // Throwable: this runs inside the crash handler after an OutOfMemoryError, where a probe can run out of memory again
            val v = try { p() } catch (t: Throwable) { "(could not read: ${t.javaClass.simpleName})" }
            sb.append(name).append(": ").append(v).append('\n')
        }
        return sb.toString()
    }

    /** Threads analysing a sweep right now (named by [MeasurementEngine.WORKER_PREFIX]). */
    fun analysisThreads(): Int {
        var g = Thread.currentThread().threadGroup ?: return 0
        while (g.parent != null) g = g.parent
        val a = arrayOfNulls<Thread>(g.activeCount() + 16)
        val n = g.enumerate(a, true)
        var k = 0
        for (i in 0 until n) if (a[i]?.name?.startsWith(MeasurementEngine.WORKER_PREFIX) == true) k++
        return k
    }

    /**
     * Fires [onHigh] once when the heap in use passes [highFraction] of the limit, and again only after it fell below [rearmFraction]
     * (checked by [check], which the session screen calls every 10 s).
     */
    class Watch(private val highFraction: Double = 0.8, private val rearmFraction: Double = 0.7, private val onHigh: (Double) -> Unit) {
        private var armed = true
        @Synchronized fun check(fraction: Double = usedFraction()) {
            if (armed && fraction >= highFraction) { armed = false; onHigh(fraction) }
            else if (!armed && fraction < rearmFraction) armed = true
        }
    }
}
