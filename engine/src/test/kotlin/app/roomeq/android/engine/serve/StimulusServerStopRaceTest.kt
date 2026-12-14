package app.roomeq.android.engine.serve

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket

/**
 * stop() while a connection ends. A handler removes its socket from the server's open set whenever its client goes away, so the set
 * can shrink at any moment while stop() snapshots it. The old snapshot (toList()) read the size and then iterated, and with one socket
 * left it threw NoSuchElementException, which also skipped every shutdown step below it.
 */
class StimulusServerStopRaceTest {
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private lateinit var addr: InetAddress
    private val toClose = mutableListOf<Socket>()

    @BeforeEach fun setUp() {
        val a = TestTls.privateAddress()
        assumeTrue(a != null, "SKIPPED: this machine has no RFC 1918 address to listen on")
        addr = a!!
    }
    @AfterEach fun tearDown() { toClose.forEach { runCatching { it.close() } } }

    private fun newServer() = StimulusServer(addr, TestTls.identity().sslContext(), mapOf("a.wav" to ByteArray(10)), { log += it }, PrivateNet::isRfc1918)

    /** A connected TLS client, handshake done, so the server has accepted it and holds its socket in the open set. */
    private fun connected(s: StimulusServer): SSLSocket {
        val raw = Socket().apply { soTimeout = 5_000; connect(InetSocketAddress(addr, s.port), 3_000) }
        toClose += raw
        return (TestTls.trustAll().socketFactory.createSocket(raw, addr.hostAddress, s.port, true) as SSLSocket).also { it.startHandshake() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun openSet(s: StimulusServer): MutableSet<Socket> =
        StimulusServer::class.java.getDeclaredField("open").apply { isAccessible = true }.get(s) as MutableSet<Socket>

    private fun replaceOpenSet(s: StimulusServer, with: MutableSet<Socket>) {
        StimulusServer::class.java.getDeclaredField("open").apply { isAccessible = true }.set(s, with)
    }

    /** Reports its one element in size, then loses it: the exact moment between reading the size and iterating that the old snapshot could not survive. */
    private class VanishingSet(private val d: MutableSet<Socket>) : java.util.AbstractSet<Socket>() {
        @Volatile var armed = false
        override val size: Int get() { val n = d.size; if (armed && n > 0) { armed = false; d.clear() }; return n }
        override fun iterator(): MutableIterator<Socket> = d.iterator()
        override fun add(element: Socket) = d.add(element)
        override fun remove(element: Socket) = d.remove(element)
        override fun clear() = d.clear()
    }

    @Test
    fun `stop survives the open set losing its only socket between the size and the iteration`() {
        val s = newServer().also { it.start() }
        val vanishing = VanishingSet(openSet(s)).also { replaceOpenSet(s, it) }
        connected(s)
        // the handler registered the socket (the handshake needs it); now arm: the next size read loses it
        val deadline = System.currentTimeMillis() + 3_000
        while (vanishing.size == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, vanishing.size, "the server did not register the connection")
        vanishing.armed = true
        s.stop()   // old code: NoSuchElementException here
        assertFalse(s.isRunning)
        assertTrue(log.any { it.contains("server stopped") }, log.toString())
    }

    /** A set whose snapshot call fails: every other shutdown step still has to run. */
    private class FailingSnapshotSet(private val d: MutableSet<Socket>) : java.util.AbstractSet<Socket>() {
        override val size: Int get() = throw IllegalStateException("snapshot failed")
        override fun iterator(): MutableIterator<Socket> = throw IllegalStateException("snapshot failed")
        override fun add(element: Socket) = d.add(element)
        override fun remove(element: Socket) = d.remove(element)
        override fun clear() = d.clear()
    }

    @Test
    fun `stop still closes the port, clears the set and logs when closing the open sockets fails`() {
        val s = newServer().also { it.start() }
        val port = s.port
        val real = openSet(s)
        connected(s)
        val deadline = System.currentTimeMillis() + 3_000
        while (real.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        replaceOpenSet(s, FailingSnapshotSet(real))
        s.stop()   // must not throw
        assertFalse(s.isRunning)
        assertTrue(real.isEmpty(), "the open set was not cleared after the failure")
        assertTrue(log.any { it.contains("server stopped") }, "the last shutdown step did not run: $log")
        assertTrue(runCatching { Socket().use { it.connect(InetSocketAddress(addr, port), 1_000) } }.isFailure, "the port is still open")
    }

    @Test
    fun `stop never throws while another thread closes the connections it is stopping, a few hundred rounds`() {
        val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        repeat(300) { round ->
            val s = newServer().also { it.start() }
            val c = connected(s)
            val go = java.util.concurrent.CountDownLatch(1)
            val closer = Thread { go.await(); runCatching { c.close() } }.apply { isDaemon = true; start() }
            go.countDown()
            try { s.stop() } catch (e: Throwable) { failures += AssertionError("round $round: ${e.javaClass.simpleName}", e) }
            closer.join(2_000)
        }
        assertTrue(failures.isEmpty(), failures.joinToString { it.message ?: "" })
    }
}
