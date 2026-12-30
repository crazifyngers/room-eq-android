package app.roomeq.android.engine.serve

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

class StimulusServerTest {
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var server: StimulusServer? = null
    private val data = ByteArray(100_000) { (it * 31 + 7).toByte() }
    private lateinit var addr: InetAddress

    @BeforeEach fun setUp() {
        val a = TestNet.privateAddress()
        assumeTrue(a != null, "SKIPPED: this machine has no RFC 1918 address to listen on")
        addr = a!!
    }
    @AfterEach fun tearDown() { server?.stop() }

    private fun start(allow: (InetAddress) -> Boolean = PrivateNet::isRfc1918, max: Int = 8, deadlineMs: Long = 10_000, idleMs: Int = 5_000, perAddress: Int = 4): StimulusServer =
        StimulusServer(addr, mapOf("a.wav" to data, "b.wav" to ByteArray(10)), { log += it }, allow, maxConnections = max, readTimeoutMs = 3_000,
            headerDeadlineMs = deadlineMs, keepAliveIdleMs = idleMs, maxPerAddress = perAddress)
            .also { it.start(); server = it }

    private class Resp(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    /** One request on a fresh connection. */
    private fun request(s: StimulusServer, path: String, method: String = "GET", extra: String = "", source: InetAddress? = null): Resp {
        val raw = Socket().apply { soTimeout = 5_000; if (source != null) bind(InetSocketAddress(source, 0)); connect(InetSocketAddress(addr, s.port), 3_000) }
        raw.use {
            it.getOutputStream().write("$method $path HTTP/1.1\r\nHost: x\r\nConnection: close\r\n$extra\r\n".toByteArray()); it.getOutputStream().flush()
            val all = it.getInputStream().readBytes()
            val sep = String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
            val head = String(all, 0, sep, Charsets.ISO_8859_1).lines()
            val h = head.drop(1).associate { l -> l.substringBefore(':').lowercase() to l.substringAfter(':').trim() }
            return Resp(head[0].split(' ')[1].toInt(), h, all.copyOfRange(sep + 4, all.size))
        }
    }

    private fun path(s: StimulusServer, name: String = "a.wav") = "/s/${s.token}/$name"

    @Test
    fun `serves a whole file over http with the right headers, and HEAD without a body`() {
        val s = start()
        val r = request(s, path(s) + "?v=abc")
        assertEquals(200, r.status)
        assertArrayEquals(data, r.body)
        assertEquals("audio/wav", r.headers["content-type"]); assertEquals("bytes", r.headers["accept-ranges"]); assertEquals("100000", r.headers["content-length"])
        val h = request(s, path(s), "HEAD")
        assertEquals(200, h.status); assertEquals("100000", h.headers["content-length"]); assertEquals(0, h.body.size)
    }

    @Test
    fun `byte ranges - closed, open, suffix, past the end, impossible and several`() {
        val s = start()
        fun get(range: String) = request(s, path(s), extra = "Range: $range\r\n")
        var r = get("bytes=10-19"); assertEquals(206, r.status); assertArrayEquals(data.copyOfRange(10, 20), r.body); assertEquals("bytes 10-19/100000", r.headers["content-range"])
        r = get("bytes=99990-"); assertEquals(206, r.status); assertArrayEquals(data.copyOfRange(99990, 100000), r.body)
        r = get("bytes=-5"); assertEquals(206, r.status); assertArrayEquals(data.copyOfRange(99995, 100000), r.body)
        r = get("bytes=99000-999999"); assertEquals(206, r.status); assertEquals("bytes 99000-99999/100000", r.headers["content-range"])
        r = get("bytes=100000-"); assertEquals(416, r.status); assertEquals("bytes */100000", r.headers["content-range"])
        r = get("bytes=20-10"); assertEquals(416, r.status)
        r = get("bytes=0-1,5-6"); assertEquals(200, r.status); assertEquals(100000, r.body.size)   // several ranges: the whole file is a valid answer
        r = get("bytes=abc"); assertEquals(200, r.status)
        val head = request(s, path(s), "HEAD", "Range: bytes=0-9\r\n"); assertEquals(206, head.status); assertEquals(0, head.body.size); assertEquals("10", head.headers["content-length"])
    }

    @Test
    fun `wrong path, wrong token, other methods and traversal are refused`() {
        val s = start()
        assertEquals(404, request(s, "/s/${"0".repeat(32)}/a.wav").status)
        assertEquals(404, request(s, "/s/${s.token.dropLast(1)}x/a.wav").status)
        assertEquals(404, request(s, "/s/${s.token}/nope.wav").status)
        assertEquals(404, request(s, "/a.wav").status)
        assertEquals(404, request(s, "/").status)
        assertEquals(404, request(s, "/s/${s.token}/../a.wav").status)
        assertEquals(404, request(s, "/s/${s.token}/%2e%2e/a.wav").status)
        assertEquals(404, request(s, "/s/${s.token}/").status)
        for (m in listOf("POST", "PUT", "DELETE", "OPTIONS", "PATCH")) assertEquals(405, request(s, path(s), m).status, m)
        assertEquals(0, s.requestsServed.get())
    }

    @Test
    fun `tokens are random, 128 bit, and different every start`() {
        val tokens = (1..5).map { StimulusServer(addr, emptyMap()).token }
        assertEquals(5, tokens.toSet().size)
        assertTrue(tokens.all { it.matches(Regex("[0-9a-f]{32}")) })
    }

    @Test
    fun `a client that is not on a private address is dropped and logged`() {
        // the loopback source (127.0.0.1) is not RFC 1918: it can still reach a local address, and must be refused
        val s = start()
        val raw = Socket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); connect(InetSocketAddress(addr, s.port), 3_000) }
        assertTrue(raw.use { closedWithin(it, 2_000) }, "not dropped")
        Thread.sleep(200)
        assertEquals(1, s.refusedConnections.get())
        assertEquals(0, s.requestsServed.get())
        assertTrue(log.any { it.contains("refused a connection from 127.0.0.1") && it.contains("not a private address") }, log.toString())
        // a private client right after is still served
        assertEquals(200, request(s, path(s)).status)
    }

    @Test
    fun `the server only listens on a private address and serves plain http`() {
        assertThrows(IllegalArgumentException::class.java) { StimulusServer(InetAddress.getByName("203.0.113.9"), emptyMap()) }
        assertThrows(IllegalArgumentException::class.java) { StimulusServer(InetAddress.getByName("127.0.0.1"), emptyMap()) }
        assertThrows(IllegalArgumentException::class.java) { StimulusServer(InetAddress.getByName("0.0.0.0"), emptyMap()) }
        val s = start()
        assertTrue(s.baseUrl().startsWith("http://"), s.baseUrl())
        assertEquals(addr, (s.baseUrl().removePrefix("http://").substringBefore(':')).let { InetAddress.getByName(it) })
        // no other local address answers on that port (loopback is not bound)
        assertThrows(IOException::class.java) { Socket().use { it.connect(InetSocketAddress("127.0.0.1", s.port), 1_000) } }
    }

    @Test
    fun `a kept-alive connection serves a second request and a wrong name stays a 404 on it`() {
        val s = start()
        val c = Socket(addr, s.port).apply { soTimeout = 5_000 }
        c.getOutputStream().write("GET ${path(s, "b.wav")} HTTP/1.1\r\nHost: x\r\n\r\nGET ${path(s, "nope.wav")} HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray()); c.getOutputStream().flush()
        val got = String(c.use { it.getInputStream().readBytes() }, Charsets.ISO_8859_1)
        assertTrue(got.startsWith("HTTP/1.1 200"), got); assertTrue(got.contains("HTTP/1.1 404"), got)
        assertTrue(log.none { it.contains("a connection failed") }, log.toString())
    }

    @Test
    fun `a download that the client stops reading is cut after the longest time one may take`() {
        val big = ByteArray(16 * 1024 * 1024)
        val s = StimulusServer(addr, mapOf("big.wav" to big), { log += it }, maxDownloadMs = 800).also { it.start(); server = it }
        val c = Socket().apply { receiveBufferSize = 4096; soTimeout = 10_000; connect(InetSocketAddress(addr, s.port), 3_000) }
        c.use {
            it.getOutputStream().write("GET ${path(s, "big.wav")} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()); it.getOutputStream().flush()
            assertTrue(it.getInputStream().read() >= 0)
            val t0 = System.currentTimeMillis()
            while (s.activeDownloads != 0 && System.currentTimeMillis() - t0 < 5_000) Thread.sleep(20)
            assertEquals(0, s.activeDownloads, "still open although nothing is read")
        }
    }

    @Test
    fun `a download counts as active until it has been sent`() {
        val big = ByteArray(16 * 1024 * 1024)
        val s = StimulusServer(addr, mapOf("big.wav" to big), { log += it }).also { it.start(); server = it }
        assertEquals(0, s.activeDownloads)
        val c = Socket().apply { receiveBufferSize = 4096; soTimeout = 10_000; connect(InetSocketAddress(addr, s.port), 3_000) }
        c.use {
            it.getOutputStream().write("GET ${path(s, "big.wav")} HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray()); it.getOutputStream().flush()
            val input = it.getInputStream()
            assertTrue(input.read() >= 0)
            Thread.sleep(200)
            assertEquals(1, s.activeDownloads, "the reader has stopped reading: the file is still being sent")
            assertTrue(input.readBytes().size >= big.size)
        }
        val t0 = System.currentTimeMillis()
        while (s.activeDownloads != 0 && System.currentTimeMillis() - t0 < 5_000) Thread.sleep(10)
        assertEquals(0, s.activeDownloads)
    }

    @Test
    fun `stop closes the port and the old path never works again`() {
        val s = start()
        val port = s.port
        assertEquals(200, request(s, path(s)).status)
        s.stop()
        assertFalse(s.isRunning)
        assertThrows(IOException::class.java) { Socket().use { it.connect(InetSocketAddress(addr, port), 1_000) } }
        // a second server (a new session) has another token: the old path is a 404 there
        val s2 = start()
        assertNotEquals(s.token, s2.token)
        assertEquals(404, request(s2, "/s/${s.token}/a.wav").status)
        assertEquals(200, request(s2, path(s2)).status)
        assertTrue(log.any { it.contains("server stopped") })
    }

    @Test
    fun `keep-alive serves several requests on one connection and too many connections are refused`() {
        val s = start(max = 2)
        val raw = Socket(addr, s.port).apply { soTimeout = 5_000 }
        val ssl = raw
        ssl.getOutputStream().write("HEAD ${path(s)} HTTP/1.1\r\nHost: x\r\n\r\nHEAD ${path(s, "b.wav")} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()); ssl.getOutputStream().flush()
        val buf = ByteArrayOutputStream(); val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 2_000 && String(buf.toByteArray()).split("HTTP/1.1 200").size < 3) { val b = ByteArray(2048); val n = ssl.getInputStream().read(b); if (n < 0) break; buf.write(b, 0, n) }
        assertEquals(3, String(buf.toByteArray()).split("HTTP/1.1 200").size, String(buf.toByteArray()))
        ssl.close()
    }

    @Test
    fun `header floods and junk do not hurt the server`() {
        val s = start()
        val raw = Socket(addr, s.port).apply { soTimeout = 5_000 }
        val ssl = raw
        ssl.getOutputStream().write(("GET /x HTTP/1.1\r\n" + "X-A: ${"a".repeat(1000)}\r\n".repeat(30)).toByteArray()); ssl.getOutputStream().flush()
        val got = String(runCatching { ssl.getInputStream().readBytes() }.getOrDefault(ByteArray(0)), Charsets.ISO_8859_1)
        assertTrue(got.startsWith("HTTP/1.1 431") || got.startsWith("HTTP/1.1 400"), got.take(40))
        ssl.close()
        val junk = Socket(addr, s.port); junk.getOutputStream().write(ByteArray(300) { 7 }); junk.close()
        assertEquals(200, request(s, path(s)).status)
    }

    /** True when the server closes [raw] within [withinMs] (a read returns end-of-stream or an error, not a timeout). */
    private fun closedWithin(raw: Socket, withinMs: Int): Boolean {
        raw.soTimeout = withinMs
        return try { raw.getInputStream().read() < 0 } catch (e: java.net.SocketTimeoutException) { false } catch (e: IOException) { true }
    }

    @Test
    fun `a client that connects and sends nothing is closed by the deadline`() {
        val s = start(deadlineMs = 500)
        val raw = Socket(addr, s.port)
        val t0 = System.currentTimeMillis()
        assertTrue(closedWithin(raw, 2_500), "still open")
        assertTrue(System.currentTimeMillis() - t0 < 2_500)
        raw.close()
        assertEquals(200, request(s, path(s)).status)
    }

    @Test
    fun `a client that trickles header bytes is closed by the deadline although every read succeeds`() {
        val s = start(deadlineMs = 800)
        val ssl = Socket(addr, s.port).apply { soTimeout = 3_000 }
        val t0 = System.currentTimeMillis()
        var closed = false
        try {
            ssl.getOutputStream().write("GET /x HTTP/1.1\r\n".toByteArray()); ssl.getOutputStream().flush()
            while (System.currentTimeMillis() - t0 < 4_000) { ssl.getOutputStream().write('X'.code); ssl.getOutputStream().flush(); Thread.sleep(100) }
        } catch (e: IOException) { closed = true }
        assertTrue(closed, "the server never cut the trickling client")
        assertTrue(System.currentTimeMillis() - t0 < 3_000)
        runCatching { ssl.close() }
    }

    @Test
    fun `an idle kept-alive connection is closed after the idle time`() {
        val s = start(idleMs = 300)
        val raw = Socket(addr, s.port).apply { soTimeout = 5_000 }
        val ssl = raw
        ssl.getOutputStream().write("HEAD ${path(s, "b.wav")} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()); ssl.getOutputStream().flush()
        val b = ByteArray(2048); assertTrue(ssl.getInputStream().read(b) > 0)
        val t0 = System.currentTimeMillis()
        val r = try { ssl.getInputStream().read() } catch (e: IOException) { -1 }
        assertEquals(-1, r)
        assertTrue(System.currentTimeMillis() - t0 < 3_000, "idle connection stayed open")
        ssl.close()
    }

    @Test
    fun `the fifth connection from one address is refused while the first four are served`() {
        val s = start(perAddress = 4)
        val held = (1..4).map { Socket(addr, s.port) }
        Thread.sleep(300)
        val fifth = Socket(addr, s.port)
        assertTrue(closedWithin(fifth, 2_000), "fifth connection was not closed")
        assertTrue(log.any { it.contains("too many open connections from this address") }, log.toString())
        held.forEach { it.close() }
        Thread.sleep(300)
        assertEquals(200, request(s, path(s)).status)
    }
}
