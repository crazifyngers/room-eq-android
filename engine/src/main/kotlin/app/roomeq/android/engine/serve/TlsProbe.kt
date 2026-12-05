package app.roomeq.android.engine.serve

import java.net.InetAddress
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** Proves that a TLS server context can really complete a handshake: server and client both in this process, on the loopback address. */
object TlsProbe {
    /** Throws (with the real cause) when the handshake or the one-byte exchange fails. */
    fun prove(server: SSLContext, client: SSLContext = SelfCheck.trustAll()) {
        val ss = server.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        var serverError: Throwable? = null
        val t = Thread {
            try { ss.accept().use { s -> (s as SSLSocket).soTimeout = 10_000; s.startHandshake(); s.outputStream.write(42); s.outputStream.flush(); s.inputStream.read() } }
            catch (e: Throwable) { serverError = e }
        }.apply { isDaemon = true; start() }
        try {
            val c = client.socketFactory.createSocket() as SSLSocket
            c.use {
                it.soTimeout = 10_000
                it.connect(java.net.InetSocketAddress("127.0.0.1", ss.localPort), 10_000)
                it.startHandshake()
                check(it.inputStream.read() == 42) { "TLS handshake worked but the test byte did not arrive" }
                it.outputStream.write(1); it.outputStream.flush()
            }
        } catch (e: Throwable) {
            serverError?.let { e.addSuppressed(it) }
            throw e
        } finally { runCatching { ss.close() }; t.join(2_000) }
    }
}
