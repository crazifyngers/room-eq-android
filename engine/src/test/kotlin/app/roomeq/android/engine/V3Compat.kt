package app.roomeq.android.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Test helper: what a v0.2.5-v0.2.8 build wrote ("room-eq-session-3": one flat list of positions, fits and events, the compression check on
 * the first spot) made from a v4 file text, so the old-format tests keep exercising the migration the way a real old file does.
 */
object V3Compat {
    fun asV3(v4: String): String = asV3Object(v4).toString()

    fun asV3Object(v4: String): JsonObject {
        val o = Json.parseToJsonElement(v4).jsonObject
        val root = o["root"]!!.jsonObject
        val comp = (root["compression"] as? JsonObject)
        val positions = root["positions"]!!.jsonArray.mapIndexed { i, p ->
            var po = p.jsonObject
            if (i == 0 && comp != null) {
                val m = po.toMutableMap()
                comp["result"]?.let { m["compression"] = it }
                comp["quiet_sweep"]?.let { m["quiet_sweep"] = it }
                comp["repeat_sweep"]?.let { m["repeat_sweep"] = it }
                po = JsonObject(m)
            }
            po
        }
        val fits = ArrayList<JsonElement>(); val events = ArrayList<JsonElement>()
        fun nodeParts(n: JsonObject) { fits.addAll(n["fits"]!!.jsonArray); events.addAll(n["events"]!!.jsonArray) }
        for (c in o["curves"]!!.jsonArray.map { it.jsonObject }) {
            nodeParts(c)
            (c["passes"] as? JsonArray)?.forEach { nodeParts(it.jsonObject) }
        }
        events.addAll(o["events"]!!.jsonArray)
        val sorted = events.sortedBy { (it.jsonObject["at_ms"] as JsonPrimitive).content.toLong() }
        val m = o.filterKeys { it != "root" && it != "curves" }.toMutableMap()
        m["format"] = JsonPrimitive(SessionFile.V3_FORMAT)
        m["positions"] = JsonArray(positions); m["fits"] = JsonArray(fits); m["events"] = JsonArray(sorted)
        return JsonObject(m)
    }
}
