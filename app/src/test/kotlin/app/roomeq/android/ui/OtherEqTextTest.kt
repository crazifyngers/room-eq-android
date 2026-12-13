package app.roomeq.android.ui

import app.roomeq.android.engine.OtherEqRules
import app.roomeq.android.engine.OtherEqState
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqFilter
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ma.SetupPlan
import app.roomeq.android.ma.SwitchedOffFilter
import org.junit.Assert.*
import org.junit.Test

class OtherEqTextTest {
    private val hp = HighPass(24, 30.0)
    private fun f(i: Int, on: Boolean = true, d: String = "filter $i") = OtherEqFilter(i, "parametric_eq", "h$i", on, d)
    private fun plan(off: List<String> = emptyList(), dspWasOff: Boolean = false, others: List<String> = emptyList(), kept: List<String> = emptyList()) =
        SetupPlan(true, dspWasOff, listOf("a (this app)", "b"), others, switchedOff = off, keptOther = kept)

    @Test fun modeMapping() {
        assertEquals(OtherEqMode.OFF, OtherEqText.modeAt(0)); assertEquals(OtherEqMode.KEEP, OtherEqText.modeAt(1))
        assertEquals(0, OtherEqText.positionOf(OtherEqMode.OFF)); assertEquals(1, OtherEqText.positionOf(OtherEqMode.KEEP))
        assertEquals("Switch off (default)", OtherEqText.ITEMS[0])
    }

    @Test fun adoptionFollowsTheHighPassSetting() {
        assertFalse(OtherEqText.adoptState(null, hp, true, false).visible)
        val same = OtherEqText.adoptState(hp, hp, true, false)
        assertTrue(same.visible && same.enabled && same.checked); assertTrue(OtherEqText.adopts(same))
        val declined = OtherEqText.adoptState(hp, hp, false, false)
        assertTrue(declined.enabled && !declined.checked && !OtherEqText.adopts(declined)); assertTrue(declined.note!!.contains("other EQ"))
        val changed = OtherEqText.adoptState(hp, HighPass(12, 60.0), true, false)
        assertTrue(changed.visible && !changed.enabled && !changed.checked && !OtherEqText.adopts(changed)); assertNotNull(changed.note)
        val off = OtherEqText.adoptState(hp, null, true, false)
        assertFalse(OtherEqText.adopts(off))
        val locked = OtherEqText.adoptState(hp, hp, true, true)
        assertTrue(locked.visible && !locked.enabled && locked.checked && !OtherEqText.adopts(locked))
        assertTrue(OtherEqText.adoptLabel(hp).contains("30 Hz") && OtherEqText.adoptLabel(hp).contains("24 dB/oct"))
    }

    @Test fun liveLines() {
        val l = listOf(f(1, d = "high-pass"), f(2, d = "peq"), f(3, on = false, d = "tone"))
        assertEquals(emptyList<String>(), OtherEqText.liveLines(OtherEqMode.OFF, null, emptyList(), null))
        val off = OtherEqText.liveLines(OtherEqMode.OFF, l, listOf("input gain +3 dB"), 1)
        assertEquals("Would be switched off: peq.", off[0]); assertEquals("Already off: tone.", off[1]); assertTrue(off[2].contains("input gain +3 dB"))
        assertEquals("Would stay on: high-pass; peq.", OtherEqText.liveLines(OtherEqMode.KEEP, l, emptyList(), null)[0])
        assertEquals("The speaker has no other EQ switched on.", OtherEqText.liveLines(OtherEqMode.OFF, emptyList(), emptyList(), null)[0])
    }

    @Test fun checklistFiltersPreferTheConfirmedPlan() {
        val l = listOf(f(1, d = "hp"), f(2, d = "peq"))
        assertEquals(listOf("peq"), OtherEqText.checklistFilters(OtherEqMode.OFF, null, l, 1))
        assertEquals(listOf("x"), OtherEqText.checklistFilters(OtherEqMode.OFF, plan(off = listOf("x")), l, null))
        assertEquals(listOf("k"), OtherEqText.checklistFilters(OtherEqMode.KEEP, plan(kept = listOf("k")), l, null))
        assertEquals(emptyList<String>(), OtherEqText.checklistFilters(OtherEqMode.OFF, null, null, null))
    }

    @Test fun chainQuestionTitleAndButton() {
        assertEquals("Switch off and measure", OtherEqText.chainButton(plan(off = listOf("peq"))))
        assertEquals("Switch off and measure", OtherEqText.chainButton(plan(off = listOf("peq"), dspWasOff = true, others = listOf("x"))))
        assertEquals("Switch on and measure", OtherEqText.chainButton(plan(dspWasOff = true, others = listOf("x"))))
        assertEquals("Measure", OtherEqText.chainButton(plan()))
        assertEquals("DSP is off for Den", OtherEqText.chainTitle(plan(dspWasOff = true, others = listOf("x")), "Den"))
        assertEquals("Other EQ on Den", OtherEqText.chainTitle(plan(off = listOf("peq")), "Den"))
    }

