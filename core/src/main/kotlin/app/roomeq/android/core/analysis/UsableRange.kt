package app.roomeq.android.core.analysis

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The frequency range a speaker really covers, read from one measured response (v0.2.8). The compression check and the distortion
 * warnings judge only inside it: below the low roll-off the speaker is not playing, so "compression" or
 * "distortion" there says nothing about the volume.
 *
 * Generic: no speaker type, no fixed frequencies. Rule (tested on the real Living Room spots and on synthetic nulls):
 *  - reference = median of the 1/3-octave power-smoothed response over 100 Hz to 2 kHz;
 *  - locate: with the 1-octave power-smoothed response (fills room nulls), scan UP from the lowest frequency for the first f above
 *    which the response stays >= reference - 6 dB for a full octave (searched up to [LF_SEARCH_MAX_HZ]); a null above the roll-off
 *    cannot move this, because a 1-octave average does not drop 6 dB for a narrow null;
 *  - refine: the exact -6 dB crossing from the 1/3-octave data, only within half an octave of that point (the highest f in the window
 *    that is still below reference - 6 dB);
 *  - the judged range starts half an octave above the crossing (the shoulder of the roll-off is not judged either).
 * The top end has NO roll-off rule since v0.3.1 (user request: the scan down from the top marked the treble "rolling off" almost
 * always; in Speaker 2 it cut judging at 5.9 kHz while the response was at or above the mid level from 5 to 20 kHz). [hfHz] is the
 * top of the data, so nothing is cut there; what limits judging at the top is only the low-SNR exclusion (per point) and the mic
 * calibration's range (the fit range), both applied by the checks themselves. [hfMinus6Hz] is NaN (not measured).
 *
 * A limit that is not inside the data (the response is already within 6 dB at the lowest or highest grid point) is that grid
 * point: nothing is cut off there. A response with no reference (no data in 100 Hz to 2 kHz) gives no range ([find] returns null).
 */
class UsableRange(
    /** Exact -6 dB point at the low end (Hz); the lowest grid frequency when the response is already within 6 dB there. */
    val lfMinus6Hz: Double,
    /** Where judging starts: half an octave above [lfMinus6Hz] (a millionth more, so a grid point exactly half an octave up is not judged). */
    val lfHz: Double,
    /** v0.3.1: always NaN: there is no top-end roll-off rule any more (see the class doc). */
    val hfMinus6Hz: Double,
    /** v0.3.1: the top of the data (no top-end limit; the SNR rule and the calibration range limit judging there). */
    val hfHz: Double,
    /** Reference level (dB) the -6 dB points are measured from. */
    val refDb: Double,
) {
    fun contains(hz: Double) = hz >= lfHz && hz <= hfHz

    companion object {
        const val DROP_DB = 6.0
        const val LF_SEARCH_MAX_HZ = 200.0
        const val REF_LOW_HZ = 100.0
        const val REF_HIGH_HZ = 2000.0
        private val HALF_OCTAVE = sqrt(2.0)
        private const val TIE = 1.000001

        /** Power smoothing over +-[octaves]/2 around each point (rectangular window), like the reference prototype. */
        fun smooth(f: DoubleArray, db: DoubleArray, octaves: Double): DoubleArray {
            val n = f.size
            val prefix = DoubleArray(n + 1)
            for (i in 0 until n) prefix[i + 1] = prefix[i] + (if (db[i].isFinite()) 10.0.pow(db[i] / 10.0) else 0.0)
            val cnt = IntArray(n + 1)
            for (i in 0 until n) cnt[i + 1] = cnt[i] + (if (db[i].isFinite()) 1 else 0)
            val k = 2.0.pow(octaves / 2)
            val out = DoubleArray(n)
            var lo = 0; var hi = 0   // [lo, hi) = points with f/k <= f[j] <= f*k
            for (i in 0 until n) {
                while (lo < n && f[lo] < f[i] / k) lo++
                if (hi < i) hi = i
                while (hi < n && f[hi] <= f[i] * k) hi++
                val c = cnt[hi] - cnt[lo]
                out[i] = if (c == 0) Double.NaN else 10.0 * log10((prefix[hi] - prefix[lo]) / c)
            }
            return out
        }

        /** The usable range of [levelDb] on [freqHz] (ascending), or null when there is no reference level to measure from. */
        fun find(freqHz: DoubleArray, levelDb: DoubleArray): UsableRange? {
            val n = freqHz.size
            if (n < 8 || levelDb.size != n) return null
            val third = smooth(freqHz, levelDb, 1.0 / 3)
            val oct = smooth(freqHz, levelDb, 1.0)
            val ref = median((0 until n).filter { freqHz[it] in REF_LOW_HZ..REF_HIGH_HZ && third[it].isFinite() }.map { third[it] }) ?: return null
            val limit = ref - DROP_DB
            val ok = BooleanArray(n) { oct[it].isFinite() && oct[it] >= limit }

            // low end: first f (scanning up) that is ok and stays ok for the octave above it
            var lo = -1
            for (i in 0 until n) {
                if (freqHz[i] > LF_SEARCH_MAX_HZ) break
                if (!ok[i]) continue
                if ((0 until n).none { freqHz[it] >= freqHz[i] && freqHz[it] <= freqHz[i] * 2 && !ok[it] }) { lo = i; break }
            }
            val lf6: Double; val lfStart: Double
            if (lo < 0) { lf6 = Double.NaN; lfStart = Double.NaN } else {
                val fr = freqHz[lo]
                val below = (0 until n).filter { freqHz[it] >= fr / HALF_OCTAVE && freqHz[it] <= fr * HALF_OCTAVE && third[it].isFinite() && third[it] < limit }
                if (below.isEmpty()) { lf6 = freqHz[0]; lfStart = freqHz[0] }
                // half an octave above the crossing; the hair above it keeps a grid point that sits exactly half an octave up out of the range
                else { lf6 = freqHz[below.max()]; lfStart = lf6 * HALF_OCTAVE * TIE }
            }
            // a limit that was not found (the response never gets within 6 dB of the reference in the search area) is not a limit;
            // v0.3.1: no top-end limit at all (the top of the data; the -6 dB point there is not measured)
            return UsableRange(
                if (lf6.isFinite()) lf6 else freqHz[0], if (lfStart.isFinite()) lfStart else freqHz[0],
                Double.NaN, freqHz[n - 1], ref,
            )
        }

        private fun median(x: List<Double>): Double? {
            if (x.isEmpty()) return null
            val s = x.sorted()
            return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
        }
    }
}
