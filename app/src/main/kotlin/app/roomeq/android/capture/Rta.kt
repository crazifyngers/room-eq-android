package app.roomeq.android.capture

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Simple 1/3-octave real-time analyser. One Hann-windowed FFT per block of [size] samples, band power
 * summed from the bins inside each band, exponential average in the POWER domain (not dB).
 * Levels are dBFS where a full-scale sine reads 0 dB in its band.
 */
class Rta(private val sampleRate: Int, val size: Int = 16384, private val alpha: Double = 0.3) {
    val centers: DoubleArray = DoubleArray(31) { 10.0.pow((it + 13) / 10.0) } // 20 Hz .. 20 kHz (ISO base-10)
    private val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / size) }
    private val sumW = window.sum()
    private val enbw = size * window.sumOf { it * it } / (sumW * sumW)
    private val avg = DoubleArray(centers.size)
    private var primed = false
    private val re = DoubleArray(size)
    private val im = DoubleArray(size)
    private val cosT = DoubleArray(size / 2) { cos(2 * PI * it / size) }
    private val sinT = DoubleArray(size / 2) { -sin(2 * PI * it / size) }

    fun reset() { primed = false }

    /** Feed exactly [size] samples; updates the power average. */
    fun process(x: FloatArray, offset: Int = 0) {
        for (i in 0 until size) { re[i] = x[offset + i] * window[i]; im[i] = 0.0 }
        fft()
        val binHz = sampleRate.toDouble() / size
        val norm = (sumW / 2).let { it * it } * enbw
        val ratio = 2.0.pow(1.0 / 6.0)
        for (b in centers.indices) {
            val lo = centers[b] / ratio
            val hi = centers[b] * ratio
            var i0 = Math.ceil(lo / binHz).toInt()
            var i1 = Math.floor(hi / binHz).toInt()
            if (i1 < i0) { i0 = Math.round(centers[b] / binHz).toInt(); i1 = i0 }
            i0 = max(i0, 1)
            i1 = minOf(i1, size / 2 - 1)
            var p = 0.0
            for (i in i0..i1) p += re[i] * re[i] + im[i] * im[i]
            p /= norm
            avg[b] = if (!primed) p else avg[b] + alpha * (p - avg[b])
        }
        primed = true
    }

    /** Band levels in dBFS (-200 floor), after subtracting [cal] if given. */
    fun levelsDb(cal: CalFile?): DoubleArray = DoubleArray(centers.size) {
        val db = if (avg[it] > 1e-20) 10 * log10(avg[it]) else -200.0
        db - (cal?.dbAt(centers[it]) ?: 0.0)
    }

    private fun fft() {
        val n = size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val t = re[i]; re[i] = re[j]; re[j] = t; val u = im[i]; im[i] = im[j]; im[j] = u }
        }
        var len = 2
        while (len <= n) {
            val step = n / len
            for (s in 0 until n step len) {
                for (k in 0 until len / 2) {
                    val wr = cosT[k * step]; val wi = sinT[k * step]
                    val a = s + k; val b = a + len / 2
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                }
            }
            len = len shl 1
        }
    }
}

/** Block level helpers. */
object Levels {
    fun toDb(lin: Double) = if (lin > 1e-10) 20 * log10(lin) else -200.0
    fun rms(x: FloatArray, n: Int): Double {
        var s = 0.0
        for (i in 0 until n) s += x[i].toDouble() * x[i]
        return sqrt(s / max(n, 1))
    }
}
