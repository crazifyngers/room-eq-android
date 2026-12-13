package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MicCalTest {
    private val dayton = "\"Sens Factor =-19.975dB, SERNO: 0000000\"\n4.6758 -2.5 0\n5.1 -2.0 0\n1000.0 0.0 0\n1006.6 0.0 0\n19152.066 3.5 0\n"
    private val umik = "\"Sens Factor =-0.545dB, SERNO: 0000000\"\r\n20.0\t-0.5\r\n1000.0\t0.0\r\n20000.0\t1.0\r\n"
    private val umikOld = "Sens Factor =-0.545dB, AGain =18dB, SERNO: 0000000\r\n20.0\t-0.5\r\n1000.0\t0.0\r\n"
    private val imm = "*1000Hz\t-40.0\n\n20.0\t-1.0\n1000.0\t0.0\n20000.0\t2.0\n"
    private val rew = "* REW cal\n# comment\n20, -1.0, 10\n1000,0,0\n20000, 2, -5\n"

    @Test fun parsesAllLayouts() {
        val d = MicCal.parse(dayton)
        assertEquals(5, d.freqHz.size); assertEquals(-19.975, d.sensFactorDb!!, 1e-9); assertEquals(4.6758 to 19152.066, d.rangeHz)
        assertEquals(-2.5, d.db[0])
        val u = MicCal.parse(umik); assertEquals(3, u.freqHz.size); assertEquals(-0.545, u.sensFactorDb!!, 1e-9); assertEquals(1.0, u.db[2])
        val o = MicCal.parse(umikOld); assertEquals(2, o.freqHz.size); assertEquals(-0.545, o.sensFactorDb!!, 1e-9)
        val i = MicCal.parse(imm); assertEquals(3, i.freqHz.size); assertEquals(20.0, i.freqHz[0]); assertNull(i.sensFactorDb)
        val r = MicCal.parse("\uFEFF" + rew); assertEquals(3, r.freqHz.size); assertEquals(-1.0, r.db[0])
        val noHeader = MicCal.parse("100 1\n200 2\n"); assertEquals(2, noHeader.freqHz.size)
        assertThrows(IllegalArgumentException::class.java) { MicCal.parse("\"nothing\"\n") }
    }

    @Test fun interpolatesInLogFSubtractsAndReportsRange() {
        val c = MicCal.parse("100 0\n1000 4\n")
        assertEquals(2.0, c.dbAt(Math.sqrt(100.0 * 1000.0)), 1e-9) // halfway in log f
        assertEquals(0.0, c.dbAt(10.0)); assertEquals(4.0, c.dbAt(5000.0)) // ends held
        assertTrue(c.inRange(500.0)); assertFalse(c.inRange(50.0))
        val out = c.subtractFrom(doubleArrayOf(100.0, 1000.0), doubleArrayOf(10.0, 10.0))
        assertEquals(10.0, out[0], 1e-9); assertEquals(6.0, out[1], 1e-9)
    }

    @Test fun decimalCommaWithTabOrSemicolon() {
        val t = MicCal.parse("100,5\t-0,3\n200,5\t0,25\n")
        assertArrayEquals(doubleArrayOf(100.5, 200.5), t.freqHz, 1e-12); assertArrayEquals(doubleArrayOf(-0.3, 0.25), t.db, 1e-12)
        val s = MicCal.parse("100,5;-0,3\n200,5;0,25\n")
        assertArrayEquals(doubleArrayOf(100.5, 200.5), s.freqHz, 1e-12); assertArrayEquals(doubleArrayOf(-0.3, 0.25), s.db, 1e-12)
    }

    @Test fun linesThatMixTabsAndSpacesAreRead() {
        val t = MicCal.parse("100 -0.3\t0.0\n200\t0.25 0.0\n300,5 -0,5\t0\n")
        assertArrayEquals(doubleArrayOf(100.0, 200.0, 300.5), t.freqHz, 1e-12)
        assertArrayEquals(doubleArrayOf(-0.3, 0.25, -0.5), t.db, 1e-12)
        // the same through the shared splitter, which CurveImporter also uses
        assertEquals(listOf("100", "-0.3", "0.0"), splitNumberColumns("100 -0.3\t0.0"))
    }

    @Test fun nonFiniteLinesAreSkipped() {
        val c = MicCal.parse("100 1\nNaN 2\n150 NaN\nInfinity 3\n160 -Infinity\n200 2\n")
        assertArrayEquals(doubleArrayOf(100.0, 200.0), c.freqHz, 0.0)
    }

    @Test fun unsortedInputIsSortedAndFirstDuplicateWins() {
        val c = MicCal.parse("1000 3\n100 1\n500 2\n500 9\n")
        assertArrayEquals(doubleArrayOf(100.0, 500.0, 1000.0), c.freqHz, 0.0)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0), c.db, 0.0)
    }
}
