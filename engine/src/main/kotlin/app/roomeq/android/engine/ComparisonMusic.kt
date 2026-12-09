package app.roomeq.android.engine

import app.roomeq.android.ma.MaConnection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * What the speaker's own Music Assistant queue is doing. A/B and blind ABX never play a test sound: they listen to this queue
 * (pink noise is for the level match only).
 */
enum class MusicKind {
    /** The player is playing: the comparison switches the DSP while it goes on. */
    PLAYING,
    /** Paused, or idle, with items in the queue: the screen shows what is queued and a Play button resumes it. */
    QUEUED,
    /** Nothing in the queue: the screen asks the user to start music first. */
    EMPTY,
}

class MusicState(val kind: MusicKind, val title: String? = null, val artist: String? = null, val items: Int = 0) {
    /** "Title - Artist", "Title" or null. */
    val label: String? get() = title?.let { t -> if (artist.isNullOrBlank()) t else "$t \u2013 $artist" }
}

/** The queue of the speaker under comparison. Calls block; the app calls them from its worker. */
interface MusicPort {
    fun read(playerId: String): MusicState
    /** Resume the queue (what the Play button does). */
    fun resume(playerId: String)
    fun pause(playerId: String)
}

/** The comparison cannot start: the speaker's queue is empty. [message] is shown as is. */
class NoMusicException(message: String) : IllegalStateException(message)

object ComparisonMusicText {
    fun startSomeMusic(speaker: String) = "Start some music on $speaker in Music Assistant, then come back"
}

/**
 * Music Assistant implementation (queue_id == player_id for the speakers this app drives). Reads players/get for the state and
 * player_queues/get (+ player_queues/items when the queue does not carry its current item) for what is queued; resume is
 * player_queues/resume, which restarts the same item at the position it was parked at (see ComparisonController).
 */
class MaMusicPort(private val conn: MaConnection) : MusicPort {
    override fun read(playerId: String): MusicState {
        val playing = conn.player(playerId).playbackState == "playing"
        val q = conn.queue(playerId)
        val count = (q?.get("items") as? JsonPrimitive)?.intOrNull ?: (q?.get("items") as? JsonArray)?.size ?: 0
        if (count <= 0) return MusicState(MusicKind.EMPTY)
        val item = (q?.get("current_item") as? JsonObject)
            ?: conn.queueItems(playerId, 1, (q?.get("current_index") as? JsonPrimitive)?.intOrNull ?: 0).firstOrNull()
        val title = (item?.get("name") as? JsonPrimitive)?.contentOrNull
        val artists = ((item?.get("media_item") as? JsonObject)?.get("artists") as? JsonArray)
            ?.mapNotNull { ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull }?.filter { it.isNotBlank() }.orEmpty()
        return MusicState(if (playing) MusicKind.PLAYING else MusicKind.QUEUED, title, artists.joinToString(", ").ifEmpty { null }, count)
    }

    override fun resume(playerId: String) = conn.resumeQueue(playerId)
    override fun pause(playerId: String) = conn.pauseQueue(playerId)
}
