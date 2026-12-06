package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.VariableSmoothing
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.fit.sortedByFrequency
import app.roomeq.android.core.target.TargetLevel
import app.roomeq.android.ma.EqBand
import app.roomeq.android.ma.OurEq
import app.roomeq.android.ma.PlayerChannels
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/*
 * v0.3.1 stereo speakers (design: stereo-design.md). A session measures in one of three channel modes:
 *  - MONO: the player plays one channel (Music Assistant output_channels mono/left/right): today's flow, one correction on ALL.
 *  - COMBINED: a stereo player measured with both sides playing (one box, or a pair measured together): today's flow, one correction on ALL.
 *  - INDIVIDUAL: a left/right pair, each spot measures the left side then the right (the other side silent); every result and fit is per side and the
 *    correction is FL bands + FR bands (+ per-side preamp) in the app's one filter.
 * Stored keys never change: "mono" | "combined" | "individual", sides "L" | "R", layout "one" | "two_sides".
 */

/** One side of a stereo pair. [channel] is Music Assistant's AudioChannel (models dsp.py:14-20), [layout] the test sound that plays only this side. */
enum class Side(val key: String, val channel: String, val word: String, val layout: StimulusLayout) {
    L("L", "FL", "Left", StimulusLayout.LEFT),
    R("R", "FR", "Right", StimulusLayout.RIGHT);

    val other: Side get() = if (this == L) R else L

    companion object {
        fun of(key: String?): Side? = entries.firstOrNull { it.key == key }
    }
}

enum class ChannelMode(val key: String) {
    MONO("mono"), COMBINED("combined"), INDIVIDUAL("individual");

    companion object {
        fun of(key: String?): ChannelMode? = entries.firstOrNull { it.key == key }

        /** A session file without `channel_mode` (saved before 0.3.1): combined when Music Assistant said stereo, else mono (no stored value = mono). */
        fun forOldFile(outputChannels: String?): ChannelMode = if (outputChannels == PlayerChannels.STEREO) COMBINED else MONO
    }
}

/** The per-player answer to "one speaker or a left and right pair?" (stored in the app's prefs, keyed by Music Assistant player id). */
object SpeakerLayout {
    const val ONE = "one"
    const val TWO_SIDES = "two_sides"
    fun valid(v: String?) = v == ONE || v == TWO_SIDES
}

/** Where [SpeakerLayout] answers are kept (the app: SharedPreferences). */
interface SpeakerLayoutStore {
    fun get(playerId: String): String?
    fun put(playerId: String, layout: String)
}

class InMemorySpeakerLayoutStore : SpeakerLayoutStore {
    private val m = ConcurrentHashMap<String, String>()
    override fun get(playerId: String) = m[playerId]
    override fun put(playerId: String, layout: String) { require(SpeakerLayout.valid(layout)); m[playerId] = layout }
}

/**
 * Setup's channel rows (design section 2), decided from what Music Assistant says and what the user answered. The UI shows [fact] when nothing has to
 * be asked, asks [needsLayout] ("Is this one speaker or a left and right pair?") and then [needsSweeps] (Individual / Combined); Start spot stays
 * disabled while [ready] is false.
 */
class ChannelPlan(
    val outputChannels: String?,
    val layout: String?,
    val mode: ChannelMode?,
    val needsLayout: Boolean,
    val needsSweeps: Boolean,
) {
    val ready: Boolean get() = mode != null

    /** "Speaker channels: Mono (Music Assistant setting)", "Speaker: Left and right pair", ... for Setup and "Measured with". */
    fun facts(): List<String> = buildList {
        when {
            !PlayerChannels.isStereo(outputChannels) -> add("Speaker channels: ${outputChannels!!.replaceFirstChar { it.uppercase() }} (Music Assistant setting)")
            layout == SpeakerLayout.ONE -> add("Speaker: One speaker")
            layout == SpeakerLayout.TWO_SIDES -> add("Speaker: Left and right pair")
        }
        when (mode) {
            ChannelMode.INDIVIDUAL -> add("Sweeps: $INDIVIDUAL_NAME")
            ChannelMode.COMBINED -> if (layout == SpeakerLayout.TWO_SIDES) add("Sweeps: $COMBINED_NAME")
            else -> {}
        }
    }

    companion object {
        const val INDIVIDUAL_NAME = "Individual (left, then right)"
        const val COMBINED_NAME = "Combined (both at once)"
        const val INDIVIDUAL_TEXT = "Each spot measures the left side, then the right, with the other side silent. Gives a separate correction for each side. Takes twice as long."
        const val COMBINED_TEXT = "One sweep on both sides. One correction for both, measured as the sum at the mic."
        const val LAYOUT_QUESTION = "Is this one speaker or a left and right pair?"

        /** [chosen]: the Sweeps answer (only used for a pair). */
        fun of(outputChannels: String?, layout: String?, chosen: ChannelMode? = null): ChannelPlan {
            if (!PlayerChannels.isStereo(outputChannels)) return ChannelPlan(outputChannels, layout, ChannelMode.MONO, needsLayout = false, needsSweeps = false)
            return when (layout) {
                SpeakerLayout.ONE -> ChannelPlan(outputChannels, layout, ChannelMode.COMBINED, false, false)
                SpeakerLayout.TWO_SIDES -> ChannelPlan(outputChannels, layout, chosen?.takeIf { it != ChannelMode.MONO }, false, chosen == null || chosen == ChannelMode.MONO)
                else -> ChannelPlan(outputChannels, null, null, needsLayout = true, needsSweeps = false)
            }
        }
    }
}

