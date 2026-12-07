package app.roomeq.android.core.loudness

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LevelMatchTest {
    private fun lv(vararg v: Pair<String, Double>) = v.map { PresetLevel(it.first, it.second) }
    private fun gainOf(g: List<PresetGain>, id: String) = g.first { it.presetId == id }.gainDb

    @Test fun quietestIsTheReferenceAndNothingIsBoosted() {
        val g = LevelMatch.gainsFor(lv("Uncorrected" to -20.0, "B&K" to -21.8, "Harman" to -23.1))
        assertEquals(3.1, -gainOf(g, "Uncorrected"), 1e-9)
        assertEquals(1.3, -gainOf(g, "B&K"), 1e-9)
        assertEquals(0.0, gainOf(g, "Harman"), 0.0)
        assertTrue(g.all { it.gainDb <= 0.0 })
    }

    @Test fun roundsToTenthsAndKeepsOrder() {
        val g = LevelMatch.gainsFor(lv("A" to -10.04, "B" to -12.0, "C" to -10.06))
        assertEquals(listOf("A", "B", "C"), g.map { it.presetId })
        assertEquals(listOf(-2.0, 0.0, -1.9), g.map { it.gainDb })   // 1.96 -> 2.0, 1.94 -> 1.9
    }

    @Test fun singleAndEqualAndNegativeZero() {
        assertEquals(listOf(0.0), LevelMatch.gainsFor(lv("Speaker 1" to -30.0)).map { it.gainDb })
        val eq = LevelMatch.gainsFor(lv("A" to -30.0, "B" to -30.0, "C" to -30.0))
        assertTrue(eq.all { it.gainDb == 0.0 && 1.0 / it.gainDb > 0 })   // +0.0, not -0.0
    }

    @Test fun clampsAtMinus60AndRejectsBadInput() {
        assertEquals(-60.0, gainOf(LevelMatch.gainsFor(lv("A" to 0.0, "B" to -90.0)), "A"), 0.0)
        assertThrows(IllegalArgumentException::class.java) { LevelMatch.gainsFor(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { LevelMatch.gainsFor(lv("A" to 1.0, "A" to 2.0)) }
        assertThrows(IllegalArgumentException::class.java) { LevelMatch.gainsFor(lv("A" to Double.NaN)) }
    }

    @Test fun verificationPassesWithinTolerance() {
        val v = LevelMatch.verify(listOf(PresetLevelWithGain("A", -1.0, -25.0), PresetLevelWithGain("B", 0.0, -25.15)))
        assertTrue(v.withinTolerance); assertEquals(0.15, v.spreadDb, 1e-9)
        assertTrue(LevelMatch.verify(listOf(PresetLevelWithGain("A", -1.0, -25.0), PresetLevelWithGain("B", 0.0, -25.3)), 0.5).withinTolerance)
    }

    @Test fun verificationAdjustsResiduals() {
        // B came out 0.6 dB too loud; A is the quietest
        val v = LevelMatch.verify(listOf(PresetLevelWithGain("A", 0.0, -25.0), PresetLevelWithGain("B", -2.0, -24.4)))
        assertFalse(v.withinTolerance)
        assertEquals(0.0, gainOf(v.adjustedGains, "A"), 0.0)
        assertEquals(-2.6, gainOf(v.adjustedGains, "B"), 1e-9)
        // when the reference preset itself had gain -1 the set is renormalised up to max 0
        val w = LevelMatch.verify(listOf(PresetLevelWithGain("A", -1.0, -25.0), PresetLevelWithGain("B", -3.0, -24.0)))
        assertEquals(0.0, gainOf(w.adjustedGains, "A"), 0.0)
        assertEquals(-3.0, gainOf(w.adjustedGains, "B"), 1e-9)
        assertTrue(w.adjustedGains.all { it.gainDb <= 0.0 && it.gainDb >= -60.0 })
    }

    @Test fun planAllowsAtMostTwoAdjustments() {
        val plan = MatchPlan()
        plan.start(lv("A" to -20.0, "B" to -22.0))
        fun bad(g: List<PresetGain>) = listOf(PresetLevelWithGain("A", gainOf(g, "A"), -22.0), PresetLevelWithGain("B", gainOf(g, "B"), -21.0))
        val g0 = LevelMatch.gainsFor(lv("A" to -20.0, "B" to -22.0))
        val s1 = plan.submit(bad(g0)); assertTrue(s1 is MatchStep.Retry)
        val s2 = plan.submit(bad((s1 as MatchStep.Retry).gains)); assertTrue(s2 is MatchStep.Retry)
        val s3 = plan.submit(bad((s2 as MatchStep.Retry).gains)); assertTrue(s3 is MatchStep.GaveUp)
        assertEquals(2, plan.adjustmentPasses); assertEquals(3, plan.verificationPasses)
        assertEquals(1.0, plan.finalWorstDeviationDb, 1e-9); assertFalse(plan.matched); assertTrue(plan.finished)
        assertThrows(IllegalStateException::class.java) { plan.submit(bad(g0)) }
    }

    @Test fun planStopsWhenMatched() {
        val plan = MatchPlan()
        val s = plan.submit(listOf(PresetLevelWithGain("A", 0.0, -22.0), PresetLevelWithGain("B", -2.0, -22.1)))
        assertTrue(s is MatchStep.Matched); assertTrue(plan.matched)
        assertEquals(0, plan.adjustmentPasses); assertEquals(1, plan.verificationPasses)
    }

    @Test fun summaryText() {
        val nb = "\u00A0"
        assertEquals("Uncorrected -3.1${nb}dB, B&K -1.8${nb}dB, Harman 0.0${nb}dB (reference)",
            LevelMatch.summaryText(listOf("Uncorrected", "B&K", "Harman"), listOf(-3.1, -1.8, 0.0)))
        assertEquals("Living Room 0.0${nb}dB (reference)", LevelMatch.summaryText(listOf("Living Room"), listOf(-0.0)))
        assertEquals("A -2.0${nb}dB, B -1.0${nb}dB", LevelMatch.summaryText(listOf("A", "B"), listOf(-2.0, -1.0)))
    }
}
