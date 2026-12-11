package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * How undo entries are written to the phone's preferences and read back. Pure JSON, so it is tested on the host.
 *
 * Entry: `{"label":..., "t":<millis>, "config":{...}}` as v0.2.1 and earlier wrote it, plus `"own":true` and, when the config held a
 * filter of this app, `"fp":{"i":<index>,"h":"<hash>"}` (v0.2.2). An entry without `own` is read as [DspSnapshot.ownershipKnown] = false.
 */
object SnapshotCodec {
    const val MAX_PER_PLAYER = 20

    fun encode(snapshots: List<DspSnapshot>): String = JsonArray(snapshots.takeLast(MAX_PER_PLAYER).map { s ->
        buildJsonObject {
            put("label", s.label); put("t", s.takenAtMillis); put("config", s.config)
            s.written?.let { put("w", it) }
            if (s.ownershipKnown) {
                put("own", true)
                s.fingerprint?.let { fp -> put("fp", buildJsonObject { put("i", fp.filterIndex); put("h", fp.hash) }) }
                s.hpFingerprint?.let { fp -> put("hp", buildJsonObject { put("i", fp.filterIndex); put("h", fp.hash) }) }
            }
        }
    }).toString()

    fun decode(playerId: String, text: String): List<DspSnapshot> =
        (Json.parseToJsonElement(text) as JsonArray).map { e ->
            val o = e as JsonObject
            val own = (o["own"] as? JsonPrimitive)?.booleanOrNull == true
            val fp = (o["fp"] as? JsonObject)?.let { f ->
                val i = (f["i"] as? JsonPrimitive)?.intOrNull
                val h = (f["h"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
                if (i != null && h != null) OurFingerprint(playerId, i, h) else null
            }
            val hp = (o["hp"] as? JsonObject)?.let { f ->
                val i = (f["i"] as? JsonPrimitive)?.intOrNull
                val h = (f["h"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
                if (i != null && h != null) OurFingerprint(playerId + DspEditor.HP_SUFFIX, i, h) else null
            }
            DspSnapshot(
                playerId,
                (o["label"] as JsonPrimitive).content,
                (o["t"] as JsonPrimitive).longOrNull ?: 0L,
                o["config"] as JsonObject,
                fp,
                ownershipKnown = own,
                hpFingerprint = hp,
                written = o["w"] as? JsonObject,
            )
        }
}
