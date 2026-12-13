package app.roomeq.android.engine

import app.roomeq.android.ma.JsonCanon
import app.roomeq.android.ma.LevelGain
import app.roomeq.android.ma.PresetSetEntry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** One preset of a set as the watcher compares it: its id and a hash of its content WITHOUT the level-match gain (a match writes only that). */
data class SetMember(val presetId: String, val name: String, val contentHash: String)

/** A speaker's preset set at one moment. */
class SetSnapshot(val members: List<SetMember>) {
    val size: Int get() = members.size

    companion object {
        fun of(entries: List<PresetSetEntry>): SetSnapshot = SetSnapshot(entries.map { SetMember(it.presetId, it.name, contentHash(it.preset.config)) })

        /** Hash of a preset's config with the app's gain filter (the one in its slot) replaced by a fixed "off, 0 dB" and the preset id ignored. */
        fun contentHash(config: JsonObject): String {
            val fl = LevelGain.filtersOf(config)
            val i = LevelGain.indexIn(fl)
            val neutral = if (i == null) config else JsonObject(config.toMutableMap().apply {
                put("filters", JsonArray(fl.toMutableList().also { it[i] = LevelGain.filterJson(false, 0.0) }))
            })
            return JsonCanon.digest(neutral, setOf("preset_id"))
        }
    }
}

/** Whether a speaker's set is level-matched. */
sealed class MatchStatus {
    /** The set has fewer than two presets: nothing to match. */
    object NotNeeded : MatchStatus()
    /** The set matches the stored match, made at [atMs]. */
    class Matched(val atMs: Long) : MatchStatus()
    /** [reason] in plain words. */
    class NeedsRematch(val reason: String) : MatchStatus()
}

/**
 * v0.4 re-match trigger. The stored match of a speaker (when it was made and which presets, with which content, it covered) lives in a
 * [KeyValuePort]. A set whose membership or whose preset content (other than the level-match gain) changed since is "needs re-match";
 * [needsRematch] compares two snapshots (a curve applied or added, a preset deleted), [status] compares the set with the stored match.
 * The UI calls the flow itself: [onSetChanged] only decides and, when a re-match is due, starts it through the injected runner.
 */
class PresetSetWatcher(private val port: KeyValuePort, private val zone: TimeZone = TimeZone.getDefault()) {

    /** Stores that [set] was matched at [atMs] (call after the gains were saved: [LevelMatchFlow.save] does). */
    fun recordMatch(playerId: String, set: SetSnapshot, atMs: Long) {
        port.put(key(playerId), buildJsonObject {
            put("at_ms", atMs)
            put("members", buildJsonArray { set.members.forEach { m -> add(buildJsonObject { put("id", m.presetId); put("name", m.name); put("hash", m.contentHash) }) } })
        }.toString())
    }

    fun forget(playerId: String) = port.remove(key(playerId))

    /** The stored match, or null. */
    fun stored(playerId: String): Pair<Long, SetSnapshot>? = port.get(key(playerId))?.let { text ->
        runCatching {
            val o = Json.parseToJsonElement(text).jsonObject
            (o["at_ms"] as JsonPrimitive).longOrNull!! to SetSnapshot(o["members"]!!.jsonArray.map { e ->
                val m = e.jsonObject; SetMember((m["id"] as JsonPrimitive).content, (m["name"] as? JsonPrimitive)?.contentOrNull ?: "", (m["hash"] as JsonPrimitive).content)
            })
        }.getOrNull()
    }

    /** The set now against the stored match. A set that was never matched needs a match as soon as it has two presets. */
    fun status(playerId: String, current: SetSnapshot): MatchStatus {
        if (current.size < 2) return MatchStatus.NotNeeded
        val (at, was) = stored(playerId) ?: return MatchStatus.NeedsRematch("the presets were never matched")
        return changeReason(was, current)?.let { MatchStatus.NeedsRematch(it) } ?: MatchStatus.Matched(at)
    }

    /** True when going from [before] to [after] needs a re-match (membership changed, or a preset's content did). A set under two presets needs none. */
    fun needsRematch(before: SetSnapshot, after: SetSnapshot): Boolean = after.size >= 2 && changeReason(before, after) != null

    /**
     * A curve was applied or added to the set, or a set preset was deleted: when that needs a re-match, [runner] is called with [playerId] (the
     * UI starts [LevelMatchFlow] there) and true is returned. An exception of the runner propagates; the stored match is not touched, so the status stays "needs re-match".
     */
    fun onSetChanged(playerId: String, before: SetSnapshot, after: SetSnapshot, runner: (String) -> Unit): Boolean {
        if (!needsRematch(before, after)) return false
        runner(playerId)
        return true
    }

    /** "Matched at 3:41 PM" or "Needs re-match" (the UI adds [MatchStatus.NeedsRematch.reason] where there is room). */
    fun statusText(s: MatchStatus): String = when (s) {
        MatchStatus.NotNeeded -> "Only one preset: nothing to match"
        is MatchStatus.Matched -> "Matched at " + SimpleDateFormat("h:mm a", Locale.US).apply { timeZone = zone }.format(s.atMs).replace(' ', '\u00A0')
        is MatchStatus.NeedsRematch -> "Needs a level match"
    }

    private fun changeReason(was: SetSnapshot, now: SetSnapshot): String? {
        val before = was.members.associateBy { it.presetId }; val after = now.members.associateBy { it.presetId }
        val added = after.keys - before.keys; val removed = before.keys - after.keys
        if (added.isNotEmpty()) return "a preset was added to the set (${added.joinToString { after.getValue(it).name }})"
        if (removed.isNotEmpty()) return "a preset was deleted from the set (${removed.joinToString { before.getValue(it).name }})"
        val changed = after.keys.filter { after.getValue(it).contentHash != before.getValue(it).contentHash }
        if (changed.isNotEmpty()) return "a preset of the set changed (${changed.joinToString { after.getValue(it).name }})"
        return null
    }

    private fun key(playerId: String) = "levelmatch.$playerId"
}
