package app.roomeq.android.core.loudness

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random

class AbxTest {
    @Test fun binomialKnownValues() {
        assertEquals(0.0384, Abx.binomialPOneSided(12, 16), 5e-5)
        assertEquals(0.4018, Abx.binomialPOneSided(9, 16), 5e-5)
        assertEquals(1.5259e-5, Abx.binomialPOneSided(16, 16), 1e-9)
        assertEquals(0.5982, Abx.binomialPOneSided(8, 16), 5e-5)
        assertEquals(1.0, Abx.binomialPOneSided(0, 16), 1e-12)
        assertEquals(0.5, Abx.binomialPOneSided(1, 1), 1e-12)
        assertEquals(Math.pow(2.0, -20.0), Abx.binomialPOneSided(20, 20), 1e-15)
        assertThrows(IllegalArgumentException::class.java) { Abx.binomialPOneSided(17, 16) }
    }

    @Test fun verdictWording() {
        assertEquals("12 of 16: about a 4% chance by luck, so the difference is probably audible", Abx.verdictText(12, 16))
        assertEquals("9 of 16: no better than guessing", Abx.verdictText(9, 16))
        assertEquals("16 of 16: less than a 1% chance by luck, so the difference is probably audible", Abx.verdictText(16, 16))
        assertEquals("14 of 20: about a 6% chance by luck, not quite convincing", Abx.verdictText(14, 20))
        assertEquals("11 of 16: no better than guessing", Abx.verdictText(11, 16))
        assertEquals("12 of 14: about a 1% chance by luck, so the difference is probably audible", Abx.verdictText(12, 14))
    }

    @Test fun trialCountBoundsAreEnforced() {
        assertEquals(16, AbxPlan().trials)
        assertEquals(8, AbxPlan(8).trials); assertEquals(32, AbxPlan(32).trials)
        assertThrows(IllegalArgumentException::class.java) { AbxPlan(7) }
        assertThrows(IllegalArgumentException::class.java) { AbxPlan(33) }
    }

    @Test fun randomisationIsBalancedAndNotPredictable() {
        val rnd = Random(20260101L)
        var a = 0; var total = 0
        val pair = Array(2) { IntArray(2) }
        repeat(312) {
            val x = AbxPlan(32, rnd).xIsA
            for (i in x.indices) { if (x[i]) a++; total++; if (i > 0) pair[if (x[i - 1]) 1 else 0][if (x[i]) 1 else 0]++ }
        }
        assertTrue(total >= 9_984)
        val e = total / 2.0
        val chi1 = (a - e) * (a - e) / e + ((total - a) - e) * ((total - a) - e) / e
        assertTrue(chi1 < 10.83, "balance chi2 $chi1")                // p = 0.001, 1 df
        val n = pair.sumOf { it.sum() }.toDouble()
        var chi3 = 0.0
        for (r in 0..1) for (c in 0..1) { val ex = n / 4; chi3 += (pair[r][c] - ex) * (pair[r][c] - ex) / ex }
        assertTrue(chi3 < 16.27, "pair chi2 $chi3")                   // independence of consecutive trials, 3 df
    }

    @Test fun defaultRandomWorks() {
        val s = AbxSession(AbxPlan())
        assertEquals(16, s.trials)
    }

    private fun run(seed: Long, answerer: (Boolean?) -> Boolean): AbxSession {
        val s = AbxSession(AbxPlan(8, Random(seed)))
        while (true) {
            s.recordSwitch()
            s.answer(answerer(null))
            if (s.finished) break
            s.nextTrial()
        }
        return s
    }

    @Test fun sessionFlowScoreAndLog() {
        var t = 0L
        val s = AbxSession(AbxPlan(8, Random(3)), nanoClock = { t += 2_000_000_000L; t })
        var correct = 0
        for (i in 1..8) {
            assertEquals(i, s.currentTrial); assertFalse(s.finished)
            s.recordSwitch(); s.recordSwitch()
            val ok = s.answer(true)           // always "X is A"
            if (ok) correct++
            assertEquals(ok, s.reveal())      // X was A exactly when "A" was right
            assertEquals(correct, s.correctCount); assertEquals(i, s.answeredCount)
            if (i < 8) { assertTrue(s.awaitingNext); s.nextTrial() }
        }
        assertTrue(s.finished)
        assertEquals(8, s.log.size)
        assertEquals(2, s.log[0].switchCount); assertEquals(2.0, s.log[0].secondsTaken, 1e-9)
        assertTrue(s.log.all { it.answeredXIsA && it.correct == it.xWasA })
        assertTrue(s.logJson().startsWith("[{\"trial\":1,\"xWasA\":"))
        assertEquals("$correct of 8", s.scoreText)
        assertEquals(Abx.verdictText(correct, 8), s.verdict())
        assertEquals(Abx.binomialPOneSided(correct, 8), s.pValue(), 0.0)
    }

    @Test fun cannotAnswerTwiceOrAfterTheEnd() {
        val s = AbxSession(AbxPlan(8, Random(1)))
        s.answer(true)
        assertThrows(IllegalStateException::class.java) { s.answer(false) }
        assertThrows(IllegalStateException::class.java) { s.recordSwitch() }
        val f = run(2) { true }
        assertThrows(IllegalStateException::class.java) { f.answer(true) }
        assertThrows(IllegalStateException::class.java) { f.nextTrial() }
        assertEquals(8, f.log.size)
    }

    @Test fun cannotAdvanceOrRevealBeforeAnswering() {
        val s = AbxSession(AbxPlan(8, Random(1)))
        assertThrows(IllegalStateException::class.java) { s.reveal() }
        assertThrows(IllegalStateException::class.java) { s.nextTrial() }
    }

    @Test fun xIsNotInThePublicApi() {
        for (c in listOf(AbxPlan::class.java, AbxSession::class.java)) {
            for (m in c.methods) {
                if (m.name.contains('$')) continue   // internal members: mangled, invisible to Kotlin callers
                assertTrue(m.returnType != BooleanArray::class.java, "${c.simpleName}.${m.name}")
                assertFalse(m.name.contains("xIs", ignoreCase = true) || m.name.contains("hidden", ignoreCase = true), m.name)
            }
        }
    }
}
