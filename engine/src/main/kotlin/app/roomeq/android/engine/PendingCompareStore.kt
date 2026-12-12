package app.roomeq.android.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * The records the Compare screen makes (level matches, A/B and blind runs) that no session holds yet, kept on disk (app-private) one file per
 * speaker, so they survive the app being closed. The file is the `comparison` section of a session file ([ComparisonJson]) plus the player id.
 * A file is rewritten after every change and deleted when its speaker has nothing waiting. A damaged or foreign file reads as nothing waiting.
 */
class PendingCompareStore(private val dir: File) {
    class Pending(val levelMatches: List<LevelMatchRecord>, val comparisons: List<ComparisonRunRecord>)

    private fun file(playerId: String) = File(dir, "pending-" + MessageDigest.getInstance("SHA-256").digest(playerId.toByteArray()).take(8).joinToString("") { "%02x".format(it) } + ".json")

    @Synchronized fun write(playerId: String, levelMatches: List<LevelMatchRecord>, comparisons: List<ComparisonRunRecord>) {
        val f = file(playerId)
        if (levelMatches.isEmpty() && comparisons.isEmpty()) { f.delete(); return }
        dir.mkdirs()
        val text = SessionFile.noNonFinite(buildJsonObject {
            put("format", FORMAT); put("player_id", playerId)
            put("comparison", ComparisonJson.section(levelMatches, comparisons))
        }).toString()
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(text)
        check(tmp.renameTo(f)) { "Could not store the Compare records on the phone." }
    }

    /** What waits for [playerId]; empty when nothing was stored or the file cannot be read. */
    @Synchronized fun read(playerId: String): Pending = readFile(file(playerId), playerId)

    /** Every speaker's waiting records: player id to what waits. Files that cannot be read are skipped. */
    @Synchronized fun readAll(): Map<String, Pending> {
        val out = LinkedHashMap<String, Pending>()
        dir.listFiles { f -> f.isFile && f.name.startsWith("pending-") && f.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
            val pid = runCatching { Json.parseToJsonElement(f.readText()).jsonObject["player_id"]?.let { (it as? JsonPrimitive)?.contentOrNull } }.getOrNull() ?: return@forEach
            val p = readFile(f, pid)
            if (p.levelMatches.isNotEmpty() || p.comparisons.isNotEmpty()) out[pid] = p
        }
        return out
    }

    private fun readFile(f: File, playerId: String): Pending {
        if (!f.isFile) return Pending(emptyList(), emptyList())
        val o: JsonObject = runCatching { Json.parseToJsonElement(f.readText()).jsonObject }.getOrNull() ?: return Pending(emptyList(), emptyList())
        if ((o["format"] as? JsonPrimitive)?.contentOrNull != FORMAT || (o["player_id"] as? JsonPrimitive)?.contentOrNull != playerId) return Pending(emptyList(), emptyList())
        val lm = ArrayList<LevelMatchRecord>(); val runs = ArrayList<ComparisonRunRecord>()
        ComparisonJson.read(o["comparison"] as? JsonObject, lm, runs)
        return Pending(lm.filter { it.playerId == playerId }, runs.filter { it.playerId == playerId })
    }

    companion object { const val FORMAT = "room-eq-pending-compare-1" }
}
