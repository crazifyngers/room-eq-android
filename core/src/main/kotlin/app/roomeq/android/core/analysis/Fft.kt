package app.roomeq.android.core.analysis

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * In-place iterative radix-2 complex FFT (length must be a power of two). Neither direction is scaled:
 * [forward] computes X[k] = sum x[n] e^{-j2 pi kn/N}, [inverse] computes x[n] = sum X[k] e^{+j2 pi kn/N}
 * (divide by N yourself for a true inverse). Instances are cached per size and are thread-safe.
 */
class Fft private constructor(val size: Int) {
    private val cosTable = DoubleArray(size / 2) { cos(2.0 * PI * it / size) }
    private val sinTable = DoubleArray(size / 2) { sin(2.0 * PI * it / size) }
    /** The bit reversal is computed as it is used (it was a table of 4 bytes per point: 4 MB at 2^20); the same permutation. */
    private val bits = Integer.numberOfTrailingZeros(size)

    init { require(size >= 1 && size and (size - 1) == 0) { "FFT size must be a power of two, got $size" } }

    fun forward(re: DoubleArray, im: DoubleArray) = transform(re, im, -1.0)
    fun inverse(re: DoubleArray, im: DoubleArray) = transform(re, im, 1.0)

    /** Transforms the first [size] values of [re] and [im] (longer arrays are allowed: the work arrays are shared between sizes). */
    private fun transform(re: DoubleArray, im: DoubleArray, sign: Double) {
        require(re.size >= size && im.size >= size) { "arrays must have at least length $size" }
        for (i in 0 until size) {
            val j = if (bits == 0) 0 else Integer.reverse(i) ushr (32 - bits)
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        // v0.3.1: the radix-2 stages two at a time (one pass over the data for stages len and 2*len): half the memory traffic.
        // Every butterfly is the same arithmetic as the one-stage-per-pass loop of v0.3.0 (same twiddle index, same operations in the
        // same order), so the output is bit for bit the same (FftTest checks 2^1..2^20 against that loop).
        var len = 2
        if (Integer.numberOfTrailingZeros(size) % 2 == 1) {   // an odd stage count: the first stage (len 2) on its own
            val wr = cosTable[0]
            val wi = sign * sinTable[0]
            var a = 0
            while (a < size) {
                val b = a + 1
                val xr = re[b] * wr - im[b] * wi
                val xi = re[b] * wi + im[b] * wr
                re[b] = re[a] - xr; im[b] = im[a] - xi
                re[a] += xr; im[a] += xi
                a += 2
            }
            len = 4
        }
        while (len * 2 <= size) {
            val h = len / 2               // half of stage len = a quarter of stage 2*len
            val step1 = size / len
            val step2 = size / (2 * len)
            var start = 0
            while (start < size) {
                for (k in 0 until h) {
                    val t1 = k * step1
                    val w1r = cosTable[t1]; val w1i = sign * sinTable[t1]
                    val t2a = k * step2
                    val w2ar = cosTable[t2a]; val w2ai = sign * sinTable[t2a]
                    val t2b = (k + h) * step2
                    val w2br = cosTable[t2b]; val w2bi = sign * sinTable[t2b]
                    val a = start + k; val b = a + h; val c = b + h; val d = c + h
                    // stage len: (a, b) and (c, d), both with twiddle w1
                    var xr = re[b] * w1r - im[b] * w1i
                    var xi = re[b] * w1i + im[b] * w1r
                    val br = re[a] - xr; val bi = im[a] - xi
                    val ar = re[a] + xr; val ai = im[a] + xi
                    xr = re[d] * w1r - im[d] * w1i
                    xi = re[d] * w1i + im[d] * w1r
                    val dr = re[c] - xr; val di = im[c] - xi
                    val cr = re[c] + xr; val ci = im[c] + xi
                    // stage 2*len: (a, c) with w2a and (b, d) with w2b
                    xr = cr * w2ar - ci * w2ai
                    xi = cr * w2ai + ci * w2ar
                    re[c] = ar - xr; im[c] = ai - xi
                    re[a] = ar + xr; im[a] = ai + xi
                    xr = dr * w2br - di * w2bi
                    xi = dr * w2bi + di * w2br
                    re[d] = br - xr; im[d] = bi - xi
                    re[b] = br + xr; im[b] = bi + xi
                }
                start += 2 * len
            }
            len *= 4
        }
    }

    companion object {
        private val cache = java.util.concurrent.ConcurrentHashMap<Int, Fft>()
        fun of(size: Int): Fft = cache.getOrPut(size) { Fft(size) }
        fun nextPow2(n: Int): Int { var p = 1; while (p < n) p = p shl 1; return p }

        /** Linear convolution of two real signals through the FFT. Result length a.size + b.size - 1. */
        fun convolve(a: DoubleArray, b: DoubleArray): DoubleArray {
            val n = a.size + b.size - 1
            val m = nextPow2(n)
            val fft = of(m)
            val ar = a.copyOf(m); val ai = DoubleArray(m)
            val br = b.copyOf(m); val bi = DoubleArray(m)
            fft.forward(ar, ai); fft.forward(br, bi)
            for (i in 0 until m) {
                val r = ar[i] * br[i] - ai[i] * bi[i]
                val q = ar[i] * bi[i] + ai[i] * br[i]
                ar[i] = r; ai[i] = q
            }
            fft.inverse(ar, ai)
            return DoubleArray(n) { ar[it] / m }
        }

        /**
         * [a] convolved with two real signals at the cost of one convolution: b1 + i*b2 is transformed once, and since [a] is real
         * the real part of the result is a*b1 and the imaginary part a*b2 (equal to two [convolve] calls up to rounding).
         * v0.2.7: the transform of b1 + i*b2 is the same for every sweep of a session (the inverse filters never change), so it is kept
         * ([spectrumOf]), and the two work arrays of the product are reused per thread: the result is bit for bit the one of v0.2.6.
         */
        fun convolveTwo(a: DoubleArray, b1: DoubleArray, b2: DoubleArray): Pair<DoubleArray, DoubleArray> {
            require(b1.size == b2.size)
            val n = a.size + b1.size - 1
            val m = nextPow2(n)
            val fft = of(m)
            val (br, bi) = spectrumOf(b1, b2, m)
            val (ar, ai) = scratch(m)
            System.arraycopy(a, 0, ar, 0, a.size); java.util.Arrays.fill(ar, a.size, m, 0.0)
            java.util.Arrays.fill(ai, 0.0)
            fft.forward(ar, ai)
            for (i in 0 until m) {
                val r = ar[i] * br[i] - ai[i] * bi[i]
                val q = ar[i] * bi[i] + ai[i] * br[i]
                ar[i] = r; ai[i] = q
            }
            fft.inverse(ar, ai)
            return DoubleArray(n) { ar[it] / m } to DoubleArray(n) { ai[it] / m }
        }

        /** What [convolveTwoWrapped] returns: arrays of the linear length; only indices in [validFrom, validTo) hold the convolution. */
        class Wrapped(val c: DoubleArray, val h: DoubleArray, val validFrom: Int, val validTo: Int)

        /**
         * v0.3.1: [convolveTwo] with an FFT of nextPow2(max(a.size, b.size)) instead of nextPow2(a.size + b.size - 1) (2^19 instead of
         * 2^20 for a 48 kHz sweep): the circular result equals the linear one except that the linear indices m..n-1 fold back onto
         * 0..n-m-1. The returned arrays have the linear length n; the folded head [0, n-m) and the tail [m, n) are set to 0.0 and
         * marked invalid ([Wrapped.validFrom], [Wrapped.validTo]); in between the values are the linear convolution up to rounding
         * (another FFT size rounds differently: AnalysisGoldenTest measures it). When the smaller FFT would not be smaller, this is
         * [convolveTwo] with the whole range valid.
         */
        fun convolveTwoWrapped(a: DoubleArray, b1: DoubleArray, b2: DoubleArray): Wrapped {
            require(b1.size == b2.size)
            val n = a.size + b1.size - 1
            val m = nextPow2(maxOf(a.size, b1.size))
            if (m >= nextPow2(n)) { val (x, y) = convolveTwo(a, b1, b2); return Wrapped(x, y, 0, n) }
            val fft = of(m)
            val (br, bi) = spectrumOf(b1, b2, m)
            val (ar, ai) = scratch(m)
            System.arraycopy(a, 0, ar, 0, a.size); java.util.Arrays.fill(ar, a.size, m, 0.0)
            java.util.Arrays.fill(ai, 0.0)
            fft.forward(ar, ai)
            for (i in 0 until m) {
                val r = ar[i] * br[i] - ai[i] * bi[i]
                val q = ar[i] * bi[i] + ai[i] * br[i]
                ar[i] = r; ai[i] = q
            }
            fft.inverse(ar, ai)
            val bad = n - m
            val x = DoubleArray(n); val y = DoubleArray(n)
            for (i in bad until m) { x[i] = ar[i] / m; y[i] = ai[i] / m }
            return Wrapped(x, y, bad, m)
        }

        private class SpectrumKey(val b1: DoubleArray, val b2: DoubleArray, val m: Int) {
            override fun equals(other: Any?) = other is SpectrumKey && other.b1 === b1 && other.b2 === b2 && other.m == m
            override fun hashCode() = 31 * (31 * System.identityHashCode(b1) + System.identityHashCode(b2)) + m
        }

        /** The few transforms in use (one per FFT size: the recording's and the noise tiling's); least recently used leaves first. */
        private val spectra = object : LinkedHashMap<SpectrumKey, Pair<DoubleArray, DoubleArray>>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SpectrumKey, Pair<DoubleArray, DoubleArray>>) = size > 4
        }

