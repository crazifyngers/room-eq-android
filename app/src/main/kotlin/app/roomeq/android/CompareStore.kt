package app.roomeq.android

import android.content.SharedPreferences
import app.roomeq.android.engine.ComparisonRunRecord
import app.roomeq.android.engine.KeyValuePort
import app.roomeq.android.engine.LEVEL_MATCH_ATTEMPTS_KEPT
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.engine.SavedSession
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * v0.4: the engine's key-value port on SharedPreferences. Writes are synchronous ([SharedPreferences.Editor.commit]): the "comparison
 * running" marker must be on disk before the first switch, and a stored level match must not be lost by a kill right after the save.
 */
class PrefsKeyValue(private val p: SharedPreferences) : KeyValuePort {
    override fun get(key: String): String? = p.getString(key, null)
    override fun put(key: String, value: String) { check(p.edit().putString(key, value).commit()) { "Could not store \"$key\" on the phone." } }
    override fun remove(key: String) { p.edit().remove(key).commit() }
}

/**
 * Hands the records the Compare screen makes (level matches, A/B and blind runs) to the session screen of the same speaker, which owns the
 * session file: the session screen drains them when it is shown again ([SessionActivity.onResume]) and saves them in the session. A record
 * waits here (in memory) until a session of that speaker is open.
 */
object CompareBridge {
    private val levelMatches = CopyOnWriteArrayList<LevelMatchRecord>()
    private val comparisons = CopyOnWriteArrayList<ComparisonRunRecord>()

    /** Adds an attempt; the same attempt again (it began at the same moment, e.g. finished and then saved) replaces the earlier record. Newest ten per speaker. */
    @Synchronized fun add(r: LevelMatchRecord) {
        val same = levelMatches.filter { it.playerId == r.playerId && it.startedAtMs == r.startedAtMs }
        levelMatches.removeAll(same.toSet())
        levelMatches += r
        val mine = levelMatches.filter { it.playerId == r.playerId }.sortedBy { it.startedAtMs }
        mine.dropLast(LEVEL_MATCH_ATTEMPTS_KEPT).forEach { levelMatches.remove(it) }
    }

    /** The attempts of [playerId] no session holds yet, oldest first (for an export made before a session exists). */
    fun pendingFor(playerId: String): List<LevelMatchRecord> = levelMatches.filter { it.playerId == playerId }.sortedBy { it.startedAtMs }
    fun add(r: ComparisonRunRecord) { comparisons += r }
    val pending: Int get() = levelMatches.size + comparisons.size

    /** Moves the waiting records of [s]'s speaker into it; true when it took any (the caller then saves the session). */
    @Synchronized fun drainInto(s: SavedSession): Boolean {
        val lm = levelMatches.filter { it.playerId == s.playerId }
        val cmp = comparisons.filter { it.playerId == s.playerId }
        if (lm.isEmpty() && cmp.isEmpty()) return false
        lm.forEach { s.addLevelMatch(it) }; s.comparisons.addAll(cmp)
        levelMatches.removeAll(lm.toSet()); comparisons.removeAll(cmp.toSet())
        return true
    }

    fun clear() { levelMatches.clear(); comparisons.clear() }
}

/** The one-time notice that the level-match gain was found switched on and was switched off (see [app.roomeq.android.engine.LevelGainSafety]). */
object SafetyNotice {
    private val message = AtomicReference<String?>(null)
    fun post(text: String) { message.set(text) }
    /** The notice, once: the second call gets null until another is posted. */
    fun take(): String? = message.getAndSet(null)
    val waiting: Boolean get() = message.get() != null
}
