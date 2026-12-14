package app.roomeq.android.engine.serve

import app.roomeq.android.engine.StimulusSpec
import java.net.InetSocketAddress
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** What the on-phone check found, in plain words. */
class CheckReport(val ok: Boolean, val text: String)

/**
 * The silent check of the test sounds on this phone: makes the files, starts the real https server on the private address
 * WITHOUT the foreground service, connects to it from the phone itself with a real TLS handshake, fetches the first bytes of one
 * file with a Range request and stops again. Never throws: every failure (any Throwable) becomes a report with the class and message.
 */
object SelfCheck {
    /** [rate]: the rate of the test sounds to check (the app passes the last speaker's rate, or the mic's when none was read yet). */
    fun run(host: StimulusHost, rate: Int, sslClient: SSLContext = trustAll(), rangeBytes: Int = 1024): CheckReport {
        var step = "starting"
        val t0 = System.nanoTime()
        return try {
            step = "making the test sounds"
            val b = host.bundle(rate)
            step = "starting the https server"
            host.withTemporaryServer(rate) { baseUrl, bindAddress, identityNote ->
                val u = java.net.URI(baseUrl)
                step = "TLS handshake to ${u.host}:${u.port}"
                val name = StimulusSpec.pinkFile(rate)
                val expected = b.files()[name] ?: error("no file $name in the bundle")
                val want = minOf(rangeBytes, expected.size)
                val sock = sslClient.socketFactory.createSocket() as SSLSocket
                sock.use { s ->
                    s.soTimeout = 15_000
                    s.connect(InetSocketAddress(bindAddress, u.port), 10_000)
                    s.startHandshake()
                    val proto = s.session.protocol; val suite = s.session.cipherSuite
                    step = "fetching $name with a Range request"
                    s.outputStream.write("GET ${u.path}$name HTTP/1.1\r\nHost: ${u.host}\r\nRange: bytes=0-${want - 1}\r\nConnection: close\r\n\r\n".toByteArray())
                    s.outputStream.flush()
                    val all = s.inputStream.readBytes()
                    val sep = indexOf(all, "\r\n\r\n".toByteArray())
                    require(sep > 0) { "no HTTP answer (${all.size} bytes)" }
                    val head = String(all, 0, sep, Charsets.ISO_8859_1)
                    val status = head.lineSequence().first()
                    require(status.contains(" 206 ")) { "expected 206 Partial Content, got: $status" }
                    val body = all.copyOfRange(sep + 4, all.size)
                    require(body.size == want) { "expected $want bytes, got ${body.size}" }
                    require(body.contentEquals(expected.copyOfRange(0, want))) { "the bytes served are not the bytes of the file" }
                    CheckReport(true, "Ready: the phone made the test sounds, started its https server at ${u.host} (private network), made a real $proto handshake to itself ($suite; $identityNote) and fetched the first $want bytes of the pink noise file with a Range request (206 Partial Content, bytes identical). " +
                        "Files: ${b.entries.joinToString(", ") { it.name.substringAfter("roomeq-").substringBefore("-v") + " " + it.sha256.take(8) }}. " +
                        "First-run making took ${"%.1f".format(b.generationSeconds)}\u00A0s; this check ${"%.1f".format((System.nanoTime() - t0) / 1e9)}\u00A0s.")
                }
            }
        } catch (e: NoPrivateAddressException) {
            CheckReport(false, e.message ?: "No private network address.")
        } catch (e: Exception) {
            CheckReport(false, "Check failed while $step: ${describe(e)}")
        } catch (e: LinkageError) {
            // a phone without the Keystore or Conscrypt classes (NoClassDefFoundError) gets a report, not a crash
            CheckReport(false, "Check failed while $step: ${describe(e)}")
        }
    }

    fun describe(t: Throwable): String {
        val sb = StringBuilder("${t.javaClass.name}: ${t.message ?: "(no message)"}")
        var c = t.cause; var n = 0
        while (c != null && n < 3) { sb.append(" (caused by ${c.javaClass.name}: ${c.message ?: "(no message)"})"); c = c.cause; n++ }
        return sb.toString()
    }

    fun trustAll(): SSLContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<javax.net.ssl.TrustManager>(object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(c: Array<out java.security.cert.X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out java.security.cert.X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }), null)
    }

    private fun indexOf(a: ByteArray, p: ByteArray): Int {
        outer@ for (i in 0..a.size - p.size) { for (j in p.indices) if (a[i + j] != p[j]) continue@outer; return i }
        return -1
    }
}
