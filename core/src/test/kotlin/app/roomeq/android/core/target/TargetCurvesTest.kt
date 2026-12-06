package app.roomeq.android.core.target

import app.roomeq.android.core.fit.LogGrid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class TargetCurvesTest {
    @Test
    fun `built-in curves have their published values`() {
        val h = BuiltInTargets.harman2013(48_000.0)
        // v0.3.1: the consensus approximation. Expected values: the median of the six free approximations, 1/6-octave smoothed and
        // normalised to 0 dB at 1 kHz, read at these grid points (Hz -> dB); the two-shelf fit must stay within 0.15 dB of each.
        val ref = h.db(1000.0)
        val consensus = listOf(20.0 to 6.712, 98.741 to 3.706, 197.699 to 1.082, 1010.526 to -0.008, 2023.276 to -0.763,
            4989.016 to -1.794, 9989.01 to -2.844, 20_000.0 to -4.238)
        for ((f, db) in consensus) assertEquals(db, h.db(f) - ref, 0.15, "Harman consensus at $f Hz")
        assertEquals(0.0, BuiltInTargets.BK_1974.db(1000.0), 1e-12)
        assertEquals(2.19, BuiltInTargets.BK_1974.db(63.0), 1e-12)
        assertEquals(-4.06, BuiltInTargets.BK_1974.db(30_000.0), 1e-12) // held
        assertEquals(5.64, BuiltInTargets.oliveToole().db(20.0), 0.01)
        assertEquals(-4.32, BuiltInTargets.oliveToole().db(20_000.0), 0.01)
        val room = BuiltInTargets.roomCurve()
        assertEquals(0.0, room.db(500.0), 1e-12)
        assertEquals(3.32, room.db(20.0), 0.01)
        assertEquals(3.32, room.db(10.0), 0.01) // held below LF rise end
        assertEquals(-1.66, room.db(10_000.0), 0.01)
        assertEquals(5, BuiltInTargets.all(48_000.0).size)
    }

    @Test
    fun `target level matches the measurement over 300 Hz - 3 kHz`() {
        val f = LogGrid.create(20.0, 20_000.0, 48)
        val measured = DoubleArray(f.size) { if (f[it] < 200) 90.0 else 80.0 }
        val t = TargetLevel.alignedTargetDb(f, measured, BuiltInTargets.FLAT)
        assertEquals(80.0, t[0], 1e-9)
    }

    @Test
    fun `REW house curve with comments and comma separator`() {
        val text = """
            * REW house curve
            * freq dB
            20, 6.0
            100 3.0
            1000	0
            20000 -3
        """.trimIndent()
        val c = CurveImporter.parse(text).curve
        assertEquals(4, c.frequencies.size)
        assertEquals(6.0, c.db(10.0))
        assertEquals(1.5, c.db(316.227766), 1e-6) // log-f interpolation
    }

    @Test
    fun `HouseCurve txt with phase column`() {
        val text = "HouseCurve target\nFrequency Gain Phase\n20 4.5 0\n200 1.0 0\n2000 0.0 0\n20000 -2.0 0\n"
        val c = CurveImporter.parse(text).curve
        assertEquals(listOf(20.0, 200.0, 2000.0, 20000.0), c.frequencies.toList())
        assertEquals(-2.0, c.db(20000.0))
    }

    @Test
    fun `AutoEq csv with header and with semicolon decimal comma`() {
        val a = CurveImporter.parse("frequency,raw\n20,6.5\n1000,0.0\n20000,-4.0\n").curve
        assertEquals(6.5, a.db(20.0))
        val b = CurveImporter.parse("frequency;raw\n20;6,5\n1000;0,0\n20000;-4,0\n").curve
        assertEquals(6.5, b.db(20.0))
        val c = CurveImporter.parse("frequency,smoothed,raw\n20,1.0,6.5\n1000,0.0,0.0\n").curve
        assertEquals(6.5, c.db(20.0))
    }

    @Test
    fun `Dirac targetcurve`() {
        val text = "NAME\nHARMAN\nDEVICENAME\nLiving Room\nBREAKPOINTS\n10 6\n105 3\n1000 0\n20000 -2\nLOWLIMITHZ\n10\nHIGHLIMITHZ\n24000\n"
        val r = CurveImporter.parse(text)
        assertEquals(CurveImporter.Format.DIRAC_TARGETCURVE, r.format)
        assertEquals("HARMAN", r.curve.name)
        assertEquals(4, r.curve.frequencies.size)
        assertEquals(10.0, r.lowLimitHz)
        assertEquals(24000.0, r.highLimitHz)
        assertEquals(-2.0, r.curve.db(20000.0))
    }

    @Test
    fun `descending or too short files are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { CurveImporter.parse("100 1\n50 2\n") }
        assertThrows(IllegalArgumentException::class.java) { CurveImporter.parse("100 1\n") }
    }
}
