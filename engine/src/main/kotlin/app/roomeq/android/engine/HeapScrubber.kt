package app.roomeq.android.engine

import java.io.InputStream
import java.io.OutputStream

/**
 * Removes secrets and network addresses from a heap dump while copying it. Every match is overwritten with filler of the SAME length,
 * so the file size and the hprof record structure stay intact. Works in chunks (a dump can be hundreds of MB), keeping an overlap so a
 * match across a chunk border is still found.
 *
 * What is removed, as Latin-1/UTF-8 and as UTF-16LE:
 *  - each of [secrets] (shorter than [MIN_SECRET] chars are ignored),
 *  - IPv4 dotted quads,
 *  - stimulus path tokens ("/s/" and 32 lowercase hex characters).
 * And, for secrets of 8+ bytes, copies masked as in a WebSocket client frame: the payload is XORed with a repeating 4-byte key that sits
 * just before it. Where the payload starts relative to the key is unknown, so the key is not looked for: a masked copy at p means
 * dump[p+i] xor s[i] is the same for all i with equal i mod 4, i.e. dump[p+i] xor dump[p+i+4] == s[i] xor s[i+4] for every i.
 */
class HeapScrubber(secrets: List<String>, private val chunkSize: Int = 1 shl 20) {
    class Report(val secrets: Long, val masked: Long, val addresses: Long, val stimulusPaths: Long) {
        val total get() = secrets + masked + addresses + stimulusPaths
        override fun toString() = "secrets=$secrets masked=$masked addresses=$addresses stimulusPaths=$stimulusPaths"
    }

    private class Masked(val len: Int, val d: ByteArray)

    private val exact: List<ByteArray>
    private val firstByte = BooleanArray(256)
    private val masked: List<Masked>
    private val overlap: Int

    init {
        require(chunkSize >= 1)
        val usable = secrets.filter { it.length >= MIN_SECRET }.distinct()
        val e = LinkedHashMap<String, ByteArray>()
        val m = ArrayList<Masked>()
        for (s in usable) {
            val plain = setOf(s.toByteArray(Charsets.UTF_8), s.toByteArray(Charsets.ISO_8859_1))
            for (b in plain + setOf(s.toByteArray(Charsets.UTF_16LE))) e[b.joinToString(",")] = b
            for (b in plain) if (b.size >= MIN_MASKED) {
                val d = ByteArray(b.size - 4) { (b[it].toInt() xor b[it + 4].toInt()).toByte() }
                if (d.any { it.toInt() != 0 }) m += Masked(b.size, d)   // a period-4 secret would match any run of equal bytes
            }
        }
        exact = e.values.sortedByDescending { it.size }
        exact.forEach { firstByte[it[0].toInt() and 0xFF] = true }
        masked = m
        overlap = (exact.maxOfOrNull { it.size } ?: 0).coerceAtLeast(masked.maxOfOrNull { it.len } ?: 0).coerceAtLeast(STIMULUS_BYTES) + 4
    }

