package app.roomeq.android.engine

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.sortedByFrequency
import app.roomeq.android.ma.EqBand
import app.roomeq.android.ma.JsonCanon
import app.roomeq.android.ma.OurEq
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** fit.Band <-> ma.EqBand. The fitter's band type names are MA's own (BandType.maName). Channel is always ALL. */
fun Band.toEqBand() = EqBand(frequency = frequency, q = q, gain = gain, type = type.maName, enabled = enabled)
fun EqBand.toBand() = Band(BandType.fromMaName(type), frequency, gain, q, enabled)
fun List<Band>.toOurEq() = OurEq(sortedByFrequency().map { it.toEqBand() }, preamp = 0.0)

/** Null for a band type this app does not know. (Looked up here: the core module is not touched for this.) */
internal fun bandTypeOrNull(name: String): BandType? = BandType.entries.firstOrNull { it.maName == name }

/** A band whose type this app does not know. MA can have more band types than the fitter writes. */
class UnknownBandException(val bandType: String) :
    Exception("a band of type '$bandType' that this app does not know")

/**
 * Bands of a parametric_eq filter object as MA stores it, for a filter that is OURS (every band is one the fitter wrote).
 * @throws UnknownBandException when a band has a type this app does not know: that filter was edited in Music Assistant, so it
 * is not ours any more (see [DspEditor.locate]: an edited filter no longer matches the stored fingerprint).
 */
fun parametricBands(filter: JsonObject): List<Band> =
    (filter["bands"] as? JsonArray)?.map { e ->
        val o = e as JsonObject
        val type = (o["type"] as? JsonPrimitive)?.content ?: ""
        fun d(k: String) = (o[k] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        Band(
            bandTypeOrNull(type) ?: throw UnknownBandException(type), d("frequency"), d("gain"), d("q"),
            (o["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
        )
    } ?: emptyList()

/** Same, or null when the filter has a band this app does not know (treat the filter as the user's own, not ours). */
fun parametricBandsOrNull(filter: JsonObject): List<Band>? = try { parametricBands(filter) } catch (_: UnknownBandException) { null }

/** Bands of a filter we do NOT own: bands of an unknown type or with out-of-range values are skipped and counted, never thrown. */
class LenientBands(val bands: List<Band>, val skipped: Int)

fun parametricBandsLenient(filter: JsonObject): LenientBands {
    var skipped = 0
    val out = ArrayList<Band>()
    (filter["bands"] as? JsonArray)?.forEach { e ->
        val o = e as? JsonObject
        val type = (o?.get("type") as? JsonPrimitive)?.contentOrNull?.let { bandTypeOrNull(it) }
        if (o == null || type == null) { skipped++; return@forEach }
        fun d(k: String) = (o[k] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        try {
            out += Band(type, d("frequency"), d("gain"), d("q"), (o["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true)
        } catch (_: IllegalArgumentException) { skipped++ }
    }
    return LenientBands(out, skipped)
}

/** Every enabled band of every enabled parametric_eq filter in a DSP config (what MA runs), in chain order. Unknown bands are skipped. */
fun enabledChainBands(config: JsonObject): List<Band> {
    if ((config["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return emptyList()
    return (config["filters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        .filter { (it["type"] as? JsonPrimitive)?.contentOrNull == "parametric_eq" && (it["enabled"] as? JsonPrimitive)?.booleanOrNull != false }
        .flatMap { parametricBandsLenient(it).bands }.filter { it.enabled }
}

/** Same bands? Type and on/off exact, frequency, gain and Q as numbers (1e-9 relative): MA returns our values in its own number text. */
fun bandsEquivalent(a0: List<Band>, b0: List<Band>): Boolean {
    // v0.2.8: as sorted sets (a chain written by an older build in fitter order still compares equal)
    val a = a0.sortedByFrequency(); val b = b0.sortedByFrequency()
    return a.size == b.size && a.indices.all { i ->
        val x = a[i]; val y = b[i]
        x.type == y.type && x.enabled == y.enabled &&
            JsonCanon.numbersEqual(x.frequency, y.frequency) && JsonCanon.numbersEqual(x.gain, y.gain) && JsonCanon.numbersEqual(x.q, y.q)
    }
}
