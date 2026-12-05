package app.roomeq.android.engine

import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.JsonCanon
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** Result of comparing the speaker's DSP chain now with the chain a session was measured through. */
class StaleResult(val stale: Boolean, val diffs: List<String>) {
    /** The warning shown before Apply from an old session. */
    fun message(speaker: String): String =
        "$speaker's other EQ changed since this measurement (${diffs.joinToString("; ")}); the result may be wrong. Measure again or apply anyway."
}

/**
 * Before Apply from an old session: has anything in the speaker's chain OTHER than this app's own filter changed since the
 * measurement? Compared: the global enabled flag, input/output gain, and every other filter in order (its type, its enabled flag,
 * its bands, preamp, limiter ceiling, ...). This app's own filter is left out on both sides (it is what Apply writes).
 */
object StaleGuard {
    fun check(editor: DspEditor, playerId: String, stored: JsonObject?, storedOursIndex: Int?, live: JsonObject): StaleResult {
        if (stored == null) return StaleResult(true, listOf("this session has no record of the DSP chain it was measured through"))
        val liveOurs = editor.locate(playerId, live, resolve = false)
        val a = others(editor, stored, storedOursIndex)
        val b = others(editor, live, liveOurs)
        val diffs = ArrayList<String>()
        for (k in setOf("enabled", "input_gain", "output_gain")) {
            if (!JsonCanon.equivalent(stored[k], live[k])) diffs += "DSP ${k.replace('_', ' ')}: ${text(stored[k])} -> ${text(live[k])}"
        }
        // any other top-level key (not the filters, not the preset marker)
        for (k in (stored.keys + live.keys) - setOf("enabled", "input_gain", "output_gain", "filters", "preset_id")) {
            if (!JsonCanon.equivalent(stored[k], live[k])) diffs += "$k changed"
        }
        if (a.size != b.size) diffs += "${a.size} other filter(s) then, ${b.size} now"
        val n = minOf(a.size, b.size)
        // same filters in another order?
        val order = (0 until n).filter { !JsonCanon.equivalent(a[it], b[it]) }
        if (order.isNotEmpty() && a.size == b.size && sameSet(a, b)) diffs += "the other filters are in a different order"
        else for (i in order) diffs += describe(i, a[i], b[i])
        return StaleResult(diffs.isNotEmpty(), diffs)
    }

    private fun others(editor: DspEditor, cfg: JsonObject, ours: Int?): List<JsonElement> =
        editor.filters(cfg).filterIndexed { i, _ -> i != ours }.map { sortBands(it) }

    /** v0.2.8: a parametric_eq filter's bands compare as a set sorted by frequency (the same bands in another order are not a change). */
    private fun sortBands(f: JsonElement): JsonElement {
        val o = f as? JsonObject ?: return f
        val bands = o["bands"] as? JsonArray ?: return f
        if ((o["type"] as? JsonPrimitive)?.contentOrNull != "parametric_eq") return f
        fun d(e: JsonElement, k: String) = ((e as? JsonObject)?.get(k) as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val sorted = bands.sortedWith(compareBy<JsonElement>({ d(it, "frequency") }, { d(it, "gain") }, { d(it, "q") }))
        return JsonObject(o + ("bands" to JsonArray(sorted)))
    }

    private fun sameSet(a: List<JsonElement>, b: List<JsonElement>): Boolean {
        val rest = b.toMutableList()
        for (x in a) { val i = rest.indexOfFirst { JsonCanon.equivalent(x, it) }; if (i < 0) return false; rest.removeAt(i) }
        return true
    }

    private fun typeOf(e: JsonElement) = (e as? JsonObject)?.get("type")?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "?"
    private fun text(e: JsonElement?) = (e as? JsonPrimitive)?.contentOrNull ?: "none"

    private fun describe(pos: Int, a: JsonElement, b: JsonElement): String {
        val ta = typeOf(a); val tb = typeOf(b)
        val where = "filter ${pos + 1} (${if (ta == tb) ta else "$ta -> $tb"})"
        if (ta != tb) return "$where replaced"
        val x = a as? JsonObject ?: return "$where changed"
        val y = b as? JsonObject ?: return "$where changed"
        val parts = ArrayList<String>()
        if (!JsonCanon.equivalent(x["enabled"], y["enabled"])) parts += "enabled ${text(x["enabled"])} -> ${text(y["enabled"])}"
        for (k in listOf("preamp", "ceiling")) if (!JsonCanon.equivalent(x[k], y[k])) parts += "$k ${text(x[k])} -> ${text(y[k])}\u00A0dB"
        if (!JsonCanon.equivalent(x["bands"], y["bands"])) {
            val bx = (x["bands"] as? JsonArray)?.size ?: 0; val by = (y["bands"] as? JsonArray)?.size ?: 0
            parts += if (bx != by) "bands $bx -> $by" else "bands changed"
        }
        if (parts.isEmpty()) parts += "changed"
        return "$where: ${parts.joinToString(", ")}"
    }
}
