package app.roomeq.android.ma

import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

/**
 * The first bytes of a message, read before the rest arrives: the first two top-level keys and their values when those are strings,
 * numbers, booleans or null (an object or array value is not read). Music Assistant writes its dataclasses in field order
 * (music_assistant_models event.py MassEvent: event, object_id, data; api.py results: message_id, result, partial; ServerInfoMessage:
 * server_id, server_version, ...), so an event's type and object id are always in the head.
 */
class MessageHead(val firstKey: String?, val firstValue: String?, val secondKey: String?, val secondValue: String?) {
    /** The event type when the message is an event, else null. */
    val event: String? get() = if (firstKey == "event") firstValue else null
    /** The event's object id (player or queue id) when it is in the head, else null. */
    val objectId: String? get() = if (firstKey == "event" && secondKey == "object_id") secondValue else null
    /** The message id of a command result, else null. */
    val messageId: String? get() = if (firstKey == "message_id") firstValue else null

    override fun toString(): String = when {
        event != null -> "event $event" + (objectId?.let { " ($it)" } ?: "")
        messageId != null -> "result of message $messageId"
        else -> "message starting with ${firstKey ?: "?"}"
    }

    companion object {
        /** Reads the head from the first [len] bytes (UTF-8). Stops quietly where the bytes end or the JSON is not what it expects. */
        fun parse(b: ByteArray, len: Int): MessageHead {
            val p = HeadParser(b, len)
            val keys = arrayOfNulls<String>(2); val values = arrayOfNulls<String>(2)
            p.ws(); if (!p.eat('{'.code)) return MessageHead(null, null, null, null)
            for (i in 0 until 2) {
                p.ws(); if (i == 1 && !p.eat(','.code)) break
                p.ws(); val k = p.string() ?: break
                keys[i] = k
                p.ws(); if (!p.eat(':'.code)) break
                p.ws(); val v = p.scalar() ?: break
                values[i] = v.value
                if (!v.complete) break
            }
            return MessageHead(keys[0], values[0], keys[1], values[1])
        }
    }

    private class Scalar(val value: String?, val complete: Boolean)

    private class HeadParser(val b: ByteArray, val len: Int) {
        var i = 0
        fun ws() { while (i < len && (b[i].toInt() == ' '.code || b[i].toInt() == '\n'.code || b[i].toInt() == '\r'.code || b[i].toInt() == '\t'.code)) i++ }
        fun eat(c: Int): Boolean = if (i < len && b[i].toInt() == c) { i++; true } else false

        /** A JSON string at the cursor; null when it is not a string or is cut off. */
        fun string(): String? {
            if (!eat('"'.code)) return null
            val out = java.io.ByteArrayOutputStream()
            while (i < len) {
                val c = b[i].toInt() and 0xff
                when {
                    c == '"'.code -> { i++; return String(out.toByteArray(), Charsets.UTF_8) }
                    c == '\\'.code -> {
                        if (i + 1 >= len) return null
                        val e = b[i + 1].toInt().toChar()
                        i += 2
                        when (e) {
                            '"', '\\', '/' -> out.write(e.code)
                            'b' -> out.write(8); 'f' -> out.write(12); 'n' -> out.write(10); 'r' -> out.write(13); 't' -> out.write(9)
                            'u' -> {
                                if (i + 4 > len) return null
                                val cp = String(b, i, 4, Charsets.US_ASCII).toIntOrNull(16) ?: return null
                                i += 4
                                out.write(cp.toChar().toString().toByteArray(Charsets.UTF_8))
                            }
                            else -> return null
                        }
                    }
                    else -> { out.write(c); i++ }
                }
            }
            return null
        }

        /** A string, number, true/false or null; null when the value is an object or array or is cut off. */
        fun scalar(): Scalar? {
            if (i >= len) return null
            return when (b[i].toInt().toChar()) {
                '"' -> string()?.let { Scalar(it, true) }
                '{', '[' -> null
                else -> {
                    val s = i
                    while (i < len && b[i].toInt().toChar() !in ",}] \n\r\t") i++
                    if (i >= len) return null
                    val t = String(b, s, i - s, Charsets.US_ASCII)
                    Scalar(if (t == "null") null else t, true)
                }
            }
        }
    }
}

