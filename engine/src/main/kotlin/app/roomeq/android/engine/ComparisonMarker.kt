package app.roomeq.android.engine

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The persisted "a comparison is running" marker (v0.4). It is written BEFORE the first switch of a comparison or level match and cleared
 * AFTER the speaker was put back, so that [LevelGainSafety] can tell a comparison that is genuinely running in this process from one
 * a dead process left behind with the level-match gain on.
 *
 * The value is "<process token>|<player id>|<start ms>". The process token is new for every process, so a marker written by an earlier
 * run of the app never matches; a marker of this process only counts while its comparison is registered in memory ([runningHere]).
 */
class ComparisonMarker(private val port: KeyValuePort, private val processToken: String = PROCESS_TOKEN) {
    class Entry(val token: String, val playerId: String, val startedAtMs: Long)

    /** Called before the first switch. */
    fun begin(playerId: String, atMs: Long) {
        port.put(key(playerId), "$processToken|$playerId|$atMs")
        active.add(processToken + "|" + playerId)
    }

    /** Called after the speaker was restored (and only then: a failed restore leaves the marker, and the safety check finds the gain). */
    fun end(playerId: String) {
        active.remove(processToken + "|" + playerId)
        port.remove(key(playerId))
    }

    fun read(playerId: String): Entry? = port.get(key(playerId))?.split('|')?.takeIf { it.size >= 3 }?.let { Entry(it[0], it[1], it[2].toLongOrNull() ?: 0L) }

    /** True when a comparison of [playerId] is running in this process right now (its marker is ours and it has not ended). */
    fun runningHere(playerId: String): Boolean = (processToken + "|" + playerId) in active && read(playerId)?.token == processToken

    fun clearStale(playerId: String) { port.remove(key(playerId)) }

    companion object {
        /** New for every process. */
        val PROCESS_TOKEN: String = UUID.randomUUID().toString()
        private val active = ConcurrentHashMap.newKeySet<String>()
        fun key(playerId: String) = "comparison.running.$playerId"
    }
}
