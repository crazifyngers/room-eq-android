package app.roomeq.android.serve

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.roomeq.android.engine.serve.TlsIdentity
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.security.auth.x500.X500Principal

/**
 * The phone's own self-signed certificate for the test-sound server. The key pair is made inside the Android Keystore (EC P-256, the
 * key never leaves it) with a self-signed certificate valid for two years; it is made again when it has less than 30 days left.
 * Nobody has to trust it: Music Assistant's ffmpeg does not verify certificates, and the app never offers plain HTTP.
 */
class AndroidKeystoreIdentity(private val nowMs: () -> Long = System::currentTimeMillis) : TlsIdentity {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun cert(ks: KeyStore): X509Certificate? = ks.getCertificate(ALIAS) as? X509Certificate

    @Synchronized private fun ensureKey(): KeyStore {
        val ks = store()
        val c = cert(ks)
        if (c == null || c.notAfter.time - nowMs() < 30L * DAY || c.notBefore.time > nowMs()) {
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
            val now = nowMs()
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA1, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=Room EQ test sounds"))
                .setCertificateSerialNumber(BigInteger.valueOf(now))
                .setCertificateNotBefore(Date(now - DAY))
                .setCertificateNotAfter(Date(now + 2 * 365L * DAY))
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        }
        return store()
    }

    override fun sslContext(): SSLContext {
        val ks = ensureKey()
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, null) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    override fun fingerprint(): String {
        val c = cert(ensureKey()) ?: return "?"
        return MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString("") { "%02x".format(it) }
    }

    private companion object { const val ALIAS = "roomeq-test-sounds-tls"; const val DAY = 24L * 3600 * 1000 }
}
