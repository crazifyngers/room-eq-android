package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * First message the server sends on connect (ServerInfoMessage, music_assistant_models/api.py).
 * 2.10.14 live: schema_version 65, min_supported_schema_version 28.
 */
data class MaServerInfo(val serverId: String, val serverVersion: String, val schemaVersion: Int, val raw: JsonObject)

/** Subset of the Player dict from players/all and players/get that the app needs. [raw] keeps the rest. */
data class MaPlayer(
    val playerId: String,
    val name: String,
    val provider: String?,
    val available: Boolean,
    val playbackState: String?,
    val syncedTo: String?,
    val groupMembers: List<String>,
    val supportedFeatures: List<String>,
    val type: String?,
    val volumeControl: String?,
    val activeSource: String?,
    val raw: JsonObject,
    /** `powered`: null when the player has no power control. */
    val powered: Boolean? = null,
    /** `volume_level` as MA sends it (an integer on 2.10.14, 0-100); null when absent. */
    val volumeLevel: Double? = null,
    val volumeMuted: Boolean? = null,
    /** `enabled`: false when the player is disabled in MA's settings (MA's default true; players/all leaves these out unless asked). */
    val enabled: Boolean = true,
    /** `hide_in_ui`: "Hide in the UI" is set for the player in MA (default false). */
    val hideInUi: Boolean = false,
    /**
     * `private`: a player MA does not offer to other clients as a playback target, set by its provider, not by the user (default false;
     * music_assistant_models 1.1.205 player.py). Older servers do not send it.
     */
    val isPrivate: Boolean = false,
) {
    /** True when MA keeps this player out of its own lists: disabled, hidden in the UI or private. The app lists it only when asked to. */
    val hiddenInMa: Boolean get() = !enabled || hideInUi || isPrivate

    /** The volume as shown to the user: "50", or "?" when MA did not report one. */
    val volumeText: String get() = volumeLevel?.let { Math.round(it).toString() } ?: "?"

    /** Throws [MaGroupedPlayerException] when MA would force this player's DSP off (see [dspForcedOffByGroup]). */
    fun requireUngrouped() {
        if (dspForcedOffByGroup) {
            throw MaGroupedPlayerException(
                playerId,
                "Player '$name' is grouped (synced_to=$syncedTo, members=$groupMembers); " +
                    "Music Assistant forces DSP off for grouped players. Ungroup it and measure again.",
            )
        }
    }

    /**
     * True when MA forces this player's DSP off or hands it to another player.
     * Read in code (server 2.10.8 music_assistant/controllers/players/controller.py:3352-3396,
     * _handle_group_dsp_change): a player that is a group member or leader of >0 children (>1 for a PlayerGroup)
     * has DSP disabled unless it advertises PlayerFeature.MULTI_DEVICE_DSP ("multi_device_dsp").
     */
    val dspForcedOffByGroup: Boolean
        get() {
            val threshold = if (type == "group") 1 else 0
            val multi = syncedTo != null || groupMembers.size > threshold
            return multi && "multi_device_dsp" !in supportedFeatures
        }

    companion object {
        fun fromJson(o: JsonObject): MaPlayer {
            fun str(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
            fun strList(k: String) = (o[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            return MaPlayer(
                playerId = str("player_id") ?: error("player without player_id"),
                name = str("name") ?: str("display_name") ?: str("player_id")!!,
                provider = str("provider"),
                available = (o["available"] as? JsonPrimitive)?.booleanOrNull ?: false,
                playbackState = str("playback_state") ?: str("state"),
                syncedTo = str("synced_to"),
                groupMembers = strList("group_members"),
                supportedFeatures = strList("supported_features"),
                type = str("type"),
                volumeControl = str("volume_control"),
                activeSource = str("active_source"),
                raw = o,
                powered = (o["powered"] as? JsonPrimitive)?.booleanOrNull,
                volumeLevel = (o["volume_level"] as? JsonPrimitive)?.doubleOrNull,
                volumeMuted = (o["volume_muted"] as? JsonPrimitive)?.booleanOrNull,
                // each with MA's default when the key is absent (an older server)
                enabled = (o["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
                hideInUi = (o["hide_in_ui"] as? JsonPrimitive)?.booleanOrNull ?: false,
                isPrivate = (o["private"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }
    }
}

/** A saved MA DSP preset (DSPConfigPreset, music_assistant_models/dsp.py: name, config, preset_id). */
data class MaDspPreset(val name: String, val presetId: String?, val config: JsonObject) {
    companion object {
        fun fromJson(o: JsonObject) = MaDspPreset(
            name = o["name"]!!.jsonPrimitive.content,
            presetId = (o["preset_id"] as? JsonPrimitive)?.contentOrNull,
            config = o["config"]!!.jsonObject,
        )
    }
}

internal fun JsonElement.asObjectList(): List<JsonObject> = jsonArray.map { it.jsonObject }
