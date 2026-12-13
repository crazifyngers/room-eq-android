package app.roomeq.android

import android.content.SharedPreferences
import app.roomeq.android.engine.ComparisonRunRecord
import app.roomeq.android.engine.KeyValuePort
import app.roomeq.android.engine.LEVEL_MATCH_ATTEMPTS_KEPT
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.engine.PendingCompareStore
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
 * waits here until a session of that speaker is open. Once [attach]ed to a [PendingCompareStore] the waiting records are also kept on disk
 * (app-private, one file per speaker), so they survive the app being closed; without one (JVM tests) they live in memory only.
 */
object CompareBridge {
    private val levelMatches = CopyOnWriteArrayList<LevelMatchRecord>()
    private val comparisons = CopyOnWriteArrayList<ComparisonRunRecord>()
    private var store: PendingCompareStore? = null

    /** What a session has taken ([drainInto]) but its file does not hold yet: it stays on disk until [commit], and returns to waiting on [release]. */
    private class Taken(val playerId: String, val levelMatches: List<LevelMatchRecord>, val comparisons: List<ComparisonRunRecord>)
    private val taken = LinkedHashMap<String, Taken>()

    /** The text of the last failed write to disk, or null; a failed write never stops a comparison (the record stays in memory). */
    @Volatile var lastStoreError: String? = null
        private set

    /** Starts keeping records in [s] and loads what an earlier run left there (it joins anything already waiting in memory). */
    @Synchronized fun attach(s: PendingCompareStore?) {
        store = s
        if (s == null) return
        for ((pid, p) in runCatching { s.readAll() }.getOrDefault(emptyMap())) {
            p.levelMatches.forEach { r -> if (levelMatches.none { it.playerId == pid && it.startedAtMs == r.startedAtMs }) levelMatches += r }
            p.comparisons.forEach { r -> if (comparisons.none { it.playerId == pid && it.startedAtMs == r.startedAtMs && it.kind == r.kind }) comparisons += r }
        }
    }

    /** Rewrites the file of [playerId]: the waiting records and the ones a session has taken but not saved yet. True when it was written (or there is no store). */
    private fun persist(playerId: String): Boolean {
        val s = store ?: return true
        val heldLm = taken.values.filter { it.playerId == playerId }.flatMap { it.levelMatches }
        val heldCmp = taken.values.filter { it.playerId == playerId }.flatMap { it.comparisons }
        return runCatching {
            s.write(playerId, (levelMatches.filter { it.playerId == playerId } + heldLm).sortedBy { it.startedAtMs }, comparisons.filter { it.playerId == playerId } + heldCmp)
        }.onFailure { lastStoreError = it.message ?: it.javaClass.simpleName }.onSuccess { lastStoreError = null }.isSuccess
    }

    /**
     * Adds an attempt; the same attempt again (it began at the same moment, e.g. finished and then saved) replaces the earlier record. Newest ten per speaker.
     * True when the record is also on disk (or no store is attached); false when the write failed: the record is then kept in memory only, until the app closes.
     */
    @Synchronized fun add(r: LevelMatchRecord): Boolean {
        val same = levelMatches.filter { it.playerId == r.playerId && it.startedAtMs == r.startedAtMs }
        levelMatches.removeAll(same.toSet())
        levelMatches += r
        val mine = levelMatches.filter { it.playerId == r.playerId }.sortedBy { it.startedAtMs }
        mine.dropLast(LEVEL_MATCH_ATTEMPTS_KEPT).forEach { levelMatches.remove(it) }
        return persist(r.playerId)
    }

    /** The attempts of [playerId] no session holds yet, oldest first (for an export made before a session exists). */
    fun pendingFor(playerId: String): List<LevelMatchRecord> = levelMatches.filter { it.playerId == playerId }.sortedBy { it.startedAtMs }

    /** Adds an A/B or blind run; same return as the level-match [add]. A run that began at the same moment is replaced; the newest [COMPARISON_RUNS_KEPT] per speaker are kept. */
    @Synchronized fun add(r: ComparisonRunRecord): Boolean {
        comparisons.removeAll(comparisons.filter { it.playerId == r.playerId && it.startedAtMs == r.startedAtMs && it.kind == r.kind }.toSet())
        comparisons += r
        val mine = comparisons.filter { it.playerId == r.playerId }.sortedBy { it.startedAtMs }
        mine.dropLast(COMPARISON_RUNS_KEPT).forEach { comparisons.remove(it) }
        return persist(r.playerId)
    }
    val pending: Int get() = levelMatches.size + comparisons.size

    /**
     * Moves the waiting records of [s]'s speaker into it; true when it took any (the caller then saves the session). The records stay on disk
     * until [commit] says the session file holds them, so a failed save or a killed app loses nothing.
     */
    @Synchronized fun drainInto(s: SavedSession): Boolean {
        val lm = levelMatches.filter { it.playerId == s.playerId }
        val cmp = comparisons.filter { it.playerId == s.playerId }
        if (lm.isEmpty() && cmp.isEmpty()) return false
        lm.forEach { s.addLevelMatch(it) }; s.comparisons.addAll(cmp)
        levelMatches.removeAll(lm.toSet()); comparisons.removeAll(cmp.toSet())
        val before = taken[s.id]
        taken[s.id] = Taken(s.playerId, (before?.levelMatches.orEmpty()) + lm, (before?.comparisons.orEmpty()) + cmp)
        return true
    }

    /** The session [sessionId] was written with the records it took: they are only in its file now, so the copy on disk goes. */
    @Synchronized fun commit(sessionId: String) {
        val t = taken.remove(sessionId) ?: return
        persist(t.playerId)
    }

    /** The session [sessionId] went away without being written: its records wait again (they are still on disk). */
    @Synchronized fun release(sessionId: String) {
        val t = taken.remove(sessionId) ?: return
        t.levelMatches.forEach { r -> if (levelMatches.none { it.playerId == r.playerId && it.startedAtMs == r.startedAtMs }) levelMatches += r }
        t.comparisons.forEach { r -> if (comparisons.none { it.playerId == r.playerId && it.startedAtMs == r.startedAtMs && it.kind == r.kind }) comparisons += r }
    }

    /** Forgets every waiting record, in memory and on disk. */
    @Synchronized fun clear() {
        val players = (levelMatches.map { it.playerId } + comparisons.map { it.playerId } + taken.values.map { it.playerId }).toSet()
        levelMatches.clear(); comparisons.clear(); taken.clear()
        players.forEach { persist(it) }
    }
}

/** The newest A/B and blind runs kept waiting per speaker (the same cap as the level matches). */
const val COMPARISON_RUNS_KEPT = LEVEL_MATCH_ATTEMPTS_KEPT

/** The one-time notice that the level-match gain was found switched on and was switched off (see [app.roomeq.android.engine.LevelGainSafety]). */
object SafetyNotice {
    private val message = AtomicReference<String?>(null)
    fun post(text: String) { message.set(text) }
    /** The notice, once: the second call gets null until another is posted. */
    fun take(): String? = message.getAndSet(null)
    val waiting: Boolean get() = message.get() != null
}
