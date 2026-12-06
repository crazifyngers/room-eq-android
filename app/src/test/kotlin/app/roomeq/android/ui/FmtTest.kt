package app.roomeq.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class FmtTest {
    private val ny = TimeZone.getTimeZone("America/New_York")
    private fun at(h: Int, m: Int, s: Int): Long = Calendar.getInstance(ny).apply { clear(); set(2026, Calendar.DECEMBER, 3, h, m, s) }.timeInMillis

    @Test fun `Hz has no decimals from 100 Hz and one below`() {
        assertEquals("45.3", Fmt.hz(45.27))
        assertEquals("99.9", Fmt.hz(99.94))
        assertEquals("100", Fmt.hz(99.96))
        assertEquals("120", Fmt.hz(120.4))
        assertEquals("2400", Fmt.hz(2399.6))
        assertEquals("20.0", Fmt.hz(20.0))
        assertEquals("2.4\u00A0kHz", Fmt.hzU(2400.0))
        assertEquals("2.35\u00A0kHz", Fmt.hzU(2350.0))
        assertEquals("20\u00A0kHz", Fmt.hzU(20000.0))
        assertEquals("1\u00A0kHz", Fmt.hzU(1000.0))
        assertEquals("120\u00A0Hz", Fmt.hzU(120.4))
        assertEquals("45.3\u00A0Hz", Fmt.hzU(45.27))
        assertEquals("10\u00A0Hz\u00A0to\u00A020\u00A0kHz", Fmt.hzRange(10.0, 20000.0))
        assertEquals("48\u00A0kHz", Fmt.withUnit("48", "kHz"))
        assertEquals("—", Fmt.hz(Double.NaN))
    }

    @Test fun `dB has one decimal, signed where asked, and no minus zero`() {
        assertEquals("-3.2", Fmt.db(-3.24))
        assertEquals("0.0", Fmt.db(-0.04))
        assertEquals("+2.0", Fmt.dbSigned(1.96))
        assertEquals("-3.5", Fmt.dbSigned(-3.5))
        assertEquals("0.0", Fmt.dbSigned(0.01))
        assertEquals("0.0", Fmt.dbSigned(-0.01))
        assertEquals("-24.5\u00A0dBFS", Fmt.dbfsU(-24.5))
        assertEquals("1.5\u00A0dB", Fmt.dbU(1.5))
        assertEquals("—", Fmt.db(Double.POSITIVE_INFINITY))
    }

    @Test fun `Q has two decimals below 10 and one from 10, ms are whole, percent fits its size`() {
        assertEquals("0.71", Fmt.q(0.7071))
        assertEquals("4.30", Fmt.q(4.3))
        assertEquals("12.5", Fmt.q(12.46))
        assertEquals("412", Fmt.msFromSec(0.4124))
        assertEquals("412\u00A0ms", Fmt.msU(412.4))
        assertEquals("3.0", Fmt.pct(3.0))
        assertEquals("0.50", Fmt.pct(0.5))
        assertEquals("3.0\u00A0%", Fmt.pctU(3.0))
        assertEquals("1.5", Fmt.plain(1.5)); assertEquals("3", Fmt.plain(3.0))
    }

    @Test fun `numbers use a dot on every phone`() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("-3.2", Fmt.db(-3.24)); assertEquals("45.3", Fmt.hz(45.27)); assertEquals("0.71", Fmt.q(0.7071))
        } finally { Locale.setDefault(old) }
    }

    @Test fun `times are 12-hour`() {
        assertEquals("6:58:47 AM", Fmt.time12(at(6, 58, 47), ny))
        assertEquals("6:58:47 PM", Fmt.time12(at(18, 58, 47), ny))
        assertEquals("12:00:05 AM", Fmt.time12(at(0, 0, 5), ny))
        assertEquals("12:30:00 PM", Fmt.time12(at(12, 30, 0), ny))
        assertEquals("6:58 PM", Fmt.timeShort12(at(18, 58, 47), ny))
        assertEquals("Dec 3, 2026, 6:58 PM", Fmt.dateTime12(at(18, 58, 47), ny))
    }

    @Test fun `the event log stamps 12-hour times`() {
        val log = app.roomeq.android.engine.EventLog(now = { at(18, 58, 47) }, zone = ny)
        assertEquals("6:58:47 PM session opened", log.add("session opened"))
        assertEquals("6:58:47 PM ERROR Reading: IllegalStateException: x", log.error("Reading", IllegalStateException("x")))
    }

    @Test fun `the measuring instruction is built from the engine's messages`() {
        val m = MeasureInstruction()
        assertEquals("Spot 2 — sweep 1 of 3 — keep the mic still", m.from("Spot 2: sweep 1 of 3"))
        assertEquals("Spot 2 — sweep 1 of 3 done — nudge the mic a few inches (next sweep in 4\u00A0s)", m.from("Spot 2: nudge the mic a few inches now (next sweep in 4 s)"))
        // v0.2.7: sweeps 1, 1b and 1c with the mic held still; no "back to the start" wording anywhere
        val hold = "Spot 1 (MLP) — hold the mic still for the next 3 sweeps (about 40\u00A0s)"
        val h = MeasureInstruction()
        assertEquals(hold, h.from("Spot 1 (MLP): hold the mic still for the next 3 sweeps (about 40 s)"))
        assertEquals(hold, h.from("Spot 1 (MLP): sweep 1 of 3"))
        assertEquals(hold, h.from("Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)"))
        assertEquals(hold, h.from("Spot 1 (MLP): sweep 1c - 6 dB quieter, mic not moved"))
        // v0.2.7: while 1c plays the line stays up through the timing reference; after 1c it names the three sweeps
        assertEquals(hold, h.from("Waiting for the timing reference (5 kHz to 20 kHz chirp)"))
        assertEquals(hold, h.from("Timing reference found 1203 ms after the play command (52 dB above the room noise)"))
        assertEquals("Spot 1 (MLP) — sweeps 1, 1b and 1c done — nudge the mic a few inches (next sweep in 4\u00A0s)", h.from("Spot 1 (MLP): nudge the mic a few inches now (next sweep in 4 s)"))
        assertEquals("Spot 1 (MLP) — sweep 2 of 3 — keep the mic still", h.from("Spot 1 (MLP): sweep 2 of 3"))
        assertEquals("Spot 1 (MLP) — sweep 2 of 3 done — nudge the mic a few inches (next sweep in 4\u00A0s)", MeasureInstruction().also { it.from("Spot 1 (MLP): sweep 2 of 3") }.from("Spot 1 (MLP): nudge the mic a few inches now (next sweep in 4 s)"))
        assertNull(h.from("Spot 1 (MLP): analyzing sweep 2"))
        // v0.2.7: once the sound is heard the big line says what to do now, not "starting the test sound"
        assertEquals("Starting the test sound", h.from("Waiting for Music Assistant to report Living Room playing the test sound"))
        assertEquals("Spot 1 (MLP) — sweep 2 of 3 — keep the mic still", h.from("Sound detected 1.2 s after the play command (-30.0 dBFS; room noise -72.0 dBFS)"))
        // the engine holds the next sweep back while two recordings wait for the analysis
        assertEquals("Spot 2 — the next sweep waits for the analysis to catch up; leave the mic where it is",
            MeasureInstruction().from("Spot 2: waiting for the analysis to catch up (2 sweeps waiting) before the next sweep"))
        assertNull(MeasureInstruction().from("Sound detected 1.2 s after the play command (-30.0 dBFS; room noise -72.0 dBFS)"))
        assertEquals("Moving mic 1 — 12 of 45\u00A0s — keep moving the mic slowly", m.from("Moving mic 1: 12 of 45 s integrated"))
        assertEquals("Quiet please — recording the room's noise (3\u00A0s)", m.from("Mic started (48000 Hz); recording 3 s of room noise before the sound"))
        assertNull(m.from("Reading player up_living"))
        assertEquals("Spot 3 (MLP)", MeasureInstruction().spot("Spot 3 (MLP)"))
    }

    @Test fun `no unit is ever split from its number by a normal space`() {
        val all = listOf(Fmt.hzU(45.0), Fmt.hzU(2400.0), Fmt.dbU(3.0), Fmt.dbSignedU(-2.0), Fmt.dbfsU(-20.0), Fmt.msU(5.0), Fmt.pctU(3.0), Fmt.withUnit("48", "kHz"))
        for (t in all) assertEquals(false, Regex("\\d \\S").containsMatchIn(t) && !t.contains("\u00A0"), t)
        for (t in all) assertEquals(false, Regex("\\d (Hz|kHz|dB|dBFS|ms|%)").containsMatchIn(t), t)
    }

    @Test fun `axis ticks use the Hz rules without a unit`() {
        assertEquals("20", Fmt.hzTick(20.0)); assertEquals("31.5", Fmt.hzTick(31.5)); assertEquals("100", Fmt.hzTick(100.0))
        assertEquals("500", Fmt.hzTick(500.0)); assertEquals("1k", Fmt.hzTick(1000.0)); assertEquals("2.35k", Fmt.hzTick(2350.0)); assertEquals("20k", Fmt.hzTick(20000.0))
        assertEquals("—", Fmt.hzTick(Double.NaN))
    }

    @Test fun `values with units use a non-breaking space`() {
        assertEquals("2.35\u00A0kHz", Fmt.hzU(2350.0)); assertEquals("20.0\u00A0Hz", Fmt.hzU(20.0)); assertEquals("100\u00A0Hz", Fmt.hzU(100.0))
        assertEquals("3.0\u00A0%", Fmt.pctU(3.0)); assertEquals("-30.5\u00A0dB", Fmt.dbU(-30.5)); assertEquals("10\u00A0Hz\u00A0to\u00A020\u00A0kHz", Fmt.hzRange(10.0, 20000.0))
    }
}
