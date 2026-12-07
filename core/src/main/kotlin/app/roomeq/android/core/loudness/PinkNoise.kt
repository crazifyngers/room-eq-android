package app.roomeq.android.core.loudness

import app.roomeq.android.core.analysis.Fft
import java.security.MessageDigest
import java.util.Random

/**
 * Deterministic, band-limited pink (1/f power, -3 dB per octave) noise for level-matching and A/B listening.
 *
 * Made by FFT shaping, the periodic-noise method [app.roomeq.android.core.analysis.Stimulus.periodicPink] also uses (Resonalyze
 * PeriodicNoiseSynthesis, MIT): every bin of one period gets magnitude f^(-1/2) (so power density 1/f) and a seeded uniform random
 * phase, then one inverse FFT. Because exactly one period is synthesised, the signal is periodic with the returned length: played
 * in a loop it has no seam, and every Fourier line is constant in time (stationary). The band is flat-top: full weight from
 * [loHz] to [hiHz], then a raised-cosine fall to zero over [TAPER_OCTAVES] octave outside each edge (limited by 0 Hz and Nyquist);
 * everything beyond is exactly zero (before any PCM quantisation). The result is scaled so its largest sample is [peakDbfs] dBFS.
 *
 * Generator rules (as Stimuli.kt): same arguments, same samples (phases come from java.util.Random, whose algorithm is specified,
 * and StrictMath); the rate is an argument; the peak level leaves headroom. The WAV format is the caller's: [WavIo] PCM24 like
 * the other test sounds.
 *
 * Length: the FFT needs a power of two, so the period is the smallest power of two >= durationS * rate ([periodSamples]).
 */
object PinkNoise {
    /** Bump when anything that changes the samples changes; part of [cacheKey]. */
    const val VERSION = 1
    /** Taper length outside each band edge, in octaves. */
    const val TAPER_OCTAVES = 1.0 / 6.0

    fun periodSamples(rate: Int, durationS: Double): Int {
        require(rate >= 8_000) { "bad sample rate $rate" }
        require(durationS > 0 && durationS * rate < (1 shl 24)) { "duration out of range" }
        return Fft.nextPow2(maxOf(16, Math.ceil(durationS * rate).toInt()))
    }

    fun generate(rate: Int, durationS: Double, loHz: Double, hiHz: Double, seed: Long, peakDbfs: Double = -12.0): DoubleArray {
        require(loHz > 0 && hiHz > loHz) { "band must satisfy 0 < loHz < hiHz" }
        require(hiHz < rate / 2.0) { "hiHz $hiHz must be below Nyquist at $rate Hz" }
        require(peakDbfs <= 0.0) { "peakDbfs must be <= 0 (headroom)" }
        val n = periodSamples(rate, durationS)
        val rnd = Random(seed)
        val re = DoubleArray(n); val im = DoubleArray(n)
        val taper = StrictMath.pow(2.0, TAPER_OCTAVES)
        val half = n / 2
        for (k in 1 until half) {
            val f = k.toDouble() * rate / n
            val w = edgeWeight(f, loHz, hiHz, taper)
            val phase = 2.0 * StrictMath.PI * rnd.nextDouble()   // drawn for every bin so the phase of a bin does not depend on the band
            if (w <= 0.0) continue
            val mag = w / StrictMath.sqrt(f)
            re[k] = mag * StrictMath.cos(phase); im[k] = mag * StrictMath.sin(phase)
            re[n - k] = re[k]; im[n - k] = -im[k]
        }
        Fft.of(n).inverse(re, im)
        var pk = 0.0
        for (v in re) pk = maxOf(pk, Math.abs(v))
        val s = if (pk > 0) Math.pow(10.0, peakDbfs / 20.0) / pk else 1.0
        return DoubleArray(n) { re[it] * s }
    }

    private fun edgeWeight(f: Double, lo: Double, hi: Double, taper: Double): Double = when {
        f >= lo && f <= hi -> 1.0
        f < lo && f > lo / taper -> 0.5 - 0.5 * StrictMath.cos(StrictMath.PI * (StrictMath.log(f / (lo / taper)) / StrictMath.log(taper)))
        f > hi && f < hi * taper -> 0.5 + 0.5 * StrictMath.cos(StrictMath.PI * (StrictMath.log(f / hi) / StrictMath.log(taper)))
        else -> 0.0
    }

    /**
     * A stable name for the file [generate] would make: "roomeq-pinkband-v1-" plus the first 16 hex digits of the SHA-256 of the
     * canonical parameter string (exact double bits, so no formatting differences). The engine's SHA cache can use it as the file
     * stem. Parameters that give the same samples (a duration that rounds to the same period) give the same key.
     */
    fun cacheKey(rate: Int, durationS: Double, loHz: Double, hiHz: Double, seed: Long, peakDbfs: Double = -12.0): String {
        val canon = "pinkband|v$VERSION|rate=$rate|period=${periodSamples(rate, durationS)}|lo=${java.lang.Double.doubleToLongBits(loHz)}" +
            "|hi=${java.lang.Double.doubleToLongBits(hiHz)}|seed=$seed|peak=${java.lang.Double.doubleToLongBits(peakDbfs)}|taper=${java.lang.Double.doubleToLongBits(TAPER_OCTAVES)}"
        val h = MessageDigest.getInstance("SHA-256").digest(canon.toByteArray(Charsets.UTF_8))
        return "roomeq-pinkband-v$VERSION-" + h.take(8).joinToString("") { "%02x".format(it) }
    }
}
