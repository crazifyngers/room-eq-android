package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Music Assistant WebSocket API client (server 2.10.x, schema 65).
 *
 * Protocol, all read in server code at tag 2.10.8 (music_assistant/controllers/webserver/websocket_client.py):
 *  - on connect the server sends a ServerInfoMessage first (L130-131), no message_id;
 *  - the client's first message must be {"message_id","command":"auth","args":{"token":...}} (L212-213, 399-463);
 *    success result is {"authenticated":true,"user":{...}} and events are only sent after it (L459-466);
 *  - every other command is {"message_id","command","args"}; the answer is a SuccessResultMessage
 *    {"message_id","result","partial"} or ErrorResultMessage {"message_id","error_code","details"}
 *    (music_assistant_models/api.py); partial=true chunks of a list arrive before the final one (L286-300);
 *  - error codes: 20 AuthenticationRequired, 21 AuthenticationFailed, 22 InsufficientPermissions,
 *    23 InvalidToken (music_assistant_models/errors.py);
 *  - events are {"event","object_id","data"} (music_assistant_models/event.py) with no message_id.
 *
 * TLS only: the URL must be wss://host[:port][/ws] (https:// is accepted and rewritten to wss://).
 * ws:// and http:// are refused with [MaInsecureUrlException] before any network access.
 *
 * Events: Music Assistant sends every event to every authenticated socket, with no way to subscribe to fewer (server 2.10.15
 * webserver/websocket_client.py:554-619), and its `tasks_updated` event carries the whole task list (34 MB every 30 s measured on a
 * server with a metadata backlog). The socket ([MaSocket]) therefore reads each message's head first and only reads in full, parses and
 * delivers an event that a listener asked for (by event type and, optionally, object id); everything else is dropped unparsed while it
 * streams in. Command results are always read (up to [MAX_KEPT_MESSAGE_BYTES]). [stats] counts what was read and dropped.
 *
 * Blocking API: call it from a background thread. [http] can be injected (tests use a client that trusts a
 * test certificate).
 *
 * One instance is one connection: after the socket closed or failed ([isOpen] false) it is dead for good; open a new
 * instance (see [MaConnection], which does that and retries idempotent reads). MA closes sockets that stop answering its
 * 25 s heartbeat (a backgrounded, frozen app does), by sending a close frame: [Listener.onClosing] answers it and fails
 * everything waiting, otherwise calls would sit until their timeout.
 */
