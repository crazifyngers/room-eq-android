package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.Deflater

/**
 * A bare WebSocket server speaking Music Assistant's protocol, for traffic too large for MockWebServer (OkHttp's server side refuses
 * to send a message over 16 MB, and Music Assistant sends 34 MB ones). Frames are written by hand (RFC 6455), unmasked, and compressed
 * with permessage-deflate when the client offers it (Music Assistant's aiohttp server does that by default: WebSocketResponse
 * compress=True). Answers `auth`, `players/get` (a canned player) and anything else with null; [hugeResultFor] answers a command with
 * a result of [hugeResultBytes]. Test use only.
 */
class RawMaServer {
    private val held = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
    private val certs = HandshakeCertificates.Builder().heldCertificate(held).build()
    val certificatePem: String = held.certificatePem()
    val clientCertificates: HandshakeCertificates = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
    private val server: ServerSocket = certs.sslContext().serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("localhost"))
    val port: Int get() = server.localPort
    val url: String get() = "wss://localhost:$port/ws"
    private val conns = CopyOnWriteArrayList<Conn>()
    @Volatile var hugeResultFor: String? = null
    @Volatile var hugeResultBytes: Int = 0
    val connections: Int get() = conns.count { !it.closed }

    fun start(): RawMaServer {
        Thread({
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                Thread({ runCatching { Conn(s).run() } }, "raw-ma-conn").apply { isDaemon = true }.start()
            }
        }, "raw-ma-accept").apply { isDaemon = true }.start()
        return this
    }

    fun stop() { runCatching { server.close() }; conns.forEach { it.kill() } }

    /** Sends [text] to every open connection; blocks while the client is slow to read (TCP back-pressure). */
    fun broadcast(text: String) { val b = text.toByteArray(Charsets.UTF_8); conns.forEach { if (!it.closed) runCatching { it.sendText(b) } } }

    /** Same, with the bytes compressed once (no context takeover is negotiated, so a compressed message can be sent again). */
    fun prepared(text: String): Prepared = Prepared(text.toByteArray(Charsets.UTF_8))
    fun broadcast(p: Prepared) { conns.forEach { if (!it.closed) runCatching { it.sendPrepared(p) } } }

    class Prepared(val raw: ByteArray) { val deflated: ByteArray by lazy { deflate(raw) } }

    private inner class Conn(val s: Socket) {
        @Volatile var closed = false
        private lateinit var out: OutputStream
        private var deflate = false

        fun kill() { closed = true; runCatching { s.close() } }

        fun run() {
            val input = BufferedInputStream(s.getInputStream())
            out = s.getOutputStream()
            val headers = HashMap<String, String>()
            readLine(input)
            while (true) { val l = readLine(input); if (l.isEmpty()) break; val c = l.indexOf(':'); if (c > 0) headers[l.substring(0, c).trim().lowercase()] = l.substring(c + 1).trim() }
            val key = headers["sec-websocket-key"] ?: return kill()
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            deflate = headers["sec-websocket-extensions"].orEmpty().contains("permessage-deflate")
            val ext = if (deflate) "Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover; client_no_context_takeover\r\n" else ""
            synchronized(this) {
                out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n$ext\r\n".toByteArray()); out.flush()
            }
            conns += this
            sendText("""{"server_id":"raw","server_version":"2.10.15","schema_version":65,"min_supported_schema_version":28}""".toByteArray())
            try {
                while (!closed) {
                    val (op, payload) = readFrame(input) ?: break
                    when (op) {
                        1 -> handle(String(payload, Charsets.UTF_8))
                        8 -> { synchronized(this) { frame(8, payload.copyOf(minOf(2, payload.size)), false) }; break }
                        9 -> synchronized(this) { frame(10, payload, false) }
                    }
                }
            } finally { closed = true; conns -= this; runCatching { s.close() } }
        }

        private fun handle(text: String) {
            val o = Json.parseToJsonElement(text).jsonObject
            val id = o["message_id"]!!.jsonPrimitive.content
            val cmd = o["command"]!!.jsonPrimitive.content
            if (cmd == hugeResultFor) {
                val sb = StringBuilder(hugeResultBytes + 64).append("""{"message_id":"$id","result":[""")
                while (sb.length < hugeResultBytes) sb.append("\"").append("x".repeat(1000)).append("\",")
                sb.append("\"end\"],\"partial\":false}")
                sendText(sb.toString().toByteArray()); return
            }
            val result = when (cmd) {
                "auth" -> """{"authenticated":true,"user":{"username":"tester","role":"admin"}}"""
                "players/get" -> MaTraffic.playerJson((o["args"] as JsonObject)["player_id"]!!.jsonPrimitive.content, 0)
                else -> "null"
            }
            sendText("""{"message_id":"$id","result":$result,"partial":false}""".toByteArray())
        }

        fun sendText(raw: ByteArray) = sendPrepared(Prepared(raw))

        fun sendPrepared(p: Prepared) = synchronized(this) { if (deflate) frame(1, p.deflated, true) else frame(1, p.raw, false) }

        private fun frame(op: Int, payload: ByteArray, rsv1: Boolean) {
            val h = ByteArrayOutputStream()
            h.write(0x80 or (if (rsv1) 0x40 else 0) or op)
            val n = payload.size
            when {
                n <= 125 -> h.write(n)
                n <= 0xffff -> { h.write(126); h.write(n shr 8); h.write(n) }
                else -> { h.write(127); for (sh in 56 downTo 0 step 8) h.write((n.toLong() shr sh).toInt()) }
            }
            out.write(h.toByteArray()); out.write(payload); out.flush()
        }
    }

    companion object {
        fun deflate(raw: ByteArray): ByteArray {
            val d = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            d.setInput(raw)
            val bos = ByteArrayOutputStream(raw.size / 8 + 64)
            val buf = ByteArray(64 * 1024)
            while (true) { val k = d.deflate(buf, 0, buf.size, Deflater.SYNC_FLUSH); bos.write(buf, 0, k); if (k < buf.size && d.needsInput()) break }
            d.end()
            val b = bos.toByteArray()
            return b.copyOf(b.size - 4)   // RFC 7692 7.2.1: drop the 00 00 ff ff tail
        }

        private fun readLine(i: InputStream): String {
            val sb = StringBuilder()
            while (true) { val c = i.read(); if (c < 0) throw java.io.EOFException(); if (c == '\n'.code) return sb.toString().trimEnd('\r'); sb.append(c.toChar()) }
        }

        private fun readFrame(i: InputStream): Pair<Int, ByteArray>? {
            val b0 = i.read(); if (b0 < 0) return null
            val b1 = i.read()
            var len = (b1 and 0x7f).toLong()
            if (len == 126L) len = ((i.read() shl 8) or i.read()).toLong() else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or i.read().toLong() } }
            val mask = if (b1 and 0x80 != 0) ByteArray(4).also { readFully(i, it) } else null
            val p = ByteArray(len.toInt()); readFully(i, p)
            if (mask != null) for (k in p.indices) p[k] = (p[k].toInt() xor mask[k and 3].toInt()).toByte()
            return (b0 and 0x0f) to p
        }

        private fun readFully(i: InputStream, b: ByteArray) { var o = 0; while (o < b.size) { val k = i.read(b, o, b.size - o); if (k < 0) throw java.io.EOFException(); o += k } }
    }
}

