package app.roomeq.android.engine.serve

import app.roomeq.android.engine.MeasurementCancelled
import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.engine.measuring
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI

class StimulusHostTest {
    @TempDir lateinit var dir: File
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var host: StimulusHost? = null
    private var clock = 1_000_000L
    private var addrs = ArrayList<PrivateNet.LocalAddress>()
    private var started = 0; private var stopped = 0

    private fun host(): StimulusHost {
        val a = TestNet.privateAddress(); assumeTrue(a != null, "SKIPPED: no RFC 1918 address on this machine")
        addrs += PrivateNet.LocalAddress(a!!, PrivateNet.Link.WIFI, true)
        val hooks = object : ServingHooks { override fun started() { started++ }; override fun stopped() { stopped++ } }
        return StimulusHost(StimulusStore(dir, "t", { log += it }), { addrs.toList() }, hooks, { log += it }, now = { clock }, checkEveryMs = 3_600_000).also { host = it }
    }
    @AfterEach fun tearDown() { host?.stop("test end") }

    @Test fun `a wait for the user holds no server and no service, and both come back for the next sound`() {
        val h = host()
        h.beginMeasurement().use { _ ->
            h.beginSound().use { _ -> h.urls(48_000) }
            assertTrue(h.isServing); assertEquals(1 to 0, started to stopped)
            h.idle("waiting for Ready") {
                assertFalse(h.isServing, "closed at once, not after the 30 s")
                assertEquals(1 to 1, started to stopped, "the service is let go for the wait")
            }
            assertEquals(2 to 1, started to stopped)
            h.beginSound().use { _ -> h.urls(48_000); assertTrue(h.isServing) }
        }
        h.stop("end")
        assertEquals(2 to 2, started to stopped)
    }

    @Test fun `a wait that begins after the server closed by itself lets the service go too, and a stop in it starts nothing`() {
        val h = host()
        assertThrows(IllegalStateException::class.java) {
            h.beginMeasurement().use { _ ->
                h.beginSound().use { _ -> h.urls(48_000) }
                clock += 30_000; h.check(); assertFalse(h.isServing); assertEquals(0, stopped)
                h.idle("waiting for Ready") { assertEquals(1, stopped); throw IllegalStateException("stopped") }
            }
        }
        assertEquals(1 to 1, started to stopped)
    }


    private fun listening(url: String): Boolean {
        val u = URI(url)
        return try { Socket().use { it.connect(InetSocketAddress(u.host, u.port), 800) }; true } catch (e: IOException) { false }
    }

    private fun status(url: String): Int = (URI(url).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection).run {
        connectTimeout = 3_000; readTimeout = 10_000
        responseCode.also { if (it == 200) inputStream.use { s -> s.readBytes() } }
    }

    /** One sound: the hold, its URL, and the end of it. */
    private fun play(h: StimulusHost): String = h.beginSound().use { h.urls(48_000).sweep }

    @Test
    fun `urls open the server once, share one random path, carry the file hashes and are plain http`() {
        val h = host()
        assertFalse(h.isServing)
        val u = h.urls(48_000)
        assertTrue(h.isServing); assertEquals(1, started)
        assertTrue(u.sweep.startsWith("http://")); assertTrue(u.pink.startsWith("http://")); assertTrue(u.sweepM6.startsWith("http://"))
        val hashes = h.hashes()
        assertTrue(u.sweep.endsWith("/${StimulusSpec.SWEEP_FILE}?v=${hashes[StimulusSpec.SWEEP_FILE]!!.take(12)}"), u.sweep)
        assertEquals(u.sweep.substringBefore("roomeq-"), u.pink.substringBefore("roomeq-"))
        assertEquals(u.sweep, h.urls(48_000).sweep)   // same window, same URLs
        assertEquals(1, started)
        assertEquals(200, status(u.sweep))
        assertTrue(u.sweep.startsWith(h.ownBaseUrl()!!))
        h.stop(); assertEquals(1, stopped)
        assertFalse(listening(u.sweep)); assertNull(h.ownBaseUrl())
    }

    @Test
    fun `nothing listens before the first sound - preparing and a running measurement open no socket`() {
        val h = host()
        h.beginMeasurement().use {
            h.prepare(48_000)
            h.prepare(48_000, app.roomeq.android.engine.StimulusLayout.LEFT)
            h.prepareLevelNoise(app.roomeq.android.engine.LevelNoiseSpec(48_000, 60.0, 8_000.0, fileSeconds = 6.0))
            h.beginSound().use { assertFalse(h.isServing); assertNull(h.ownBaseUrl()) }
            assertFalse(h.isServing)
            assertEquals(1, started, "the foreground service holds the app from the start of the measurement")
        }
        assertEquals(1, stopped)
        assertTrue(log.none { it.contains("serving over") }, log.toString())
    }

    @Test
    fun `open during a long play, still open 29 s after it and closed at 30 s`() {
        val h = host()
        val sound = h.beginSound()
        val url = h.urls(48_000).sweep
        clock += 120_000; h.check()
        assertTrue(h.isServing, "never closed while a sound plays")
        sound.close()
        clock += 29_000; h.check()
        assertTrue(h.isServing); assertEquals(200, status(url))
        clock += 1_000; h.check()   // 30 s after the sound ended, 1 s after the last request
        assertFalse(h.isServing); assertFalse(listening(url)); assertEquals(1, stopped)
        assertTrue(log.any { it.contains("closing the server (30 s after the last test sound)") }, log.toString())
        assertTrue(log.any { it.contains("server opened for a test sound") }, log.toString())
    }