    @Test fun chainQuestionIsFourListsOneLinePerFilter() {
        val p = SetupPlan(true, true, listOf("a (this app)", "b"), listOf("peq"), switchedOff = listOf("peq", "convolution (room correction)"),
            keptOther = listOf("tone"), gainsReported = listOf("input gain +3 dB"), adopted = "your high-pass 24 dB/oct at 30 Hz (filter 2)",
            userHighPasses = listOf("your high-pass 12 dB/oct at 20 Hz"), notes = listOf("The speaker's other EQ changed since this session recorded it."))
        val c = OtherEqText.chainConfirm(p, "Den")
        assertEquals(listOf("Will run", "Switched off", "Taken over by this app", "Unchanged"), c.groups.map { it.title })
        assertEquals(listOf("a (this app)", "b"), c.groups[0].items); assertTrue(c.groups[0].numbered)
        assertEquals(listOf("peq", "convolution (room correction)"), c.groups[1].items)
        assertEquals(listOf("your high-pass 24 dB/oct at 30 Hz (filter 2)"), c.groups[2].items)
        assertEquals(listOf("tone (other EQ, kept)", "High-pass of yours: your high-pass 12 dB/oct at 20 Hz", "input gain +3 dB (reported, not changed)"), c.groups[3].items)
        assertTrue(c.notes.toString(), c.notes[0].startsWith("Confirming turns DSP on, which also turns on: peq"))
        assertEquals("The speaker's other EQ changed since this session recorded it.", c.notes[1])
        assertTrue("one line per filter", c.groups.all { g -> g.items.all { '\n' !in it } })
    }

    @Test fun chainQuestionSaysWhatTheButtonDoesAndNeverThatNothingWasWritten() {
        val changed = OtherEqText.chainConfirm(plan(off = listOf("peq")), "Den")
        assertEquals("Switch off and measure writes this to Den's DSP, then plays test sounds. \"Undo this app's last change\" puts the chain back as it was.", changed.closing)
        val same = OtherEqText.chainConfirm(SetupPlan(false, false, listOf("a (this app)"), emptyList(), notes = listOf("n")), "Den")
        assertEquals("Measure plays test sounds with this chain. Nothing in Den's DSP is changed.", same.closing)
        assertEquals(listOf("Will run"), same.groups.map { it.title })   // empty groups are left out
        assertFalse(OtherEqText.chainBody(plan(off = listOf("peq")), "Den").contains("Nothing has been written"))
        assertEquals(listOf("Nothing: DSP stays off"), OtherEqText.chainConfirm(SetupPlan(true, true, emptyList(), listOf("x")), "Den").groups[0].items)
    }

    @Test fun chainBodyIsTheSameQuestionAsText() {
        val b = OtherEqText.chainBody(plan(off = listOf("peq"), dspWasOff = true, others = listOf("peq"), kept = listOf("tone")), "Den")
        assertTrue(b.startsWith("Confirming turns DSP on"))
        assertTrue(b.contains("Will run:\n1. a (this app)\n2. b\n"))
        assertTrue(b.contains("Switched off (Stay in the DSP list, not deleted. Undo switches them back on.):\n- peq\n"))
        assertTrue(b.contains("Unchanged:\n- tone (other EQ, kept)\n"))
        assertEquals(1, Regex("Will run").findAll(b).count())
    }

    @Test fun recordedRowsForNewAndOldSessions() {
        val st = OtherEqState(OtherEqMode.OFF, switchedOff = listOf(SwitchedOffFilter(2, "parametric_eq", "h", "peq")), gains = listOf("input gain +3 dB"))
        val rows = OtherEqText.recordedRows(st, OtherEqMode.OFF)
        assertEquals("Other EQ" to "Switch off: 1 switched off", rows[0]); assertEquals("Switched off" to "peq", rows[1]); assertEquals("DSP gains", rows[2].first)
        assertEquals("Switch off: none on the speaker", OtherEqText.recordedLine(OtherEqState(OtherEqMode.OFF), OtherEqMode.OFF))
        assertEquals("Keep: 1 left running", OtherEqText.recordedLine(OtherEqState(OtherEqMode.KEEP, kept = listOf(SwitchedOffFilter(1, "t", "h", "x"))), OtherEqMode.KEEP))
        assertEquals(listOf("Other EQ" to "Keep (not recorded)"), OtherEqText.recordedRows(null, OtherEqMode.KEEP, recorded = false))
        assertEquals(OtherEqRules.OLD_FILE_NOTE, OtherEqText.oldFileNote(false)); assertNull(OtherEqText.oldFileNote(true))
    }

    @Test fun reenableIsOfferedOnlyWithSwitchedOffFilters() {
        assertFalse(OtherEqText.reenableOffered(null))
        assertFalse(OtherEqText.reenableOffered(OtherEqState(OtherEqMode.KEEP)))
        assertTrue(OtherEqText.reenableOffered(OtherEqState(OtherEqMode.OFF, switchedOff = listOf(SwitchedOffFilter(1, "t", "h", "x")))))
        assertTrue(OtherEqText.reenableIntro("Den").contains("high-pass and fit stay"))
    }
}