/**
 * Minimal WebSocket client (RFC 6455) for [MaClient], over TLS only, with permessage-deflate (RFC 7692) for what the server sends.
 *
 * Why not OkHttp's WebSocket: OkHttp hands every text message to the listener as one String, after holding the whole (inflated)
 * message in a buffer. Music Assistant 2.10.15 sends every authenticated socket a `tasks_updated` event with the FULL task list
 * whenever a task changes (server controllers/tasks/controller.py:970-973, webserver/websocket_client.py:604-616; there is no
 * per-client subscription, :554-619). On a server with a metadata backlog that is a 34 MB message every 30 s (58,888 tasks,
 * measured on a real 2.10.15 server). Each one cost the app the buffer, a byte copy, a 68 MB UTF-16 String on Android and a JSON tree
 * of 1.35 million entries, which ran the 256 MB Java heap out.
 *
 * Here a message is streamed: its first [HEAD_BYTES] bytes are read into a [MessageHead], [Listener.keep] decides from it, and a
 * message that is not kept is read off the socket and inflated in small chunks and dropped, never held. A kept message is held up to
 * [maxKeptBytes]; past that it is dropped too and reported through [Listener.onDropped].
 *
 * Callbacks come from the one reader thread, in order. [send] queues to a writer thread and never blocks on the network. A ping is
 * sent every [pingIntervalMs]; a ping still unanswered at the next one fails the socket (a half-open connection), like OkHttp's
 * pingInterval did. The server's pings (Music Assistant's 25 s heartbeat) are answered at once.
 */
