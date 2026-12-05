package app.roomeq.android.core

import app.roomeq.android.core.analysis.SnrCheck
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DisplayFmtTest {
    private val nb = "\u00A0"

    @Test fun `Hz below 100 has one decimal, 100 to 999 is whole and 1 kHz up is kHz with a non-breaking space`() {
        assertEquals("45.3${nb}Hz", DisplayFmt.hz(45.27))
        assertEquals("120${nb}Hz", DisplayFmt.hz(120.4))
        assertEquals("2.35${nb}kHz", DisplayFmt.hz(2350.0))
        assertEquals("20${nb}kHz", DisplayFmt.hz(20000.0))
        assertEquals("48${nb}kHz", DisplayFmt.hz(48000.0))
        assertEquals("10${nb}Hz\u00A0to\u00A020${nb}kHz", DisplayFmt.hzRange(10.0, 20000.0))
        assertEquals("28.3${nb}Hz\u00A0to\u00A01.34${nb}kHz", DisplayFmt.hzRange(28.3, 1340.0))
        assertEquals("10${nb}Hz", DisplayFmt.hzWhole(10.0)); assertEquals("10.0${nb}Hz", DisplayFmt.hz(10.0))
        assertEquals("-", DisplayFmt.hz(Double.NaN))
    }

    @Test fun `spans and other units use a non-breaking space`() {
        assertEquals("25.0 to 45.0${nb}Hz", DisplayFmt.hzSpan(25.0, 45.0))
        assertEquals("25.0 to 45.0${nb}Hz", SnrCheck.span(25.0, 45.0))
        assertEquals("1.2 to 3${nb}kHz", DisplayFmt.hzSpan(1200.0, 3000.0))
        assertEquals("20${nb}dB", DisplayFmt.dbWhole(20.0))
        assertEquals("-3.2${nb}dB", DisplayFmt.db(-3.24))
        assertEquals("+2.0${nb}dB", DisplayFmt.dbSigned(1.96))
        assertEquals("-24.5${nb}dBFS", DisplayFmt.dbfs(-24.5))
        assertEquals("3${nb}%", DisplayFmt.pct(3.0, trim = true))
        assertEquals("1.5${nb}%", DisplayFmt.pct(1.5))
        assertEquals("0.50${nb}%", DisplayFmt.pct(0.5))
        assertEquals("3${nb}s", DisplayFmt.sec(3.0))
        assertEquals("412${nb}ms", DisplayFmt.ms(412.0))
    }

    @Test fun `a volume is never a bare number`() {
        assertEquals("32${nb}%", DisplayFmt.volume("32"))
        assertEquals("unknown", DisplayFmt.volume("?"))
    }
}
