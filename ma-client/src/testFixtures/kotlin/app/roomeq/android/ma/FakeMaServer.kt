package app.roomeq.android.ma

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import javax.net.ssl.SSLSocketFactory
import java.math.BigDecimal
import java.math.MathContext
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fake Music Assistant WebSocket server over TLS (self-signed cert for "localhost").
 *
 * Message shapes follow server 2.10.8 (see MaClient KDoc for file:line): ServerInfoMessage first, then `auth`
 * (websocket_client.py:130-131, 399-466), then commands answered with {"message_id","result"} or
 * {"message_id","error_code","details"}. Command semantics mirror controllers/config/dsp.py:59-138:
 * dsp/save stores the config with preset_id cleared; dsp_presets/save generates an 8-char id when none is given;
 * apply_preset copies the preset config and sets preset_id. Scope check: config.players.write needs an admin token
 * (websocket_client.py:262-272 -> error 22).
 *
 * Number text: MA parses the JSON it is sent into Python floats and returns them in Python's own repr, which can differ in
 * text from what Kotlin/ART wrote ("1.0E-4" vs "0.0001", "30.0" vs "30", other digit strings for the same double). [numberStyle]
 * makes the fake return numbers in such other forms, so the app's comparisons and hashes are tested on numbers, not on text.
 *
 * Playback: player_queues/play_media sets the player's playback_state to "playing" (unless [playOnPlayMedia] is false:
 * MA accepted the command but nothing started, as with an announcement in progress), stop/clear set it back to "idle".
 *
 * Failure injection: [closeAllSockets] (server sends a close frame, as MA does for a socket that missed its heartbeat),
 * [dropAllSockets] (TCP dropped without a close frame), [muteAllSockets] (half-open: receives, never answers) and per-command
 * one-shot [Fault]s (no answer, answer lost after applying, error result, connection dropped or closed when the command arrives).
 */
class FakeMaServer(val adminToken: String = "admin-token", val readOnlyToken: String = "viewer-token") {
    private val heldCert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
    private val serverCerts = HandshakeCertificates.Builder().heldCertificate(heldCert).build()

