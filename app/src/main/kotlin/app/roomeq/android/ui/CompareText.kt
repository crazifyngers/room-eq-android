package app.roomeq.android.ui

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.loudness.LevelMatch
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.ui.Fmt.NB
import app.roomeq.android.core.loudness.AbxTrialRecord
import app.roomeq.android.engine.ComparisonOutcome
import app.roomeq.android.engine.LevelMatchResult
import app.roomeq.android.engine.MatchStatus
import app.roomeq.android.engine.PresetSetWatcher
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.PresetSetEntry
import app.roomeq.android.ma.SetProblem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** One preset of the set as the Compare hub lists it; [filters] is the number of filters it holds (null when the preset is not saved yet or not readable). */
class HubPreset(val curve: String, val gainText: String, val filters: Int? = null)

/** Where the level match of the set stands. */
enum class HubStatus { MATCHED, NEEDS_REMATCH, TOO_SMALL }

/** What the Compare hub shows. */
class HubState(
    val speaker: String,
    val presets: List<HubPreset>,
    val status: HubStatus,
    /** "Matched at 3:41 PM" / "Needs re-match" / "Apply a curve first to compare it with Uncorrected." (from [PresetSetWatcher.statusText]). */
    val statusText: String,
    /** Why a re-match is due (plain words), or null. */
    val reason: String? = null,
    /** "Match levels" may be pressed (the set has two presets, or gets two by creating Uncorrected). */
    val canMatch: Boolean = true,
    /** The set has no Uncorrected preset: the level match creates it first. */
    val willCreateUncorrected: Boolean = false,
    /** The saved Uncorrected holds a curve's correction (plain words why): the level match saves it again first. */
    val repairsUncorrected: String? = null,
    /** Two curves hold the same filters (plain words): the level match refuses until that is fixed. */
    val setProblem: String? = null,
    /** When the stored match was made, "3:41 PM" (null when the set is not matched). */
    val matchedAtText: String? = null,
    /** The same moment in ms (the saved level-match record of that match has it as its savedAtMs); null when the set is not matched. */
    val matchedAtMs: Long? = null,
) {
    /** Two different presets exist to compare. */
    val canCompare: Boolean get() = presets.size >= 2
}

/** What the speaker's own queue is doing, for the A/B and blind screens (never says which preset plays). */
class MusicPanel(val kind: app.roomeq.android.engine.MusicKind, val speaker: String, val nowText: String?) {
    /** Play button shown: the queue is paused (or idle) with items. */
    val canPlay: Boolean get() = kind == app.roomeq.android.engine.MusicKind.QUEUED
}

/** The A/B screen's state. */
class AbState(
    val speaker: String,
    val presetA: String,
    val presetB: String,
    /** "A" or "B": the preset that plays now; null before the first switch has finished. */
    val live: String?,
    val busy: Boolean,
    val music: MusicPanel? = null,
) {
    val liveName: String? get() = when (live) { "A" -> presetA; "B" -> presetB; else -> null }
}

/** The blind screen's state: nothing that tells which preset is live (see [app.roomeq.android.engine.ComparisonView]). */
class BlindState(
    val trial: Int,
    val trials: Int,
    val answered: Int,
    val canPressA: Boolean,
    val canPressB: Boolean,
    val canPressX: Boolean,
    val canAnswer: Boolean,
    val switching: Boolean,
    val music: MusicPanel? = null,
    /** What the user last chose to listen to in this trial: 0 = A, 1 = X, 2 = B, -1 = nothing yet. Never says which preset X is. */
    val heard: Int = -1,
)

/** The end of a blind run. */
class BlindResultState(
    val presetA: String,
    val presetB: String,
    val answered: Int,
    val planned: Int,
    val correct: Int,
    val scoreText: String?,
    val verdict: String?,
    val rows: List<List<String>>,
    /** The one-sided p-value in words ("0.038"), or null when no trial was answered. */
    val pValueText: String? = null,
) {
    val stoppedEarly: Boolean get() = answered < planned
}

