package app.roomeq.android.ma

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * v0.2.8: what the app does with the speaker's own EQ filters while it measures. A filter that changes the frequency response and is not
 * one of the app's two is "other EQ": with [OFF] it is switched off (enabled=false, nothing deleted, nothing moved) for the session's
 * measurements; with [KEEP] it is left running and the measurement contains it.
 */
enum class OtherEqMode {
    OFF, KEEP;

    /** The word used in saved files and exports. */
    val key: String get() = name.lowercase()

    companion object {
        fun of(key: String?): OtherEqMode? = entries.firstOrNull { it.key == key?.lowercase() }
    }
}

/**
 * A filter this app switched off. [index] is its position in the config right after the write, [hash] the canonical hash of the whole
 * filter JSON ignoring `enabled` ([OtherEq.hashOf]): the filter is found again by (type + hash), then by position.
 */
data class SwitchedOffFilter(val index: Int, val type: String, val hash: String, val description: String)

/** One other-EQ filter in a config: position, type, canonical hash, whether it is on, and its description. */
data class OtherEqFilter(val index: Int, val type: String, val hash: String, val enabled: Boolean, val description: String) {
    fun asRecord() = SwitchedOffFilter(index, type, hash, description)
}

/** What a re-enable did ([DspService.reenableOtherEq]). */
data class ReenableResult(
    /** Switched on by this call. */
    val reenabled: List<SwitchedOffFilter>,
    /** Not in the chain any more (removed, or edited: the content hash no longer matches): reported, never guessed. */
    val notFound: List<SwitchedOffFilter>,
    /** Found and already on (the user had switched them on). */
    val alreadyOn: List<SwitchedOffFilter>,
    /** True when the config's global DSP switch is off: the filters are on in the list but do not run until DSP is switched on. Not changed here. */
    val dspOff: Boolean,
    /** The write (null when nothing needed writing). */
    val write: ApplyResult?,
) {
    fun summary(): String = buildString {
        append(if (reenabled.isEmpty()) "Nothing was switched back on." else "Switched back on: ${reenabled.joinToString("; ") { it.description }}.")
        if (alreadyOn.isNotEmpty()) append(" Already on: ${alreadyOn.joinToString("; ") { it.description }}.")
        if (notFound.isNotEmpty()) append(" Not found in the speaker's DSP list any more (changed or removed in Music Assistant), left alone: ${notFound.joinToString("; ") { it.description }}.")
        if (dspOff && reenabled.isNotEmpty()) append(" The speaker's DSP is switched off as a whole, so they do not run until it is switched on.")
    }
}

/** A high-pass filter of the user's (not the app's) in a chain. [highPass] is null when the app cannot represent its slope or cutoff. */
data class UserHighPass(val index: Int, val highPass: HighPass?, val description: String)

/** Pure classification of DSP filters (Music Assistant 2.10.15 types, music_assistant_models dsp.py DSPFilterType). */
object OtherEq {
    /** The filter types that change the frequency response. */
    val EQ_TYPES: Set<String> = setOf("parametric_eq", "tone_control", "high_low_pass", "convolution")

    /** Types that are never touched: protection, dynamics, level, channel and stereo handling. */
    val LEFT_ALONE_TYPES: Set<String> = setOf("safety_limiter", "compressor", "gain", "balance", "stereo_width", "crossfeed", "transpose")

    fun isOtherEqType(type: String?): Boolean = type != null && type in EQ_TYPES

    fun typeOf(e: JsonElement?): String? = ((e as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull

    fun isEnabled(e: JsonObject): Boolean = (e["enabled"] as? JsonPrimitive)?.booleanOrNull != false

    /** Canonical hash of the whole filter ignoring its own `enabled` flag (numbers as numbers, keys sorted). */
    fun hashOf(filter: JsonObject): String = JsonCanon.digest(filter, setOf("enabled"))

    /** The filter with `enabled` set; every other key/value/order stays as it was. */
    fun withEnabled(filter: JsonObject, on: Boolean): JsonObject =
        JsonObject(filter.toMutableMap().apply { put("enabled", JsonPrimitive(on)) })

    /** The config-level gains that are not 0 dB, as sentences ("input gain +3 dB"). Reported, never changed. */
    fun gainsReported(config: JsonObject): List<String> = listOf("input_gain" to "input gain", "output_gain" to "output gain").mapNotNull { (k, name) ->
        val v = (config[k] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
        if (kotlin.math.abs(v) < 0.005) null else "$name ${if (v > 0) "+" else "-"}${trim(kotlin.math.abs(v))} dB"
    }

    private fun trim(d: Double): String = if (d == Math.rint(d)) d.toInt().toString() else String.format(java.util.Locale.ROOT, "%.2f", d).trimEnd('0').trimEnd('.')
}
