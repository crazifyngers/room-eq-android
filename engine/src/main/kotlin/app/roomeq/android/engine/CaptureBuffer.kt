package app.roomeq.android.engine

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Thread-safe growing mono buffer fed by the capture thread; counts clipped samples.
 * v0.3.1: also notes when each block arrived ([timeNanos], read on the capture thread as the block is appended), so [health] can
 * tell whether samples went missing between the microphone and the app (see [CaptureHealth]).
 */
class CaptureBuffer(initialCapacity: Int = 1 shl 20, private val timeNanos: () -> Long = System::nanoTime) {
    private var data = FloatArray(initialCapacity)
    @Volatile var size = 0; private set
    @Volatile var clipped = 0; private set
    @Volatile var peak = 0.0; private set
    private val lock = Any()
    private var blockEnd = IntArray(1024)
    private var blockAt = LongArray(1024)
    private var blocks = 0

    fun append(block: FloatArray, n: Int) = synchronized(lock) {
        val at = timeNanos()
        if (size + n > data.size) data = data.copyOf(maxOf(data.size * 2, size + n))
        System.arraycopy(block, 0, data, size, n)
        for (i in 0 until n) { val a = kotlin.math.abs(block[i]); if (a >= CLIP) clipped++; if (a > peak) peak = a.toDouble() }
        size += n
        if (n > 0) {
            if (blocks == blockEnd.size) { blockEnd = blockEnd.copyOf(blocks * 2); blockAt = blockAt.copyOf(blocks * 2) }
            blockEnd[blocks] = size; blockAt[blocks] = at; blocks++
        }
    }

    fun copy(from: Int = 0, to: Int = size): DoubleArray = synchronized(lock) {
        val t = to.coerceAtMost(size); val f = from.coerceIn(0, t)
        DoubleArray(t - f) { data[f + it].toDouble() }
    }

    /** The samples [from, to) as recorded (floats: half the memory of [copy]; toDouble() of each gives [copy]'s values exactly). */
    fun copyFloats(from: Int = 0, to: Int = size): FloatArray = synchronized(lock) {
        val t = to.coerceAtMost(size); val f = from.coerceIn(0, t)
        data.copyOfRange(f, t)
    }

    /** RMS in dBFS of [from, to). */
    fun rmsDb(from: Int, to: Int): Double = synchronized(lock) {
        val t = to.coerceAtMost(size); val f = from.coerceIn(0, t)
        if (t <= f) return -200.0
        var s = 0.0
        for (i in f until t) s += data[i].toDouble() * data[i]
        val r = sqrt(s / (t - f))
        if (r > 0) 20 * log10(r) else -200.0
    }

    /** v0.3.1: whether samples went missing while this buffer was filled, from the blocks' arrival times (see [CaptureHealth.of]). */
    fun health(sampleRate: Int): CaptureHealth = synchronized(lock) { CaptureHealth.of(blockEnd.copyOf(blocks), blockAt.copyOf(blocks), sampleRate) }

    companion object { const val CLIP = 0.999f }
}

/**
 * v0.3.1 (user request: the analysis at normal priority must never cost a sweep its samples): what the arrival times of a capture's blocks say.
 *
 * Every block arrives after its last sample was recorded, so (arrival time - the time its last sample should have had, counting
 * samples from the first) has a lower edge that stays level while no sample is lost; a block that arrived late (the app was busy)
 * only sits above that edge for a while and the blocks after it catch up. When samples are lost, every later block is that much
 * "later" for good, so the lower edge steps up by the lost time. The edge is the smallest per-[WINDOW_SEC]-window minimum from each
 * window to the end (late blocks that catch up do not lift it); a step of more than [STEP_MIN_MS] plus [DRIFT_PPM] of the time since
 * the last step (the mic's clock against the phone's) counts as a gap. [samplesExpected] = the samples got plus the lost time at the rate (what the phone's clock says the capture
 * spanned); [samplesGot] = what arrived. [maxStallMs] = the longest wait between two blocks (late data; on its own it loses nothing).
 * A loss shorter than [STEP_MIN_MS] is not seen here; inside the sweep the timing references' clock offset catches far smaller ones.
 */
