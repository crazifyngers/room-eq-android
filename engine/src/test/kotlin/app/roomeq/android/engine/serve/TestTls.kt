package app.roomeq.android.engine.serve

import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.MessageDigest
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Test helpers: a self-signed EC certificate made with the JDK's keytool (the app's is made by the Android Keystore), and trust-all clients. */
object TestTls {
    class Identity(private val ctx: SSLContext, private val fp: String) : TlsIdentity {
        override fun sslContext() = ctx
        override fun fingerprint() = fp
    }

    private val cached: Identity by lazy { make() }
    fun identity(): Identity = cached

    /** The same kind of identity, but its server-side SSLContext comes from [provider] (for example Conscrypt, the TLS stack on Android). */
    fun identity(provider: java.security.Provider): Identity = make(provider)

    private fun make(provider: java.security.Provider? = null): Identity {
        val dir = java.nio.file.Files.createTempDirectory("roomeq-tls").toFile().apply { deleteOnExit() }
        val ks = File(dir, "k.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val pb = ProcessBuilder(keytool, "-genkeypair", "-alias", "t", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg", "SHA256withECDSA",
            "-dname", "CN=Room EQ test sounds", "-validity", "30", "-storetype", "PKCS12", "-keystore", ks.path, "-storepass", "changeit", "-keypass", "changeit")
            .redirectErrorStream(true)
        val p = pb.start(); val out = p.inputStream.readBytes().decodeToString()
        check(p.waitFor() == 0) { "keytool failed: $out" }
        val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, "changeit".toCharArray()) } }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "changeit".toCharArray()) }
        val ctx = (if (provider == null) SSLContext.getInstance("TLS") else SSLContext.getInstance("TLS", provider)).apply { init(kmf.keyManagers, null, null) }
        val cert = store.getCertificate("t") as X509Certificate
        val fp = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
        return Identity(ctx, fp)
    }

    /** A client context that accepts any certificate (MA's ffmpeg does not verify either; see FfmpegServeTest). */
    fun trustAll(): SSLContext = trustAll(null)

    /** The same trust-all client context from a named provider (null = the JDK default). */
    fun trustAll(provider: java.security.Provider?): SSLContext = (if (provider == null) SSLContext.getInstance("TLS") else SSLContext.getInstance("TLS", provider)).apply {
        init(null, arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }), null)
    }

    /** An RFC 1918 IPv4 address of this machine, or null (then the real-socket tests are skipped, and say so). */
    fun privateAddress(): InetAddress? = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && PrivateNet.isRfc1918(it) }
}
