package app.roomeq.android.engine.serve

import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.engine.StimulusSet
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

class StimulusHostTest {
    @TempDir lateinit var dir: File
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var host: StimulusHost? = null
    private var clock = 1_000_000L
    private var addrs = ArrayList<PrivateNet.LocalAddress>()
    private var started = 0; private var stopped = 0

    private fun host(idleMs: Long = 60_000): StimulusHost {
        val a = TestTls.privateAddress(); assumeTrue(a != null, "SKIPPED: no RFC 1918 address on this machine")
        addrs += PrivateNet.LocalAddress(a!!, PrivateNet.Link.WIFI, true)
        val hooks = object : ServingHooks { override fun started() { started++ }; override fun stopped() { stopped++ } }
        return StimulusHost(StimulusStore(dir, "t", { log += it }), { addrs.toList() }, TestTls.identity(), hooks, { log += it }, idleMs, { clock }, checkEveryMs = 3_600_000).also { host = it }
    }
    @AfterEach fun tearDown() { host?.stop("test end") }

    private fun listening(url: String): Boolean {
        val u = java.net.URI(url)
        return try { Socket().use { it.connect(InetSocketAddress(u.host, u.port), 800) }; true } catch (e: IOException) { false }
    }

    @Test
    fun `urls start the server once, share one random path, carry the file hashes and stop with the hooks called`() {
        val h = host()
        assertFalse(h.isServing)
        val u = h.urls(48_000)
        assertTrue(h.isServing); assertEquals(1, started)
        assertTrue(u.sweep.startsWith("https://")); assertTrue(u.pink.startsWith("https://")); assertTrue(u.sweepM6.startsWith("https://"))
        val hashes = h.hashes()
        assertTrue(u.sweep.endsWith("/${StimulusSpec.SWEEP_FILE}?v=${hashes[StimulusSpec.SWEEP_FILE]!!.take(12)}"), u.sweep)
        assertEquals(u.sweep.substringBefore("roomeq-"), u.pink.substringBefore("roomeq-"))
        assertEquals(u.sweep, h.urls(48_000).sweep)   // same window, same URLs
        assertEquals(1, started)
        assertTrue(listening(u.sweep))
        h.stop(); assertEquals(1, stopped)
        assertFalse(listening(u.sweep))
        val u2 = h.urls(48_000)
        assertNotEquals(u.sweep.substringBefore("roomeq-"), u2.sweep.substringBefore("roomeq-"))   // a new random path every start
        assertEquals(2, started)
    }

    @Test
    fun `an idle server stops by itself and the URLs of the old window do not work`() {
        val h = host(idleMs = 60_000)
        val u = h.urls(48_000)
        clock += 30_000; h.check(); assertTrue(h.isServing)
        h.urls(48_000)                            // the engine asks again: the idle time starts over
        clock += 59_000; h.check(); assertTrue(h.isServing)
        clock += 2_000; h.check()
        assertFalse(h.isServing); assertFalse(listening(u.sweep)); assertEquals(1, stopped)
        assertTrue(log.any { it.contains("idle for") })
    }

    @Test
    fun `the server stops when the phone loses the address it listens on`() {
        val h = host()
        val u = h.urls(48_000)
        addrs.clear()
        h.check()
        assertFalse(h.isServing); assertFalse(listening(u.sweep))
        assertTrue(log.any { it.contains("no longer has the address") })
    }

    @Test
    fun `no private address - does not start, nothing listens, and says why in plain words`() {
        val h = StimulusHost(StimulusStore(dir, "t", { log += it }), { listOf(PrivateNet.LocalAddress(java.net.InetAddress.getByName("203.0.113.9"), PrivateNet.Link.WIFI, true)) }, TestTls.identity(), log = { log += it })
        host = h
        val ex = assertThrows(NoPrivateAddressException::class.java) { h.prepare(48_000) }
        assertTrue(ex.message!!.contains("no private address"), ex.message)
        assertFalse(h.isServing)
        assertTrue(log.any { it.contains("not started") })
        // through the measurement engine's door as well
        val set = StimulusSet(48_000, { DoubleArray(StimulusSpec.PINK_PERIOD) }, h)
        assertThrows(NoPrivateAddressException::class.java) { set.sweepUrl }
        val none = StimulusHost(StimulusStore(dir, "t", {}), { emptyList() }, TestTls.identity())
        assertTrue(assertThrows(NoPrivateAddressException::class.java) { none.prepare(48_000) }.message!!.contains("no network address"))
    }

    @Test
    fun `hosted fallback only passes files that are the phone's files`() {
        val h = host()
        val same = HostedFallback("https://example.invalid/room-eq/", { r -> h.bundle(r) }, { h.hashes() })
        val u = same.urls(48_000)
        assertTrue(u.sweep.startsWith("https://example.invalid/room-eq/roomeq-sweep"))   // this host makes the hosted files byte for byte
        val other = HostedFallback("https://example.invalid/room-eq/", { r -> h.bundle(r) }, { h.hashes() }, StimulusSpec.HOSTED_SHA256.mapValues { "0".repeat(64) }).urls(48_000)
        assertTrue(assertThrows(IllegalStateException::class.java) { other.pink }.message!!.contains("not the same samples"))
        assertThrows(IllegalArgumentException::class.java) { StimulusSet.hosted("http://example.invalid/", "a", "b", "c") }
    }
}
