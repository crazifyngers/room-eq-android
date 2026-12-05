package app.roomeq.android.engine.serve

import javax.net.ssl.SSLContext

/**
 * Uses [primary] (the Android Keystore key) when it can really complete a TLS handshake as a server on this phone, proven once
 * per process with [probe]; otherwise [fallback] (a key pair the app made itself, stored encrypted). Still self-signed, still https only.
 */
class SwitchingIdentity(
    private val primary: TlsIdentity,
    private val fallback: TlsIdentity,
    private val log: (String) -> Unit = {},
    private val probe: (SSLContext) -> Unit = { TlsProbe.prove(it) },
) : TlsIdentity {
    private var chosen: TlsIdentity? = null
    private var why = ""

    @Synchronized private fun pick(): TlsIdentity {
        chosen?.let { return it }
        val c = try { probe(primary.sslContext()); primary } catch (t: Throwable) {
            why = SelfCheck.describe(t)
            log("Test sounds: the Android Keystore key cannot serve TLS on this phone ($why); using a key pair the app made itself")
            fallback
        }
        chosen = c
        return c
    }

    override fun sslContext(): SSLContext = pick().sslContext()
    override fun fingerprint(): String = pick().fingerprint()
    override fun kind(): String = pick().let { if (it === primary) it.kind() else "app-made key (Keystore key refused: $why)" }
}
