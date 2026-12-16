package app.roomeq.android.ui

import app.roomeq.android.ComparisonRunner
import app.roomeq.android.core.loudness.Abx
import app.roomeq.android.core.loudness.AbxTrialRecord
import app.roomeq.android.engine.ComparisonMode
import app.roomeq.android.engine.ComparisonOutcome
import app.roomeq.android.engine.ComparisonRunRecord
import app.roomeq.android.engine.ComparisonView
import app.roomeq.android.engine.InMemoryKeyValue
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.LevelMatchOutcome
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.engine.MatchStatus
import app.roomeq.android.engine.MusicState
import app.roomeq.android.engine.PresetSetWatcher
import app.roomeq.android.ma.MaDspPreset
import app.roomeq.android.ma.PresetSetEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.Calendar
import java.util.TimeZone

/** Example data of the Compare screens (example names only). */
internal object CompareFixtures {
    val tz: TimeZone = TimeZone.getTimeZone("America/New_York")
    val watcher = PresetSetWatcher(InMemoryKeyValue(), tz)
    const val SPEAKER = "Speaker A"

    /** A preset config with one parametric EQ of [bands] bands (the filter count the pickers show); Uncorrected has none. */
    fun config(bands: Int): JsonObject {
        val b = (1..bands).joinToString(",") { "{\"frequency\":${100 * it},\"gain\":-1.0,\"q\":2.0}" }
        return Json.parseToJsonElement("{\"filters\":[{\"type\":\"parametric_eq\",\"enabled\":true,\"preamp\":0.0,\"bands\":[$b]}]}") as JsonObject
    }

    fun entry(curve: String, gain: Double, bands: Int = 0) = PresetSetEntry("$SPEAKER - req - $curve", "id-$curve", gain, curve, MaDspPreset("$SPEAKER - req - $curve", "id-$curve", config(bands)))

    val entries = listOf(entry("Uncorrected", -3.1), entry("Curve 1", -1.8, 8), entry("Curve 2", 0.0, 15))
    val fullNames = entries.map { it.name }
    val curves = entries.map { it.curve }

    /**
     * The saved record of the match [matched] shows as made at 3:41 PM, as it waits on the phone for [playerId]: matched, recorded with the
     * UMM-6, at volume 90. The hub builds its result line from it.
     */
    fun savedMatch(playerId: String): LevelMatchRecord = LevelMatchRecord.stopped(playerId, SPEAKER, at341pm() - 180_000, at341pm() - 5_000, LevelMatchOutcome.SAVED, "", 90.0,
        inputDevice = InputDeviceId(12, "UMM-6", "USB_DEVICE", true).text).copy(matched = true, saved = true, savedAtMs = at341pm())

    fun at341pm(): Long = Calendar.getInstance(tz).apply { clear(); set(2026, Calendar.DECEMBER, 7, 15, 41) }.timeInMillis

    fun matched() = CompareText.hub(SPEAKER, entries, MatchStatus.Matched(at341pm()), watcher)
    fun needsRematch() = CompareText.hub(SPEAKER, entries, MatchStatus.NeedsRematch("a preset was added to the set (Curve 2)"), watcher)
    fun tooSmall() = CompareText.hub(SPEAKER, listOf(entries[0]), MatchStatus.NotNeeded, watcher)
    /** One applied curve, no Uncorrected saved yet: the hub lists Uncorrected first (pending) and the set is two. */
    val oneCurve = listOf(entry("Curve 2", 0.0, 15))
    fun oneCurveHub() = CompareText.hub(SPEAKER, oneCurve, MatchStatus.NotNeeded, watcher)
    /** The same with Uncorrected saved and the levels matched. */
    val oneCurveSaved = listOf(entry("Uncorrected", -2.5), entry("Curve 2", 0.0, 15))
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

    /**
     * A runner that only records what the screen asked of it. [bFails] makes the switch to B throw; with [bEnds] that switch has also ended the
     * run (as a failed step does: the controller puts the speaker back, or fails to, and stops).
     */
    class FakeRunner(var v: ComparisonView, var out: ComparisonOutcome? = null, var startFails: Throwable? = null, var bFails: Throwable? = null, var bEnds: Boolean = false) : ComparisonRunner {
        val calls = ArrayList<String>()
        override fun start(playerId: String, presetA: PresetSetEntry, presetB: PresetSetEntry, mode: ComparisonMode, trials: Int) { calls += "start"; startFails?.let { throw it } }
        override fun playMusic() { calls += "play" }
        override fun pressA() { calls += "A" }
        override fun pressB() { calls += "B"; bFails?.let { if (bEnds) v = view(v.mode, running = false, finished = true); throw it } }
        override fun pressX() { calls += "X" }
        override fun answer(xIsA: Boolean) { calls += "answer:$xIsA" }
        override fun stop(): ComparisonOutcome? { calls += "stop"; v = view(v.mode, running = false, finished = true); return out }
        override fun view() = v
        override fun outcome() = out
        override fun close() { calls += "close"; v = view(v.mode, running = false, finished = true) }
    }
}
