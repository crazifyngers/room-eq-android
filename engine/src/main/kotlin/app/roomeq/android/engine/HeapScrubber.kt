package app.roomeq.android.engine

import app.roomeq.android.engine.serve.StimulusToken
import java.io.InputStream
import java.io.OutputStream

/**
 * Removes secrets and network addresses from a heap dump while copying it. Every match is overwritten with filler of the SAME length,
 * so the file size and the hprof record structure stay intact. Works in chunks (a dump can be hundreds of MB), keeping an overlap so a
 * match across a chunk border is still found.
 *
 * What is removed, as Latin-1/UTF-8 and as UTF-16 in both byte orders (ART writes char[] and uncompressed Strings high byte first;
 * Java's own UTF-16LE copies sit in byte buffers):
 *  - each of [secrets] (shorter than [MIN_SECRET] chars are ignored),
 *  - IPv4 dotted quads (also at the end of a sentence: "from 10.0.0.5."),
 *  - stimulus path tokens ("/s/" and [StimulusToken.HEX_CHARS] lowercase hex characters),
 *  - any JWT-shaped run (`eyJ...` `.` `eyJ...` `.` 20+ characters), whatever [secrets] holds: a token that was replaced or could not be
 *    decrypted is still removed.
 * And, for secrets of 8+ bytes, copies masked as in a WebSocket client frame: the payload is XORed with a repeating 4-byte key that sits
 * just before it. Where the payload starts relative to the key is unknown, so the key is not looked for: a masked copy at p means
 * dump[p+i] xor s[i] is the same for all i with equal i mod 4, i.e. dump[p+i] xor dump[p+i+4] == s[i] xor s[i+4] for every i.
 *
 * Not removed: IPv6 addresses, IPv4 addresses stored as a 32-bit integer (Inet4Address), and the bare stimulus token without its "/s/".
 */
class HeapScrubber(secrets: List<String>, private val chunkSize: Int = 1 shl 20) {
    class Report(val secrets: Long, val masked: Long, val addresses: Long, val stimulusPaths: Long, val jwts: Long = 0) {
        val total get() = secrets + masked + addresses + stimulusPaths + jwts
        override fun toString() = "secrets=$secrets masked=$masked addresses=$addresses stimulusPaths=$stimulusPaths jwts=$jwts"
    }

    private class Masked(val len: Int, val d: ByteArray)
    /** A literal to find; [mode] is how its characters are stored ([BYTE], [LE], [BE]) and decides the filler. */
    private class Exact(val b: ByteArray, val mode: Int)

    private val exact: List<Exact>
    private val firstByte = BooleanArray(256)
    private val masked: List<Masked>
    /** maskedGate[x] is true when x is the first xor-difference (b[p] xor b[p+4]) of some masked pattern. */
    private val maskedGate = BooleanArray(256)
    private val overlap: Int

    init {
        require(chunkSize >= 1)
        val usable = secrets.filter { it.length >= MIN_SECRET }.distinct()
        val e = LinkedHashMap<String, Exact>()
        val m = LinkedHashMap<String, Masked>()
        for (s in usable) {
            // UTF-8 and Latin-1 are the same bytes for ASCII: compare by content so a secret is looked for once
            val plain = listOf(s.toByteArray(Charsets.UTF_8), s.toByteArray(Charsets.ISO_8859_1)).distinctBy { it.joinToString(",") }
            for (b in plain) e.putIfAbsent("$BYTE:" + b.joinToString(","), Exact(b, BYTE))
            s.toByteArray(Charsets.UTF_16LE).let { e.putIfAbsent("$LE:" + it.joinToString(","), Exact(it, LE)) }
            s.toByteArray(Charsets.UTF_16BE).let { e.putIfAbsent("$BE:" + it.joinToString(","), Exact(it, BE)) }
            for (b in plain) if (b.size >= MIN_MASKED) {
                val d = ByteArray(b.size - 4) { (b[it].toInt() xor b[it + 4].toInt()).toByte() }
                if (d.any { it.toInt() != 0 }) m.putIfAbsent(d.joinToString(","), Masked(b.size, d))   // a period-4 secret would match any run of equal bytes
            }
        }
        exact = e.values.sortedByDescending { it.b.size }
        exact.forEach { firstByte[it.b[0].toInt() and 0xFF] = true }
        masked = m.values.toList()
        masked.forEach { maskedGate[it.d[0].toInt() and 0xFF] = true }
        overlap = (exact.maxOfOrNull { it.b.size } ?: 0).coerceAtLeast(masked.maxOfOrNull { it.len } ?: 0)
            .coerceAtLeast(STIMULUS_BYTES).coerceAtLeast(JWT_MAX_CHARS * 2) + 4
    }