class MaClient(
    url: String,
    token: String,
    private val http: OkHttpClient = defaultHttp(),
    private val timeoutMs: Long = 30_000,
) : AutoCloseable {

    /** Dropped once the server accepted it: it is sent once per client, and a reconnect builds a new client with a fresh token. */
    private var token: String? = token

    val wsUrl: String = normaliseUrl(url)

    /** Reads and stop/clear: MA answers these in milliseconds, so a silent socket is detected after this, not after [timeoutMs]. */
    private val readTimeoutMs: Long = minOf(timeoutMs, READ_TIMEOUT_MS)

    private val json = Json { ignoreUnknownKeys = true }
    private val ids = AtomicInteger(0)
    private val pending = ConcurrentHashMap<String, Pending>()
    private val eventListeners = CopyOnWriteArrayList<EventSub>()
    private val serverInfoFuture = CompletableFuture<MaServerInfo>()

    @Volatile private var socket: MaSocket? = null
    @Volatile private var closedReason: Throwable? = null
    @Volatile private var authenticated = false
    private val closeLock = Any()
    private val closeListeners = CopyOnWriteArrayList<(String) -> Unit>()

    /** True while the socket is open and authenticated; false before [connect] and once it closed, failed or was closed by us. */
    val isOpen: Boolean get() = socket != null && authenticated && closedReason == null

    /** Why the connection stopped being usable (null while it is). */
    val closedBecause: String? get() = closedReason?.let { it.message ?: it.javaClass.simpleName }

    /** Filled by [connect]. */
    @Volatile var serverInfo: MaServerInfo? = null
        private set

    /** The `user` object from the auth result (username, role). */
    @Volatile var user: JsonObject? = null
        private set

    private class Pending(val command: String, val future: CompletableFuture<JsonElement>) {
        val partial = ArrayList<JsonElement>()
    }

    /** A listener and which events it wants: the message is parsed only when some listener's [wants] says yes. */
    internal class EventSub(val wants: (event: String, objectId: String?) -> Boolean, val fn: (JsonObject) -> Unit)

    /** Events of the types in [PLAYER_EVENTS] (small, per player). */
    fun addEventListener(l: (JsonObject) -> Unit) = addEventListener(PLAYER_EVENTS, null, l)

    /** Events of the given types, and only for [objectId] when it is not null. Other events are never parsed. */
    fun addEventListener(events: Set<String>, objectId: String?, l: (JsonObject) -> Unit) {
        eventListeners += EventSub({ e, o -> e in events && (objectId == null || objectId == o) }, l)
    }

    internal fun addEventSub(sub: EventSub) { eventListeners += sub }

    private val keptMessages = AtomicLong(); private val keptBytes = AtomicLong()
    private val droppedMessages = AtomicLong(); private val droppedBytes = AtomicLong()
    private val largestMessage = AtomicLong(); @Volatile private var largestWhat: String = ""

    /** Traffic counts of this connection, for the heap report and the session log. */
    fun stats(): MaTrafficStats = MaTrafficStats(
        keptMessages.get(), keptBytes.get(), droppedMessages.get(), droppedBytes.get(), largestMessage.get(), largestWhat,
        pending.size, eventListeners.size,
    )

    private fun count(head: MessageHead?, bytes: Long, kept: Boolean) {
        if (kept) { keptMessages.incrementAndGet(); keptBytes.addAndGet(bytes) } else { droppedMessages.incrementAndGet(); droppedBytes.addAndGet(bytes) }
        if (bytes > largestMessage.get()) { largestMessage.set(bytes); largestWhat = head?.toString() ?: "message" }
    }

    /** Called once, from an OkHttp thread, with the reason when this connection stops being usable (also when we close it). */
    fun addCloseListener(l: (String) -> Unit) { closeListeners += l }

    /** Opens the socket, waits for server info, sends `auth`. Throws on a bad token. Returns the server info. */
    fun connect(): MaServerInfo {
        check(socket == null) { "already connected" }
        socket = MaSocket(wsUrl, http, Listener(), MAX_KEPT_MESSAGE_BYTES).also { it.start() }
        val info = try {
            serverInfoFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            close()
            throw MaConnectionException("No server info from ${safeUrl(wsUrl)}: ${rootMessage(e)}", e)
        }
        serverInfo = info
        val auth = try {
            val t = token ?: throw IllegalStateException("this client already authenticated; open a new one")
            command("auth", buildJsonObject { put("token", t) })
        } catch (e: MaException) {
            close()
            throw e
        }
        user = (auth as? JsonObject)?.get("user") as? JsonObject
        if ((auth as? JsonObject)?.get("authenticated")?.jsonPrimitive?.boolean != true) {
            close()
            throw MaAuthException("Server did not confirm authentication", null)
        }
        authenticated = true
        token = null
        return info
    }

    /**
     * Sends a command and waits for its result. Returns the `result` element (JsonNull when null).
     * A timeout or a failed send means the connection cannot be trusted any more (a half-open TCP connection looks exactly
     * like that): it is closed, [isOpen] turns false and the next [MaConnection.connected] opens a new one.
     */
    fun command(name: String, args: JsonObject? = null, timeoutMs: Long = this.timeoutMs): JsonElement {
        val ws = socket ?: throw MaConnectionException("not connected")
        closedReason?.let { throw MaConnectionException("socket closed: ${it.message}", it) }
        val id = ids.incrementAndGet().toString()
        val p = Pending(name, CompletableFuture())
        pending[id] = p
        // failAll sets closedReason before it drains `pending`: checking again after registering means a close that raced
        // with this call cannot leave the future waiting for its timeout.
        closedReason?.let { pending.remove(id); throw MaConnectionException("socket closed: ${it.message}", it) }
        val msg = buildJsonObject {
            put("message_id", id)
            put("command", name)
            if (args != null) put("args", args)
        }
        if (!ws.send(msg.toString())) {
            pending.remove(id)
            val ex = MaConnectionException("could not send '$name' (socket closed)")
            failAll(ex); ws.cancel()
            throw ex
        }
        try {
            return p.future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            val ex = MaConnectionException("'$name' timed out after $timeoutMs ms", e)
            failAll(ex); ws.cancel()
            throw ex
        } catch (e: ExecutionException) {
            throw (e.cause as? MaException) ?: MaConnectionException("'$name' failed: ${rootMessage(e)}", e)
        } finally {
            pending.remove(id)   // also when the waiting thread is interrupted: nothing stays registered
        }
    }

    override fun close() {
        val s = socket
        socket = null
        // A socket that already failed, got a close frame, or never finished connecting/authenticating cannot complete a close
        // handshake (a stalled upgrade would keep its socket and thread for good): cancel it. Only a healthy one is closed politely.
        if (s != null) { if (closedReason == null && authenticated) s.close(1000, "bye") else s.cancel() }
        failAll(MaConnectionException("closed by client"))
    }

    // ---- typed commands (names and args from server 2.10.8 sources, cited per method) ----------------

    /**
     * players/all (scope players.read) with `return_disabled` true (server 2.10.14 players/controller.py:451-458: `return_unavailable=True`,
     * `return_disabled=False`, `provider_filter`, `return_protocol_players=False`; iter_players skips disabled players unless asked and
     * never looks at `hide_in_ui` or `private`). Disabled players come back too, so the app decides what to list ([MaPlayer.hiddenInMa]).
     */
    fun players(): List<MaPlayer> =
        command("players/all", buildJsonObject { put("return_disabled", true) }, readTimeoutMs).asObjectList().map(MaPlayer::fromJson)

    /** players/get {player_id} (players/controller.py). */
    fun player(playerId: String): MaPlayer =
        MaPlayer.fromJson(command("players/get", args("player_id" to playerId), readTimeoutMs).jsonObject)

    /**
     * players/cmd/volume_set {player_id, volume_level} (server 2.10.15 players/controller.py:942-961, scope players.control). The level
     * is an integer 0-100; the server clamps it. It answers null at once, also when it ignored the command (an unavailable or unknown
     * player: the `handle_player_command` wrapper only logs a warning), so the caller reads the player back to see what happened.
     * One call, never repeated by this client.
     */
    fun setVolume(playerId: String, level: Int) {
        require(level in 0..100) { "volume must be 0-100, not $level" }
        command("players/cmd/volume_set", buildJsonObject { put("player_id", playerId); put("volume_level", level) }, readTimeoutMs)
    }

    /**
     * player_queues/play_media {queue_id, media, option} (player_queues/controller.py:488-500, scope queues.control).
     * For MA's universal/Sendspin players queue_id == player_id. [url] must be https (TLS rule), with one exception: a URL under
     * [ownServer], the base URL of the app's own test-sound server (plain http, open only while test sounds play). MA's builtin
     * provider ffprobes it and caches the probe 30 days per URL string, so add a version query string.
     * Option "replace" replaces the queue and starts playback (QueueOption.REPLACE).
     */
    fun playMedia(queueId: String, url: String, option: String = "replace", ownServer: String? = null) {
        val own = ownServer != null && ownServer.startsWith("http://") && ownServer.endsWith("/") && url.startsWith(ownServer)
        require(url.startsWith("https://") || own) { "stimulus URL must be https:// (TLS rule) or one of the app's own test-sound server: $url" }
        command(
            "player_queues/play_media",
            buildJsonObject { put("queue_id", queueId); put("media", url); put("option", option) },
        )
    }

    /** player_queues/stop {queue_id} (player_queues/controller.py:688-696). */
    fun stop(queueId: String) { command("player_queues/stop", args("queue_id" to queueId), readTimeoutMs) }

    /**
     * player_queues/clear {queue_id} (player_queues/controller.py:628-634 at 2.10.8; also switches shuffle off). Used after a
     * measurement so the stimulus is not left in the queue, where a later "play" would start a test sound.
     */
    fun clearQueue(queueId: String) { command("player_queues/clear", args("queue_id" to queueId), readTimeoutMs) }

    /** player_queues/get {queue_id} (player_queues/controller.py:263). Null when the queue is unknown. */
    fun queue(queueId: String): JsonObject? =
        command("player_queues/get", args("queue_id" to queueId), readTimeoutMs) as? JsonObject

    /** player_queues/items {queue_id, limit, offset} (server 2.10.15 player_queues/controller.py:288-293, scope queues.read): QueueItem dicts (name, media_item.artists). */
    fun queueItems(queueId: String, limit: Int = 1, offset: Int = 0): List<JsonObject> =
        (command("player_queues/items", buildJsonObject { put("queue_id", queueId); put("limit", limit); put("offset", offset) }, readTimeoutMs) as? JsonArray)
            ?.mapNotNull { it as? JsonObject } ?: emptyList()

    /**
     * player_queues/resume {queue_id, fade_in} (player_queues/controller.py:894-957, scope queues.control): plays the queue from where it is parked
     * (the item and position it paused at, `resume_pos`); a queue that is already playing is restarted at its current position. Raises QueueEmpty when
     * the queue has no items. One call; the caller never repeats it blindly.
     */
    fun resumeQueue(queueId: String) { command("player_queues/resume", buildJsonObject { put("queue_id", queueId); put("fade_in", false) }, readTimeoutMs) }

    /** player_queues/pause {queue_id} (player_queues/controller.py:716-): pauses and keeps the position (`resume_pos`). */
    fun pauseQueue(queueId: String) { command("player_queues/pause", args("queue_id" to queueId), readTimeoutMs) }

    /**
     * config/players/get {player_id} -> PlayerConfig (server 2.10.15 controllers/config/players.py:205-206, scope config.players.read).
     * Read-only. `values` maps each config key to its ConfigEntry (`value`, `default_value`, `options`); see [PlayerRates.fromConfig].
     */
    fun playerConfig(playerId: String): JsonObject =
        command("config/players/get", args("player_id" to playerId), readTimeoutMs).jsonObject

    /** config/players/dsp/get {player_id} -> full DSPConfig (config/dsp.py:59-72). A never-configured player returns enabled=false. */
    fun getDsp(playerId: String): JsonObject =
        command("config/players/dsp/get", args("player_id" to playerId), readTimeoutMs).jsonObject

    /**
     * config/players/dsp/save {player_id, config} (config/dsp.py:74-83, scope config.players.write = admin).
     * Replaces the WHOLE DSPConfig and clears preset_id; restarts playback if the player is playing (players/controller.py:2570).
     */
    fun saveDsp(playerId: String, config: JsonObject): JsonObject =
        command("config/players/dsp/save", buildJsonObject { put("player_id", playerId); put("config", config) }).jsonObject

    /** config/dsp_presets/get (config/dsp.py:100-104): list of {name, config, preset_id}. */
    fun getPresets(): List<MaDspPreset> = command("config/dsp_presets/get", timeoutMs = readTimeoutMs).asObjectList().map(MaDspPreset::fromJson)

    /**
     * config/dsp_presets/save {preset} (config/dsp.py:106-138). With [presetId] null a new id is generated, so the same name
     * twice makes two presets; pass the existing id to update (that clears the preset selection on players whose preset config changed).
     */
    fun savePreset(name: String, config: JsonObject, presetId: String? = null): MaDspPreset {
        val preset = buildJsonObject {
            put("name", name)
            put("config", config)
            if (presetId != null) put("preset_id", presetId)
        }
        return MaDspPreset.fromJson(command("config/dsp_presets/save", buildJsonObject { put("preset", preset) }).jsonObject)
    }

    /** config/dsp_presets/remove {preset_id} (config/dsp.py:140-152, scope config.players.write). Also clears the preset selection of players that used it. */
    fun removePreset(presetId: String) { command("config/dsp_presets/remove", args("preset_id" to presetId)) }

    /**
     * config/players/dsp/apply_preset {player_id, preset_id} (config/dsp.py:85-98). Copies the WHOLE preset config over the
     * player's config (a KeyError if unknown) and sets preset_id.
     */
    fun applyPreset(playerId: String, presetId: String): JsonObject =
        command("config/players/dsp/apply_preset", args("player_id" to playerId, "preset_id" to presetId)).jsonObject

    /** Throws [MaGroupedPlayerException] when MA would force this player's DSP off (see [MaPlayer.dspForcedOffByGroup]). */
    fun requireUngrouped(player: MaPlayer) = player.requireUngrouped()

    // ---- internals --------------------------------------------------------------------------------

    private fun args(vararg kv: Pair<String, String>) = buildJsonObject { kv.forEach { (k, v) -> put(k, v) } }

    private fun failAll(t: Throwable) {
        val first: Boolean
        synchronized(closeLock) { first = closedReason == null; if (first) closedReason = t }
        val reason = closedReason ?: t
        // the listeners first: a caller woken by a failed request reconnects at once, and the loss of this socket would then go unrecorded
        if (first) closeListeners.forEach { l -> runCatching { l(t.message ?: t.javaClass.simpleName) } }
        serverInfoFuture.completeExceptionally(reason)
        pending.values.forEach { it.future.completeExceptionally(reason) }
        pending.clear()
    }

    private inner class Listener : MaSocket.Listener {
        override fun onOpen() {}

        override fun keep(head: MessageHead): Boolean {
            val e = head.event ?: return true   // results, server info, anything not an event: read
            val o = head.objectId
            return eventListeners.any { it.wants(e, o) }
        }

        override fun onDropped(head: MessageHead, bytes: Long, oversize: Boolean) {
            count(head, bytes, kept = false)
            if (!oversize) return
            // a result too large to read: fail its command now instead of letting it wait for the timeout
            val id = head.messageId ?: return
            val p = pending.remove(id) ?: return
            p.future.completeExceptionally(MaCommandException(p.command, -1, "answer of ${bytes / 1024}\u00A0KB is larger than this app reads (${MAX_KEPT_MESSAGE_BYTES / 1048576}\u00A0MB)"))
        }

        override fun onMessage(text: String) {
            count(null, text.length.toLong(), kept = true)
            val o = try { json.parseToJsonElement(text).jsonObject } catch (_: Exception) { return }
            when {
                o.containsKey("server_version") -> serverInfoFuture.complete(
                    MaServerInfo(
                        o["server_id"]?.jsonPrimitive?.contentOrNull ?: "",
                        o["server_version"]!!.jsonPrimitive.content,
                        o["schema_version"]?.jsonPrimitive?.int ?: 0,
                        o,
                    ),
                )
                o.containsKey("message_id") -> handleResult(o)
                o.containsKey("event") -> {
                    val e = (o["event"] as? JsonPrimitive)?.contentOrNull ?: return
                    val id = (o["object_id"] as? JsonPrimitive)?.contentOrNull
                    eventListeners.forEach { s -> if (s.wants(e, id)) runCatching { s.fn(o) } }
                }
            }
        }

        private fun handleResult(o: JsonObject) {
            val id = o["message_id"]!!.jsonPrimitive.content
            val p = pending[id] ?: return
            if (o.containsKey("error_code")) {
                pending.remove(id)
                val code = o["error_code"]!!.jsonPrimitive.int
                val details = o["details"]?.jsonPrimitive?.contentOrNull
                p.future.completeExceptionally(mapError(p.command, code, details))
                return
            }
            val result = o["result"] ?: JsonNull
            val partial = (o["partial"] as? JsonPrimitive)?.contentOrNull == "true"
            if (partial) {
                (result as? JsonArray)?.let { p.partial.addAll(it) }
                return
            }
            pending.remove(id)
            p.future.complete(if (p.partial.isNotEmpty()) JsonArray(p.partial + ((result as? JsonArray) ?: emptyList())) else result)
        }

        /** The server sent a close frame (MA does this to sockets that miss its heartbeat). Answer it and fail all waiting calls. */
        override fun onClosing(code: Int, reason: String) {
            failAll(MaConnectionException("socket closed by the server ($code${if (reason.isBlank()) "" else " $reason"})"))
        }

        override fun onClosed(code: Int, reason: String) {
            failAll(MaConnectionException("socket closed ($code $reason)"))
        }

        override fun onFailure(t: Throwable) {
            failAll(MaConnectionException("socket failure: ${t.message}", t))
        }
    }

    companion object {
        const val READ_TIMEOUT_MS = 10_000L

        /** Largest message read in full (results and wanted events). Music Assistant's answers this app asks for are far smaller (players/all ~20 KB). */
        const val MAX_KEPT_MESSAGE_BYTES = 4 * 1024 * 1024

        /** Small per-player events (music_assistant_models enums.py EventType); the default for [addEventListener] without a type list. */
        val PLAYER_EVENTS: Set<String> = setOf(
            "player_added", "player_updated", "player_removed", "player_config_updated", "player_dsp_config_updated",
            "queue_added", "queue_updated", "queue_items_updated", "queue_time_updated",
        )

        /**
         * The URL as it may appear in events, messages and exports: scheme, host, port and path only. A user name, password,
         * query string or fragment typed into the address (some people put a token there) is dropped.
         */
        fun safeUrl(url: String): String {
            val m = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*://)(?:[^/@?#]*@)?([^/?#]*)([^?#]*)""").find(url.trim()) ?: return "(unreadable address)"
            return m.groupValues[1] + m.groupValues[2] + m.groupValues[3]
        }

        /**
         * Supplies DNS, TLS (socket factory, hostname verifier, pinning) and the connect timeout to [MaSocket]; the socket itself
         * pings every 30 s. One instance can serve many connections.
         */
        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()

        /** Accepts wss://host[/ws] or https://host[/ws]; refuses anything else. Returns the wss URL ending in /ws. */
        fun normaliseUrl(url: String): String {
            val u = url.trim()
            val lower = u.lowercase()
            val rest = when {
                lower.startsWith("wss://") -> u.substring(6)
                lower.startsWith("https://") -> u.substring(8)
                lower.startsWith("ws://") || lower.startsWith("http://") ->
                    throw MaInsecureUrlException("Refusing a plain-text Music Assistant URL (TLS only): use wss:// or https://")
                else -> throw MaInsecureUrlException("Music Assistant URL must start with wss:// or https://")
            }.trimEnd('/')
            if (rest.isEmpty()) throw MaInsecureUrlException("Music Assistant URL has no host")
            return "wss://" + (if (rest.endsWith("/ws")) rest else "$rest/ws")
        }

        internal fun mapError(command: String, code: Int, details: String?): MaException = when (code) {
            22 -> MaMissingScopeException(
                "Music Assistant refused '$command': the token's user lacks the required scope" +
                    " (${details ?: ""}). Writing DSP needs an ADMIN user's long-lived token.",
                code,
            )
            20, 21, 23 -> MaAuthException("Music Assistant rejected the token (${details ?: "code $code"}). Create a new long-lived token in Settings -> Profile.", code)
            else -> MaCommandException(command, code, details)
        }

        private fun rootMessage(e: Throwable): String = generateSequence(e) { it.cause }.last().let { it.message ?: it.javaClass.simpleName }
    }
}
/** What one connection read and dropped; see [MaClient.stats]. */
data class MaTrafficStats(
    val keptMessages: Long, val keptBytes: Long, val droppedMessages: Long, val droppedBytes: Long,
    val largestMessageBytes: Long, val largestMessage: String, val pendingCalls: Int, val eventListeners: Int,
) {
    override fun toString(): String =
        "read $keptMessages messages (${mb(keptBytes)}), dropped unread $droppedMessages (${mb(droppedBytes)}), " +
            "largest ${mb(largestMessageBytes)} ($largestMessage), $pendingCalls calls waiting, $eventListeners event listeners"

    private fun mb(b: Long) = String.format(java.util.Locale.US, "%.1f\u00A0MB", b / 1048576.0)
}
