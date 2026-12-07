package app.roomeq.android.core.loudness

import java.io.Serializable
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.security.SecureRandom
import java.util.Locale
import java.util.Random

/**
 * Blind ABX test plan: for each trial the hidden X is A or B with probability 1/2, drawn independently (no balancing, no
 * alternation, so a listener cannot infer X from earlier trials). [random] is injectable for tests; the default is [SecureRandom].
 */
class AbxPlan(val trials: Int = DEFAULT_TRIALS, random: Random = SecureRandom()) {
    init { require(trials in MIN_TRIALS..MAX_TRIALS) { "trials must be $MIN_TRIALS..$MAX_TRIALS, got $trials" } }

    /** True where X is A. Internal: the UI never reads it; [AbxSession] hands X out only through [AbxSession.reveal]. */
    internal val xIsA: BooleanArray = BooleanArray(trials) { random.nextBoolean() }

    companion object { const val MIN_TRIALS = 8; const val MAX_TRIALS = 32; const val DEFAULT_TRIALS = 16 }
}

/** One finished trial. [trial] counts from 1. */
data class AbxTrialRecord(
    val trial: Int,
    val xWasA: Boolean,
    val answeredXIsA: Boolean,
    val correct: Boolean,
    val switchCount: Int,
    val secondsTaken: Double,
) : Serializable {
    fun toJson(): String = "{\"trial\":$trial,\"xWasA\":$xWasA,\"answeredXIsA\":$answeredXIsA,\"correct\":$correct," +
        "\"switchCount\":$switchCount,\"secondsTaken\":${String.format(Locale.ROOT, "%.2f", secondsTaken)}}"
}

/**
 * State machine of one ABX run. Per trial: [recordSwitch] as the listener flips between A, B and X, then [answer] once;
 * the answer's record (with X) is available from then on ([reveal], [log]); [nextTrial] starts the following trial. X of the
 * current, unanswered trial is private.
 */
class AbxSession(plan: AbxPlan, private val nanoClock: () -> Long = System::nanoTime) {
    private val x: BooleanArray = plan.xIsA.copyOf()
    val trials: Int = plan.trials
    private val records = ArrayList<AbxTrialRecord>()
    private var index = 0
    private var answered = false
    private var switches = 0
    private var startedAt = nanoClock()

    /** The trial in progress (or just answered), counted from 1. */
    val currentTrial: Int get() = index + 1
    val finished: Boolean get() = answered && index == trials - 1
    val awaitingNext: Boolean get() = answered && !finished
    val answeredCount: Int get() = records.size
    val correctCount: Int get() = records.count { it.correct }
    /** "correct of answered", e.g. "3 of 5". */
    val scoreText: String get() = "$correctCount of $answeredCount"
    val log: List<AbxTrialRecord> get() = records.toList()

    fun recordSwitch() { check(!answered) { "trial already answered" }; switches++ }

    /** Answers the current trial: [xIsA] true means "X is the same as A". Returns whether it was right. */
    fun answer(xIsA: Boolean): Boolean {
        check(!answered) { if (finished) "the test is finished" else "trial already answered; call nextTrial()" }
        val secs = (nanoClock() - startedAt) / 1e9
        val rec = AbxTrialRecord(index + 1, x[index], xIsA, x[index] == xIsA, switches, secs)
        records.add(rec)
        answered = true
        return rec.correct
    }

    /** True if X of the trial just answered was A. Allowed only after an answer. */
    fun reveal(): Boolean { check(answered) { "answer the trial first" }; return x[index] }

    fun nextTrial() {
        check(awaitingNext) { if (finished) "the test is finished" else "answer the trial first" }
        index++; answered = false; switches = 0; startedAt = nanoClock()
    }

    fun pValue(): Double = if (answeredCount == 0) 1.0 else Abx.binomialPOneSided(correctCount, answeredCount)
    fun verdict(): String = Abx.verdictText(correctCount, answeredCount)
    fun logJson(): String = records.joinToString(",", "[", "]") { it.toJson() }
}

object Abx {
    /** Exact P(X >= [correct]) for X ~ Binomial([n], 1/2): the chance of scoring at least this well by guessing. One-sided. */
    fun binomialPOneSided(correct: Int, n: Int): Double {
        require(n >= 1 && correct in 0..n) { "need 0 <= correct <= n, n >= 1" }
        var c = BigInteger.ONE   // C(n, 0)
        var sum = BigInteger.ZERO
        for (k in 0..n) {
            if (k >= correct) sum = sum.add(c)
            c = c.multiply(BigInteger.valueOf((n - k).toLong())).divide(BigInteger.valueOf((k + 1).toLong()))
        }
        return BigDecimal(sum).divide(BigDecimal(BigInteger.ONE.shiftLeft(n)), MathContext.DECIMAL64).toDouble()
    }

    const val SIGNIFICANT_P = 0.05
    const val SUGGESTIVE_P = 0.10

    /** Plain-words verdict: p < 0.05 probably audible; 0.05..0.10 not quite convincing; otherwise no better than guessing. */
    fun verdictText(correct: Int, n: Int): String {
        val p = binomialPOneSided(correct, n)
        val head = "$correct of $n: "
        return when {
            p < SIGNIFICANT_P -> head + chance(p) + " by luck, so the difference is probably audible"
            p < SUGGESTIVE_P -> head + chance(p) + " by luck, not quite convincing"
            else -> head + "no better than guessing"
        }
    }

    private fun chance(p: Double): String {
        val pct = Math.round(p * 100.0).toInt()
        return if (pct < 1) "less than a 1% chance" else (if (pct == 8 || pct == 11 || pct == 18) "about an " else "about a ") + "$pct% chance"
    }
}