/** What the hub knows about the stored level match, from its saved record (null parts are left out, never guessed). */
class MatchNote(val within: String?, val mic: String?, val volume: String?)

/** The level-match progress view: the latest finished measurement. */
class MatchProgressState(
    val speaker: String,
    val presetCount: Int,
    val volumeText: String,
    val rows: List<List<String>>,
    val elapsedSeconds: Int,
    val lastLine: String?,
    /** How many presets have at least one finished measurement (the progress bar's steps). */
    val measured: Int = 0,
)

/** What the start dialog says. */
class MatchStartInfo(
    val speaker: String,
    val presetCount: Int,
    val volumeText: String,
    val createsUncorrected: Boolean,
    /** A curve was added to the set or a preset deleted: the re-match is offered, not silent. */
    val auto: Boolean = false,
    val reason: String? = null,
    /** The saved Uncorrected holds a curve's correction: it is saved again first (why, plain words). */
    val repairsUncorrected: String? = null,
)

/** One row of the result dialog's table. */
class MatchResultRow(val curve: String, val levelText: String, val gainText: String, val checkText: String)

/** What the finished level match shows. */
class MatchResultInfo(
    val matched: Boolean,
    val summary: String,
    val details: String,
    val rows: List<MatchResultRow>,
    val flagged: Boolean,
    /** Measured against predicted level change per preset (Preset, Measured, Predicted, Level in dB SPL), for the second table. */
    val changes: List<List<String>> = emptyList(),
    /** Heading of that table, e.g. "Change against Uncorrected". */
    val changesTitle: String = "",
    /** The microphone input the levels were recorded from, e.g. "UMM-6 (USB_DEVICE, id 12)". */
    val inputText: String = "",
)

/** The "levels did not change" refusal: what the filters predict against what the microphone measured. */
class RefusalInfo(val title: String, val message: String, val rows: List<List<String>>, val rowsTitle: String)

object CompareText {
    const val RESTART_NOTE = "Each switch restarts the song for a moment; this is how Music Assistant applies a sound change."
    const val OWN_MUSIC_NOTE = "This listens to your own music: whatever is playing on the speaker in Music Assistant, or its queue when paused. No test sound is played. The level match gain is on while you compare, so A and B are equally loud."
    const val LEVEL_NOTE = "Level matching plays pink noise through each preset, measures it with the microphone and stores a gain (0 dB or lower) in the preset, so the presets sound equally loud. The quietest preset is the reference (0 dB)."
    /** Under the A and B buttons of the hub (the Music Assistant queue is what plays). */
    const val AB_NOTE = "Switches the speaker between A and B on the music in your Music Assistant queue"
    /** What a step that waits for the level match says in place of its note. */
    const val AFTER_MATCH = "After the level match"
    const val BLIND_NOTE = "Tells you whether you can hear a difference"
    /** What the CompareBridge does with a finished run or level match: it is stored on the phone under the speaker's id, and joins its next saved session. */
    const val KEPT_NOTE = "Results are kept on this phone with this speaker, and are added to its next saved session."
    /** The card that replaces [KEPT_NOTE] after a record could not be written to the phone's storage (until a later write works). */
    const val NOT_STORED_TITLE = "Not saved on the phone"
    const val SCORE_LATER = "Score at the end"
    const val SWITCH_HINT = "Switch as often as you like before answering."
    const val P_NOTE = "The p-value is the chance of scoring this well or better by guessing alone (one-sided)."
    const val SAFETY_TITLE = "Level match gain switched off"
    const val NOT_STORED_WARNING = "This record could not be written to the phone's storage. It is kept until the app closes: save a session of this speaker, or export the details, before then."

