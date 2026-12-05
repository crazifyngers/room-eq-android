package app.roomeq.android.engine.serve

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import javax.net.ssl.SSLContext

class SelfCheckTest {
    @TempDir lateinit var dir: File
    private var started = 0; private var stopped = 0
    private var host: StimulusHost? = null

    private fun host(identity: TlsIdentity = TestTls.identity(), addrs: List<PrivateNet.LocalAddress>? = null): StimulusHost {
        val list = addrs ?: run {
            val a = TestTls.privateAddress(); assumeTrue(a != null, "SKIPPED: no RFC 1918 address on this machine")
            listOf(PrivateNet.LocalAddress(a!!, PrivateNet.Link.WIFI, true))
        }
        val hooks = object : ServingHooks { override fun started() { started++ }; override fun stopped() { stopped++ } }
        return StimulusHost(StimulusStore(dir, "t", {}), { list }, identity, hooks, {}, checkEveryMs = 3_600_000).also { host = it }
    }
    @AfterEach fun tearDown() { host?.stop("end") }

    @Test fun `the check does a real handshake and a Range fetch, uses no foreground service and leaves nothing running`() {
        val h = host()
        val r = SelfCheck.run(h, 48_000)
        assertTrue(r.ok, r.text)
        assertTrue(r.text.contains("TLSv1"), r.text); assertTrue(r.text.contains("206 Partial Content"), r.text)
        assertEquals(0, started); assertEquals(0, stopped); assertFalse(h.isServing)
    }

    @Test fun `a failing key is reported with class and message instead of throwing`() {
        val bad = object : TlsIdentity {
            override fun sslContext(): SSLContext = throw java.security.UnrecoverableKeyException("Failed to obtain information about private key")
            override fun fingerprint() = "?"
        }
        val r = SelfCheck.run(host(bad), 48_000)
        assertFalse(r.ok)
        assertTrue(r.text.contains("java.security.UnrecoverableKeyException: Failed to obtain information about private key"), r.text)
        assertTrue(r.text.contains("starting the https server"), r.text)
    }

    @Test fun `an Error such as a missing class is reported too`() {
        val bad = object : TlsIdentity {
            override fun sslContext(): SSLContext = throw NoClassDefFoundError("org/conscrypt/Foo")
            override fun fingerprint() = "?"
        }
        assertTrue(SelfCheck.run(host(bad), 48_000).text.contains("NoClassDefFoundError"))
    }

    @Test fun `a handshake that fails is reported as such`() {
        val h = host()
        val picky = SSLContext.getInstance("TLS").apply { init(null, null, null) }   // default trust: rejects the self-signed certificate
        val r = SelfCheck.run(h, 48_000, picky)
        assertFalse(r.ok); assertTrue(r.text.contains("TLS handshake"), r.text); assertTrue(r.text.contains("SSL"), r.text)
        assertFalse(h.isServing)
    }

    @Test fun `no private address is plain words, not a crash`() {
        val r = SelfCheck.run(host(addrs = emptyList()), 48_000)
        assertFalse(r.ok); assertFalse(r.text.startsWith("Check failed")); assertTrue(r.text.isNotBlank())
    }

    @Test fun `the check reuses a measurement's running server and leaves it running`() {
        val h = host()
        h.urls(48_000); assertTrue(h.isServing)
        assertTrue(SelfCheck.run(h, 48_000).ok)
        assertTrue(h.isServing)
    }
}
