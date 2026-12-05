package app.roomeq.android.engine.serve

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import javax.net.ssl.SSLContext

class SwitchingIdentityTest {
    private class Fake(val name: String, val ctx: () -> SSLContext) : TlsIdentity {
        override fun sslContext() = ctx()
        override fun fingerprint() = name
        override fun kind() = name
    }
    private val good = Fake("keystore") { TestTls.identity().sslContext() }
    private val fallback = Fake("appmade") { TestTls.identity().sslContext() }

    @Test fun `uses the primary when it completes a real handshake`() {
        val s = SwitchingIdentity(good, fallback)
        assertEquals("keystore", s.fingerprint()); assertEquals("keystore", s.kind())
    }

    @Test fun `falls back when the primary cannot make a context`() {
        val log = ArrayList<String>()
        val bad = Fake("keystore") { throw java.security.UnrecoverableKeyException("Failed to obtain information about private key") }
        val s = SwitchingIdentity(bad, fallback, { log += it })
        assertEquals("appmade", s.fingerprint())
        assertTrue(s.kind().contains("Keystore key refused") && s.kind().contains("UnrecoverableKeyException"), s.kind())
        assertEquals(1, log.size)
        s.sslContext(); assertEquals(1, log.size)   // decided once
    }

    @Test fun `falls back when the context exists but the handshake fails (no key managers)`() {
        val noKey = Fake("keystore") { SSLContext.getInstance("TLS").apply { init(null, null, null) } }
        val s = SwitchingIdentity(noKey, fallback)
        assertEquals("appmade", s.fingerprint())
    }

    @Test fun `if the fallback is broken too the error surfaces`() {
        val bad = Fake("k") { throw IllegalStateException("no key") }
        assertThrows(IllegalStateException::class.java) { SwitchingIdentity(bad, bad).sslContext() }
    }
}