internal class MaSocket(
    private val wsUrl: String,
    private val http: OkHttpClient,
    private val listener: Listener,
    private val maxKeptBytes: Int,
    private val pingIntervalMs: Long = 30_000,
) {
    interface Listener {
        fun onOpen()
        /** Decide from the head whether the message is read in full and passed to [onMessage]. */
        fun keep(head: MessageHead): Boolean
        fun onMessage(text: String)
        /** A message read and thrown away: not wanted, or kept but larger than the limit ([oversize]). */
        fun onDropped(head: MessageHead, bytes: Long, oversize: Boolean)
        fun onClosing(code: Int, reason: String)
        fun onClosed(code: Int, reason: String)
        fun onFailure(t: Throwable)
    }

    private val finished = AtomicBoolean(false)
    private val closeSent = AtomicBoolean(false)
    @Volatile private var raw: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var cancelled = false
    @Volatile private var awaitingPong = false
    private val pongs = AtomicLong(0)
    private var pingTask: ScheduledFuture<*>? = null
    private val queuedBytes = AtomicLong(0)
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "MA socket writer").apply { isDaemon = true } }
    private val random = SecureRandom()
    private var deflate = false
    private var serverNoContextTakeover = false

    /** Opens the connection on a new reader thread; the result arrives through the listener. */
    fun start() {
        Thread({ run() }, "MA socket reader").apply { isDaemon = true }.start()
    }

    /** Queues a text message. False when the socket is closing or gone, or more than [MAX_QUEUE_BYTES] are waiting. */
    fun send(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return enqueue(OP_TEXT, bytes)
    }

    /** Starts a polite close: sends a close frame, waits up to [CLOSE_WAIT_MS] for the server's, then drops the connection. */
    fun close(code: Int, reason: String?): Boolean {
        if (finished.get() || !closeSent.compareAndSet(false, true)) return false
        val r = (reason ?: "").toByteArray(Charsets.UTF_8)
        val p = ByteArray(2 + r.size); p[0] = (code shr 8).toByte(); p[1] = code.toByte(); r.copyInto(p, 2)
        writeLater(OP_CLOSE, p)
        SCHEDULER.schedule({ if (!finished.get()) fail(SocketTimeoutException("no close frame from the server within $CLOSE_WAIT_MS ms")) }, CLOSE_WAIT_MS, TimeUnit.MILLISECONDS)
        return true
    }

    /** Drops the connection at once (also while it is still connecting); the listener gets [Listener.onFailure]. */
    fun cancel() {
        cancelled = true
        fail(IOException("Canceled"))
    }

    // ---- reader ----------------------------------------------------------------------------------------

    private fun run() {
        try {
            val input = connect()
            if (cancelled) throw IOException("Canceled")
            listener.onOpen()
            pingTask = SCHEDULER.scheduleAtFixedRate({ ping() }, pingIntervalMs, pingIntervalMs, TimeUnit.MILLISECONDS)
            readLoop(input)
        } catch (e: Exception) {
            fail(e)
        } catch (e: Error) {
            fail(IOException("reader stopped: $e", e))
            throw e   // an OutOfMemoryError must still reach the app's crash report
        }
    }

    private fun connect(): InputStream {
        val uri = URI(wsUrl)
        val host = uri.host?.removePrefix("[")?.removeSuffix("]") ?: throw ProtocolException("no host in $wsUrl")
        val port = if (uri.port == -1) 443 else uri.port
        val path = (uri.rawPath?.ifEmpty { null } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        val addrs = http.dns.lookup(host)
        var last: Exception? = null
        var tcp: Socket? = null
        for (a in addrs) {
            if (cancelled) throw IOException("Canceled")
            val s = http.socketFactory.createSocket()
            raw = s
            try {
                s.connect(InetSocketAddress(a, port), http.connectTimeoutMillis.takeIf { it > 0 } ?: 10_000)
                tcp = s; break
            } catch (e: IOException) { last = e; runCatching { s.close() } }
        }
        val plain = tcp ?: throw (last ?: IOException("no address for $host"))
        val ssl = http.sslSocketFactory.createSocket(plain, host, port, true) as SSLSocket
        raw = ssl
        if (cancelled) { runCatching { ssl.close() }; throw IOException("Canceled") }
        if (!isIpAddress(host)) runCatching { ssl.sslParameters = ssl.sslParameters.apply { serverNames = listOf(SNIHostName(host)) } }
        val handshakeTimeout = http.connectTimeoutMillis.takeIf { it > 0 } ?: 10_000
        ssl.soTimeout = handshakeTimeout
        ssl.startHandshake()
        if (!http.hostnameVerifier.verify(host, ssl.session)) throw SSLPeerUnverifiedException("Hostname $host not verified (certificate does not match)")
        http.certificatePinner.check(host, ssl.session.peerCertificates.toList())

        val o = ssl.getOutputStream(); out = o
        val keyBytes = ByteArray(16).also { random.nextBytes(it) }
        val key = Base64.getEncoder().encodeToString(keyBytes)
        val hostHeader = (if (host.contains(':')) "[$host]" else host) + (if (port != 443) ":$port" else "")
        val req = "GET $path HTTP/1.1\r\nHost: $hostHeader\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Extensions: permessage-deflate\r\n" +
            "User-Agent: room-eq\r\n\r\n"
        synchronized(o) { o.write(req.toByteArray(Charsets.US_ASCII)); o.flush() }

        val input = BufferedInputStream(ssl.getInputStream(), 16 * 1024)
        val status = readLine(input)
        val code = status.split(' ').getOrNull(1)?.toIntOrNull()
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val c = line.indexOf(':')
            if (c > 0) {
                val k = line.substring(0, c).trim().lowercase()
                val v = line.substring(c + 1).trim()
                headers[k] = headers[k]?.let { "$it, $v" } ?: v
            }
            if (headers.size > 100) throw ProtocolException("too many response headers")
        }
        if (code != 101) throw ProtocolException("Expected HTTP 101 response but was '$code ${status.substringAfter(' ').substringAfter(' ')}'")
        if (!headers["upgrade"].orEmpty().equals("websocket", ignoreCase = true)) throw ProtocolException("Expected 'Upgrade' header value 'websocket'")
        if (!headers["connection"].orEmpty().lowercase().contains("upgrade")) throw ProtocolException("Expected 'Connection' header value 'Upgrade'")
        val expect = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)))
        if (headers["sec-websocket-accept"] != expect) throw ProtocolException("Expected 'Sec-WebSocket-Accept' header value '$expect'")
        headers["sec-websocket-extensions"]?.let { ext ->
            for (e in ext.split(',')) {
                val parts = e.split(';').map { it.trim() }
                if (parts[0].isEmpty()) continue
                if (!parts[0].equals("permessage-deflate", ignoreCase = true)) throw ProtocolException("unexpected extension: ${parts[0]}")
                deflate = true
                serverNoContextTakeover = parts.drop(1).any { it.equals("server_no_context_takeover", ignoreCase = true) }
            }
        }
        ssl.soTimeout = 0   // the socket idles between messages; dead links are found by the ping
        return input
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw EOFException("connection closed during the WebSocket upgrade")
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) throw ProtocolException("response header line too long")
        }
    }

    private fun readLoop(input: InputStream) {
        val buf = ByteArray(16 * 1024)
        val inflater = if (deflate) Inflater(true) else null
        val inflated = ByteArray(32 * 1024)
        val sink = Sink()
        var inMessage = false
        var compressed = false
        try {
            while (true) {
                val b0 = input.read(); if (b0 < 0) throw EOFException("the server closed the connection without a close frame")
                val b1 = readByte(input)
                val fin = b0 and 0x80 != 0
                val rsv1 = b0 and 0x40 != 0
                if (b0 and 0x30 != 0) throw ProtocolException("reserved bits set")
                val op = b0 and 0x0f
                if (b1 and 0x80 != 0) throw ProtocolException("server frames must not be masked")
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = ((readByte(input) shl 8) or readByte(input)).toLong()
                else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or readByte(input).toLong() }; if (len < 0) throw ProtocolException("frame too long") }
                if (op >= 8) {
                    if (!fin || len > 125) throw ProtocolException("bad control frame")
                    val p = ByteArray(len.toInt()); readFully(input, p, len.toInt())
                    when (op) {
                        OP_CLOSE -> {
                            val code = if (p.size >= 2) ((p[0].toInt() and 0xff) shl 8) or (p[1].toInt() and 0xff) else 1005
                            val reason = if (p.size > 2) String(p, 2, p.size - 2, Charsets.UTF_8) else ""
                            listener.onClosing(code, reason)
                            if (closeSent.compareAndSet(false, true)) {
                                val echo = if (p.size >= 2) byteArrayOf(p[0], p[1]) else ByteArray(0)
                                runCatching { writeNow(OP_CLOSE, echo) }
                            }
                            if (finished.compareAndSet(false, true)) { cleanup(); listener.onClosed(code, reason) }
                            return
                        }
                        OP_PING -> writeLater(OP_PONG, p)
                        OP_PONG -> { awaitingPong = false; pongs.incrementAndGet() }
                        else -> throw ProtocolException("unknown control opcode $op")
                    }
                    continue
                }
                when (op) {
                    OP_TEXT, OP_BINARY -> {
                        if (inMessage) throw ProtocolException("new message before the last one ended")
                        inMessage = true
                        compressed = rsv1
                        if (compressed && inflater == null) throw ProtocolException("compressed frame without permessage-deflate")
                        sink.begin(binary = op == OP_BINARY)
                    }
                    OP_CONTINUATION -> if (!inMessage || rsv1) throw ProtocolException("unexpected continuation frame")
                    else -> throw ProtocolException("unknown opcode $op")
                }
                var left = len
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw EOFException("connection closed inside a frame")
                    left -= n
                    if (compressed) inflate(inflater!!, buf, n, inflated, sink) else sink.write(buf, 0, n)
                }
                if (fin) {
                    if (compressed) {
                        inflate(inflater!!, DEFLATE_TAIL, DEFLATE_TAIL.size, inflated, sink)
                        if (serverNoContextTakeover) inflater.reset()
                    }
                    inMessage = false
                    sink.finish()
                }
            }
        } finally {
            inflater?.end()
        }
    }

    private fun inflate(inf: Inflater, src: ByteArray, n: Int, out: ByteArray, sink: Sink) {
        inf.setInput(src, 0, n)
        try {
            while (true) {
                val k = inf.inflate(out)
                if (k > 0) sink.write(out, 0, k)
                if (k == 0 && (inf.needsInput() || inf.finished() || inf.needsDictionary())) break
            }
        } catch (e: DataFormatException) { throw ProtocolException("bad compressed data: ${e.message}") }
    }

    /** Collects one message: the head first, then the rest is either kept (up to the limit) or counted and dropped. */
    private inner class Sink {
        private val headBuf = ByteArray(HEAD_BYTES)
        private var headLen = 0
        private var decided = false
        private var keeping = false
        private var oversize = false
        private var binary = false
        private var head: MessageHead? = null
        private var kept: ByteArray? = null
        private var keptLen = 0
        private var total = 0L

        fun begin(binary: Boolean) {
            this.binary = binary
            headLen = 0; decided = false; keeping = false; oversize = false; head = null; keptLen = 0; total = 0
        }

        fun write(b: ByteArray, off: Int, n: Int) {
            total += n
            var o = off; var left = n
            if (!decided) {
                val k = minOf(left, HEAD_BYTES - headLen)
                b.copyInto(headBuf, headLen, o, o + k); headLen += k; o += k; left -= k
                if (headLen == HEAD_BYTES) decide()
            }
            if (decided && keeping && left > 0) append(b, o, left)
        }

        private fun decide() {
            decided = true
            val h = MessageHead.parse(headBuf, headLen)
            head = h
            keeping = !binary && listener.keep(h)
            if (keeping) append(headBuf, 0, headLen)
        }

        private fun append(b: ByteArray, off: Int, n: Int) {
            if (!keeping) return
            if (keptLen.toLong() + n > maxKeptBytes) { keeping = false; oversize = true; if ((kept?.size ?: 0) > KEEP_BUFFER_START) kept = null; return }
            var k = kept ?: ByteArray(KEEP_BUFFER_START).also { kept = it }
            if (keptLen + n > k.size) {
                var size = k.size
                while (size < keptLen + n) size = minOf(maxKeptBytes, size * 2).coerceAtLeast(keptLen + n)
                k = k.copyOf(size); kept = k
            }
            b.copyInto(k, keptLen, off, off + n); keptLen += n
        }

        fun finish() {
            if (!decided) decide()
            val h = head!!
            if (keeping) {
                val text = String(kept!!, 0, keptLen, Charsets.UTF_8)
                if (kept!!.size > KEEP_BUFFER_START) kept = null   // do not hold a large buffer between messages
                keptLen = 0
                listener.onMessage(text)
            } else {
                listener.onDropped(h, total, oversize)
            }
        }
    }

    private fun readByte(input: InputStream): Int { val c = input.read(); if (c < 0) throw EOFException("connection closed inside a frame header"); return c }

    private fun readFully(input: InputStream, b: ByteArray, n: Int) {
        var o = 0
        while (o < n) { val k = input.read(b, o, n - o); if (k < 0) throw EOFException("connection closed inside a frame"); o += k }
    }

    // ---- writer ----------------------------------------------------------------------------------------

    private fun enqueue(op: Int, payload: ByteArray): Boolean {
        if (finished.get() || closeSent.get() || out == null) return false
        if (queuedBytes.get() + payload.size > MAX_QUEUE_BYTES) return false
        writeLater(op, payload)
        return true
    }

    private fun writeLater(op: Int, payload: ByteArray) {
        queuedBytes.addAndGet(payload.size.toLong())
        try {
            writer.execute {
                try { writeNow(op, payload) } catch (e: IOException) { fail(e) } finally { queuedBytes.addAndGet(-payload.size.toLong()) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { queuedBytes.addAndGet(-payload.size.toLong()) }
    }

    /** One masked frame (RFC 6455 5.3: a client masks everything it sends). */
    private fun writeNow(op: Int, payload: ByteArray) {
        val o = out ?: throw IOException("not connected")
        val n = payload.size
        val header = java.io.ByteArrayOutputStream(14)
        header.write(0x80 or op)
        when {
            n <= 125 -> header.write(0x80 or n)
            n <= 0xffff -> { header.write(0x80 or 126); header.write(n shr 8); header.write(n) }
            else -> { header.write(0x80 or 127); for (s in 56 downTo 0 step 8) header.write((n.toLong() shr s).toInt()) }
        }
        val mask = ByteArray(4).also { random.nextBytes(it) }
        header.write(mask)
        val masked = ByteArray(n) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() }
        synchronized(o) { o.write(header.toByteArray()); o.write(masked); o.flush() }
    }

    private fun ping() {
        if (finished.get()) return
        if (awaitingPong) { fail(SocketTimeoutException("sent ping but didn't receive pong within $pingIntervalMs ms (after ${pongs.get()} successful ping/pongs)")); return }
        awaitingPong = true
        writeLater(OP_PING, ByteArray(0))
    }

    // ---- end -------------------------------------------------------------------------------------------

    private fun fail(t: Throwable) {
        if (!finished.compareAndSet(false, true)) return
        cleanup()
        listener.onFailure(t)
    }

    private fun cleanup() {
        pingTask?.cancel(false)
        writer.shutdown()
        // let a queued close frame go out first, then drop the TCP connection
        SCHEDULER.execute {
            runCatching { writer.awaitTermination(200, TimeUnit.MILLISECONDS) }
            writer.shutdownNow()
            runCatching { raw?.close() }
        }
        if (cancelled) runCatching { raw?.close() }
    }

    internal companion object {
        const val HEAD_BYTES = 512
        const val KEEP_BUFFER_START = 64 * 1024
        const val MAX_QUEUE_BYTES = 16L * 1024 * 1024
        const val CLOSE_WAIT_MS = 2_000L
        const val OP_CONTINUATION = 0x0
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val DEFLATE_TAIL = byteArrayOf(0, 0, 0xff.toByte(), 0xff.toByte())

        /** Shared timer for pings and close timeouts. */
        val SCHEDULER: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "MA socket timer").apply { isDaemon = true } }

        fun isIpAddress(host: String) = host.contains(':') || host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
    }
}
