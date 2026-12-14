package app.roomeq.android.ma

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The one Music Assistant connection of the app. A [MaClient] is a single socket and is dead for good once MA (or the
 * network) closed it, so nothing may hold on to a client: ask [connected] every time. It hands out the live client, or
 * opens a new one (new socket + auth) when there is none or its socket is no longer open.
 *
 * Holding on to the first client forever fails once MA closes the socket (it closes sockets that miss its 25 s heartbeat, and a
 * backgrounded app is frozen): every call hangs until its 30 s timeout and the failure is hidden.
 *
 * Retry policy (only for connection failures, [MaConnectionException]; a server error such as an unknown player is
 * never retried):
 *  - idempotent reads and stop/clear: [idempotent] reconnects and runs the call once more;
 *  - everything else (play_media, DSP saves, preset saves): never repeated here. Callers decide how to verify first.
 *
 * Every connect, reconnect, lost socket and retry is reported to [onEvent] (plain text, no timestamp: the receiver
 * stamps it). The token is never part of an event.
 */
class MaConnection private constructor(
    private val factory: (() -> MaClient)?,
    initial: MaClient?,
    private val onEvent: (String) -> Unit,
) {
    constructor(
        urlProvider: () -> String,
        tokenProvider: () -> String?,
        http: OkHttpClient = MaClient.defaultHttp(),
        timeoutMs: Long = 30_000,
        onEvent: (String) -> Unit = {},
    ) : this(
        factory = {
            val token = tokenProvider() ?: throw IllegalStateException("No Music Assistant token stored yet.")
            MaClient(urlProvider(), token, http, timeoutMs)
        },
        initial = null,
        onEvent = onEvent,
    )

    @Volatile private var current: MaClient? = initial
    private class Sub(val events: Set<String>, val objectId: String?, val fn: (JsonObject) -> Unit) {
        fun wants(e: String, o: String?) = e in events && (objectId == null || objectId == o)
    }
    private val eventListeners = CopyOnWriteArrayList<Sub>()

    /**
     * Server events ({"event","object_id","data"}) of the live connection, also after a reconnect, of the types in [events] and only
     * for [objectId] when it is given. MA sends every event to every authenticated socket; an event no listener wants is dropped
     * unparsed by the socket (see [MaClient]). Called on the socket's reader thread.
     */
    fun addEventListener(events: Set<String>, objectId: String?, l: (JsonObject) -> Unit) { eventListeners += Sub(events, objectId, l) }

    /** [MaClient.PLAYER_EVENTS] of every player. */
    fun addEventListener(l: (JsonObject) -> Unit) = addEventListener(MaClient.PLAYER_EVENTS, null, l)

    fun removeEventListener(l: (JsonObject) -> Unit) { eventListeners.removeAll { it.fn === l } }

    /** Number of registered event listeners (for the heap report). */
    val eventListenerCount: Int get() = eventListeners.size

    /** Traffic of the live connection (null before the first connect). */
    fun stats(): MaTrafficStats? = current?.stats()

    /** Server info of the live connection (null before the first connect). */
    @Volatile var serverInfo: MaServerInfo? = initial?.serverInfo
        private set

    /** Number of connections opened so far; changes whenever a new client replaced the old one. */
    @Volatile var generation: Int = if (initial != null) 1 else 0
        private set

    /** False for [fixed] connections, which cannot open a new socket. */
    val canReconnect: Boolean get() = factory != null

    /** True while the current client's socket is open. Does not connect. */
    val isOpen: Boolean get() = current?.isOpen == true

    /** The current client if its socket is open, else null. Does not connect. */
    fun openClientOrNull(): MaClient? = current?.takeIf { it.isOpen }

    /**
     * The live client; (re)connects when there is none or its socket is not open. Blocking (up to the connect timeouts),
     * synchronized: concurrent callers wait for one reconnect instead of racing to open several sockets.
     */
    @Synchronized fun connected(): MaClient {
        val c = current
        if (c != null && (c.isOpen || factory == null)) return c
        return open(if (c == null) "first connect" else "connection lost: ${c.closedBecause ?: "socket not open"}")
    }

    /** Close the current client and open a new one. */
    @Synchronized fun reconnect(reason: String): MaClient = open(reason)

    /** After [failed] broke: use the client another thread already opened meanwhile if it is live, else reconnect. */
    @Synchronized fun reconnectAfterFailure(failed: MaClient, reason: String): MaClient {
        val c = current
        if (c != null && c !== failed && c.isOpen) return c
        return open(reason)
    }

    @Synchronized fun close() {
        val c = current
        current = null; serverInfo = null
        if (c != null) runCatching { c.close() }
    }

    private fun open(reason: String): MaClient {
        val f = factory ?: throw MaConnectionException("cannot reconnect: this connection wraps one existing client")
        val old = current
        current = null; serverInfo = null
        if (old != null) runCatching { old.close() }
        val c = f()
        onEvent("MA connecting to ${MaClient.safeUrl(c.wsUrl)} ($reason)")
        c.addCloseListener { why -> if (current === c) onEvent("MA socket lost: $why") }
        c.addEventSub(MaClient.EventSub({ e, o -> eventListeners.any { it.wants(e, o) } }) { o ->
            val e = (o["event"] as? JsonPrimitive)?.contentOrNull
            val id = (o["object_id"] as? JsonPrimitive)?.contentOrNull
            if (e != null) eventListeners.forEach { s -> if (s.wants(e, id)) runCatching { s.fn(o) } }
        })
        try {
            val info = c.connect()
            current = c; serverInfo = info; generation++
            val who = (c.user?.get("username") as? JsonPrimitive)?.contentOrNull
            onEvent("MA connected: server ${info.serverVersion}, schema ${info.schemaVersion}${if (who != null) ", user $who" else ""}")
            return c
        } catch (e: Exception) {
            runCatching { c.close() }
            onEvent("MA connect failed: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    /**
     * Runs [block] on the live client. If it fails with a connection error (socket closed, send failed, timeout), reconnects
     * and runs it once more; a second failure propagates. Only for calls that are safe to repeat.
     */
    fun <T> idempotent(label: String, block: (MaClient) -> T): T {
        val c = connected()
        try {
            return block(c)
        } catch (e: MaConnectionException) {
            if (!canReconnect) throw e
            onEvent("MA $label failed: ${e.message}; reconnecting and retrying once")
            return block(reconnectAfterFailure(c, "$label failed"))
        }
    }

    /**
     * Sets the player's volume: ONE call, never retried after a connection error (a lost answer could mean the volume changed; the caller
     * reads the player back to see). Reconnects first when the socket is already known to be dead.
     */
    fun setVolume(playerId: String, level: Int) = connected().setVolume(playerId, level)

    // ---- idempotent reads and stop/clear, with the retry above -----------------------------------------

    fun players(): List<MaPlayer> = idempotent("players/all") { it.players() }
    fun player(playerId: String): MaPlayer = idempotent("players/get") { it.player(playerId) }
    fun queue(queueId: String): JsonObject? = idempotent("player_queues/get") { it.queue(queueId) }
    fun getDsp(playerId: String): JsonObject = idempotent("config/players/dsp/get") { it.getDsp(playerId) }
    fun playerConfig(playerId: String): JsonObject = idempotent("config/players/get") { it.playerConfig(playerId) }
    fun getPresets(): List<MaDspPreset> = idempotent("config/dsp_presets/get") { it.getPresets() }
    fun queueItems(queueId: String, limit: Int = 1, offset: Int = 0): List<JsonObject> = idempotent("player_queues/items") { it.queueItems(queueId, limit, offset) }
    fun pauseQueue(queueId: String) = idempotent("player_queues/pause") { it.pauseQueue(queueId) }
    /** One call, never retried after a connection error (the caller reads the player back). */
    fun resumeQueue(queueId: String) = connected().resumeQueue(queueId)
    fun stop(queueId: String) = idempotent("player_queues/stop") { it.stop(queueId) }
    fun clearQueue(queueId: String) = idempotent("player_queues/clear") { it.clearQueue(queueId) }

    companion object {
        /**
         * Wraps one already connected client. It never reconnects and never retries: for tests and callers that manage the
         * client themselves.
         */
        fun fixed(client: MaClient): MaConnection = MaConnection(null, client, {})
    }
}