class CaptureHealth(
    val samplesGot: Long,
    val samplesExpected: Long,
    /** (sample index where the gap was seen, about how many samples were lost) per gap. */
    val gaps: List<Pair<Long, Long>>,
    val maxStallMs: Double,
    /** Read errors the microphone reported during the capture (each one counts as a gap too). */
    val readErrors: Int = 0,
) {
    val gapCount: Int get() = gaps.size + readErrors
    val ok: Boolean get() = gapCount == 0

    fun withReadErrors(n: Int) = CaptureHealth(samplesGot, samplesExpected, gaps, maxStallMs, n)

    /** "no samples lost (480000 got, 480000 expected)" or "2 capture gaps: about 4096 samples lost at 3.2 s; 1 read error from the microphone (...)". */
    fun text(sampleRate: Int): String {
        if (ok) return "no samples lost ($samplesGot got, $samplesExpected expected)"
        val parts = gaps.map { (at, n) -> "about $n samples lost at ${"%.1f".format(java.util.Locale.US, at.toDouble() / sampleRate)}\u00A0s" } +
            (if (readErrors > 0) listOf("$readErrors read error${if (readErrors == 1) "" else "s"} from the microphone") else emptyList())
        return "$gapCount capture gap${if (gapCount == 1) "" else "s"}: ${parts.joinToString("; ")} ($samplesGot samples got, $samplesExpected expected)"
    }

    /** The numbers of this check as a typed set, for the plain-words error. */
    fun facts(sampleRate: Int): CaptureGapFacts = CaptureGapFacts(
        lostSamples = gaps.sumOf { it.second }, gapCount = gaps.size,
        firstGapAtSec = gaps.singleOrNull()?.let { it.first.toDouble() / sampleRate }, readErrors = readErrors,
        samplesGot = samplesGot, samplesExpected = samplesExpected,
    )

    /** The exception for a failed check: [text] for the log, [facts] for the screen. */
    fun toException(sampleRate: Int): CaptureGapException = CaptureGapException(text(sampleRate), facts(sampleRate))

    companion object {
        const val WINDOW_SEC = 1.0
        const val STEP_MIN_MS = 5.0
        const val DRIFT_PPM = 500.0

        /** [blockEnd]: cumulative sample count after each block; [blockAt]: its arrival time (ns, monotonic). */
        fun of(blockEnd: IntArray, blockAt: LongArray, fs: Int): CaptureHealth {
            val nb = blockEnd.size
            if (nb == 0 || fs <= 0) return CaptureHealth(0, 0, emptyList(), 0.0)
            val got = blockEnd[nb - 1].toLong()
            var stall = 0.0
            for (b in 1 until nb) stall = maxOf(stall, (blockAt[b] - blockAt[b - 1]) / 1e6)
            // offset (ns) of each block: arrival minus the nominal time of its last sample (from the first sample)
            val off = DoubleArray(nb) { blockAt[it] - blockEnd[it] * 1e9 / fs }
            // windows of WINDOW_SEC by sample count; a last window shorter than half of one joins the one before it
            val win = (WINDOW_SEC * fs).toLong()
            val starts = ArrayList<Int>()
            var b = 0
            while (b < nb) {
                starts += b
                val limit = (blockEnd[b].toLong() / win + 1) * win
                while (b < nb && blockEnd[b] <= limit) b++
            }
            if (starts.size >= 2) {
                val lastFrom = blockEnd[starts.last() - 1].toLong()
                if (got - lastFrom < win / 2) starts.removeAt(starts.size - 1)
            }
            val mins = DoubleArray(starts.size); val fromSample = LongArray(starts.size); val tOf = DoubleArray(starts.size)
            for (w in starts.indices) {
                val e = if (w + 1 < starts.size) starts[w + 1] else nb
                var m = Double.POSITIVE_INFINITY
                for (k in starts[w] until e) if (off[k] < m) m = off[k]
                mins[w] = m; fromSample[w] = if (starts[w] == 0) 0L else blockEnd[starts[w] - 1].toLong(); tOf[w] = blockAt[starts[w]].toDouble()
            }
            // the edge from here on: the smallest window minimum at or after each window. A loss lifts every later block, so this steps
            // up where it happened; late blocks that catch up do not lift it (a window made only of held-back blocks is not a step)
            val after = DoubleArray(starts.size)
            for (w in starts.indices.reversed()) after[w] = if (w + 1 < starts.size) minOf(mins[w], after[w + 1]) else mins[w]
            val gaps = ArrayList<Pair<Long, Long>>()
            var base = after[0]; var baseT = tOf[0]
            for (w in 1 until starts.size) {
                val rise = after[w] - base
                val allow = STEP_MIN_MS * 1e6 + DRIFT_PPM * 1e-6 * (tOf[w] - baseT)
                if (rise > allow) {
                    gaps += fromSample[w] to Math.round(rise * fs / 1e9)
                    base = after[w]; baseT = tOf[w]
                }
            }
            val lost = gaps.sumOf { it.second }
            return CaptureHealth(got, got + lost, gaps, stall)
        }
    }
}
