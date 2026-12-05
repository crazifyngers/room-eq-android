package app.roomeq.android.ma

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * v0.3.1: a player's `output_channels` setting (Music Assistant 2.10.15 constants.py:451-464 CONF_ENTRY_OUTPUT_CHANNELS: stereo | left | right |
 * mono, default "stereo", advanced). The stream uses the rendering player's own value, else its parent's, else "stereo"
 * (controllers/streams/audio.py:4668-4682). A mono speaker left at the default also reads "stereo", so the value alone cannot tell a
 * left/right pair from one box: the app asks the user then (stereo-design.md section 2).
 */
object PlayerChannels {
    const val STEREO = "stereo"
    const val LEFT = "left"
    const val RIGHT = "right"
    const val MONO = "mono"
    val VALUES = listOf(STEREO, LEFT, RIGHT, MONO)

    /** The value from a `config/players/get` result (the user's value, else the entry's default); null when the entry is missing. */
    fun fromConfig(config: JsonObject?): String? {
        val e = (config?.get("values") as? JsonObject)?.get("output_channels") as? JsonObject ?: return null
        val v = e["value"]?.takeIf { it !is JsonNull } ?: e["default_value"]?.takeIf { it !is JsonNull }
        return (v as? JsonPrimitive)?.contentOrNull?.lowercase()
    }

    /** True when the player plays two sides (only "stereo"; a missing entry counts as MA's default, "stereo"). */
    fun isStereo(value: String?): Boolean = (value ?: STEREO) == STEREO
}
