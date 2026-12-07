package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** The app's level-match gain as it stands in a chain: where, whether it runs, and how much it cuts. */
data class LevelGainState(val index: Int, val enabled: Boolean, val gainDb: Double)

/**
 * The level-match gain filter: a Music Assistant `gain` filter (GainFilter, models 1.1.205 dsp.py:146-151: `enabled`, `type`="gain",
 * `gain` -60..60 dB) that the app owns so that two presets of a set can be compared at the same loudness.
 *
 * Rules:
 *  - it is only ever a CUT: the value is in [MIN_DB]..[MAX_DB] (0 dB), never a boost ([checked] refuses anything above 0 dB);
 *  - it is saved switched OFF at 0 dB by default and only switched on for a comparison;
 *  - chain order in every preset of a set: high-pass, correction EQ (none in "Uncorrected"), LEVEL-MATCH GAIN, safety limiter. Its slot is
 *    "directly before the first safety_limiter, at the end when the chain has none" ([slot]).
 *
 * How the app recognises it: see [DspEditor.locateGain] (the rule is documented there).
 */
object LevelGain {
    const val MIN_DB = -60.0
    const val MAX_DB = 0.0
    const val TYPE = "gain"

    /** [db] as the value to store: refuses NaN/infinity, a boost (above 0 dB) and anything below [MIN_DB]; -0.0 and rounding dust become 0.0. */
    fun checked(db: Double): Double {
        require(!db.isNaN() && !db.isInfinite()) { "The level-match gain must be a number." }
        require(db <= MAX_DB + 1e-9) { "The level-match gain only cuts: it must be 0 dB or lower (got $db dB)." }
        require(db >= MIN_DB) { "The level-match gain must be at least $MIN_DB dB (got $db dB)." }
        return if (db > MAX_DB || kotlin.math.abs(db) < 1e-12) 0.0 else db
    }

    /** [db] forced into the allowed range (a NaN becomes 0 dB): for callers that prefer clamping a measured value to refusing it. */
    fun clampDb(db: Double): Double = if (db.isNaN()) 0.0 else checked(db.coerceIn(MIN_DB, MAX_DB))

    /** The filter as the server stores it (field order of the dataclass: enabled, type, gain). */
    fun filterJson(enabled: Boolean, gainDb: Double): JsonObject = buildJsonObject {
        put("enabled", enabled); put("type", TYPE); put("gain", checked(gainDb))
    }

    fun isGain(e: JsonElement?): Boolean = typeOf(e) == TYPE

    /** Where the app's gain belongs in [filters]: directly before the first safety_limiter, else at the end. */
    fun slot(filters: List<JsonElement>): Int =
        filters.indexOfFirst { typeOf(it) == "safety_limiter" }.takeIf { it >= 0 } ?: filters.size

    /** The gain filter sitting in the slot (the one directly before the first limiter, or the last filter when there is no limiter), else null. */
    fun indexIn(filters: List<JsonElement>): Int? = (slot(filters) - 1).takeIf { it >= 0 && isGain(filters[it]) }

    fun filtersOf(config: JsonObject): List<JsonElement> = (config["filters"] as? JsonArray)?.toList() ?: emptyList()

    /** What the gain filter in [config]'s slot holds (a preset's stored level-match value), or null when the slot has none. */
    fun stateIn(config: JsonObject): LevelGainState? {
        val fl = filtersOf(config)
        val i = indexIn(fl) ?: return null
        return stateOf(i, fl[i] as JsonObject)
    }

    fun stateOf(index: Int, filter: JsonObject) = LevelGainState(
        index, (filter["enabled"] as? JsonPrimitive)?.booleanOrNull != false, (filter["gain"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
    )

    /**
     * [config] with the gain filter of the slot set to ([enabled], [gainDb]) (inserted at the slot when there is none). [at] names the filter
     * to change instead of the one in the slot; with [replaceSlot] false a new filter is inserted at the slot even when a gain filter stands
     * there (it is not the app's: a live chain's own gain filter is never overwritten). Everything else, including the other keys of the changed filter, stays as it was. Returns the
     * config and the filter's index.
     */
    fun place(config: JsonObject, enabled: Boolean, gainDb: Double, at: Int? = null, replaceSlot: Boolean = true): Pair<JsonObject, Int> {
        val fl = filtersOf(config).toMutableList()
        val value = JsonPrimitive(checked(gainDb))
        val idx = at ?: if (replaceSlot) indexIn(fl) else null
        val index: Int
        if (idx != null) {
            val old = fl[idx] as JsonObject
            fl[idx] = JsonObject(old.toMutableMap().apply { put("enabled", JsonPrimitive(enabled)); put("type", JsonPrimitive(TYPE)); put("gain", value) })
            index = idx
        } else {
            index = slot(fl); fl.add(index, filterJson(enabled, gainDb))
        }
        return JsonObject(config.toMutableMap().apply { put("filters", JsonArray(fl)) }) to index
    }

    private fun typeOf(e: JsonElement?): String? = ((e as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
}
