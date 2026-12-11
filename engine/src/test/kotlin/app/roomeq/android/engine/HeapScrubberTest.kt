package app.roomeq.android.engine

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

class HeapScrubberTest {
    private val token = "eyJhbGciOiJIUzI1NiJ9.example-token-value-0123456789"
    private val url = "https://ma.example.test:8095"
    private val host = "ma.example.test"
    private val hostPort = "ma.example.test:8095"
    private val secrets = listOf(token, url, host, hostPort)
    private val path = "/s/" + "0123456789abcdef0123456789abcdef"

    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun wide(s: String) = s.toByteArray(Charsets.UTF_16LE)
    private fun masked(s: String, key: ByteArray): ByteArray = latin(s).let { b -> ByteArray(b.size) { (b[it].toInt() xor key[it and 3].toInt()).toByte() } }

    private fun indexOf(h: ByteArray, n: ByteArray): Int {
        outer@ for (i in 0..h.size - n.size) { for (j in n.indices) if (h[i + j] != n[j]) continue@outer; return i }
        return -1
    }

    private class Stand(val bytes: ByteArray, val spans: List<IntRange>)

    /** Random filler (no 'x', digits, dots or slashes, so nothing accidental matches) with every sensitive item embedded. */
    private fun stand(chunk: Int): Stand {
        val rnd = Random(7)
        val noise = ByteArray(5000) { (rnd.nextInt(0x80, 0xF0)).toByte() }
        val key = byteArrayOf(0x5A, 0x13, 0x77.toByte(), 0xC4.toByte())
        val items = listOf(latin(token), wide(token), masked(token, key), latin(url), wide(url), latin(host), wide(host), latin(hostPort),
            latin("192.168.1.23"), wide("192.168.1.23"), latin("10.0.0.5"), wide("10.0.0.5"), latin(path), wide(path))
        val out = ByteArrayOutputStream()
        val spans = ArrayList<IntRange>()
        var pos = 0
        fun gap(n: Int) { out.write(noise, pos % 3000, n); pos += n }
        gap(13)   // odd offset for the first masked copy
        for (it in items) {
            val start = out.size(); out.write(it); spans += start until out.size()
            gap(7 + (spans.size * 3) % 11)
        }
        // matches across a chunk border: place one item so it straddles the first border, and one the second
        for (border in 1..2) {
            val it = latin(token)
            while (out.size() < border * chunk - it.size / 2) gap(1)
            val start = out.size(); out.write(it); spans += start until out.size()
        }
        val maskedAtBorder = masked(token, key)
        while (out.size() < 3 * chunk - 5) gap(1)
        val start = out.size(); out.write(maskedAtBorder); spans += start until out.size()
        val ipAtBorder = wide("10.0.0.5")
        while (out.size() < 4 * chunk - 3) gap(1)
        val s2 = out.size(); out.write(ipAtBorder); spans += s2 until out.size()
        gap(50)
        return Stand(out.toByteArray(), spans)
    }

    private fun scrub(data: ByteArray, chunk: Int, list: List<String> = secrets): Pair<ByteArray, HeapScrubber.Report> {
        val o = ByteArrayOutputStream()
        val r = HeapScrubber(list, chunk).scrub(ByteArrayInputStream(data), o)
        return o.toByteArray() to r
    }

    @Test fun scrubbedDumpHoldsNoTokenInEitherEncoding() {
        val chunk = 600
        val s = stand(chunk)
        val key = byteArrayOf(0x5A, 0x13, 0x77.toByte(), 0xC4.toByte())
        val (out, report) = scrub(s.bytes, chunk)
        assertEquals(s.bytes.size, out.size)
        for (x in listOf(token, url, host, hostPort, "192.168.1.23", "10.0.0.5", path)) {
            assertEquals(-1, indexOf(out, latin(x)), "latin $x")
            assertEquals(-1, indexOf(out, wide(x)), "utf16 $x")
        }
        assertEquals(-1, indexOf(out, masked(token, key)), "masked token")
        // nothing outside the matched spans changed, everything inside is filler
        val inSpan = BooleanArray(out.size).also { m -> s.spans.forEach { r -> for (i in r) m[i] = true } }
        for (i in out.indices) if (!inSpan[i]) assertEquals(s.bytes[i], out[i], "byte $i outside a match changed")
        assertTrue(report.total >= s.spans.size, report.toString())
        assertTrue(report.masked >= 2 && report.addresses >= 4 && report.stimulusPaths >= 2, report.toString())
    }

    @Test fun fullModeKeepsEverything() {
        val s = stand(600)
        val o = ByteArrayOutputStream()
        val copy = s.bytes.inputStream().copyTo(o)
        assertEquals(s.bytes.size.toLong(), copy)
        assertArrayEquals(s.bytes, o.toByteArray())
        assertTrue(indexOf(o.toByteArray(), latin(token)) >= 0)
        assertTrue(indexOf(o.toByteArray(), wide("10.0.0.5")) >= 0)
    }

    @Test fun resultDoesNotDependOnChunkSize() {
        val s = stand(600)
        val a = scrub(s.bytes, 600).first
        for (c in listOf(1, 7, 97, 4096, 1 shl 20)) assertArrayEquals(a, scrub(s.bytes, c).first, "chunk $c")
    }

    @Test fun versionStringsAndShortSecretsAreLeftAlone() {
        val text = latin("v1.2.3.4.5 and 1.2.3 and 999.1.1.1 abc /s/zz")
        val (out, r) = scrub(text, 16, listOf("ab", "abc"))
        assertArrayEquals(text, out)
        assertEquals(0L, r.total)
    }

    @Test fun addressesInsideTextAreReplacedWithSameLengthFiller() {
        val (out, _) = scrub(latin("peer=10.0.0.5;"), 4, emptyList())
        assertEquals("peer=xxxxxxxx;", String(out, Charsets.ISO_8859_1))
        val (w, _) = scrub(wide("a10.0.0.5b"), 4, emptyList())
        assertEquals(wide("axxxxxxxxb").toList(), w.toList())
    }

    @Test fun maskedCopyIsFoundWhateverThePhase() {
        val key = byteArrayOf(1, 2, 3, 4)
        for (phase in 0..3) {
            val payload = ByteArray(token.length) { (latin(token)[it].toInt() xor key[(it + phase) and 3].toInt()).toByte() }
            val data = ByteArray(40) { 0x90.toByte() } + payload + ByteArray(40) { 0x91.toByte() }
            val (out, r) = scrub(data, 11)
            assertEquals(1L, r.masked, "phase $phase")
            assertEquals(data.size, out.size)
            assertTrue(out.slice(40 until 40 + payload.size).all { it == 'x'.code.toByte() })
        }
    }
}
