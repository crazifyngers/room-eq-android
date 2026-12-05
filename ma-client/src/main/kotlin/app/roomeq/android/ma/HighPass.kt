package app.roomeq.android.ma

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * v0.2.8: the protective high-pass of a speaker, written as Music Assistant's own `high_low_pass` filter (HighLowPassFilter, models
 * music_assistant_models/dsp.py:192-236): mode `high_pass`, cutoff [frequencyHz] (20-20000 Hz, validated by the server), slope
 * [slopeDb] 12 or 24 dB/octave (the server also accepts 48; not offered). The server builds it as Butterworth sections
 * (server 2.10.15 helpers/dsp.py:231-243): 12 dB/oct is one section of Q 0.7071, 24 dB/oct two (Q 0.5412 and 1.3066).
 *
 * It is a filter of its own, separate from the app's 10-band parametric_eq filter, and has its own ownership record.
 */
data class HighPass(val slopeDb: Int, val frequencyHz: Double) {
    init {
        require(slopeDb in SLOPES) { "The high-pass slope must be 12 or 24 dB/octave." }
        require(frequencyHz in MIN_HZ..MAX_HZ) { "The high-pass frequency must be ${MIN_HZ.toInt()} to ${MAX_HZ.toInt()} Hz." }
    }

    /** The filter as the server stores it (field order of the dataclass: enabled, type, mode, frequency, slope). */
    fun toFilterJson(enabled: Boolean = true): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("type", "high_low_pass")
        put("mode", "high_pass")
        put("frequency", frequencyHz)
        put("slope", slopeDb)
    }

    /** "12 dB/oct Butterworth at 60 Hz". */
    fun text(): String = "${label(slopeDb)} at ${frequencyText()}"

    /** "40 Hz" (a whole number without decimals), with a non-breaking space. */
    fun frequencyText(): String = "${if (frequencyHz == Math.rint(frequencyHz)) frequencyHz.toInt().toString() else frequencyHz.toString()}\u00A0Hz"

    companion object {
        val SLOPES = listOf(12, 24)
        const val MIN_HZ = 20.0
        const val MAX_HZ = 20_000.0

        fun label(slopeDb: Int) = "$slopeDb dB/oct Butterworth"

        /** The high-pass in a filter JSON of type high_low_pass, mode high_pass; null for any other filter or a slope this app does not offer. */
        fun fromFilterJson(f: JsonElement?): HighPass? {
            val o = f as? JsonObject ?: return null
            if (str(o["type"]) != "high_low_pass" || str(o["mode"]) != "high_pass") return null
            val slope = (o["slope"] as? JsonPrimitive)?.intOrNull ?: ((o["slope"] as? JsonPrimitive)?.doubleOrNull?.toInt()) ?: return null
            val hz = (o["frequency"] as? JsonPrimitive)?.doubleOrNull ?: return null
            if (slope !in SLOPES || hz !in MIN_HZ..MAX_HZ) return null
            return HighPass(slope, hz)
        }

        private fun str(e: JsonElement?) = (e as? JsonPrimitive)?.contentOrNull
    }
}
