package app.roomeq.android.engine.serve

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Encrypts the app-made private key at rest (Android: an AES-GCM key inside the Android Keystore; tests: any cipher). */
interface SecretBox { fun encrypt(plain: ByteArray): ByteArray; fun decrypt(boxed: ByteArray): ByteArray }

/**
 * Fallback TLS identity for a phone whose Keystore EC key cannot act as a TLS server key: an EC P-256 key pair and a self-signed
 * certificate made by the app (no library; the certificate is DER built by hand), kept in [dir]: `cert.der` as is, `key.enc` as the
 * PKCS#8 key encrypted by [box]. Made again when it has less than 30 days left. Still self-signed, still https only.
 */
class AppMadeIdentity(private val dir: File, private val box: SecretBox, private val nowMs: () -> Long = System::currentTimeMillis) : TlsIdentity {
    private class Material(val cert: X509Certificate, val key: java.security.PrivateKey)
    private var material: Material? = null

    @Synchronized private fun load(): Material {
        material?.takeIf { it.cert.notAfter.time - nowMs() > 30L * DAY }?.let { return it }
        val m = readStored() ?: make()
        material = m
        return m
    }

    private fun readStored(): Material? = try {
        val cf = File(dir, "cert.der"); val kf = File(dir, "key.enc")
        if (!cf.isFile || !kf.isFile) null else {
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(cf.inputStream()) as X509Certificate
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(box.decrypt(kf.readBytes())))
            if (cert.notAfter.time - nowMs() < 30L * DAY || cert.notBefore.time > nowMs()) null else Material(cert, key)
        }
    } catch (e: Exception) { null }   // unreadable or undecryptable: make a new one

    private fun make(): Material {
        val kp: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), SecureRandom()) }.generateKeyPair()
        val now = nowMs()
        val der = selfSignedDer(kp, "Room EQ test sounds", BigInteger.valueOf(now), Date(now - DAY), Date(now + 2 * 365L * DAY))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        cert.verify(kp.public)
        dir.mkdirs()
        File(dir, "key.enc").writeBytes(box.encrypt(kp.private.encoded))
        File(dir, "cert.der").writeBytes(der)
        return Material(cert, kp.private)
    }

    override fun sslContext(): SSLContext {
        val m = load()
        val pw = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }.toCharArray()
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("k", m.key, pw, arrayOf(m.cert)) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pw) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    override fun fingerprint(): String = MessageDigest.getInstance("SHA-256").digest(load().cert.encoded).joinToString("") { "%02x".format(it) }
    override fun kind(): String = "app-made key"

    companion object {
        private const val DAY = 24L * 3600 * 1000

        /** A minimal X.509 v3 certificate (no extensions), ecdsa-with-SHA256, signed with [kp]'s private key. */
        fun selfSignedDer(kp: KeyPair, cn: String, serial: BigInteger, notBefore: Date, notAfter: Date): ByteArray {
            val sigAlg = seq(oid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))   // 1.2.840.10045.4.3.2
            val name = seq(set(seq(oid(byteArrayOf(0x55, 0x04, 0x03)), tlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))   // CN=
            val tbs = seq(
                tlv(0xA0, tlv(0x02, byteArrayOf(2))),   // version v3
                tlv(0x02, serial.toByteArray()),
                sigAlg, name,
                seq(utc(notBefore), utc(notAfter)),
                name,
                kp.public.encoded,   // SubjectPublicKeyInfo
            )
            val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(tbs) }.sign()
            return seq(tbs, sigAlg, tlv(0x03, byteArrayOf(0) + sig))
        }

        private fun len(n: Int): ByteArray = when {
            n < 128 -> byteArrayOf(n.toByte())
            n < 256 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }
        private fun tlv(tag: Int, v: ByteArray): ByteArray = ByteArrayOutputStream().apply { write(tag); write(len(v.size)); write(v) }.toByteArray()
        private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
        private fun set(vararg parts: ByteArray) = tlv(0x31, parts.fold(ByteArray(0)) { a, b -> a + b })
        private fun oid(v: ByteArray) = tlv(0x06, v)
        private fun utc(d: Date) = tlv(0x17, SimpleDateFormat("yyMMddHHmmss'Z'").apply { timeZone = TimeZone.getTimeZone("UTC") }.format(d).toByteArray())
    }
}