/**
 * Music Assistant 2.10.15 event traffic with real sizes, measured on a live server for 20 minutes (idle, metadata backlog): a
 * `tasks_updated` event of 34.3 MB every 30 s (58,888 task objects of ~580 bytes: 58,782 pending metadata lookups), player_updated
 * ~2.3 KB, media_item_updated ~3.9 KB. The texts here are synthetic with the same shape and size; names carry an em dash so they
 * are not plain ASCII (Android stores such a String with 2 bytes per character, as it would the real names).
 */
object MaTraffic {
    const val REAL_TASK_COUNT = 58_888

    fun tasksUpdated(count: Int = REAL_TASK_COUNT): String {
        val sb = StringBuilder(count * 600 + 64)
        sb.append("""{"event":"tasks_updated","object_id":null,"data":[""")
        for (i in 0 until count) {
            if (i > 0) sb.append(',')
            val h = String.format("%032x", i.toLong() * 2654435761L)
            sb.append("""{"name":"Update metadata for Track $i — Some Album Title","id":"metadata_lookup_$h","status":"pending","logs":[],"schedule":null,""")
            sb.append(""""last_run":null,"next_run":null,"user_id":null,"last_run_user_id":null,"created_at":"2026-01-01T12:38:52.406401+00:00",""")
            sb.append(""""updated_at":"2026-01-01T12:38:52.406439+00:00","started_at":null,"finished_at":null,"last_error":null,"failure_count":0,""")
            sb.append(""""failure_messages":[],"metadata":{"task_domain":"metadata_lookup","item_uri":"library://track/$i"},"progress":null,""")
            sb.append(""""progress_text":null,"allow_retry":false,"allow_cancel":true,"report":null}""")
        }
        return sb.append("]}").toString()
    }

    /** A player object of ~2.3 KB. */
    fun playerJson(pid: String, n: Int): String {
        val filler = (0 until 12).joinToString(",") { """"extra_$it":"${"v".repeat(120)}"""" }
        return """{"player_id":"$pid","provider":"test","type":"player","name":"Player $pid","available":true,"powered":true,""" +
            """"playback_state":"idle","volume_level":30,"volume_muted":false,"elapsed_time":$n.0,"group_members":[],"synced_to":null,$filler}"""
    }

    fun playerUpdated(pid: String, n: Int): String = """{"event":"player_updated","object_id":"$pid","data":${playerJson(pid, n)}}"""

    fun mediaItemUpdated(n: Int): String =
        """{"event":"media_item_updated","object_id":"library://album/$n","data":{"item_id":"$n","name":"Album $n","metadata":{"description":"${"d".repeat(3700)}"}}}"""
}