    @Test
    fun `a new sound inside the window keeps it open with the same URL and the count starts again at its end`() {
        val h = host()
        val first = play(h)
        clock += 25_000; h.check()
        val sound = h.beginSound()
        assertEquals(first, h.urls(48_000).sweep)
        clock += 60_000; h.check(); assertTrue(h.isServing)
        sound.close()
        sound.close()   // closing twice ends it once
        clock += 29_000; h.check(); assertTrue(h.isServing)
        clock += 1_000; h.check(); assertFalse(h.isServing)
    }

    @Test
    fun `a later sound opens the server again with a new URL and the old one is gone`() {
        val h = host()
        val old = play(h)
        clock += 30_000; h.check(); assertFalse(h.isServing)
        val next = play(h)
        assertTrue(h.isServing)
        assertNotEquals(old, next)
        assertNotEquals(URI(old).path, URI(next).path, "a new random path every time it opens")
        assertEquals(200, status(next))
        // the old path does not work on the new server either
        assertEquals(404, status(next.replace(URI(next).path, URI(old).path)))
    }

    @Test
    fun `an open download keeps it open past the 30 s`() {
        val h = host()
        val url = h.beginSound().use { h.urls(48_000).pink }   // 70 s of noise, about 10 MB
        val u = URI(url)
        val c = Socket().apply { receiveBufferSize = 4096; soTimeout = 10_000; connect(InetSocketAddress(u.host, u.port), 3_000) }
        c.use {
            it.getOutputStream().write("GET ${u.path} HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray()); it.getOutputStream().flush()
            assertTrue(it.getInputStream().read() >= 0)
            Thread.sleep(200)
            clock += 60_000; h.check()
            assertTrue(h.isServing, "the file is still being sent")
            assertEquals(404, status(url), "the 30 s are over: nothing new is served while the last download finishes")
            h.beginSound().use { assertEquals(200, status(url), "a new sound is served again over the same server") }
            clock += 60_000   // and the 30 s after that sound are over too
            assertTrue(it.getInputStream().readBytes().size > 1_000_000)
        }
        val t0 = System.currentTimeMillis()
        while (h.isServing && System.currentTimeMillis() - t0 < 5_000) { h.check(); Thread.sleep(20) }
        assertFalse(h.isServing)
    }

    @Test
    fun `leaving closes at once even while a sound plays`() {
        val h = host()
        val sound = h.beginSound()
        val url = h.urls(48_000).sweep
        h.stop("the session screen was closed")
        assertFalse(h.isServing); assertFalse(listening(url))
        assertTrue(log.any { it.contains("closing the server (the session screen was closed)") }, log.toString())
        sound.close()
    }

    @Test
    fun `losing the address closes at once even while a sound plays`() {
        val h = host()
        val sound = h.beginSound()
        val url = h.urls(48_000).sweep
        addrs.clear()
        h.check()
        assertFalse(h.isServing); assertFalse(listening(url))
        assertTrue(log.any { it.contains("no longer has the address") })
        sound.close()
    }

    @Test
    fun `a cancelled or failed measurement closes at once, a finished one leaves the 30 s`() {
        val h = host()
        h.measuring { play(h) }
        assertTrue(h.isServing); assertEquals(0, stopped, "the service stays while the server is open")
        assertThrows(MeasurementCancelled::class.java) { h.measuring { play(h); throw MeasurementCancelled() } }
        assertFalse(h.isServing)
        assertTrue(log.any { it.contains("closing the server (the measurement was stopped)") }, log.toString())
        assertEquals(1, stopped)
        assertThrows(IllegalStateException::class.java) { h.measuring { play(h); throw IllegalStateException("boom") } }
        assertFalse(h.isServing)
        assertTrue(log.any { it.contains("closing the server (the measurement ended with an error: IllegalStateException)") }, log.toString())
        assertEquals(2, stopped)
    }

    @Test
    fun `abandon never cuts off a sound that is playing`() {
        val h = host()
        val sound = h.beginSound()
        h.urls(48_000)
        h.abandon("another measurement failed")
        assertTrue(h.isServing)
        sound.close()
        h.abandon("failed")
        assertFalse(h.isServing)
    }

    @Test
    fun `the foreground service stays for the whole measurement while the socket closes and opens again`() {
        val h = host()
        h.beginMeasurement().use {
            play(h)
            clock += 30_000; h.check()
            assertFalse(h.isServing); assertEquals(0, stopped)
            play(h)
            assertTrue(h.isServing); assertEquals(1, started, "not started again: it never stopped")
        }
        assertEquals(0, stopped)
        clock += 30_000; h.check()
        assertEquals(1, stopped)
    }

    @Test
    fun `no private address - does not open, nothing listens, and says why in plain words`() {
        val h = StimulusHost(StimulusStore(dir, "t", { log += it }), { listOf(PrivateNet.LocalAddress(java.net.InetAddress.getByName("203.0.113.9"), PrivateNet.Link.WIFI, true)) }, log = { log += it })
        host = h
        val ex = assertThrows(NoPrivateAddressException::class.java) { h.prepare(48_000) }
        assertTrue(ex.message!!.contains("no private address"), ex.message)
        assertFalse(h.isServing)
        assertTrue(log.any { it.contains("not started") })
        // through the measurement engine's door as well
        val set = StimulusSet(48_000, { DoubleArray(StimulusSpec.PINK_PERIOD) }, h)
        assertThrows(NoPrivateAddressException::class.java) { set.sweepUrl }
        val none = StimulusHost(StimulusStore(dir, "t", {}), { emptyList() })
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
