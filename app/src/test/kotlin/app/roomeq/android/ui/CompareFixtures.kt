package app.roomeq.android.ui

import app.roomeq.android.ComparisonRunner
import app.roomeq.android.core.loudness.Abx
import app.roomeq.android.core.loudness.AbxTrialRecord
import app.roomeq.android.engine.ComparisonMode
import app.roomeq.android.engine.ComparisonOutcome
import app.roomeq.android.engine.ComparisonRunRecord
import app.roomeq.android.engine.ComparisonView
import app.roomeq.android.engine.InMemoryKeyValue
import app.roomeq.android.engine.MatchStatus
import app.roomeq.android.engine.MusicState
import app.roomeq.android.engine.PresetSetWatcher
import app.roomeq.android.ma.MaDspPreset
import app.roomeq.android.ma.PresetSetEntry
import kotlinx.serialization.json.JsonObject
import java.util.Calendar
import java.util.TimeZone

/** Example data of the v0.4 Compare screens (example names only). */
internal object CompareFixtures {
    val tz: TimeZone = TimeZone.getTimeZone("America/New_York")
    val watcher = PresetSetWatcher(InMemoryKeyValue(), tz)
    const val SPEAKER = "Living Room"

    fun entry(curve: String, gain: Double) = PresetSetEntry("$SPEAKER - req - $curve", "id-$curve", gain, curve, MaDspPreset("$SPEAKER - req - $curve", "id-$curve", JsonObject(emptyMap())))

    val entries = listOf(entry("Uncorrected", -3.1), entry("B&K", -1.8), entry("Harman", 0.0))
    val fullNames = entries.map { it.name }
    val curves = entries.map { it.curve }

    fun at341pm(): Long = Calendar.getInstance(tz).apply { clear(); set(2026, Calendar.DECEMBER, 7, 15, 41) }.timeInMillis

    fun matched() = CompareText.hub(SPEAKER, entries, MatchStatus.Matched(at341pm()), watcher)
    fun needsRematch() = CompareText.hub(SPEAKER, entries, MatchStatus.NeedsRematch("a preset was added to the set (Harman)"), watcher)
    fun tooSmall() = CompareText.hub(SPEAKER, listOf(entries[0]), MatchStatus.NotNeeded, watcher)
    /** One applied curve, no Uncorrected saved yet: the hub lists Uncorrected first (pending) and the set is two. */
    val oneCurve = listOf(entry("Harman", 0.0))
    fun oneCurveHub() = CompareText.hub(SPEAKER, oneCurve, MatchStatus.NotNeeded, watcher)
    /** The same with Uncorrected saved and the levels matched. */
    val oneCurveSaved = listOf(entry("Uncorrected", -2.5), entry("Harman", 0.0))
    fun oneCurveMatchedHub() = CompareText.hub(SPEAKER, oneCurveSaved, MatchStatus.Matched(at341pm()), watcher)

    fun view(mode: ComparisonMode, running: Boolean = true, finished: Boolean = false, trial: Int? = null, trials: Int? = null, answered: Int? = null,
             a: Boolean = true, b: Boolean = true, x: Boolean = true, ans: Boolean = false, live: String? = null, text: String = "",
             music: MusicState? = null, canPlay: Boolean = false) =
        ComparisonView(mode, running, finished, trial, trials, answered, a, b, x, ans, live, text, music, canPlay)

    /** [correct] of [n] trials right, the wrong ones spread over the run (7 and 16 share no factor, so exactly n - correct fall below the cut). */
    fun trialLog(n: Int, correct: Int): List<AbxTrialRecord> = (1..n).map { t ->
        val xWasA = t % 3 != 0
        val right = (t * 7) % n >= n - correct
        AbxTrialRecord(t, xWasA, if (right) xWasA else !xWasA, right, 3, 12.5)
    }

    fun outcome(correct: Int, n: Int): ComparisonOutcome {
        val log = trialLog(n, correct)
        val rec = ComparisonRunRecord(ComparisonRunRecord.KIND_ABX, 1_800_000_000_000L, 1_800_000_300_000L, "player-1", SPEAKER, entries[0].presetId, entries[0].name,
            entries[2].presetId, entries[2].name, true, n, n, correct, Abx.binomialPOneSided(correct, n), Abx.verdictText(correct, n), 3 * n, "[]")
        return ComparisonOutcome(rec, "$correct of $n", rec.pValue, rec.verdict, log)
    }

    /** A runner that only records what the screen asked of it. */
    class FakeRunner(var v: ComparisonView, var out: ComparisonOutcome? = null, var startFails: Throwable? = null) : ComparisonRunner {
        val calls = ArrayList<String>()
        override fun start(playerId: String, presetA: PresetSetEntry, presetB: PresetSetEntry, mode: ComparisonMode, trials: Int) { calls += "start"; startFails?.let { throw it } }
        override fun playMusic() { calls += "play" }
        override fun pressA() { calls += "A" }
        override fun pressB() { calls += "B" }
        override fun pressX() { calls += "X" }
        override fun answer(xIsA: Boolean) { calls += "answer:$xIsA" }
        override fun stop(): ComparisonOutcome? { calls += "stop"; v = view(v.mode, running = false, finished = true); return out }
        override fun view() = v
        override fun outcome() = out
        override fun close() { calls += "close"; v = view(v.mode, running = false, finished = true) }
    }
}
