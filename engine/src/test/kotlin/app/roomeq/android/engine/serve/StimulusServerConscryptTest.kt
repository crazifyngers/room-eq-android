package app.roomeq.android.engine.serve

import org.conscrypt.Conscrypt
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.Provider
import java.security.Security
import javax.net.ssl.SSLSocket

/**
 * The test-sound server on Conscrypt, the TLS stack Android uses. The desktop JVM's SunJSSE implements socket calls that Conscrypt
 * rejects (for example the layered createSocket(Socket, InputStream, boolean), which throws UnsupportedOperationException there),
 * so the other serving tests cannot show that the server works on a phone. Here the provider is inserted at position 1 and the
 * server's SSLContext, its socket factory and its sockets all come from it; the client is the JDK's own.
 */
class StimulusServerConscryptTest {
    companion object {
        private lateinit var conscrypt: Provider
        private lateinit var identity: TestTls.Identity

        @JvmStatic @BeforeAll fun installProvider() {
            conscrypt = Conscrypt.newProvider()
            Security.insertProviderAt(conscrypt, 1)
            identity = TestTls.identity(conscrypt)
        }
        @JvmStatic @AfterAll fun removeProvider() { Security.removeProvider(conscrypt.name) }
    }

    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var server: StimulusServer? = null
    private val data = ByteArray(100_000) { (it * 31 + 7).toByte() }
    private lateinit var addr: InetAddress

    @BeforeEach fun setUp() {
        val a = TestTls.privateAddress()
        assumeTrue(a != null, "SKIPPED: this machine has no RFC 1918 address to listen on")
        addr = a!!
    }
    @AfterEach fun tearDown() { server?.stop() }

    private fun start(deadlineMs: Long = 10_000, idleMs: Int = 5_000, perAddress: Int = 4): StimulusServer =
        StimulusServer(addr, identity.sslContext(), mapOf("a.wav" to data), { log += it }, PrivateNet::isRfc1918, maxConnections = 8, readTimeoutMs = 3_000,
            headerDeadlineMs = deadlineMs, keepAliveIdleMs = idleMs, maxPerAddress = perAddress).also { it.start(); server = it }

    private fun client(s: StimulusServer, soTimeout: Int = 5_000): SSLSocket {
        val raw = Socket().apply { this.soTimeout = soTimeout; connect(java.net.InetSocketAddress(addr, s.port), 3_000) }
        return TestTls.trustAll(null).socketFactory.createSocket(raw, addr.hostAddress, s.port, true) as SSLSocket
    }

