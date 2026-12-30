package app.roomeq.android.engine.serve

import app.roomeq.android.engine.Scheduling
import app.roomeq.android.engine.ServeStat
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The tiny HTTP server that hands the test sounds to Music Assistant (its ffmpeg fetches the URLs directly).
 *
 *  - Plain HTTP: Music Assistant verifies TLS certificates and a phone has no certificate it would accept. What is served is test
 *    sounds only, and [StimulusHost] keeps the server open only while they play.
 *  - Listens on one private address ([bind], must be RFC 1918; a random free port) and drops every connection whose source
 *    is not private ([allowPeer], RFC 1918 by default) before any byte is read, logging it.
 *  - Serves only the files in [files], read-only, under `/s/<token>/<name>`; the 128-bit random token is new for every
 *    server instance and stops working when [stop] runs. GET and HEAD, single byte ranges (ffmpeg may seek).
 *  - Everything else (other paths, other methods, other tokens) is refused without saying which part was wrong.
 */
class StimulusServer(
    private val bind: InetAddress,
    private val files: Map<String, ByteArray>,
    private val log: (String) -> Unit = {},
    private val allowPeer: (InetAddress) -> Boolean = PrivateNet::isRfc1918,
    private val maxConnections: Int = 8,
    private val readTimeoutMs: Int = 20_000,
    /** Overall time allowed for the request headers (a socket timeout alone cannot stop a client that trickles bytes). */
    private val headerDeadlineMs: Long = 10_000,
    /** How long a kept-alive connection may sit idle between two requests. */
    private val keepAliveIdleMs: Int = 5_000,
    /** Open connections allowed from one peer address. */
    private val maxPerAddress: Int = 4,
    /** Called with every file answer (not HEAD, not errors): how fast it was delivered. */
    private val onServed: (ServeStat) -> Unit = {},
    /**
     * The longest one file answer may take. A peer that stops reading (or vanished) would else hold its download, and with it the
     * server, open for good. Far above any real one: the longest file is 70 s and Music Assistant reads it in well under that.
     */
    private val maxDownloadMs: Long = 5 * 60_000L,
) {
    init { require(PrivateNet.isRfc1918(bind)) { "The test-sound server only listens on private addresses (got a public one)." } }

    /** Unguessable path part of this instance. */
    val token: String = ByteArray(StimulusToken.BYTES).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    @Volatile private var server: java.net.ServerSocket? = null
    @Volatile private var running = false
    private var acceptor: Thread? = null
    private var pool: ExecutorService? = null
    private val open: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val servingThread = ThreadLocal<String>()
    private var watchdog: java.util.concurrent.ScheduledExecutorService? = null
    /** True: no new file answer is started (the host waits for the last download before it closes). Running ones finish. */
    @Volatile var draining = false
    /** The last [MAX_STATS] file answers, oldest first. */
    val stats = java.util.concurrent.CopyOnWriteArrayList<ServeStat>()

    /** The port, valid after [start]. */
    val port: Int get() = server?.localPort ?: -1
    val isRunning: Boolean get() = running

    /** File answers being sent right now: the host does not close the server while there is one. */
    val activeDownloads: Int get() = downloads.get()
    private val downloads = AtomicInteger()
    val refusedConnections = AtomicInteger()
    val requestsServed = AtomicInteger()
    private val logged = AtomicInteger()

    fun baseUrl(): String = "http://${bind.hostAddress}:$port/s/$token/"

    @Synchronized fun start() {
        check(!running) { "already started" }
        val ss = java.net.ServerSocket(0, 16, bind)
        server = ss
        running = true
        // the threads that deliver the test sound have a real-time deadline: they raise their own priority once they run (Scheduling)
        val tf = java.util.concurrent.ThreadFactory { r -> Thread({ servingThread.set(Scheduling.raiseServing()); r.run() }, "roomeq-serve").apply { isDaemon = true } }
        pool = Executors.newCachedThreadPool(tf)
        // a cancelled deadline leaves the queue at once, not only when it would have fired
        watchdog = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r -> Thread(r, "roomeq-serve-watchdog").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        acceptor = Thread({ Scheduling.raiseServing(); acceptLoop(ss) }, "roomeq-accept").apply { isDaemon = true; start() }
        log("Test sounds: serving over plain http on ${bind.hostAddress}:${ss.localPort} (private network only), ${files.size} files")
    }

    @Synchronized fun stop() {
        if (!running) return
        running = false
        // Every step runs even when an earlier one fails, so a stop never leaves the pool or the watchdog running.
        runCatching { server?.close() }
        // A handler removes its own socket from [open] when its connection ends, at any moment. toTypedArray() is the set's own toArray,
        // which tolerates that; toList() reads the size and then iterates, and with one socket left it threw NoSuchElementException.
        runCatching { open.toTypedArray().forEach { runCatching { it.close() } } }
        runCatching { open.clear() }
        runCatching { pool?.shutdownNow() }
        runCatching { watchdog?.shutdownNow() }
        runCatching { acceptor?.join(2_000) }
        log("Test sounds: server stopped (${requestsServed.get()} requests served, ${refusedConnections.get()} connections refused)")
    }

    private fun logLimited(msg: String) {
        val n = logged.incrementAndGet()
        if (n <= 40) log(msg) else if (n == 41) log("Test sounds: further server events are not logged one by one")
    }

    private fun acceptLoop(ss: java.net.ServerSocket) {
        while (running) {
            val s = try { ss.accept() } catch (e: IOException) { if (running) logLimited("Test sounds: accept failed: ${e.javaClass.simpleName}"); return }
            val peer = s.inetAddress
            if (!allowPeer(peer)) {
                refusedConnections.incrementAndGet()
                logLimited("Test sounds: refused a connection from ${peer.hostAddress} (not a private address)")
                runCatching { s.close() }
                continue
            }
            if (open.size >= maxConnections) {
                logLimited("Test sounds: refused a connection from ${peer.hostAddress} (too many open connections)")
                runCatching { s.close() }
                continue
            }
            if (open.count { it.inetAddress == peer } >= maxPerAddress) {
                logLimited("Test sounds: refused a connection from ${peer.hostAddress} (too many open connections from this address)")
                runCatching { s.close() }
                continue
            }
            open += s
            try { pool?.execute { handle(s) } } catch (e: Exception) { open -= s; runCatching { s.close() } }
        }
    }

    // ------------------------------------------------------------ HTTP

    private class Request(val method: String, val path: String, val version: String, val headers: Map<String, String>)

    private fun handle(s: Socket) {
        try {
            s.soTimeout = readTimeoutMs
            val input = BufferedInputStream(s.getInputStream(), 8192)
            val out = s.getOutputStream()
            var served = 0
            while (running && served < 200) {
                val dl = deadline(s)
                if (served > 0) s.soTimeout = keepAliveIdleMs
                val req = try { readRequest(input, onFirstByte = { s.soTimeout = readTimeoutMs }) } catch (e: BadRequest) { respond(out, e.status, e.text, closeAfter = true); return } finally { dl.cancel(false) } ?: return
                served++
                val keep = respondTo(req, out, s)
                if (!keep) return
            }
        } catch (e: IOException) {
            // client went away or timeout: nothing to serve any more
        } catch (e: RuntimeException) {
            logLimited("Test sounds: a connection failed: ${e.javaClass.simpleName}")
        } finally {
            open -= s
            runCatching { s.close() }
        }
    }

    /** Closes [s] after [afterMs] unless the returned future is cancelled first. */
    private fun deadline(s: Socket, afterMs: Long = headerDeadlineMs): java.util.concurrent.Future<*> =
        try { watchdog!!.schedule({ runCatching { s.close() } }, afterMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        catch (e: java.util.concurrent.RejectedExecutionException) { runCatching { s.close() }; java.util.concurrent.CompletableFuture<Unit>() }

    private class BadRequest(val status: Int, val text: String) : Exception()

    /** null on a clean end of the connection before any byte of a request. */
    private fun readRequest(input: BufferedInputStream, onFirstByte: () -> Unit = {}): Request? {
        var total = 0
        fun line(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else throw BadRequest(400, "Bad Request")
                if (total == 0) onFirstByte()
                total++
                if (total > MAX_HEADER_BYTES) throw BadRequest(431, "Request Header Fields Too Large")
                if (c == '\n'.code) return sb.toString().removeSuffix("\r")
                sb.append(c.toChar())
            }
        }
        val first = line() ?: return null
        val parts = first.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw BadRequest(400, "Bad Request")
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val l = line() ?: throw BadRequest(400, "Bad Request")
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i <= 0 || headers.size >= 40) throw BadRequest(400, "Bad Request")
            headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        return Request(parts[0], parts[1], parts[2], headers)
    }

    /** Answers one request; returns true when the connection may be used for another one. */
    private fun respondTo(req: Request, out: OutputStream, socket: Socket): Boolean {
        val peer = socket.inetAddress
        val keep = req.version == "HTTP/1.1" && !req.headers["connection"].orEmpty().lowercase().contains("close")
        if (req.method != "GET" && req.method != "HEAD") { respond(out, 405, "Method Not Allowed", closeAfter = true, extra = "Allow: GET, HEAD\r\n"); return false }
        val bytes = lookup(req.path)
        if (bytes == null || !running || draining) {
            logLimited("Test sounds: refused a request from ${peer.hostAddress} (no such file)")
            respond(out, 404, "Not Found", closeAfter = keep.not())
            return keep
        }
        val name = req.path.substringBefore('?').substringAfterLast('/')
        val size = bytes.size.toLong()
        val range = parseRange(req.headers["range"], size)
        val head = req.method == "HEAD"
        val t0 = System.nanoTime()
        var firstByteMs = 0L
        fun record(sent: Long, from: Int) {
            if (head) return
            val total = (System.nanoTime() - t0) / 1_000_000
            val st = ServeStat(name, sent, firstByteMs, total, ServeStat.wavSeconds(bytes, sent), servingThread.get() ?: "unknown", Scheduling.sweepActive)
            stats += st; while (stats.size > MAX_STATS) runCatching { stats.removeAt(0) }   // the last MAX_STATS only
            onServed(st)
        }
        // heavy work (the analysis) steps back while a test sound is being sent, and only then (see Scheduling)
        val sending = !head && range !is Rng.Unsatisfiable
        val limit = if (sending) deadline(socket, maxDownloadMs) else null
        if (sending) { downloads.incrementAndGet(); Scheduling.sweepBegin() }
        try { when (range) {
            is Rng.Unsatisfiable -> { respond(out, 416, "Range Not Satisfiable", closeAfter = !keep, extra = "Content-Range: bytes */$size\r\n"); return keep }
            is Rng.Part -> {
                val len = range.to - range.from + 1
                writeHead(out, 206, "Partial Content", len, keep, "Content-Range: bytes ${range.from}-${range.to}/$size\r\n")
                out.flush()
                firstByteMs = (System.nanoTime() - t0) / 1_000_000
                if (!head) writeBody(out, bytes, range.from.toInt(), len.toInt())
                out.flush()
                record(len, range.from.toInt())
                logLimited("Test sounds: ${req.method} $name bytes ${range.from}-${range.to} to ${peer.hostAddress}")
            }
            else -> {
                writeHead(out, 200, "OK", size, keep, "")
                out.flush()
                firstByteMs = (System.nanoTime() - t0) / 1_000_000
                if (!head) writeBody(out, bytes, 0, bytes.size)
                out.flush()
                record(size, 0)
                logLimited("Test sounds: ${req.method} $name (whole file) to ${peer.hostAddress}")
            }
        } } finally { limit?.cancel(false); if (sending) { Scheduling.sweepEnd(); downloads.decrementAndGet() } }
        requestsServed.incrementAndGet()
        return keep
    }

    /** The bytes for `/s/<token>/<name>[?query]`, or null (wrong token, unknown name, anything else). */
    private fun lookup(rawPath: String): ByteArray? {
        val p = rawPath.substringBefore('?')
        if (!p.startsWith("/s/")) return null
        val rest = p.removePrefix("/s/")
        val slash = rest.indexOf('/')
        if (slash < 0) return null
        val tok = rest.substring(0, slash)
        val name = rest.substring(slash + 1)
        val okTok = MessageDigest.isEqual(tok.toByteArray(Charsets.US_ASCII), token.toByteArray(Charsets.US_ASCII))
        val bytes = files[name]
        return if (okTok) bytes else null
    }

    private sealed class Rng {
        object None : Rng()
        object Unsatisfiable : Rng()
        class Part(val from: Long, val to: Long) : Rng()
    }

    private fun parseRange(h: String?, size: Long): Rng {
        if (h == null) return Rng.None
        val v = h.trim()
        if (!v.lowercase().startsWith("bytes=")) return Rng.None
        val spec = v.substring(6).trim()
        if (spec.contains(',')) return Rng.None   // several ranges: a full answer is allowed
        val dash = spec.indexOf('-')
        if (dash < 0) return Rng.None
        val a = spec.substring(0, dash).trim(); val b = spec.substring(dash + 1).trim()
        return try {
            if (a.isEmpty()) {
                val n = b.toLong()
                if (n <= 0) Rng.Unsatisfiable else Rng.Part(maxOf(0L, size - n), size - 1)
            } else {
                val from = a.toLong()
                val to = if (b.isEmpty()) size - 1 else minOf(b.toLong(), size - 1)
                if (from >= size || to < from) Rng.Unsatisfiable else Rng.Part(from, to)
            }
        } catch (e: NumberFormatException) { Rng.None }
    }

    /** The body in 64 kB writes, so a slow reader is seen as it goes and no write is one huge call. */
    private fun writeBody(out: OutputStream, b: ByteArray, from: Int, len: Int) {
        var o = from; val end = from + len
        while (o < end) { val n = minOf(CHUNK, end - o); out.write(b, o, n); o += n }
    }

    private fun writeHead(out: OutputStream, status: Int, text: String, length: Long, keep: Boolean, extra: String) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(text).append("\r\n")
        sb.append("Content-Type: audio/wav\r\n")
        sb.append("Content-Length: ").append(length).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append(extra)
        sb.append("Connection: ").append(if (keep) "keep-alive" else "close").append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun respond(out: OutputStream, status: Int, text: String, closeAfter: Boolean, extra: String = "") {
        val body = text.toByteArray(Charsets.US_ASCII)
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(text).append("\r\n")
        sb.append("Content-Type: text/plain\r\nContent-Length: ").append(body.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n").append(extra)
        sb.append("Connection: ").append(if (closeAfter) "close" else "keep-alive").append("\r\n\r\n")
        try { out.write(sb.toString().toByteArray(Charsets.US_ASCII)); out.write(body); out.flush() } catch (e: IOException) { }
    }

    private companion object { const val MAX_HEADER_BYTES = 16 * 1024; const val CHUNK = 64 * 1024; const val MAX_STATS = 200 }
}