    /** The status line after "Export details": what was saved to Downloads and whether the text reached the clipboard, each said as it happened. */
    fun exportDetailsStatus(savedPath: String?, copied: Boolean, chars: Int): Pair<String, Tone> = when {
        savedPath != null && copied -> "Level match details saved to $savedPath and copied ($chars characters)." to Tone.OK
        savedPath != null -> "Level match details saved to $savedPath. They could NOT be copied (too large for the clipboard)." to Tone.WARN
        copied -> "Level match details copied ($chars characters). They could NOT be saved to Downloads." to Tone.WARN
        else -> "Level match details could NOT be saved to Downloads and could NOT be copied ($chars characters)." to Tone.ERROR
    }

    fun gain(db: Double): String = DisplayFmt.db(db)

    /** Said when the set has no applied curve: Uncorrected is the reference, not a curve, so it never counts as one. */
    const val APPLY_FIRST = "Apply a curve first to compare it with Uncorrected."
    /** The Uncorrected row of a set that has none yet (the level match creates it). */
    const val UNCORRECTED_PENDING = "not saved yet"
    /** Under "Because <curves> hold the same filters." on the hub. */
    const val SAME_FILTERS_ADVICE = "Apply the curve again or delete one of the two presets, then match levels."
    /** Under "Because the preset Uncorrected holds the correction of <curve>." on the hub. */
    const val REPAIR_NOTE = "Match levels saves Uncorrected again first, with the fit left out."

    fun hub(speaker: String, entries: List<PresetSetEntry>, status: MatchStatus, watcher: PresetSetWatcher, problem: SetProblem? = null): HubState {
        val noUncorrected = entries.none { it.isUncorrected }
        val curves = entries.count { !it.isUncorrected }
        // the set is always Uncorrected + every applied curve: Uncorrected is listed (and chosen) even before it is saved
        val members = entries.size + if (noUncorrected) 1 else 0
        val rows = (if (noUncorrected) listOf(HubPreset(DspService.UNCORRECTED, UNCORRECTED_PENDING)) else emptyList()) + entries.map { HubPreset(it.curve, gain(it.gainDb), filterCount(it.preset.config)) }
        val canMatch = members >= 2 && curves >= 1
        val repair = problem?.takeIf { it.uncorrectedHoldsCorrection }?.text
        val (kind, reason) = when {
            !canMatch -> HubStatus.TOO_SMALL to null
            problem != null -> HubStatus.NEEDS_REMATCH to problem.short
            status is MatchStatus.NotNeeded -> HubStatus.NEEDS_REMATCH to "Uncorrected is not saved yet"
            status is MatchStatus.Matched -> HubStatus.MATCHED to null
            status is MatchStatus.NeedsRematch -> HubStatus.NEEDS_REMATCH to status.reason
            else -> HubStatus.TOO_SMALL to null
        }
        val text = when {
            !canMatch -> APPLY_FIRST
            problem != null -> "Needs a level match"
            status is MatchStatus.NotNeeded -> "Needs a level match"
            status is MatchStatus.NeedsRematch -> "Needs a level match"
            else -> watcher.statusText(status)
        }
        return HubState(speaker, rows, kind, text, reason, canMatch = canMatch, willCreateUncorrected = noUncorrected,
            repairsUncorrected = repair, setProblem = problem?.takeIf { !it.uncorrectedHoldsCorrection }?.let { SAME_FILTERS_ADVICE },
            matchedAtText = if (kind == HubStatus.MATCHED && text.startsWith(MATCHED_AT)) text.removePrefix(MATCHED_AT) else null,
            matchedAtMs = if (kind == HubStatus.MATCHED) (status as? MatchStatus.Matched)?.atMs else null)
    }

    /**
     * What the hub says of the stored match: built from the saved level-match record whose save time is the match's ([HubState.matchedAtMs]),
     * among the records waiting on this phone for the speaker ([pending], oldest first). Null when the set is not matched or no such record is
     * waiting (a session has taken it): the hub then shows only the time.
     */
    fun matchNote(st: HubState, pending: List<LevelMatchRecord>): MatchNote? {
        val at = st.matchedAtMs ?: return null
        return pending.lastOrNull { it.saved && it.savedAtMs == at }?.let { note(it) }
    }

