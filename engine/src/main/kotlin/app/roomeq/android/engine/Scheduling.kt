package app.roomeq.android.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Who may use the CPU while a test sound is being delivered to the speaker.
 *
 * The phone serves the sweep over HTTPS and the speaker plays it as it arrives, so the serving threads have a deadline (real time).
 * The mic capture thread has one too. The analysis of the previous sweep, and any other heavy work, has none, so while a test sound
 * is being sent ([sweepBegin] .. [sweepEnd], called by the server around each answer) every registered heavy thread runs at
 * background priority (Java priority 4, which ART maps to nice 10 and the background group), and goes back to normal priority when
 * nothing is being sent. v0.3.5 held the window for the whole capture (pre-roll, start, sound, tail, stop), which left the analysis
 * at background priority most of the time on the phone; recordings then queued up behind it until the heap ran out. The serving threads raise
 * themselves above normal ([raiseServing]); the app adds the platform's audio priority through [audioHook].
 *
 * Only scheduling changes; no result depends on it.
 */
object Scheduling {
    /** Java priority of heavy work while a sweep plays (ART: nice 10, background group; v0.3.0.1 ran the analysis here all the time). */
    const val BACKGROUND_PRIORITY = Thread.NORM_PRIORITY - 1
    const val NORMAL_PRIORITY = Thread.NORM_PRIORITY
    /** Java priority of a serving thread (ART: nice -8); [audioHook] may raise it further. */
    const val SERVING_PRIORITY = Thread.MAX_PRIORITY

    /** Set by the app: gives the calling thread the platform's audio priority (Android: THREAD_PRIORITY_AUDIO) and returns a note, or null. */
    @Volatile var audioHook: () -> String? = { null }

    private val lock = Any()
    private val active = AtomicInteger()
    private val heavy = ConcurrentHashMap.newKeySet<Thread>()

    /** True while a test sound is being sent. */
    val sweepActive: Boolean get() = active.get() > 0

    /** Called when a test sound starts being sent: heavy threads go to background priority. Pair with [sweepEnd] (in a finally). Nests. */
    fun sweepBegin() = synchronized(lock) { if (active.incrementAndGet() == 1) heavy.forEach { apply(it, BACKGROUND_PRIORITY) } }

    fun sweepEnd() = synchronized(lock) { if (active.decrementAndGet() <= 0) { active.set(0); heavy.forEach { apply(it, NORMAL_PRIORITY) } } }

    /** Registers a thread of CPU-heavy work (analysis worker); it takes the priority the current state asks for. */
    fun registerHeavy(t: Thread) = synchronized(lock) { heavy += t; apply(t, if (sweepActive) BACKGROUND_PRIORITY else NORMAL_PRIORITY) }

    fun unregisterHeavy(t: Thread) = synchronized(lock) { heavy -= t }

    /** The priority a registered heavy thread should have right now. */
    fun heavyPriority(): Int = if (sweepActive) BACKGROUND_PRIORITY else NORMAL_PRIORITY

    private fun apply(t: Thread, p: Int) { try { if (t.isAlive || t.state == Thread.State.NEW) t.priority = p } catch (_: Exception) { } }

    /** Called inside a serving thread: above normal, plus the platform's audio priority. Returns the thread's scheduling in plain words. */
    fun raiseServing(): String {
        try { Thread.currentThread().priority = SERVING_PRIORITY } catch (_: Exception) { }
        val note = try { audioHook() } catch (_: Exception) { null }
        return ThreadInfo.current() + (note?.let { ", $it" } ?: "")
    }
}
