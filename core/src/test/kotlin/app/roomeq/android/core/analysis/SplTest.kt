package app.roomeq.android.core.analysis

import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SplTest {
    private fun assertEquals(e: Double, a: Double?, d: Double, m: String) = org.junit.jupiter.api.Assertions.assertEquals(e, a!!, d, m)

    private fun file(header: String) = MicCal.parse("$header\n20 0 0\n1000 0 0\n20000 0 0\n")

    @Test fun `the Sens Factor and the serial are read with and without spaces`() {
        for ((h, sens, ser) in listOf(
            Triple("\"Sens Factor =-25.014dB, SERNO: 7001234\"", -25.014, "7001234"),
            Triple("\"Sens Factor = -25.014 dB, SERNO:7001234\"", -25.014, "7001234"),
            Triple("Sens Factor=-25.014dB,SERNO 7001234", -25.014, "7001234"),
            Triple("\"Sens Factor =+3.5dB, SERNO= ab-12\"", 3.5, "ab-12"),
        )) {
            val c = file(h)
            assertEquals(sens, c.sensFactorDb!!, 1e-9, h); assertEquals(ser, c.serial, h)
        }
        val none = file("* just a comment")
        assertNull(none.sensFactorDb); assertNull(none.serial)
        assertEquals("0000000", file("\"Sens Factor =-19.975dB, SERNO: 0000000\"").serial)
        assertNull(file("\"Sens Factor =-0.545dB, AGain =18dB\"").serial)
    }

    @Test fun `the estimate is dBFS plus 94 minus the Sens Factor`() {
        val s = SplScale.estimate(-25.014)!!
        assertEquals(119.014, s.offsetDb, 1e-9)
        assertEquals(119.014 - 30.0, s.spl(-30.0), 1e-9)
        assertEquals("\u2248\u00A089\u00A0dB\u00A0SPL (estimate)", s.text(-30.0))
        assertEquals("\u2248\u00A089", s.number(-30.0))
        assertFalse(s.calibrated)
        assertNull(SplScale.estimate(null))
        assertEquals("\u2014", s.text(Double.NEGATIVE_INFINITY)); assertEquals("\u2014", s.text(-200.0))
        assertTrue(s.methodLine().contains("estimate") && s.methodLine().contains("-25.0"))
    }

    @Test fun `dBFS is the plain RMS so a full scale sine reads minus 3 dBFS and a full scale square reads 0`() {
        val n = 48_000
        val sine = DoubleArray(n) { sin(2 * Math.PI * 1000.0 * it / 48_000.0) }
        val rms = sqrt(sine.sumOf { it * it } / n)
        assertEquals(-3.0103, 20 * log10(rms), 0.001)
        val square = DoubleArray(n) { if (it % 2 == 0) 1.0 else -1.0 }
        assertEquals(0.0, 20 * log10(sqrt(square.sumOf { it * it } / n)), 1e-9)
        // a 94 dB calibrator tone reads exactly the Sens Factor (by REW's definition), which the estimate turns back into 94 dB
        assertEquals(94.0, SplScale.estimate(-25.014)!!.spl(-25.014), 1e-9)
    }

    @Test fun `a meter calibration replaces the estimate and is labelled with its date`() {
        val at = 1_796_700_000_000L   // Dec 8, 2026 UTC
        val c = SplCalibration.of("7001234", readingDb = 72.0, measuredDbfs = -41.5, atMs = at)
        assertEquals(113.5, c.offsetDb, 1e-9)
        val s = SplScale.choose(-25.014, c)!!
        assertTrue(s.calibrated); assertEquals(113.5, s.offsetDb, 1e-9)
        val t = s.text(-41.5)
        assertTrue(t.startsWith("72\u00A0dB\u00A0SPL (calibrated ") && t.endsWith("2026)") && !t.contains("\u2248"), t)
        assertEquals("Dec 8, 2026", SplScale.dateText(at, java.time.ZoneOffset.UTC))
        assertFalse(SplScale.choose(-25.014, null)!!.calibrated)
        assertNull(SplScale.choose(null, null))
        assertNotNull(SplScale.choose(null, c))
        assertThrows(IllegalArgumentException::class.java) { SplCalibration.of("x", 12.0, -40.0, at) }
        assertThrows(IllegalArgumentException::class.java) { SplCalibration.of("x", 70.0, Double.NEGATIVE_INFINITY, at) }
        val back = SplScale.restore(s.method.key, s.offsetDb, at, null)!!
        assertEquals(s.offsetDb, back.offsetDb); assertTrue(back.calibrated)
        assertEquals(119.014, SplScale.restore(SplScale.Method.ESTIMATE.key, 119.014, null, -25.014)!!.offsetDb, 1e-9)
        assertNull(SplScale.restore("nonsense", 1.0, null, null))
    }

    private fun e(key: String, noise: Double, mic: String = "A", cond: String = "48000 Hz|usb") = MicDrift.Entry(key, mic, cond, 0L, noise)

    @Test fun `the drift note shows past 6 dB from the median of earlier sessions of the same mic and conditions`() {
        val earlier = listOf(e("1", -62.0), e("2", -60.0), e("3", -64.0), e("x", -20.0, mic = "B"), e("y", -20.0, cond = "44100 Hz|usb"))
        assertEquals(-62.0, MicDrift.compare(earlier, e("n", -62.0))!!.medianDbfs)
        assertNull(MicDrift.note(earlier, e("n", -62.0)))
        assertNull(MicDrift.note(earlier, e("n", -56.0)))           // exactly 6 dB: not over
        assertEquals(MicDrift.NOTE, MicDrift.note(earlier, e("n", -55.9)))
        assertEquals(MicDrift.NOTE, MicDrift.note(earlier, e("n", -68.5)))   // a drop counts as well
        assertEquals("Mic gain may have changed; SPL estimates may be off.", MicDrift.NOTE)
        // the session itself is not its own earlier session
        assertNull(MicDrift.note(earlier + e("n", -40.0), e("n", -62.0)))
        // too few earlier sessions: nothing to compare with
        assertNull(MicDrift.note(listOf(e("1", -62.0)), e("n", -30.0)))
        assertNull(MicDrift.note(emptyList(), e("n", -30.0)))
        assertEquals(-61.0, MicDrift.median(listOf(-62.0, -60.0)))
    }
}