/** The Results note of a Combined session (design section 6). */
const val COMBINED_RESULTS_NOTE = "Combined: both sides played together. The result is their sum at the mic; a correction applies the same to both sides."

// ---------------------------------------------------------------------------------------------------------------------- side check (section 3)

/**
 * After the first Individual spot: left and right compared, 1/3-octave smoothed, from 200 Hz to 5 kHz (inside the judged range).
 *  - [Kind.SILENT_SIDE]: one side more than 20 dB below the other over the whole band (red: check the speaker and Output channels).
 *  - [Kind.SAME]: levels within 1 dB and shapes within the repeat difference + 0.5 dB at every point (amber: probably mixes both sides).
 *  - [Kind.NONE]: nothing to say.
 */
class SideCheck(
    val kind: Kind,
    /** The quiet side for [Kind.SILENT_SIDE]. */
    val quietSide: Side?,
    /** Mean right minus left over the band (dB). */
    val levelDiffDb: Double,
    /** Largest |shape difference| (difference minus its mean) over the band (dB). */
    val maxShapeDiffDb: Double,
    /** The repeat difference the shape was compared with (dB). */
    val repeatDb: Double,
    val loHz: Double,
    val hiHz: Double,
) {
    enum class Kind(val key: String) { NONE("none"), SILENT_SIDE("silent_side"), SAME("same") }

    fun text(): String? = when (kind) {
        Kind.SILENT_SIDE -> "The ${quietSide!!.word.lowercase()} side made almost no sound. Check that this speaker really has a ${quietSide.word.lowercase()} side, and Music Assistant's Output channels setting."
        Kind.SAME -> "Left and right measured the same. This speaker probably mixes both sides into one; Combined is enough."
        Kind.NONE -> null
    }

    /** The two buttons the callout offers (first = the one that keeps going). */
    fun actions(): List<String> = when (kind) {
        Kind.SILENT_SIDE -> listOf("Redo spot", "Switch to one speaker")
        Kind.SAME -> listOf("Keep Individual", "Switch to Combined")
        Kind.NONE -> emptyList()
    }

    companion object {
        const val LO_HZ = 200.0
        const val HI_HZ = 5_000.0
        const val SILENT_DB = 20.0
        const val SAME_LEVEL_DB = 1.0
        const val SAME_SHAPE_MARGIN_DB = 0.5
        /** Used when the spot has no repeat sweep to compare with. */
        const val DEFAULT_REPEAT_DB = 1.0

        /** [repeatDb]: the spot's repeat difference (the compression check's largest |sweep 1 - 1b|), null = [DEFAULT_REPEAT_DB]. */
        fun judge(left: PositionResult, right: PositionResult, repeatDb: Double?, judgedLoHz: Double = 0.0, judgedHiHz: Double = Double.MAX_VALUE): SideCheck {
            val lo = maxOf(LO_HZ, judgedLoHz); val hi = minOf(HI_HZ, judgedHiHz)
            val f = left.response.freqHz
            val l = VariableSmoothing.fixedOctave(f, left.response.levelDb, 3.0)
            val r = VariableSmoothing.fixedOctave(right.response.freqHz, right.response.levelDb, 3.0).let { rr ->
                if (right.response.freqHz.contentEquals(f)) rr else DoubleArray(f.size) { interp(right.response.freqHz, rr, f[it]) }
            }
            val idx = f.indices.filter { f[it] in lo..hi && l[it].isFinite() && r[it].isFinite() }
            val rep = repeatDb?.takeIf { it.isFinite() } ?: DEFAULT_REPEAT_DB
            if (idx.isEmpty()) return SideCheck(Kind.NONE, null, Double.NaN, Double.NaN, rep, lo, hi)
            val d = idx.map { r[it] - l[it] }
            val mean = d.average()
            val shape = d.maxOf { abs(it - mean) }
            val kind = when {
                d.all { it < -SILENT_DB } -> Kind.SILENT_SIDE
                d.all { it > SILENT_DB } -> Kind.SILENT_SIDE
                abs(mean) <= SAME_LEVEL_DB && shape <= rep + SAME_SHAPE_MARGIN_DB -> Kind.SAME
                else -> Kind.NONE
            }
            val quiet = if (kind == Kind.SILENT_SIDE) (if (mean < 0) Side.R else Side.L) else null
            return SideCheck(kind, quiet, mean, shape, rep, lo, hi)
        }

        private fun interp(x: DoubleArray, y: DoubleArray, at: Double): Double {
            if (at <= x.first()) return y.first(); if (at >= x.last()) return y.last()
            var i = java.util.Arrays.binarySearch(x, at); if (i >= 0) return y[i]
            i = -i - 1
            val t = (at - x[i - 1]) / (x[i] - x[i - 1]); return y[i - 1] + t * (y[i] - y[i - 1])
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------- level difference (section 6)

/**
 * Right minus left level per spot (mean over 300 Hz-3 kHz, the fit's level-alignment range), paired by spot. Shown and offered as a trim only when the
 * data supports it: |mean| >= 0.5 dB, the same sign at every spot, and the spread of the per-spot differences (max - min) smaller than |mean|.
 */
class SideLevelDifference(val perSpotDb: List<Double>, val meanDb: Double, val supported: Boolean, val loHz: Double, val hiHz: Double) {
    /** "Right is 1.8 dB quieter than left (300 Hz–3 kHz average, all spots)" or the level-matched sentence. */
    fun text(): String {
        if (!supported) return MATCHED_TEXT
        val quieter = if (meanDb < 0) "Right" else "Left"; val louder = if (meanDb < 0) "left" else "right"
        return "$quieter is ${DisplayFmt.db(abs(meanDb))} quieter than $louder (${DisplayFmt.hzRange(loHz, hiHz)} average, all spots)"
    }

    /** The per-side gain of the optional trim: the louder side lowered by the difference (never a boost); zeros when not supported. */
    fun trimDb(): Map<Side, Double> = if (!supported) mapOf(Side.L to 0.0, Side.R to 0.0)
        else if (meanDb < 0) mapOf(Side.L to meanDb, Side.R to 0.0) else mapOf(Side.L to 0.0, Side.R to -meanDb)

    companion object {
        const val MIN_DB = 0.5
        const val MATCHED_TEXT = "Left and right are level-matched within the measurement's repeatability."

        fun of(left: List<PositionResult>, right: List<PositionResult>, loHz: Double = SessionSettings.DEFAULT_ALIGN_LOW_HZ, hiHz: Double = SessionSettings.DEFAULT_ALIGN_HIGH_HZ): SideLevelDifference? {
            val n = minOf(left.size, right.size)
            if (n == 0) return null
            val d = (0 until n).map { i ->
                TargetLevel.meanDb(right[i].response.freqHz, right[i].response.levelDb, loHz, hiHz) - TargetLevel.meanDb(left[i].response.freqHz, left[i].response.levelDb, loHz, hiHz)
            }
            val mean = d.average()
            val sameSign = d.all { it > 0 } || d.all { it < 0 }
            val spread = d.max() - d.min()
            return SideLevelDifference(d, mean, abs(mean) >= MIN_DB && sameSign && spread < abs(mean), loHz, hiHz)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------- the EQ the app writes

/**
 * What one Apply writes into the app's single parametric_eq filter. Mono / Combined: [right] null, [bands] on channel ALL, preamp 0 (as before 0.3.1).
 * Individual: [bands] are the LEFT side (FL) and [right] the right side (FR); [gainDb] the per-side gain (the level-match trim, <= 0 dB).
 * Bands are sorted low to high within each side, left side first ([toOurEq]).
 */
data class AppEq(val bands: List<Band>, val right: List<Band>? = null, val gainDb: Map<Side, Double> = emptyMap()) {
    val stereo: Boolean get() = right != null

    fun side(side: Side): List<Band> = if (side == Side.L) bands else right ?: bands
    fun gain(side: Side): Double = gainDb[side] ?: 0.0
    val bandCount: Int get() = bands.size + (right?.size ?: 0)

    /**
     * Music Assistant's filter. Per side: total gain = preamp + per_channel_preamp[side] (helpers/dsp.py:85-107), so the shared part is the
     * lower of the two gains and each side's extra is its gain minus that (only sides with a non-zero extra are listed).
     */
    fun toOurEq(): OurEq {
        val r = right ?: return bands.toOurEq()
        val gl = gain(Side.L); val gr = gain(Side.R)
        val shared = minOf(gl, gr)
        val pcp = buildMap { if (gl - shared != 0.0) put("FL", gl - shared); if (gr - shared != 0.0) put("FR", gr - shared) }
        val b = bands.sortedByFrequency().map { it.toEqBand().copy(channel = "FL") } + r.sortedByFrequency().map { it.toEqBand().copy(channel = "FR") }
        return OurEq(b, preamp = shared, perChannelPreamp = pcp)
    }

    /** The summed maximum, at the sample rate [rateHz] the speaker's DSP runs at, of each side's bands plus its gain (the combined EQ stays <= 0 dB on every side). Key null = mono. */
    fun summedMaxDb(rateHz: Double): Map<Side?, Double> = if (right == null) mapOf(null to EqCurve.maxSummedDb(bands, rateHz))
        else mapOf(Side.L to EqCurve.maxSummedDb(bands, rateHz) + gain(Side.L), Side.R to EqCurve.maxSummedDb(right, rateHz) + gain(Side.R))

    companion object {
        /** The bands of a parametric_eq filter as stored on the speaker, by channel ("ALL", "FL", "FR"), and its per-side gains. Null with a band type this app does not know. */
        fun fromFilter(filter: JsonObject): AppEq? {
            val byCh = LinkedHashMap<String, MutableList<Band>>()
            for (e in (filter["bands"] as? JsonArray).orEmpty()) {
                val o = e as? JsonObject ?: return null
                val one = parametricBandsOrNull(JsonObject(mapOf("bands" to JsonArray(listOf(o))))) ?: return null
                val ch = (o["channel"] as? JsonPrimitive)?.contentOrNull ?: "ALL"
                byCh.getOrPut(ch) { ArrayList() } += one
            }
            val pre = (filter["preamp"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val pcp = (filter["per_channel_preamp"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.doubleOrNull ?: 0.0 }.orEmpty()
            val stereo = byCh.keys.any { it == "FL" || it == "FR" } || pcp.values.any { it != 0.0 }
            if (!stereo) return AppEq(byCh["ALL"].orEmpty())
            // a filter with ALL bands and per-side bands is not one this app writes: ALL bands count on both sides
            val all = byCh["ALL"].orEmpty()
            return AppEq(all + byCh["FL"].orEmpty(), all + byCh["FR"].orEmpty(), mapOf(Side.L to pre + (pcp["FL"] ?: 0.0), Side.R to pre + (pcp["FR"] ?: 0.0)))
        }
    }
}

/** Same EQ (bands per side as sorted sets, gains to 1e-9)? */
fun appEqEquivalent(a: AppEq, b: AppEq): Boolean {
    if (a.stereo != b.stereo) return false
    if (!a.stereo) return bandsEquivalent(a.bands, b.bands)
    return Side.entries.all { s -> bandsEquivalent(a.side(s), b.side(s)) && app.roomeq.android.ma.JsonCanon.numbersEqual(a.gain(s), b.gain(s)) }
}

/**
 * v0.3.1: the side check of a spot's two blocks (section 3): the repeat difference is the larger of the two compression checks' largest
 * |sweep 1 - 1b| (first spot), the band starts no lower than where either side rolls off.
 */
fun MeasurementEngine.SidePair.sideCheck(): SideCheck {
    val rep = listOfNotNull(left.compression?.maxRepeatDb, right.compression?.maxRepeatDb).filter { it.isFinite() }.maxOrNull()
    val lo = listOf(left, right).mapNotNull { app.roomeq.android.core.analysis.UsableRange.find(it.response.freqHz, it.response.levelDb)?.lfHz }.filter { it.isFinite() }.maxOrNull() ?: 0.0
    return SideCheck.judge(left, right, rep, judgedLoHz = lo)
}

private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()