    private fun get(ssl: SSLSocket, path: String, close: Boolean): Pair<Int, ByteArray> {
        ssl.outputStream.write("GET $path HTTP/1.1\r\nHost: x\r\n${if (close) "Connection: close\r\n" else ""}\r\n".toByteArray()); ssl.outputStream.flush()
        val inp = ssl.inputStream
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val c = inp.read(); check(c >= 0) { "connection ended in the headers: $head" }; head.append(c.toChar()) }
        val status = head.lineSequence().first().split(' ')[1].toInt()
        val len = head.lineSequence().first { it.lowercase().startsWith("content-length:") }.substringAfter(':').trim().toInt()
        return status to inp.readNBytes(len)
    }

    @Test
    fun `the test is really running on Conscrypt`() {
        assertEquals("Conscrypt", conscrypt.name)
        assertEquals(conscrypt, identity.sslContext().provider)
        assertTrue(identity.sslContext().socketFactory.javaClass.name.contains("conscrypt", ignoreCase = true), identity.sslContext().socketFactory.javaClass.name)
        assertEquals(conscrypt, Security.getProviders()[0])
    }

    @Test
    fun `conscrypt serves a test sound over https and keeps the connection for a second request`() {
        val s = start()
        val ssl = client(s)
        ssl.use {
            val (st1, body1) = get(it, "/s/${s.token}/a.wav", close = false)
            assertEquals(200, st1); assertArrayEquals(data, body1)
            val (st2, _) = get(it, "/s/${s.token}/nope.wav", close = false)
            assertEquals(404, st2)
        }
        assertTrue(log.none { it.contains("a connection failed") }, log.toString())
    }

    @Test
    fun `conscrypt - a client that connects and sends nothing is closed by the header deadline`() {
        val s = start(deadlineMs = 500)
        val raw = Socket(addr, s.port).apply { soTimeout = 2_500 }
        val t0 = System.currentTimeMillis()
        val r = try { raw.getInputStream().read() } catch (e: IOException) { -1 }
        assertEquals(-1, r, "the server sent data to a silent client")
        assertTrue(System.currentTimeMillis() - t0 < 2_500, "still open after the deadline")
        raw.close()
        client(s).use { assertEquals(200, get(it, "/s/${s.token}/a.wav", close = true).first) }
    }

    @Test
    fun `conscrypt - a client that trickles header bytes is cut by the deadline`() {
        val s = start(deadlineMs = 800)
        val ssl = client(s, soTimeout = 3_000)
        ssl.startHandshake()   // the handshake is not part of what the deadline is measured against here
        val t0 = System.currentTimeMillis()
        var closed = false
        try {
            ssl.outputStream.write("GET /x HTTP/1.1\r\n".toByteArray()); ssl.outputStream.flush()
            while (System.currentTimeMillis() - t0 < 4_000) { ssl.outputStream.write('X'.code); ssl.outputStream.flush(); Thread.sleep(100) }
        } catch (e: IOException) { closed = true }
        assertTrue(closed, "the server never cut the trickling client")
        assertTrue(System.currentTimeMillis() - t0 < 3_000)
        runCatching { ssl.close() }
    }

    @Test
    fun `conscrypt - an idle kept-alive connection is closed after the idle time`() {
        val s = start(idleMs = 300)
        val ssl = client(s)
        assertEquals(200, get(ssl, "/s/${s.token}/a.wav", close = false).first)
        val t0 = System.currentTimeMillis()
        val r = try { ssl.inputStream.read() } catch (e: IOException) { -1 }
        assertEquals(-1, r)
        assertTrue(System.currentTimeMillis() - t0 < 3_000)
        runCatching { ssl.close() }
    }

    @Test
    fun `conscrypt - the fifth connection from one address is refused`() {
        val s = start(perAddress = 4)
        val held = (1..4).map { Socket(addr, s.port) }
        Thread.sleep(300)
        val fifth = Socket(addr, s.port).apply { soTimeout = 2_000 }
        val r = try { fifth.getInputStream().read() } catch (e: IOException) { -1 }
        assertEquals(-1, r, "fifth connection was not closed")
        assertNotNull(log.firstOrNull { it.contains("too many open connections from this address") }, log.toString())
        held.forEach { it.close() }; fifth.close()
    }

    @Test
    fun `conscrypt - the app made identity, the TLS self-test and the server work together with Conscrypt first in the provider list`() {
        // The phone builds its identity with KeyFactory/Signature/KeyManagerFactory/SSLContext lookups by name, so with Conscrypt at position 1 they resolve there.
        val dir = java.nio.file.Files.createTempDirectory("roomeq-conscrypt-id").toFile().apply { deleteOnExit() }
        val box = object : SecretBox {
            override fun encrypt(plain: ByteArray) = plain.copyOf()
            override fun decrypt(boxed: ByteArray) = boxed.copyOf()
        }
        val id = AppMadeIdentity(dir, box, { System.currentTimeMillis() })
        assertEquals("Conscrypt", id.sslContext().provider.name)
        TlsProbe.prove(id.sslContext(), TestTls.trustAll(conscrypt))   // the self-test: SSLServerSocket accept, Conscrypt on both ends
        val s = StimulusServer(addr, id.sslContext(), mapOf("a.wav" to data), { log += it }, PrivateNet::isRfc1918).also { it.start(); server = it }
        client(s).use { c ->
            val (st, body) = get(c, "/s/${s.token}/a.wav", close = true)
            assertEquals(200, st); assertArrayEquals(data, body)
        }
        assertTrue(log.none { it.contains("a connection failed") }, log.toString())
    }
}