    fun scrub(input: InputStream, output: OutputStream): Report {
        val buf = ByteArray(chunkSize + overlap + LEAD)
        var n = 0
        var s = 0
        var eof = false
        val c = LongArray(5)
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
        return Report(c[0], c[1], c[2], c[3], c[4])
    }

    /** Scrubs matches that start in [from, limit); bytes up to [n] may be read (and overwritten). */
    private fun scan(b: ByteArray, from: Int, limit: Int, n: Int, c: LongArray) {
        var p = from
        while (p < limit) {
            var len = 0
            var mode = BYTE
            val b0 = b[p].toInt() and 0xFF
            if (firstByte[b0]) {
                val e = exactAt(b, p, n)
                if (e != null) { len = e.b.size; mode = e.mode; c[0]++ }
            }
            if (len == 0 && masked.isNotEmpty() && p + 4 < n && maskedGate[(b0 xor b[p + 4].toInt()) and 0xFF]) {
                len = maskedAt(b, p, n); if (len > 0) c[1]++
            }
            if (len == 0) {
                if (b0 == 0) {
                    // UTF-16BE: the high byte (0) comes first
                    if (p + 1 < n && START[b[p + 1].toInt() and 0xFF]) { len = textAt(b, p, n, BE, c); mode = BE }
                } else if (START[b0]) {
                    len = textAt(b, p, n, BYTE, c)
                    if (len == 0) { len = textAt(b, p, n, LE, c); mode = LE }
                }
            }
            if (len == 0) { p++; continue }
            // wide spans keep their zero bytes (x,0 for little-endian, 0,x for big-endian), everything else is x
            for (i in 0 until len) b[p + i] = when (mode) {
                LE -> if (i % 2 == 1) 0 else FILL
                BE -> if (i % 2 == 0) 0 else FILL
                else -> FILL
            }
            p += len
        }
    }