    /** The hub's result line of one saved record: "Matched within 0.2 dB", the microphone as the user knows it, the volume. */
    fun note(r: LevelMatchRecord): MatchNote = MatchNote(
        within = if (r.matched) "Matched within ${DisplayFmt.db(LevelMatch.DEFAULT_TOLERANCE_DB)}" else null,
        mic = micShort(r.inputDevice),
        volume = r.volume?.let { DisplayFmt.volume(Math.round(it).toString()) })

    /** A recorded input ("UMM-6 (USB_DEVICE, id 12)", [InputDeviceId.text]) as the user reads it ("UMM-6 (USB)"); null when none was recorded. */
    fun micShort(deviceText: String): String? {
        if (deviceText.isBlank()) return null
        val m = DEVICE_TEXT.matchEntire(deviceText.trim()) ?: return deviceText.trim()
        val (name, type, id) = m.destructured
        return InputDeviceId(id.toInt(), name, type, usb = type.startsWith("USB")).shortName
    }
    private val DEVICE_TEXT = Regex("""(.+) \(([A-Z_]+), id (\d+)\)""")

    /** The start of [PresetSetWatcher.statusText] for a matched set. */
    private const val MATCHED_AT = "Matched at "

    /** The filters a preset holds: the bands of its enabled parametric EQs. Null when the preset has no filter list to read. */
    fun filterCount(config: JsonObject): Int? {
        val list = config["filters"] as? JsonArray ?: return null
        var n = 0
        for (f in list) {
            val o = f as? JsonObject ?: continue
            if ((o["type"] as? JsonPrimitive)?.contentOrNull != "parametric_eq") continue
            if ((o["enabled"] as? JsonPrimitive)?.booleanOrNull == false) continue
            n += (o["bands"] as? JsonArray)?.size ?: 0
        }
        return n
    }

    /** "15 filters", "1 filter", "no filters"; null when the count is not known. */
    fun filtersText(n: Int?): String? = n?.let { if (it == 0) "no filters" else if (it == 1) "1${NB}filter" else "$it${NB}filters" }

    /** The value of a picker row: "Harman \u00b7 15 filters" (a preset the level match has not saved yet says so). */
    fun presetLine(p: HubPreset): String = listOfNotNull(p.curve, if (p.gainText == UNCORRECTED_PENDING) "not saved yet" else filtersText(p.filters)).joinToString(" \u00b7 ")

    /** The second line of a preset in the picker: its filters and its level match gain. */
    fun presetSub(p: HubPreset): String = listOfNotNull(filtersText(p.filters), if (p.gainText == UNCORRECTED_PENDING) "not saved yet" else "level match gain ${p.gainText}").joinToString(" \u00b7 ")

    /** The caption of an A/B tile: "Harman \u00b7 15". */
    fun tileCaption(p: HubPreset): String = if (p.filters != null && p.filters > 0) "${p.curve} \u00b7 ${p.filters}" else p.curve

    /** The one-sided p-value as the result screen names it: "0.038", "below 0.001". */
    fun pValueText(p: Double): String = if (!p.isFinite()) "-" else if (p < 0.001) "below 0.001" else String.format(java.util.Locale.US, "%.3f", p)

    /** Seconds as m:ss ("1:14"). */
    fun elapsed(seconds: Int): String = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

    /** The start text as separate short paragraphs (the level match sheet shows each as its own line). */
    fun startParagraphs(i: MatchStartInfo): List<String> = startText(i).split("\n\n").filter { it.isNotBlank() }

