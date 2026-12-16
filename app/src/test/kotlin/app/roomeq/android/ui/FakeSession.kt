package app.roomeq.android.ui

import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.AppliedState
import app.roomeq.android.engine.ApplyChange
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedCal
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.addCurve
import app.roomeq.android.engine.addFit
import app.roomeq.android.ma.HighPass
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.pow

/** Fixtures: a stereo (Individual) session of a neutral "Living Room" speaker, the main screen's sessions, Applied states. */
internal object FakeSession {
    private val zone = TimeZone.getTimeZone("America/New_York")
    fun at(h: Int, m: Int, day: Int = 5): Long = Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m, 0) }.timeInMillis
    val NOW = at(9, 41)

    /** The right side: 1.8 dB quieter, with its own bass mode near 80 Hz. */
    private fun right(p: PositionResult): PositionResult {
        val f = p.response.freqHz
        val lv = DoubleArray(f.size) { i -> p.response.levelDb[i] - 1.8 + 6.0 * exp(-(log2(f[i] / 80.0)).pow(2) / 0.03) }
        return p.copy(response = FrequencyResponse(f, lv, p.response.snrDb), side = Side.R)
    }

    /** Spots 1-3, each its left block then its right block (as SessionRecorder.addSidePair stores them). */
    val stereoPositions: List<PositionResult> by lazy { Fake.positions.flatMap { p -> listOf(p.copy(side = Side.L), right(p)) } }

    fun stereoSession(withFit: Boolean = true): Pair<SavedSession, Map<String, FitOutcome>> {
        val s = SavedSession("st1", at(9, 4), at(9, 30), "v0.3.1", 22, "up_living", "Living Room", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS,
            Fake.settings.copy(highPass = HighPass(24, 30.0)), cal = SavedCal.of(Fake.cal, "calibration.txt"), levelCheck = Fake.level)
        s.channelMode = ChannelMode.INDIVIDUAL; s.outputChannels = "stereo"; s.speakerLayout = SpeakerLayout.TWO_SIDES
        s.positions += stereoPositions
        for (sd in Side.entries) s.positionsOf(sd).firstNotNullOfOrNull { p -> p.compression?.let { CompressionCheck(it, p.quietSweep, p.repeatSweep) } }?.let { s.compressionBySide[sd] = it }
        val out = HashMap<String, FitOutcome>()
        if (withFit) {
            val st = s.settings.copy(target = BuiltInTargets.harman2013(48_000.0))
            val c = s.addCurve(st, at(9, 10))
            val so = Retune.fitSides(s, FitParams(st, s.positions.indices.toList()))
            val f = Retune.toStoredStereo("fit-1", at(9, 12), so)
            s.addFit(f, c.id)
            out["fit-1"] = so.left; out["fit-1:R"] = so.right
            s.addCurve(s.settings.copy(target = BuiltInTargets.FLAT), at(9, 20))
        }
        return s to out
    }

    /** Music Assistant's speakers with neutral names: the shared fixture's first and third speaker renamed. */
    fun players() = Fake.players().let { l -> listOf(l[1], l[0].copy(playerId = "up_speaker2", name = "Speaker 2"), l[2].copy(playerId = "up_speaker3", name = "Speaker 3")) }

    /** A neutral speaker for the speaker page's tests and screenshots. */
    const val NEUTRAL_ID = "up_speaker_a"
    const val NEUTRAL_NAME = "Speaker A"

    /** [summaries] of the first speaker as sessions of [playerId] ([name]): the speaker page lists only its own speaker's sessions. */
    fun summariesOf(playerId: String = NEUTRAL_ID, name: String = NEUTRAL_NAME): List<SessionSummary> = summaries().filter { it.playerId == summaries()[0].playerId }.map { s ->
        SessionSummary(s.id, s.createdAtMs, s.updatedAtMs, name, playerId, s.kind, s.status, s.positions, s.targetName, s.applied, s.fits, s.appVersion, s.appliedOption, s.appliedLabel, s.curves, s.appliedAtMs)
    }

    /** The main screen's recent sessions: the newest one is on the speaker. */
    fun summaries(): List<SessionSummary> = listOf(
        SessionSummary("a", at(9, 4), at(9, 30), "Living Room", "up_living", MeasureKind.RAW, SessionStatus.ENDED, 3, "Harman", true, 2, "v0.3.1", curves = 2, appliedAtMs = at(9, 14)),
        SessionSummary("b", at(19, 40, 4), at(19, 55, 4), "Living Room", "up_living", MeasureKind.RAW, SessionStatus.ENDED, 3, "Flat", true, 1, "v0.3.1", curves = 1, appliedAtMs = at(19, 50, 4)),
        SessionSummary("c", at(16, 15, 1), at(16, 40, 1), "Speaker 2", "up_speaker2", MeasureKind.RAW, SessionStatus.ENDED, 3, "Harman", false, 3, "v0.3.1", curves = 3),
        SessionSummary("d", at(18, 2, 1), at(18, 10, 1), "Speaker 3", "up_speaker3", MeasureKind.RAW, SessionStatus.IN_PROGRESS, 2, "Flat", false, 0, "v0.3.0"),
    )

    /** The Applied state "on the speaker since 9:14 AM". */
    fun applied(want: AppEq, atMs: Long = at(9, 14)) = AppliedView(AppliedState(true, atMs, emptyList()), want, want, NOW)

    /** Not applied: the speaker has [have]; the change list says what differs per side (as AppliedState.compare words it). */
    fun notApplied(have: AppEq, want: AppEq, extra: List<ApplyChange> = emptyList()): AppliedView {
        val ch = ArrayList<ApplyChange>()
        fun count(n: Int) = "$n ${if (n == 1) "filter" else "filters"}"
        for (sd in (if (want.stereo) Side.entries else listOf<Side?>(null))) {
            val h = if (sd == null) have.bands else have.side(sd); val w = if (sd == null) want.bands else want.side(sd)
            val same = sameCount(h, w)
            if (same == h.size && same == w.size) continue
            ch += ApplyChange(ApplyChange.Kind.BANDS, sd, "${sd?.word ?: "Filters"}: ${count(h.size)} \u2192 ${count(w.size)} (${w.size - same} new or changed, ${h.size - same} removed, $same the same).")
        }
        return AppliedView(AppliedState(false, null, ch + extra), have, want, NOW)
    }

    /** How many of [want] are on [have] unchanged (same type, frequency within 1 %, gain and Q within 0.05), each matched once. */
    private fun sameCount(have: List<Band>, want: List<Band>): Int {
        fun equal(a: Band, b: Band) = a.type == b.type && kotlin.math.abs(a.frequency - b.frequency) <= 0.01 * b.frequency && kotlin.math.abs(a.gain - b.gain) < 0.05 && kotlin.math.abs(a.q - b.q) < 0.05
        val used = HashSet<Int>()
        return want.count { w -> have.indices.firstOrNull { it !in used && equal(have[it], w) }?.also { used += it } != null }
    }

    /** [bands] with one filter dropped and one gain changed (an older choice of the same curve). */
    fun older(bands: List<Band>): List<Band> = bands.sortedBy { it.frequency }.let { b -> b.dropLast(1).mapIndexed { i, x -> if (i == 1) x.copy(gain = x.gain + 1.2) else x } }
}