    private fun exactAt(b: ByteArray, p: Int, n: Int): Exact? {
        outer@ for (e in exact) {
            val s = e.b
            if (p + s.size > n) continue
            for (i in s.indices) if (b[p + i] != s[i]) continue@outer
            return e
        }
        return null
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

    /** An address, a stimulus path or a JWT starting at p, stored in [mode]; counts it in [c]. Returns its length in bytes, or 0. */
    private fun textAt(b: ByteArray, p: Int, n: Int, mode: Int, c: LongArray): Int {
        val first = ch(b, p, n, mode)
        val len: Int
        if (isDigit(first)) { len = ipv4At(b, p, n, mode); if (len > 0) c[2]++ }
        else if (first == '/'.code) { len = stimulusAt(b, p, n, mode); if (len > 0) c[3]++ }
        else if (first == 'e'.code) { len = jwtAt(b, p, n, mode); if (len > 0) c[4]++ }
        else len = 0
        return len
    }

    /** Character at p, or -1 when there is none or it is not a single-byte-range character. [mode]: [BYTE], [LE] (low byte first) or [BE] (high byte first). */
    private fun ch(b: ByteArray, p: Int, n: Int, mode: Int): Int {
        if (p < 0) return -1
        return when (mode) {
            BYTE -> if (p < n) b[p].toInt() and 0xFF else -1
            LE -> if (p + 2 <= n && b[p + 1].toInt() == 0) b[p].toInt() and 0xFF else -1
            else -> if (p + 2 <= n && b[p].toInt() == 0) b[p + 1].toInt() and 0xFF else -1
        }
    }

    private fun step(mode: Int) = if (mode == BYTE) 1 else 2

    private fun isDigit(c: Int) = c in '0'.code..'9'.code

    private fun isB64Url(c: Int) = c in '0'.code..'9'.code || c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c == '_'.code || c == '-'.code

    private fun ipv4At(b: ByteArray, p: Int, n: Int, mode: Int): Int {
        val st = step(mode)
        val before = ch(b, p - st, n, mode)
        if (isDigit(before) || before == '.'.code) return 0
        var q = p
        for (octet in 0 until 4) {
            var digits = 0
            var v = 0
            while (digits < 4) {
                val c = ch(b, q, n, mode)
                if (!isDigit(c)) break
                v = v * 10 + (c - '0'.code); digits++; q += st
            }
            if (digits == 0 || digits > 3 || v > 255) return 0
            if (octet < 3) { if (ch(b, q, n, mode) != '.'.code) return 0; q += st }
        }
        val after = ch(b, q, n, mode)
        if (isDigit(after)) return 0
        // a "." ends a sentence ("from 10.0.0.5."); only "." plus a digit makes it a longer number (1.2.3.4.5)
        if (after == '.'.code && isDigit(ch(b, q + st, n, mode))) return 0
        return q - p
    }

    private fun stimulusAt(b: ByteArray, p: Int, n: Int, mode: Int): Int {
        val st = step(mode)
        if (ch(b, p, n, mode) != '/'.code || ch(b, p + st, n, mode) != 's'.code || ch(b, p + 2 * st, n, mode) != '/'.code) return 0
        for (i in 0 until StimulusToken.HEX_CHARS) {
            val c = ch(b, p + (PATH_PREFIX + i) * st, n, mode)
            if (!(c in '0'.code..'9'.code || c in 'a'.code..'f'.code)) return 0
        }
        return STIMULUS_CHARS * st
    }

    /** `eyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]{20,}`, at most [JWT_MAX_CHARS] characters (the last part is cut there). */
    private fun jwtAt(b: ByteArray, p: Int, n: Int, mode: Int): Int {
        val st = step(mode)
        if (ch(b, p, n, mode) != 'e'.code || ch(b, p + st, n, mode) != 'y'.code || ch(b, p + 2 * st, n, mode) != 'J'.code) return 0
        var q = p + 3 * st
        var count = 3
        fun run(max: Int): Int {
            var k = 0
            while (k < max && isB64Url(ch(b, q, n, mode))) { q += st; k++ }
            count += k
            return k
        }
        fun literal(s: String): Boolean {
            for (i in s.indices) if (ch(b, q + i * st, n, mode) != s[i].code) return false
            q += s.length * st; count += s.length
            return true
        }
        if (run(JWT_MAX_CHARS - count) < 1 || !literal(".") || !literal("eyJ")) return 0
        if (run(JWT_MAX_CHARS - count) < 1 || !literal(".")) return 0
        val room = JWT_MAX_CHARS - count
        if (room < JWT_SIGNATURE_MIN || run(room) < JWT_SIGNATURE_MIN) return 0
        return q - p
    }

    companion object {
        const val MIN_SECRET = 4
        const val MIN_MASKED = 8
        private const val FILL = 'x'.code.toByte()
        private const val LEAD = 2
        private const val BYTE = 0
        private const val LE = 1
        private const val BE = 2
        /** "/s/" before the token. */
        private const val PATH_PREFIX = 3
        private const val STIMULUS_CHARS = PATH_PREFIX + StimulusToken.HEX_CHARS
        private const val STIMULUS_BYTES = STIMULUS_CHARS * 2
        /** Longest JWT looked for (a Music Assistant token is a few hundred characters). */
        private const val JWT_MAX_CHARS = 2048
        private const val JWT_SIGNATURE_MIN = 20
        /** Characters a pattern can start with: digit (address), '/' (stimulus path), 'e' (JWT). */
        private val START = BooleanArray(256).also { t ->
            for (c in '0'.code..'9'.code) t[c] = true
            t['/'.code] = true; t['e'.code] = true
        }
    }
}