    fun scrub(input: InputStream, output: OutputStream): Report {
        val buf = ByteArray(chunkSize + overlap + LEAD)
        var n = 0
        var s = 0
        var eof = false
        val c = LongArray(4)
        while (true) {
            while (!eof && n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) eof = true else n += r
            }
            val limit = if (eof) n else n - overlap
            scan(buf, s, limit, n, c)
            output.write(buf, s, limit - s)
            if (eof) break
            val keep = limit - LEAD
            System.arraycopy(buf, keep, buf, 0, n - keep)
            n -= keep
            s = LEAD
        }
        return Report(c[0], c[1], c[2], c[3])
    }

    /** Scrubs matches that start in [from, limit); bytes up to [n] may be read (and overwritten). */
    private fun scan(b: ByteArray, from: Int, limit: Int, n: Int, c: LongArray) {
        var p = from
        while (p < limit) {
            var len = 0
            if (firstByte[b[p].toInt() and 0xFF]) { len = exactAt(b, p, n); if (len > 0) c[0]++ }
            if (len == 0 && masked.isNotEmpty()) { len = maskedAt(b, p, n); if (len > 0) c[1]++ }
            if (len == 0) {
                val ch = b[p].toInt()
                if (ch in '0'.code..'9'.code) {
                    len = ipv4At(b, p, n, 1)
                    if (len == 0) len = ipv4At(b, p, n, 2)
                    if (len > 0) c[2]++
                } else if (ch == '/'.code) {
                    len = stimulusAt(b, p, n, 1)
                    if (len == 0) len = stimulusAt(b, p, n, 2)
                    if (len > 0) c[3]++
                }
            }
            if (len == 0) { p++; continue }
            // UTF-16LE spans fill as x,0 pairs, everything else as x
            val wide = len >= 2 && isWide(b, p, len)
            for (i in 0 until len) b[p + i] = if (wide && i % 2 == 1) 0 else FILL
            p += len
        }
    }

    private fun isWide(b: ByteArray, p: Int, len: Int): Boolean {
        if (len % 2 != 0) return false
        var i = 1
        while (i < len) { if (b[p + i].toInt() != 0) return false; i += 2 }
        return true
    }

    private fun exactAt(b: ByteArray, p: Int, n: Int): Int {
        outer@ for (s in exact) {
            if (p + s.size > n) continue
            for (i in s.indices) if (b[p + i] != s[i]) continue@outer
            return s.size
        }
        return 0
    }

    private fun maskedAt(b: ByteArray, p: Int, n: Int): Int {
        outer@ for (m in masked) {
            if (p + m.len > n) continue
            val d = m.d
            for (i in d.indices) if ((b[p + i].toInt() xor b[p + i + 4].toInt()).toByte() != d[i]) continue@outer
            return m.len
        }
        return 0
    }

    /** Character at p (stride 1: a byte; 2: UTF-16LE), or -1 when it is not a single-byte-range character. */
    private fun ch(b: ByteArray, p: Int, n: Int, stride: Int): Int {
        if (p < 0 || p + stride > n) return -1
        if (stride == 2 && b[p + 1].toInt() != 0) return -1
        return b[p].toInt() and 0xFF
    }

    private fun isDigit(c: Int) = c in '0'.code..'9'.code

    private fun ipv4At(b: ByteArray, p: Int, n: Int, stride: Int): Int {
        val before = ch(b, p - stride, n, stride)
        if (isDigit(before) || before == '.'.code) return 0
        var q = p
        for (octet in 0 until 4) {
            var digits = 0
            var v = 0
            while (digits < 4) {
                val c = ch(b, q, n, stride)
                if (!isDigit(c)) break
                v = v * 10 + (c - '0'.code); digits++; q += stride
            }
            if (digits == 0 || digits > 3 || v > 255) return 0
            if (octet < 3) { if (ch(b, q, n, stride) != '.'.code) return 0; q += stride }
        }
        val after = ch(b, q, n, stride)
        if (isDigit(after) || after == '.'.code) return 0
        return q - p
    }

    private fun stimulusAt(b: ByteArray, p: Int, n: Int, stride: Int): Int {
        if (ch(b, p, n, stride) != '/'.code || ch(b, p + stride, n, stride) != 's'.code || ch(b, p + 2 * stride, n, stride) != '/'.code) return 0
        for (i in 0 until 32) {
            val c = ch(b, p + (3 + i) * stride, n, stride)
            if (!(c in '0'.code..'9'.code || c in 'a'.code..'f'.code)) return 0
        }
        return 35 * stride
    }

    companion object {
        const val MIN_SECRET = 4
        const val MIN_MASKED = 8
        private const val FILL = 'x'.code.toByte()
        private const val LEAD = 2
        private const val STIMULUS_BYTES = 70
    }
}
