package app.roomeq.android.engine

import app.roomeq.android.core.analysis.FrequencyResponse
import kotlin.math.log10
import kotlin.math.pow

/** A kept spot whose sweep came out far quieter than the session's other kept spots; [side] in an Individual session. */
class QuietSpot(val name: String, val side: Side?, val belowDb: Double)

/**
 * The level check between spots. A speaker that turned itself down while one spot was measured cannot be told from the room in that
 * one recording; against the other spots of the session it shows.
 *
 * Two measures, each against the median of the other kept spots. The broadband sweep level separates best between real spots, but a
 * speaker that turned down for only part of the sweep and plays strong highs hides much of the drop in it (about 6 dB for 15 dB
 * over 4 s of a 5 s sweep). So the median over third-octave bands is looked at too: it says how much quieter most of the sweep was.
 * Thresholds are our own choice, from recorded sessions: two good spots differed by at most 4.8 dB broadband and 11.1 dB in the
 * band median, a spot measured while the speaker had turned itself down was 9 dB or more under the others on both.
 */
object SpotLevels {
    /** Broadband sweep level this far under the other spots is reported. */
    const val QUIET_DB = 6.0
    /** ... and so is a median third-octave level this far under. Higher: a place in the room moves single bands a lot. */
    const val QUIET_BANDS_DB = 12.0

    private const val BANDS_FROM_HZ = 40.0
    private const val BANDS_TO_HZ = 16_000.0
    /** Bands this far under the loudest one are left out: a speaker plays nothing to compare there (a subwoofer above its range). */
    private const val BANDS_WITHIN_DB = 20.0

    /**
     * The quiet spots among [positions] (compared within one mode and side), the quietest first. A spot left out of the curve is
     * neither reported nor compared with: the others are held against the spots that are kept.
     */
    fun quiet(positions: List<PositionResult>): List<QuietSpot> {
        val kept = positions.filter { !it.leftOut }
        // worked out once per spot: the Measure list asks again at every redraw
        val bandsOf = kept.map { thirdOctaves(it.response) }
        return kept.indices.mapNotNull { i ->
            val p = kept[i]
            val others = kept.indices.filter { it != i && kept[it].mode == p.mode && kept[it].side == p.side }
            if (others.isEmpty()) return@mapNotNull null
            val broad = broadbandBelow(p.signalRmsDbfs, others.map { kept[it].signalRmsDbfs })
            val bands = bandsBelow(bandsOf[i], others.map { bandsOf[it] })
            val below = listOfNotNull(broad?.takeIf { it >= QUIET_DB }, bands?.takeIf { it >= QUIET_BANDS_DB }).maxOrNull()
            below?.let { QuietSpot(p.name, p.side, it) }
        }.sortedByDescending { it.belowDb }
    }

    private fun broadbandBelow(level: Double, others: List<Double>): Double? {
        val o = others.filter { it.isFinite() }
        return if (o.isEmpty() || !level.isFinite()) null else median(o) - level
    }

    private fun bandsBelow(own: List<Double?>, rest: List<List<Double?>>): Double? {
        val typical = own.indices.map { i -> rest.mapNotNull { it[i] }.takeIf { it.isNotEmpty() }?.let { median(it) } }
        val top = typical.filterNotNull().maxOrNull() ?: return null
        val diffs = own.indices.mapNotNull { i ->
            val t = typical[i]; val s = own[i]
            if (t == null || s == null || t < top - BANDS_WITHIN_DB) null else t - s
        }
        return if (diffs.isEmpty()) null else median(diffs)
    }

    /** Mean power per third-octave band in dB, [BANDS_FROM_HZ] to [BANDS_TO_HZ]; null where the response has no point. */
    private fun thirdOctaves(r: FrequencyResponse): List<Double?> = generateSequence(BANDS_FROM_HZ) { it * 2.0.pow(1.0 / 3) }
        .takeWhile { it < BANDS_TO_HZ }.map { lo ->
            val hi = lo * 2.0.pow(1.0 / 3)
            var sum = 0.0; var n = 0
            for (i in r.freqHz.indices) if (r.freqHz[i] >= lo && r.freqHz[i] < hi && r.levelDb[i].isFinite()) { sum += 10.0.pow(r.levelDb[i] / 10); n++ }
            if (n == 0) null else 10 * log10(sum / n)
        }.toList()

    private fun median(v: List<Double>): Double {
        val s = v.sorted()
        return (s[(s.size - 1) / 2] + s[s.size / 2]) / 2
    }
}
