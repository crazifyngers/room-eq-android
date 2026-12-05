package app.roomeq.android.engine.serve

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class AppMadeIdentityTest {
    @TempDir lateinit var dir: File
    private var clock = 1_800_000_000_000L
    private val keyBytes = ByteArray(16) { it.toByte() }
    private val box = object : SecretBox {   // test cipher: AES-GCM with a fixed key
        override fun encrypt(plain: ByteArray): ByteArray { val iv = ByteArray(12) { 7 }; val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv)) }; return iv + c.doFinal(plain) }
        override fun decrypt(boxed: ByteArray): ByteArray { val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, boxed.copyOfRange(0, 12))) }; return c.doFinal(boxed, 12, boxed.size - 12) }
    }
    private fun id() = AppMadeIdentity(dir, box, { clock })

    @Test fun `makes a self-signed EC certificate that verifies and serves a real TLS handshake`() {
        val i = id()
        TlsProbe.prove(i.sslContext())
        val cert = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(File(dir, "cert.der").inputStream()) as X509Certificate
        cert.verify(cert.publicKey)
        assertEquals("CN=Room EQ test sounds", cert.subjectX500Principal.name)
        assertEquals("SHA256withECDSA", cert.sigAlgName)
        assertTrue(cert.notAfter.time - clock > 700L * 24 * 3600 * 1000)
        assertEquals(64, i.fingerprint().length)
    }

    @Test fun `the private key is stored encrypted, not as PKCS8, and a new instance reuses the same certificate`() {
        val i = id(); val fp = i.fingerprint(); i.sslContext()
        val stored = File(dir, "key.enc").readBytes()
        assertFalse(stored.size >= 4 && stored[0] == 0x30.toByte() && stored[1] == 0x81.toByte(), "looks like plain DER")
        assertEquals(fp, id().fingerprint())
        TlsProbe.prove(id().sslContext())
    }

    @Test fun `a key file that cannot be decrypted makes a new pair instead of failing`() {
        val fp = id().fingerprint()
        File(dir, "key.enc").writeBytes(ByteArray(60) { 1 })
        val i2 = id()
        assertNotEquals(fp, i2.fingerprint())
        TlsProbe.prove(i2.sslContext())
    }

    @Test fun `a certificate near its end is replaced`() {
        val fp = id().fingerprint()
        clock += 710L * 24 * 3600 * 1000
        assertNotEquals(fp, id().fingerprint())
    }
}