    /** The finished level match for its dialog: the summary line first ([LevelMatchResult.dialogText]), then the rest of that text. */
    fun result(r: LevelMatchResult): MatchResultInfo {
        val lines = r.dialogText().lines()
        val rows = r.rows.map { row ->
            MatchResultRow(row.curve, DisplayFmt.db(row.levelAt0Db), DisplayFmt.db(row.gainDb) + if (row.presetId == r.referencePresetId) " (reference)" else "",
                if (row.repeatabilityFlagged) "Repeat differed by ${DisplayFmt.db(row.repeatabilityDb)}" else "OK")
        }
        val changes = r.rows.map { row ->
            listOf(row.curve, DisplayFmt.dbSigned(row.measuredChangeDb), DisplayFmt.dbSigned(row.predictedChangeDb),
                row.splDb?.takeIf { it.isFinite() }?.let { "\u2248\u00A0${Math.round(it)}\u00A0dB\u00A0SPL" } ?: DisplayFmt.dbfs(row.signalDbfs))
        }
        return MatchResultInfo(r.matched, lines.first(), lines.drop(1).joinToString("\n"), rows, r.flagged.isNotEmpty(), changes, "Change against ${r.trustReferenceName}", r.inputShort.ifEmpty { r.inputDevice })
    }

    fun refusal(e: app.roomeq.android.engine.LevelMatchUntrustworthyException): RefusalInfo = RefusalInfo(
        app.roomeq.android.engine.LevelMatchUntrustworthyException.TITLE,
        "Levels did not change between presets, so the measurement is not trustworthy. Nothing was saved.\n\nThe filters of these presets should change the level of the test noise by the amounts in the table, but the microphone measured almost no difference. Check that the USB measurement microphone faces the speaker, that nothing else is playing, and that the speaker really plays the test noise through its sound settings. Then run the level match again.",
        e.rows.map { listOf(it.curve, DisplayFmt.dbSigned(it.predictedDb), DisplayFmt.dbSigned(it.measuredDb)) },
        "Change against ${e.referenceCurve}",
    )

    fun startText(i: MatchStartInfo): String = buildString {
        if (i.auto) append(i.reason?.let { "The set of ${i.speaker} changed (${it}), so the levels need to be matched again.\n\n" } ?: "The set of ${i.speaker} changed, so the levels need to be matched again.\n\n")
        append("This plays pink noise on ${i.speaker} ${if (i.volumeText.isBlank()) "at the speaker's current volume" else "at the current volume, ${i.volumeText}"}. It is audible, and every preset is measured with the microphone you pick here: keep the room quiet and the microphone at the main spot.")
        append("\n\nThe ${i.presetCount} presets of the set are played one after another, each more than once; this takes a few minutes.")
        if (i.createsUncorrected) append("\n\nThe set has no Uncorrected preset yet: it is created first from the speaker's current setup (this app's fit left out).")
        i.repairsUncorrected?.let { append("\n\n$it It is saved again first, with the fit left out.") }
        append("\n\nNothing is saved until you confirm the result. The speaker's setup is put back afterwards.")
    }

    /** The row of the progress table for one finished measurement line of the flow, e.g. "Level match: Harman at 0 dB (1 of 2): -23.1 dB (±0.05 dB, 12 s)". */
    fun progressRow(line: String): List<String>? {
        val m = PROGRESS.matchEntire(line.replace('\u00A0', ' ')) ?: return null
        val (curve, pass, reading) = m.destructured
        return listOf(curve, pass, reading)
    }
    private val PROGRESS = Regex("""Level match: (.+?) (at 0 dB \(\d of \d\)|with .+ on): (-?\d.*)""")

    fun blindRows(log: List<AbxTrialRecord>): List<List<String>> = log.map { t ->
        listOf(t.trial.toString(), if (t.xWasA) "A" else "B", if (t.answeredXIsA) "A" else "B", if (t.correct) "Yes" else "No")
    }

    fun blindResult(o: ComparisonOutcome, presetA: String, presetB: String): BlindResultState = BlindResultState(
        presetA, presetB, o.record.trialsAnswered, o.record.trialsPlanned, o.record.correct, o.scoreText, o.verdict?.substringAfter(": "), blindRows(o.trialLog),
        pValueText = if (o.record.trialsAnswered > 0) o.pValue?.let { pValueText(it) } else null,
    )
}
