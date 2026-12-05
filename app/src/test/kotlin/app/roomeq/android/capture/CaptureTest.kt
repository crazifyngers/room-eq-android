package app.roomeq.android.capture

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CaptureTest {
    private val dayton = "\"Sens Factor =-19.975dB, SERNO: 0000000\"\n" +
        "4.6758 -1.2 0\n1006.6 0.0 0\n19152.066 3.0 0\n"

    @Test fun parsesDaytonIgnoringHeader() {
        val c = assertNotNull(CalFile.parse(dayton)).let { CalFile.parse(dayton)!! }
        assertEquals(3, c.points)
        assertEquals(4.6758, c.minHz, 1e-9)
        assertEquals(19152.066, c.maxHz, 1e-9)
        assertEquals(0.0, c.dbAt(1006.6), 1e-9)
    }

    @Test fun parsesUmikTabsCrlfAndStarHeader() {
        val c = CalFile.parse("*1000Hz\t-40.0\r\n\r\n20\t1.5\r\n1000\t0\r\n")!!
        assertEquals(2, c.points)
        assertEquals(1.5, c.dbAt(5.0), 1e-9)
    }

    @Test fun interpolatesInLogFrequency() {
        val c = CalFile.parse("100 0\n10000 4\n")!!
        assertEquals(2.0, c.dbAt(1000.0), 1e-9)
    }

    @Test fun rejectsEmpty() { assertEquals(null, CalFile.parse("\"just a header\"\n")) }

    @Test fun rtaReadsFullScaleSineAsZeroDbInItsBand() {
        val fs = 48000
        val rta = Rta(fs)
        val x = FloatArray(rta.size) { sin(2 * PI * 1000.0 * it / fs).toFloat() }
        repeat(5) { rta.process(x) }
        val lv = rta.levelsDb(null)
        val i = rta.centers.indexOfFirst { abs(it - 1000.0) < 1.0 }
        assertTrue(abs(lv[i] - 0.0) < 0.6, "1 kHz band = ${lv[i]}")
        assertTrue(lv[i - 3] < lv[i] - 40, "neighbour band should be far lower")
    }

    @Test fun calIsSubtracted() {
        val fs = 48000
        val rta = Rta(fs)
        val x = FloatArray(rta.size) { sin(2 * PI * 1000.0 * it / fs).toFloat() }
        rta.process(x)
        val cal = CalFile.parse("20 3\n20000 3\n")!!
        val i = rta.centers.indexOfFirst { abs(it - 1000.0) < 1.0 }
        assertEquals(rta.levelsDb(null)[i] - 3.0, rta.levelsDb(cal)[i], 1e-9)
    }
}