        private fun spectrumOf(b1: DoubleArray, b2: DoubleArray, m: Int): Pair<DoubleArray, DoubleArray> {
            val key = SpectrumKey(b1, b2, m)
            synchronized(spectra) { spectra[key] }?.let { return it }
            val br = b1.copyOf(m); val bi = b2.copyOf(m)
            of(m).forward(br, bi)
            val v = br to bi
            synchronized(spectra) { spectra[key] = v }
            return v
        }

        private val work = ThreadLocal<Array<DoubleArray>>()
        /**
         * Two arrays of at least [m] doubles for this thread (contents undefined; only the first [m] are used); freed with [releaseScratch].
         * One pair serves every size up to its own (the recording's 2^19 and the noise pass's 2^20 at 48 kHz used a pair each before).
         */
        private fun scratch(m: Int): Array<DoubleArray> {
            work.get()?.let { if (it[0].size >= m) return it }
            work.remove()   // the smaller pair goes before the larger one is made
            return arrayOf(DoubleArray(m), DoubleArray(m)).also { work.set(it) }
        }

        /** Drops this thread's work arrays (16 MB per size at 2^20): the analysis worker calls it when it ends. */
        fun releaseScratch() = work.remove()

        /**
         * Drops the shared tables ([of], 8 bytes per point: 4 MB at 2^19, 8 MB at 2^20)
         * spectra ([spectrumOf], 16 bytes per point, up to 4). They are rebuilt on the next use with the same values, so results do not
         * change; the engine calls this when a spot ends. Before, they stayed for the life of the app, and spectra of an earlier
         * session's inverse filters (kept by identity) took places the next session could not reuse.
         */
        fun releaseCaches() { cache.clear(); synchronized(spectra) { spectra.clear() } }

        /** Test hook: bytes held by [releaseCaches]'s caches. */
        fun cachedBytes(): Long = cache.keys.sumOf { 8L * it } + synchronized(spectra) { spectra.values.sumOf { 8L * (it.first.size + it.second.size) } }
    }
}