    /** Every TLS socket the server accepted, so a test can drop the TCP connection without a WebSocket close frame. */
    private val acceptedSockets = CopyOnWriteArrayList<Socket>()
    private val recordingSocketFactory: SSLSocketFactory = object : SSLSocketFactory() {
        private val d = serverCerts.sslSocketFactory()
        override fun getDefaultCipherSuites(): Array<String> = d.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = d.supportedCipherSuites
        override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean): Socket = d.createSocket(s, host, port, autoClose).also { acceptedSockets += it }
        override fun createSocket(host: String?, port: Int): Socket = d.createSocket(host, port).also { acceptedSockets += it }
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = d.createSocket(host, port, localHost, localPort).also { acceptedSockets += it }
        override fun createSocket(host: InetAddress?, port: Int): Socket = d.createSocket(host, port).also { acceptedSockets += it }
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = d.createSocket(address, port, localAddress, localPort).also { acceptedSockets += it }
    }
    private val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(heldCert.certificate).build()
    private val server = MockWebServer()

    val players = LinkedHashMap<String, JsonObject>()
    val dsp = LinkedHashMap<String, JsonObject>()
    val presets = LinkedHashMap<String, JsonObject>()
    val received = CopyOnWriteArrayList<JsonObject>()
    val queues = LinkedHashMap<String, JsonObject>()
    /** Items of a queue, as QueueItem dicts ([queueItem]); answers player_queues/items. A queue without items is empty. */
    val queueItemLists = LinkedHashMap<String, List<JsonObject>>()
    /** config/players/get results by player id (build with [playerConfig]); a player without one gets `{"values": {}}` (rates not reported). */
    val playerConfigs = LinkedHashMap<String, JsonObject>()

    /** commands whose result is sent in two chunks (partial=true, then the rest) */
    var chunkedCommands = setOf<String>()

    /** How numbers in results are written: the text of the same values as MA's Python side might emit it. */
    enum class NumberStyle {
        /** As the client sent them. */
        AS_SENT,
        /** Shortest plain decimal: 1.0E-4 -> 0.0001, 30.0 -> 30. */
        PLAIN,
        /** 17 significant digits of the double: 0.1 -> 0.10000000000000001. */
        SEVENTEEN_DIGITS,
        /** Exponent form with 17 significant digits: 63.0 -> 6.3000000000000000E+01. */
        EXPONENT,
    }

    @Volatile var numberStyle = NumberStyle.AS_SENT

    /**
     * Check a saved config the way Music Assistant does before it stores it (models 1.1.205 dsp.py ParametricEQFilter.validate
     * :101-118: preamp and per-channel preamps -60..60 dB, no ALL key in per_channel_preamp, band frequency 0..100000 Hz, Q 0.01..100,
     * gain -60..60 dB; no limit on the number of bands). A refused save answers an error and stores nothing.
     */
    @Volatile var validateLikeMa = false

    /** The parametric_eq rules of [validateLikeMa]: null when the config passes, else the reason. */
    fun maValidationError(cfg: JsonObject): String? {
        fun d(e: JsonElement?) = (e as? JsonPrimitive)?.content?.toDoubleOrNull()
        for (f in (cfg["filters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
            if ((f["type"] as? JsonPrimitive)?.content != "parametric_eq") continue
            d(f["preamp"])?.let { if (it != 0.0 && it !in -60.0..60.0) return "Preamp must be in the range -60.0 to 60.0 dB" }
            val pcp = f["per_channel_preamp"] as? JsonObject ?: JsonObject(emptyMap())
            if ("ALL" in pcp.keys) return "AudioChannel.ALL is not allowed in per_channel_preamp"
            if (pcp.keys.any { it != "FL" && it != "FR" }) return "unknown channel in per_channel_preamp"
            if (pcp.values.any { (d(it) ?: 99.0) !in -60.0..60.0 }) return "Preamp must be in the range -60.0 to 60.0 dB"
            for (b in (f["bands"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
                if ((d(b["frequency"]) ?: -1.0) !in 0.0..100000.0) return "Band frequency must be in the range 0.0 to 100000.0 Hz"
                if ((d(b["q"]) ?: -1.0) !in 0.01..100.0) return "Band Q factor must be in the range 0.01 to 100.0"
                if ((d(b["gain"]) ?: 99.0) !in -60.0..60.0) return "Band gain must be in the range -60.0 to 60.0 dB"
                val ch = (b["channel"] as? JsonPrimitive)?.content ?: "ALL"
                if (ch !in setOf("ALL", "FL", "FR")) return "unknown band channel $ch"
            }
        }
        return null
    }

    /** Applied to a config at `config/players/dsp/save` before it is stored: a server that changes a value (a rounding, a clamp). */
    @Volatile var transformOnSave: ((JsonObject) -> JsonObject)? = null

    /** When set, answers player_queues/get (null result = unknown queue) instead of [queues]: lets a test build the queue from the live DSP. */
    @Volatile var queueProvider: ((queueId: String) -> JsonObject?)? = null

    /** What a `players/cmd/volume_set` does: the level the player ends up at, or null when the player does not change (a device that ignores it). The property itself null = every player takes the asked level. */
    @Volatile var volumeSetBehavior: ((playerId: String, asked: Int) -> Int?)? = null

    /** False: play_media is accepted but the player never starts playing (an announcement in progress, a file that cannot be fetched). */
    @Volatile var playOnPlayMedia = true

    /** What the server does with a command instead of answering it normally. Queued per command name, consumed in order. */
    sealed class Fault {
        /** Handle it normally. Queue N of these before a real fault to let the first N arrivals through. */
        object Pass : Fault()
        /** Receive it, change nothing, never answer: the client runs into its timeout. */
        object Silent : Fault()
        /** Do what the command says (state changes) but never answer: a lost response. */
        object ApplyThenSilent : Fault()
        /** Answer with an error result (error_code, details). */
        class Error(val code: Int, val details: String) : Fault()
        /** Drop the TCP connection without a close frame as soon as the command arrives. */
        object DropConnection : Fault()
        /** Send a close frame as soon as the command arrives (no answer). */
        class CloseConnection(val code: Int = 1001, val reason: String = "going away") : Fault()
    }

    private val faults = ConcurrentHashMap<String, ConcurrentLinkedQueue<Fault>>()

    /** The next [times] arrivals of [command] get [fault] (use a large [times] for "always"). */
    fun fault(command: String, fault: Fault, times: Int = 1) {
        repeat(times) { faults.getOrPut(command) { ConcurrentLinkedQueue() }.add(fault) }
    }

    /** Successful `auth` commands = connections that got through (a reconnect makes it 2). */
    val authCount = AtomicInteger()

    /** Called for every command the server receives (after it is recorded, before it is handled): lets a test change server state mid-flow. */
    @Volatile var onReceive: ((command: String, args: JsonObject) -> Unit)? = null

    /**
     * DSP saves per player (config/players/dsp/save and apply_preset), whatever they carried, and the stream restarts they caused. Music Assistant
     * 2.10.15 (controllers/config/dsp.py:286-304) calls on_player_dsp_change when the previous or the new config is enabled, and that restarts
     * the queue stream of a player that is PLAYING (players/controller.py:2581-2597), even when the config is identical: so every such save
     * counts one restart.
     */
    val dspSaves = ConcurrentHashMap<String, AtomicInteger>()
    val streamRestarts = ConcurrentHashMap<String, AtomicInteger>()
    fun dspSaveCount(playerId: String) = dspSaves[playerId]?.get() ?: 0
    fun streamRestartCount(playerId: String) = streamRestarts[playerId]?.get() ?: 0
    /** Forget the counters and the request log (a test calls this after its set-up writes). */
    fun resetCounters() { dspSaves.clear(); streamRestarts.clear(); received.clear() }

    private fun countDspChange(playerId: String, previous: JsonObject?, config: JsonObject) {
        dspSaves.getOrPut(playerId) { AtomicInteger() }.incrementAndGet()
        fun on(c: JsonObject?) = (c?.get("enabled") as? JsonPrimitive)?.content == "true"
        if ((on(previous) || on(config)) && (players[playerId]?.get("playback_state") as? JsonPrimitive)?.content == "playing")
            streamRestarts.getOrPut(playerId) { AtomicInteger() }.incrementAndGet()
    }

    private var presetSeq = 0
    private val sockets = CopyOnWriteArrayList<WebSocket>()
    private val allSockets = CopyOnWriteArrayList<WebSocket>()
    private val handlers = CopyOnWriteArrayList<Handler>()

    /** Server sends a close frame on every open socket (MA does this to a client that missed its 25 s heartbeat). */
    fun closeAllSockets(code: Int = 1001, reason: String = "going away") { allSockets.toList().forEach { it.close(code, reason) } }

    /**
     * Drop the TCP connection of every open socket without a WebSocket close frame (RST, as a vanished network or a crashed
     * proxy would). WebSocket.cancel() is not usable here: on a server-side socket it fails with a NullPointerException.
     */
    fun dropAllSockets() {
        acceptedSockets.toList().forEach { s ->
            runCatching { s.setSoLinger(true, 0) }
            runCatching { s.close() }
        }
        acceptedSockets.clear()
    }

    /** Half-open: every socket open right now keeps receiving but never answers again. Sockets opened later answer normally. */
    fun muteAllSockets() { handlers.forEach { it.mute = true } }

    /** EventMessage shape: {"event","object_id","data"} (music_assistant_models/event.py), sent to authenticated sockets. */
    fun pushEvent(event: String, objectId: String, data: JsonElement = JsonNull) {
        val msg = buildJsonObject { put("event", event); put("object_id", objectId); put("data", data) }.toString()
        sockets.forEach { it.send(msg) }
    }

    private fun setPlaybackState(playerId: String, state: String) {
        val p = players[playerId] ?: return
        players[playerId] = JsonObject(p.toMutableMap().apply { put("playback_state", JsonPrimitive(state)) })
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun restyle(e: JsonElement): JsonElement = when {
        numberStyle == NumberStyle.AS_SENT -> e
        e is JsonObject -> JsonObject(e.mapValues { restyle(it.value) })
        e is JsonArray -> JsonArray(e.map { restyle(it) })
        e is JsonPrimitive && !e.isString && e.content.toDoubleOrNull() != null -> {
            val d = e.content.toDouble()
            JsonUnquotedLiteral(
                when (numberStyle) {
                    NumberStyle.PLAIN -> BigDecimal(d.toString()).stripTrailingZeros().toPlainString()
                    NumberStyle.SEVENTEEN_DIGITS -> BigDecimal(d).round(MathContext(17)).toPlainString()
                    NumberStyle.EXPONENT -> String.format(java.util.Locale.ROOT, "%.16E", d)
                    NumberStyle.AS_SENT -> e.content
                },
            )
        }
        else -> e
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
        .build()

    val url: String get() = "wss://localhost:${server.port}/ws"

    fun start() {
        server.useHttps(recordingSocketFactory, false)
        server.start(InetAddress.getByName("localhost"), 0)
        server.enqueue(MockResponse().withWebSocketUpgrade(Handler()))
        // allow reconnects in later tests
        repeat(11) { server.enqueue(MockResponse().withWebSocketUpgrade(Handler())) }
    }

    fun stop() {
        // drop first: MockWebServer.shutdown waits for open web sockets (5 s) otherwise
        dropAllSockets()
        try { server.shutdown() } catch (_: java.io.IOException) { /* MockWebServer waits on open sockets; harmless */ }
    }

    fun commandsReceived(name: String) = received.filter { it["command"]!!.jsonPrimitive.content == name }

    private inner class Handler : WebSocketListener() {
        private var user: String? = null // "admin" | "viewer"
        @Volatile var mute = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            allSockets += webSocket; handlers += this
            webSocket.send(
                """{"server_id":"fake","server_version":"2.10.8","schema_version":65,"min_supported_schema_version":28,"base_url":"https://localhost","homeassistant_addon":false,"onboard_done":true}""",
            )
        }

        // the client answered our close frame, or the socket ended: forget it
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { forget(webSocket); webSocket.close(1000, null) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { forget(webSocket) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { forget(webSocket) }
        private fun forget(webSocket: WebSocket) { sockets.remove(webSocket); allSockets.remove(webSocket) }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = Json.parseToJsonElement(text).jsonObject
            received += msg
            if (mute) return
            val id = msg["message_id"]!!.jsonPrimitive.content
            val cmd = msg["command"]!!.jsonPrimitive.content
            val args = msg["args"] as? JsonObject ?: JsonObject(emptyMap())
            if (cmd != "auth") onReceive?.invoke(cmd, args)
            var reply = true
            fun err(code: Int, d: String) { if (reply) webSocket.send("""{"message_id":"$id","error_code":$code,"details":${JsonPrimitive(d)}}""") }
            fun ok(result0: JsonElement) {
                if (!reply) return
                val result = restyle(result0)
                if (cmd in chunkedCommands && result is JsonArray && result.size > 1) {
                    val h = result.size / 2
                    webSocket.send(buildJsonObject { put("message_id", id); put("result", JsonArray(result.take(h))); put("partial", true) }.toString())
                    webSocket.send(buildJsonObject { put("message_id", id); put("result", JsonArray(result.drop(h))); put("partial", false) }.toString())
                } else {
                    webSocket.send(buildJsonObject { put("message_id", id); put("result", result); put("partial", false) }.toString())
                }
            }
            if (cmd == "auth") {
                user = when (args["token"]?.jsonPrimitive?.content) { adminToken -> "admin"; readOnlyToken -> "viewer"; else -> null }
                if (user == null) err(23, "Invalid or expired token")
                else { sockets += webSocket; authCount.incrementAndGet(); ok(buildJsonObject { put("authenticated", true); put("user", buildJsonObject { put("username", user!!); put("role", if (user == "admin") "admin" else "user") }) }) }
                return
            }
            if (user == null) { err(20, "Authentication required. Please send auth command first."); return }
            val write = cmd in setOf("players/cmd/volume_set", "config/players/dsp/save", "config/players/dsp/apply_preset", "config/dsp_presets/save", "config/dsp_presets/remove")
            if (write && user != "admin") { err(22, "This command requires the config.players.write scope"); return }
            when (val f = faults[cmd]?.poll()) {
                is Fault.Silent -> return
                is Fault.DropConnection -> { dropAllSockets(); return }
                is Fault.CloseConnection -> { webSocket.close(f.code, f.reason); return }
                is Fault.Error -> { err(f.code, f.details); return }
                is Fault.ApplyThenSilent -> reply = false
                is Fault.Pass, null -> {}
            }
            when (cmd) {
                // as MA 2.10.14 (players/controller.py iter_players): a disabled player only with return_disabled true
                "players/all" -> {
                    val withDisabled = args["return_disabled"]?.jsonPrimitive?.content == "true"
                    ok(JsonArray(players.values.filter { withDisabled || it["enabled"]?.jsonPrimitive?.content != "false" }))
                }
                "players/get" -> players[args.s("player_id")]?.let { ok(it) } ?: err(10, "Player not found")
                "players/cmd/volume_set" -> {
                    // MA 2.10.15 (players/controller.py cmd_volume_set): clamps to 0-100, ignores an unavailable or unknown player without an error,
                    // answers null; the player's volume_level follows (an integer).
                    val id = args.s("player_id"); val asked = args["volume_level"]!!.jsonPrimitive.content.toInt().coerceIn(0, 100)
                    val p = players[id]
                    if (p != null && p["available"]?.jsonPrimitive?.content == "true") {
                        val behavior = volumeSetBehavior; val applied = if (behavior == null) asked else behavior(id, asked)
                        if (applied != null) players[id] = JsonObject(p.toMutableMap().apply { put("volume_level", JsonPrimitive(applied)) })
                    }
                    ok(JsonNull)
                }
                "player_queues/play_media" -> {
                    if (playOnPlayMedia) setPlaybackState(args.s("queue_id"), "playing")
                    ok(JsonNull)
                }
                "player_queues/stop", "player_queues/clear" -> { setPlaybackState(args.s("queue_id"), "idle"); ok(JsonNull) }
                "player_queues/items" -> {
                    val all = queueItemLists[args.s("queue_id")] ?: emptyList()
                    val off = args["offset"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0; val lim = args["limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 500
                    ok(JsonArray(all.drop(off).take(lim)))
                }
                // MA 2.10.15 player_queues/resume: QueueEmpty when there are no items, else playing (from the parked item and position)
                "player_queues/resume" -> if (queueItemLists[args.s("queue_id")].isNullOrEmpty()) err(0, "Resume queue requested but queue is empty") else { setPlaybackState(args.s("queue_id"), "playing"); ok(JsonNull) }
                "player_queues/pause" -> { setPlaybackState(args.s("queue_id"), "paused"); ok(JsonNull) }
                "player_queues/get" -> ok(queueProvider?.let { it(args.s("queue_id")) } ?: queues[args.s("queue_id")] ?: JsonNull)
                "config/players/get" -> ok(playerConfigs[args.s("player_id")] ?: buildJsonObject { put("player_id", args.s("player_id")); put("values", JsonObject(emptyMap())) })
                "config/players/dsp/get" -> ok(dsp[args.s("player_id")] ?: Json.parseToJsonElement("""{"enabled":false,"filters":[],"input_gain":0.0,"output_gain":0.0,"preset_id":null}"""))
                "config/players/dsp/save" -> {
                    val cfg = JsonObject(args["config"]!!.jsonObject.toMutableMap().apply { put("preset_id", JsonNull) }).let { transformOnSave?.invoke(it) ?: it }
                    val invalid = if (validateLikeMa) maValidationError(cfg) else null
                    if (invalid != null) err(0, invalid) else { countDspChange(args.s("player_id"), dsp[args.s("player_id")], cfg); dsp[args.s("player_id")] = cfg; ok(cfg) }
                }
                "config/dsp_presets/get" -> ok(JsonArray(presets.values.toList()))
                "config/dsp_presets/save" -> {
                    val p = args["preset"]!!.jsonObject
                    val pid = (p["preset_id"] as? JsonPrimitive)?.content?.takeIf { it != "null" } ?: "pre${++presetSeq}xxxxx".take(8)
                    val stored = JsonObject(p.toMutableMap().apply { put("preset_id", JsonPrimitive(pid)) })
                    presets[pid] = stored; ok(stored)
                }
                "config/players/dsp/apply_preset" -> {
                    val p = presets[args.s("preset_id")]; if (p == null) { err(3, "DSP preset not found"); return }
                    val cfg = JsonObject(p["config"]!!.jsonObject.toMutableMap().apply { put("preset_id", JsonPrimitive(args.s("preset_id"))) })
                    countDspChange(args.s("player_id"), dsp[args.s("player_id")], cfg); dsp[args.s("player_id")] = cfg; ok(cfg)
                }
                "config/dsp_presets/remove" -> { presets.remove(args.s("preset_id")); ok(JsonNull) }
                else -> err(12, "Invalid command: $cmd")
            }
        }
    }

    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    companion object {
        /** Living-Room-like chain, shape from a live read (2.10.14): 2x 30 Hz HP, two high shelves, preamp -3, limiter -1 dB. */
        val LIVING_ROOM_DSP = """{"enabled":true,"filters":[{"enabled":true,"preamp":-3.0,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":30.0,"q":0.7,"gain":0.0,"type":"high_pass","enabled":true,"channel":"ALL"},{"frequency":30.0,"q":0.7,"gain":0.0,"type":"high_pass","enabled":true,"channel":"ALL"},{"frequency":200.0,"q":0.6,"gain":-2.0,"type":"high_shelf","enabled":true,"channel":"ALL"},{"frequency":2500.0,"q":0.6,"gain":-1.0,"type":"high_shelf","enabled":true,"channel":"ALL"}]},{"enabled":true,"type":"safety_limiter","ceiling":-1.0}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}"""
        /** Speaker-1-like: a single 45 Hz high-pass inside a parametric_eq filter, no limiter. */
        val SPEAKER_1_DSP = """{"enabled":true,"filters":[{"enabled":true,"preamp":0.0,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":45.0,"q":0.7,"gain":0.0,"type":"high_pass","enabled":true,"channel":"ALL"}]}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}"""
        /** Unconfigured-speaker-like: never configured, DSP off. */
        val EMPTY_DSP = """{"enabled":false,"filters":[],"input_gain":0.0,"output_gain":0.0,"preset_id":null}"""

        /**
         * [volume] is written as MA 2.10.14 sends it (an integer 0-100) and left out when null; same for [powered] and [muted].
         */
        fun player(
            id: String, name: String, syncedTo: String? = null, members: List<String> = emptyList(),
            features: List<String> = listOf("play_media", "volume_set"),
            volume: Number? = null, powered: Boolean? = null, muted: Boolean? = null, available: Boolean = true, state: String = "idle",
            /** Raw JSON members appended to the player, each starting with a comma: ,"active_source":"spotify" */
            extraJson: String = "",
        ): JsonObject {
            val extra = buildString {
                if (volume != null) append(""","volume_level":$volume""")
                if (powered != null) append(""","powered":$powered""")
                if (muted != null) append(""","volume_muted":$muted""")
                append(extraJson)
            }
            return Json.parseToJsonElement(
                """{"player_id":"$id","provider":"universal_player","type":"player","name":"$name","available":$available,"playback_state":"$state","synced_to":${if (syncedTo == null) "null" else "\"$syncedTo\""},"group_members":[${members.joinToString(",") { "\"$it\"" }}],"supported_features":[${features.joinToString(",") { "\"$it\"" }}],"volume_control":"vc_$id","active_source":"$id"$extra}""",
            ).jsonObject
        }

        /** A QueueItem dict as MA sends it: the item name and its media item's artists. */
        fun queueItem(queueId: String, title: String, artist: String?, index: Int = 0): JsonObject = buildJsonObject {
            put("queue_id", queueId); put("queue_item_id", "qi$index"); put("name", title); put("index", index)
            if (artist != null) put("media_item", buildJsonObject { put("name", title); put("artists", JsonArray(listOf(buildJsonObject { put("name", artist) }))) })
        }

        fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

        /**
         * A `config/players/get` result shaped like MA 2.10.15's PlayerConfig (models config_entries.py:458-461, 654): `values` maps keys to
         * ConfigEntry objects with `value`, `default_value`, `options`, `depends_on`. Pass null to leave an entry out (as MA does for players
         * that declare their own rates, config/players.py:694-695). [sampleRates] are "<rate>||<bits>" strings (MULTI_VALUE_SPLITTER "||").
         * [flowMode] null with [flowModeSampleRate] set = flow mode enforced by the provider (the entry without depends_on, players.py:697-703).
         * [sendspinFormats] (codec:rate:bit:channels) adds `preferred_sendspin_format` with those options and [sendspinPreferred] as value.
         */
        fun playerConfig(
            playerId: String,
            sampleRates: List<String>? = null,
            flowMode: Boolean? = null,
            flowModeSampleRate: String? = null,
            outputCodec: String? = "flac",
            sendspinFormats: List<String>? = null,
            sendspinPreferred: String? = null,
            outputChannels: String? = "stereo",
            /** MA 2.11: `playback_quality` and `playback_method` (pass [outputCodec] null for a 2.11 Sendspin player). */
            playbackQuality: String? = null,
        ): JsonObject {
            fun entry(key: String, value: JsonElement, default: JsonElement, options: List<String> = emptyList(), dependsOn: String? = null) = buildJsonObject {
                put("key", key); put("type", "string"); put("value", value); put("default_value", default)
                put("options", JsonArray(options.map { o -> buildJsonObject { put("title", o); put("value", o) } }))
                put("depends_on", dependsOn?.let { JsonPrimitive(it) } ?: JsonNull)
                put("advanced", true)
            }
            val values = LinkedHashMap<String, JsonElement>()
            if (outputChannels != null) values["output_channels"] = entry("output_channels", JsonPrimitive(outputChannels), JsonPrimitive("stereo"), listOf("stereo", "left", "right", "mono"))
            if (outputCodec != null) values["output_codec"] = entry("output_codec", JsonPrimitive(outputCodec), JsonPrimitive("flac"), listOf("wav", "flac", "mp3", "aac"))
            if (sampleRates != null) values["sample_rates"] = entry("sample_rates", JsonArray(sampleRates.map { JsonPrimitive(it) }), JsonArray(listOf(JsonPrimitive("44100||16"), JsonPrimitive("48000||16"))))
            if (playbackQuality != null) {
                values["playback_quality"] = entry("playback_quality", JsonPrimitive(playbackQuality), JsonPrimitive("lossless_compressed"), listOf("lossless_uncompressed", "lossless_compressed", "compressed"))
                values["playback_method"] = entry("playback_method", JsonNull, JsonPrimitive("player_queue"), listOf("track_by_track", "player_queue", "continuous"))
            }
            if (flowMode != null) values["flow_mode"] = buildJsonObject { put("key", "flow_mode"); put("type", "boolean"); put("value", flowMode); put("default_value", false) }
            if (flowModeSampleRate != null) {
                val dep = when { sendspinFormats != null -> "preferred_sendspin_format"; flowMode != null -> "flow_mode"; else -> null }
                values["flow_mode_sample_rate"] = entry("flow_mode_sample_rate", JsonPrimitive(flowModeSampleRate), JsonPrimitive("smart"), listOf("smart", "bit_perfect", "48000", "96000", "highest"), dep)
            }
            if (sendspinFormats != null) values["preferred_sendspin_format"] = entry(
                "preferred_sendspin_format", sendspinPreferred?.let { JsonPrimitive(it) } ?: JsonNull, JsonPrimitive("automatic"), listOf("automatic") + sendspinFormats,
            )
            return buildJsonObject { put("player_id", playerId); put("provider", "test"); put("values", JsonObject(values)) }
        }
    }
}
