package app.roomeq.android.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** RBJ cookbook biquad used only to build known test "rooms". */
class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
    fun process(x: DoubleArray): DoubleArray {
        val y = DoubleArray(x.size)
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (i in x.indices) {
            val v = b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x[i]; y2 = y1; y1 = v; y[i] = v
        }
        return y
    }

    /** |H| in dB at f for sample rate fs. */
    fun magDb(f: Double, fs: Double): Double {
        val w = 2 * PI * f / fs
        val nr = b0 + b1 * cos(w) + b2 * cos(2 * w); val ni = -(b1 * sin(w) + b2 * sin(2 * w))
        val dr = 1 + a1 * cos(w) + a2 * cos(2 * w); val di = -(a1 * sin(w) + a2 * sin(2 * w))
        return 10 * log10((nr * nr + ni * ni) / (dr * dr + di * di))
    }

    companion object {
        fun peaking(fs: Double, f0: Double, q: Double, gainDb: Double): Biquad {
            val a = 10.0.pow(gainDb / 40); val w0 = 2 * PI * f0 / fs; val al = sin(w0) / (2 * q)
            val a0 = 1 + al / a
            return Biquad((1 + al * a) / a0, -2 * cos(w0) / a0, (1 - al * a) / a0, -2 * cos(w0) / a0, (1 - al / a) / a0)
        }
        fun lowShelf(fs: Double, f0: Double, gainDb: Double, q: Double = 0.7071): Biquad {
            val a = 10.0.pow(gainDb / 40); val w0 = 2 * PI * f0 / fs; val al = sin(w0) / (2 * q); val c = cos(w0); val s = 2 * sqrt(a) * al
            val a0 = (a + 1) + (a - 1) * c + s
            return Biquad(a * ((a + 1) - (a - 1) * c + s) / a0, 2 * a * ((a - 1) - (a + 1) * c) / a0, a * ((a + 1) - (a - 1) * c - s) / a0,
                -2 * ((a - 1) + (a + 1) * c) / a0, ((a + 1) + (a - 1) * c - s) / a0)
        }
    }
}

class TestRoom(val filters: List<Biquad>, val delaySamples: Int, val gain: Double = 1.0) {
    fun play(x: DoubleArray): DoubleArray {
        var y = x
        for (f in filters) y = f.process(y)
        val out = DoubleArray(x.size)
        for (i in y.indices) if (i + delaySamples < out.size) out[i + delaySamples] = y[i] * gain
        return out
    }
    fun magDb(f: Double, fs: Double) = filters.sumOf { it.magDb(f, fs) } + 20 * log10(gain)
}

fun maxAbsError(freq: DoubleArray, measured: DoubleArray, lo: Double, hi: Double, truth: (Double) -> Double): Double {
    var m = 0.0
    for (i in freq.indices) if (freq[i] in lo..hi) m = maxOf(m, abs(measured[i] - truth(freq[i])))
    return m
}

fun gaussianNoise(n: Int, sigma: Double, seed: Long): DoubleArray {
    val r = java.util.Random(seed); return DoubleArray(n) { r.nextGaussian() * sigma }
}
