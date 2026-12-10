package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.core.loudness.LevelPrediction
import app.roomeq.android.core.loudness.LevelMatch
import app.roomeq.android.core.loudness.LoudnessMeter
import app.roomeq.android.core.loudness.MatchPlan
import app.roomeq.android.core.loudness.MatchStep
import app.roomeq.android.core.loudness.PresetGain
import app.roomeq.android.core.loudness.PresetLevel
import app.roomeq.android.core.loudness.PresetLevelWithGain
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.MaDspPreset
import app.roomeq.android.ma.PresetSetEntry
import kotlin.math.abs

/** The volume and mute of the speaker under test, as Music Assistant reports them (null: not reported). */
class VolumeReading(val level: Double?, val muted: Boolean?)

fun interface VolumeReader {
    fun read(): VolumeReading

    companion object {
        /** The live reading from Music Assistant (one `players/get` per call). */
        fun of(conn: MaConnection, playerId: String) = VolumeReader { conn.player(playerId).let { VolumeReading(it.volumeLevel, it.volumeMuted) } }
    }
}

/** The level match ended early because the user (or a person in the room) moved the speaker's volume or muted it. Nothing was saved. */
class LevelMatchVolumeMovedException(message: String) : IllegalStateException(message)

/** The user stopped the level match. Nothing was saved and the speaker was put back. */
class LevelMatchCancelled : Exception("The level match was stopped. Nothing was saved.")

/** The presets of the set changed between the measurement and the save: the gains no longer belong to them. */
class LevelMatchStaleException(message: String) : IllegalStateException(message)

/** What one level match is asked to do. [volume] is the player volume the test sounds were confirmed at for this session (0-100). */
class LevelMatchRequest(
    val playerId: String,
    val speaker: String,
    val volume: Double,
    /** The speaker's native rate (the one the sweeps use, [StimulusSet.playRate]). */
    val rate: Int,
    /** The noise band: the speaker's high-pass or low-end roll-off up to the microphone calibration's top ([LevelNoiseSpec.usableBand]). */
    val loHz: Double = LevelNoiseSpec.DEFAULT_LOW_HZ,
    val hiHz: Double = LevelNoiseSpec.DEFAULT_HIGH_HZ,
    val micCal: MicCal? = null,
    /**
     * The USB measurement microphone the session uses. The run refuses unless the phone reports that it records from exactly this input
     * ([AudioInput.device]); null refuses too: the level match never falls back to the phone's own microphone.
     */
    val mic: InputDeviceId? = null,
    /** Name of the calibration file applied through [micCal], for the log and the record; null when none. */
    val micCalName: String? = null,
    /** dB SPL scale of the session's microphone (estimate or SPL-meter calibrated); null shows dBFS only. */
    val spl: SplScale? = null,
)

/** One preset's row of a [LevelMatchResult]. */
class PresetMatchRow(
    val presetId: String,
    /** The full preset name, "<speaker> - req - <curve>". */
    val name: String,
    /** The curve label ("Uncorrected", "Harman", ...). */
    val curve: String,
    /** Level (dB, relative, K-weighted) with the gain at 0 dB: the mean of the two measurements. */
    val levelAt0Db: Double,
    /** The matched gain (0 dB or lower). The reference is 0.0. */
    val gainDb: Double,
    /** Level measured with [gainDb] enabled (the last verification). */
    val verifyLevelDb: Double,
    /** |first - second| measurement at 0 dB. */
    val repeatabilityDb: Double,
    /** True when [repeatabilityDb] is above [LevelMatchFlow.REPEAT_LIMIT_DB]: the measurement is less trustworthy. */
    val repeatabilityFlagged: Boolean,
    /** 95 % half width of the longest measurement of this preset. */
    val halfWidthDb: Double,
    /** How many verification measurements this preset got. */
    val passes: Int,
    /** The RMS level (dBFS, unweighted) the microphone recorded of the noise at 0 dB gain: the mean of the two measurements. */
    val signalDbfs: Double = Double.NaN,
    /** [signalDbfs] as an estimated or calibrated dB SPL; null when the microphone has no SPL scale. */
    val splDb: Double? = null,
    /** Smallest margin (dB) of the noise over the room noise of this preset's measurements. */
    val minSnrDb: Double = Double.NaN,
    /** Level change against the reference ([LevelMatchResult.trustReferenceName], normally Uncorrected) the filters predict (dB). */
    val predictedChangeDb: Double = Double.NaN,
    /** The same change as measured (level at 0 dB minus the reference's). */
    val measuredChangeDb: Double = Double.NaN,
    /** The preset Music Assistant reported as live (read back) before this preset was measured; empty when it was never confirmed. */
    val confirmedPreset: String = "",
)

/**
 * The outcome of [LevelMatchFlow.run]: for the summary dialog. Nothing is written to any preset until [LevelMatchFlow.save].
 */
class LevelMatchResult internal constructor(
    val playerId: String,
    val speaker: String,
    val rows: List<PresetMatchRow>,
    val referenceName: String,
    val referencePresetId: String,
    /** The volume the noise was played at (0-100). */
    val volume: Double,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val adjustmentPasses: Int,
    val verificationPasses: Int,
    /** True when the last verification was within the tolerance (0.2 dB). */
    val matched: Boolean,
    /** Largest minus smallest level of the last verification (dB). */
    val finalSpreadDb: Double,
    val loHz: Double,
    val hiHz: Double,
    val rateHz: Int,
    val noiseFile: String?,
    val noiseSha256: String?,
    val notes: List<String>,
    /** The input the measurements were recorded from, e.g. "UMM-6 (USB_DEVICE, id 12)". */
    val inputDevice: String = "",
    /** The curve the predicted and measured changes are against. */
    val trustReferenceName: String = "",
    /** The calibration file the level was corrected with; null when none. */
    val micCalName: String? = null,
    /** The set as it was measured; [LevelMatchFlow.save] refuses a set that is not this one any more. */
    internal val snapshot: SetSnapshot,
    internal val presets: List<MaDspPreset>,
) {
    /** "Uncorrected -3.1 dB, Harman 0.0 dB (reference)": [LevelMatch.summaryText] over the curve labels. */
    val summary: String get() = LevelMatch.summaryText(rows.map { it.curve }, rows.map { it.gainDb })

    /** Presets whose two measurements at 0 dB differed by more than the limit. */
    val flagged: List<PresetMatchRow> get() = rows.filter { it.repeatabilityFlagged }

    /** The text of the summary dialog: the summary line, whether it matched, and what to be careful about. */
    fun dialogText(): String = buildString {
        append(summary).append('\n')
        append(if (matched) "All presets are within ${DisplayFmt.db(LevelMatch.DEFAULT_TOLERANCE_DB)} of each other." else "The presets could not be brought within ${DisplayFmt.db(LevelMatch.DEFAULT_TOLERANCE_DB)} of each other (largest difference ${DisplayFmt.db(finalSpreadDb)}).")
        flagged.forEach { append("\n${it.curve}: its two measurements differed by ${DisplayFmt.db(it.repeatabilityDb)}; the result may be less exact.") }
        notes.forEach { append('\n').append(it) }
        append("\nSave these gains into the presets? Nothing is written until you confirm.")
    }

    fun toRecord(saved: Boolean = false, savedAtMs: Long? = null) = LevelMatchRecord(
        startedAtMs, endedAtMs, playerId, speaker, volume, referencePresetId, referenceName,
        rows.map { LevelMatchPresetRecord(it.presetId, it.name, it.levelAt0Db, it.gainDb, it.verifyLevelDb, it.repeatabilityDb, it.repeatabilityFlagged, it.halfWidthDb, it.passes,
            it.signalDbfs, it.splDb, it.predictedChangeDb, it.measuredChangeDb, it.confirmedPreset, it.minSnrDb) },
        adjustmentPasses, verificationPasses, matched, finalSpreadDb, loHz, hiHz, rateHz, noiseFile, noiseSha256, summary, saved, savedAtMs, notes,
        inputDevice, micCalName, trustReferenceName,
    )
}

/** What [LevelMatchFlow.save] did. */
class LevelMatchSaved(val atMs: Long, val presetNames: List<String>)

/**
 * v0.4 level matching of the presets of a speaker's set. Blocking: call from a worker thread. Nothing here plays sound by itself: the UI
 * calls [run] only after the user confirmed the test sounds at the session's volume ([LevelMatchRequest.volume]).
 *
 * For each preset of [DspService.listPresetSet]: the preset is loaded with the level-match gain OFF (0 dB), the band-limited pink noise
 * ([LevelNoiseSpec], made and served by the phone) is played at the confirmed volume and recorded by the calibrated mic at the listening spot,
 * and its K-weighted level ([LoudnessMeter]) is measured over as many seconds as +-0.1 dB needs ([LoudnessMeter.Reading.secondsNeededFor],
 * between [MIN_SECONDS] and [MAX_SECONDS]). Every preset is measured twice (the difference is the repeatability, flagged above [REPEAT_LIMIT_DB]).
 * The quietest preset is the reference (gain 0); the others get gain = reference - level (never a boost), [MatchPlan]. Then every preset is loaded with its gain ON
 * and measured again; any that is more than 0.2 dB off is adjusted, at most twice ([MatchPlan.maxAdjustments]).
 *
 * The volume is read before and after every play; if it moved the run stops with a plain-words error ([LevelMatchVolumeMovedException]).
 * Whatever happens, the speaker's DSP is put back as it was ([DspService.beginComparison]/[DspService.endComparison]), the stimulus is
 * stopped and the queue cleared. The result is NOT saved: [run] returns it for a summary dialog, and [save] writes the gains into the presets
 * (still switched off) after one confirmation for the whole set.
 */
class LevelMatchFlow(
    private val dsp: DspService,
    private val input: AudioInput,
    private val player: StimulusPlayer,
    private val noise: LevelNoiseSource,
    private val clock: Clock,
    private val volume: VolumeReader,
    private val marker: ComparisonMarker? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val progress: (String) -> Unit = {},
) {
    @Volatile private var cancelled = false

    /** Ends the run at the next step; the speaker is put back and nothing is saved. */
    fun cancel() { cancelled = true }
    private fun checkCancel() { if (cancelled) throw LevelMatchCancelled() }

    private class Measure(val levelDb: Double, val halfWidthDb: Double, val signalDbfs: Double, val snrDb: Double)

    private class Work(val entry: PresetSetEntry) {
        var level1 = Double.NaN; var level2 = Double.NaN; var half = 0.0
        var sig1 = Double.NaN; var sig2 = Double.NaN; var minSnr = Double.POSITIVE_INFINITY
        var verifyLevel = Double.NaN; var verifies = 0
        var confirmed = ""
        var predicted = Double.NaN
        val level0: Double get() = (level1 + level2) / 2.0
        val signal0: Double get() = 10.0 * Math.log10((Math.pow(10.0, sig1 / 10.0) + Math.pow(10.0, sig2 / 10.0)) / 2.0)
    }

    /** The input the phone records from, checked against the session's USB microphone; throws [LevelMatchMicException]. Returns its text. */
    private fun checkMic(req: LevelMatchRequest): String {
        val want = req.mic ?: throw LevelMatchMicException("No USB measurement microphone is selected. Plug it in, pick it in the session, then run the level match again. The phone's own microphone is never used for a level match.")
        val dev = input.device ?: throw LevelMatchMicException("The phone did not say which input it records from, so the level match cannot tell that it hears ${want.text}. Nothing was played.")
        if (!dev.usb) throw LevelMatchMicException("The phone is recording from ${dev.text}, not the USB measurement microphone ${want.text}. Plug the microphone in and run the level match again. Nothing was played.")
        if (dev.id != want.id) throw LevelMatchMicException("The phone is recording from ${dev.text}, not from the session's microphone ${want.text}. Nothing was played.")
        return dev.text
    }

    fun run(req: LevelMatchRequest): LevelMatchResult {
        cancelled = false
        val spec = LevelNoiseSpec(req.rate, req.loHz, req.hiHz)
        val entries = dsp.listPresetSet(req.speaker)
        require(entries.size >= 2) { "Apply a curve first to compare it with Uncorrected." }
        val snapshot = SetSnapshot.of(entries)
        val inputText = checkMic(req)   // before any DSP change or sound
        progress("Level match: input $inputText; calibration ${req.micCalName ?: "none"}")
        val startedAt = now()
        val before: DspSnapshot = dsp.beginComparison(req.playerId)
        marker?.begin(req.playerId, startedAt)
        var failure: Throwable? = null
        var restored = false
        try {
            progress("Level match: ${entries.size} presets of ${req.speaker} at volume ${DisplayFmt.volume(Math.round(req.volume).toString())}, band ${DisplayFmt.hzRange(req.loHz, req.hiHz)}")
            checkVolume(req, "before the level match")
            val url = noise.levelNoiseUrl(spec)
            val work = entries.map { Work(it) }
            work.forEach { it.predicted = LevelGuards.predictedChangeDb(it.entry.preset.config, req.rate, req.loHz, req.hiHz, req.micCal) }
            // 1) every preset at 0 dB, twice
            for (w in work) {
                checkCancel()
                load(req, w, gainDb = null)
                val a = measure(req, url, "${w.entry.curve} at 0\u00A0dB (1 of 2)")
                val b = measure(req, url, "${w.entry.curve} at 0\u00A0dB (2 of 2)")
                w.level1 = a.levelDb; w.level2 = b.levelDb; w.half = maxOf(a.halfWidthDb, b.halfWidthDb)
                w.sig1 = a.signalDbfs; w.sig2 = b.signalDbfs; w.minSnr = minOf(a.snrDb, b.snrDb)
                progress("Level match: ${w.entry.curve}: ${DisplayFmt.db(w.level1)} and ${DisplayFmt.db(w.level2)} (differ by ${DisplayFmt.db(abs(w.level1 - w.level2))})")
            }
            // 1b) the levels must have moved the way the filters say they must; otherwise the microphone did not hear the presets
            val trustRef = work.firstOrNull { it.entry.isUncorrected } ?: work.first()
            val trustRows = work.map { TrustRow(it.entry.curve, it.predicted - trustRef.predicted, it.level0 - trustRef.level0) }
            if (LevelPrediction.judge(trustRows.map { it.predictedDb }, trustRows.map { it.measuredDb }) == LevelPrediction.Verdict.UNCHANGED) {
                progress("Level match: the levels did not change between presets: " + trustRows.joinToString { "${it.curve} predicted ${DisplayFmt.dbSigned(it.predictedDb)}, measured ${DisplayFmt.dbSigned(it.measuredDb)}" })
                throw LevelMatchUntrustworthyException(trustRef.entry.curve, trustRows)
            }
            // 2) the gains: the quietest is the reference
            val plan = MatchPlan()
            var gains: List<PresetGain> = plan.start(work.map { PresetLevel(it.entry.presetId, it.level0) })
            val reference = work.minByOrNull { it.level0 }!!
            // 3) verify with the gains on; adjust (at most twice)
            while (true) {
                val measured = ArrayList<PresetLevelWithGain>()
                for (w in work) {
                    checkCancel()
                    val g = gains.first { it.presetId == w.entry.presetId }.gainDb
                    load(req, w, gainDb = g)
                    val m = measure(req, url, "${w.entry.curve} with ${DisplayFmt.db(g)} on")
                    w.verifyLevel = m.levelDb; w.verifies++; w.half = maxOf(w.half, m.halfWidthDb)
                    measured += PresetLevelWithGain(w.entry.presetId, g, m.levelDb)
                }
                when (val step = plan.submit(measured)) {
                    is MatchStep.Matched -> { gains = step.gains; break }
                    is MatchStep.GaveUp -> { gains = step.gains; progress("Level match: not within tolerance after ${plan.adjustmentPasses} adjustments"); break }
                    is MatchStep.Retry -> { gains = step.gains; progress("Level match: adjusting (pass ${plan.adjustmentPasses}), spread was ${DisplayFmt.db(plan.finalWorstDeviationDb)}") }
                }
            }
            val rows = work.map { w ->
                val g = gains.first { it.presetId == w.entry.presetId }.gainDb
                val diff = abs(w.level1 - w.level2)
                val tr = trustRows.first { it.curve == w.entry.curve }
                PresetMatchRow(w.entry.presetId, w.entry.name, w.entry.curve, w.level0, g, w.verifyLevel, diff, diff > REPEAT_LIMIT_DB + 1e-9, w.half, w.verifies,
                    w.signal0, req.spl?.takeIf { w.signal0.isFinite() }?.spl(w.signal0), w.minSnr, tr.predictedDb, tr.measuredDb, w.confirmed)
            }
            val notes = ArrayList<String>()
            LevelPrediction.disagreeing(trustRows.map { it.predictedDb }, trustRows.map { it.measuredDb }).forEach { i ->
                notes += "${trustRows[i].curve}: the level changed by ${DisplayFmt.dbSigned(trustRows[i].measuredDb)} against ${trustRef.entry.curve}, the filters predict ${DisplayFmt.dbSigned(trustRows[i].predictedDb)} for a flat speaker. A speaker that is not flat can explain some of it; a big gap can also mean the microphone is not where the speaker is heard."
            }
            rows.filter { it.halfWidthDb > 0.1 + 1e-9 }.takeIf { it.isNotEmpty() }?.let { notes += "The longest recording allowed (${MAX_SECONDS.toInt()}\u00A0s) was not enough for ±0.1\u00A0dB on: ${it.joinToString { r -> r.curve }}." }
            val result = LevelMatchResult(
                req.playerId, req.speaker, rows, reference.entry.curve, reference.entry.presetId, req.volume, startedAt, now(),
                plan.adjustmentPasses, plan.verificationPasses, plan.matched, plan.finalWorstDeviationDb, req.loHz, req.hiHz, req.rate,
                spec.fileName(), noise.noiseSha256(spec), notes, inputText, trustRef.entry.curve, req.micCalName, snapshot, entries.map { it.preset },
            )
            progress("Level match: ${result.summary}")
            return result
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            restored = restore(req, before, failure)
            if (restored) marker?.end(req.playerId)
        }
    }

    /**
     * Writes the matched gains into the presets of [result] (each stays switched OFF), one confirmation for the whole set having been
     * given by the caller. Refuses a set that is not the one that was measured. Stores the match with [watcher], so the set reads "matched at ...".
     */
    fun save(result: LevelMatchResult, watcher: PresetSetWatcher? = null): LevelMatchSaved {
        val current = dsp.listPresetSet(result.speaker)
        val snap = SetSnapshot.of(current)
        if (snap.members.map { it.presetId to it.contentHash } != result.snapshot.members.map { it.presetId to it.contentHash }) throw LevelMatchStaleException(
            "The presets of ${result.speaker} changed after they were measured, so these gains no longer fit them. Nothing was saved; run the level match again.",
        )
        val saved = ArrayList<String>()
        try {
            for (row in result.rows) {
                val preset = current.first { it.presetId == row.presetId }.preset
                dsp.saveMatchedGain(preset, row.gainDb)
                saved += row.name
            }
        } catch (e: Exception) {
            throw IllegalStateException("Saved the gain of ${saved.size} of ${result.rows.size} presets before this failed (${e.message ?: e.javaClass.simpleName}). " +
                "Run the level match again to finish the set.", e)
        }
        val at = now()
        watcher?.recordMatch(result.playerId, SetSnapshot.of(dsp.listPresetSet(result.speaker)), at)
        progress("Level match: saved ${saved.size} gains (all still switched off)")
        return LevelMatchSaved(at, saved)
    }

    // ------------------------------------------------------------------ steps

    /** Loads [e] with the gain off (0 dB), or with it ON at [gainDb]. */
    private fun load(req: LevelMatchRequest, w: Work, gainDb: Double?) {
        val e = w.entry
        w.confirmed = ""
        confirmLoaded(e, dsp.switchComparison(req.playerId, e.preset, gainOn = false), null)
        if (gainDb != null) confirmLoaded(e, dsp.setLevelGain(req.playerId, true, gainDb), gainDb)
        w.confirmed = e.name
        clock.sleep(SETTLE_AFTER_SWITCH_MS)   // a DSP save restarts the stream; nothing is playing now
    }

    /** The read-back of a save must be [e]'s chain with the gain off ([gainDb] null) or on at [gainDb]; otherwise it is not measured. */
    internal fun confirmLoaded(e: PresetSetEntry, readBack: kotlinx.serialization.json.JsonObject, gainDb: Double?) {
        if (!LevelGuards.liveIs(readBack, e.preset.config, gainDb)) throw PresetNotConfirmedException(
            "Music Assistant does not report ${e.curve} as the sound setting of the speaker after it was switched on (${if (gainDb == null) "gain off" else "gain ${DisplayFmt.db(gainDb)}"}), so it was not measured. Nothing was saved.",
        )
    }

    private fun checkVolume(req: LevelMatchRequest, when_: String) {
        val v = volume.read()
        val was = DisplayFmt.volume(Math.round(req.volume).toString())
        if (v.muted == true) throw LevelMatchVolumeMovedException("${req.speaker} was muted $when_. Unmute it, set the volume back to $was and run the level match again. Nothing was saved.")
        val level = v.level
        if (level != null && abs(level - req.volume) >= 0.5) throw LevelMatchVolumeMovedException(
            "The volume of ${req.speaker} changed from $was to ${DisplayFmt.volume(Math.round(level).toString())} $when_. Set it back to $was and run the level match again. Nothing was saved.",
        )
    }

    private fun measure(req: LevelMatchRequest, url: String, label: String): Measure =
        try { capture(req, url, label) } catch (e: CaptureGapException) {
            progress("Level match: $label: ${e.message}; measuring it once more")
            clock.sleep(2_000)
            try { capture(req, url, label) } catch (again: CaptureGapException) {
                throw CaptureGapException("${again.message}. The microphone lost samples on two tries in a row: keep the app on screen while it measures, close other apps, and try again.")
            }
        }

    private fun capture(req: LevelMatchRequest, url: String, label: String): Measure {
        checkCancel()
        checkMic(req)   // the phone can re-route the input between measurements (a USB mic pulled out)
        checkVolume(req, "before playing the noise")
        val fs = input.sampleRate
        check(fs > 0) { "The microphone is not open (no sample rate)." }
        val meter = LoudnessMeter(req.loHz, minOf(req.hiHz, fs * 0.45), req.micCal)
        val buf = CaptureBuffer((fs * (SETTLE_SECONDS + MAX_SECONDS + 4)).toInt(), input::blockTimeNanos)
        val errors0 = input.readErrors
        input.start(buf::append)
        val settle = (SETTLE_SECONDS * fs).toInt()
        var signalDbfs = Double.NaN; var snrDb = Double.NaN
        val reading: LoudnessMeter.Reading = try {
            waitSamples(buf, (PRE_ROLL_SECONDS * fs).toInt())
            val noiseDb = buf.rmsDb(0, buf.size)
            val playAt = buf.size
            player.play(url)
            waitSamples(buf, playAt + ((SETTLE_SECONDS + MIN_SECONDS) * fs).toInt())
            var r = meter.measure(buf.copy(playAt + settle), fs)
            val need = r.secondsNeededFor(HALF_WIDTH_GOAL_DB).coerceIn(MIN_SECONDS, MAX_SECONDS)
            if (need > MIN_SECONDS + 0.25) {
                waitSamples(buf, playAt + ((SETTLE_SECONDS + need) * fs).toInt())
                r = meter.measure(buf.copy(playAt + settle), fs)
            }
            val signal = buf.rmsDb(playAt + settle, buf.size)
            signalDbfs = signal; snrDb = signal - noiseDb
            if (signal < noiseDb + MIN_SNR_DB) throw NoSignalException(
                "The noise of the level match is not loud enough at the microphone (${DisplayFmt.dbfs(signal)} against ${DisplayFmt.dbfs(noiseDb)} of room noise; it must be at least ${DisplayFmt.db(MIN_SNR_DB)} above). Check the speaker and the microphone position, then run it again. Nothing was saved.",
            )
            if (buf.clipped > 0) throw NoSignalException("The microphone clipped (${buf.clipped} samples) during the level match: lower the microphone gain, then run it again.")
            r
        } finally {
            input.stop()
            val cleanupFailed = runCatching { player.stopAndClear() }.exceptionOrNull()
            if (cleanupFailed != null) progress("Level match: could not stop and clear the queue: ${cleanupFailed.javaClass.simpleName}: ${cleanupFailed.message}")
        }
        val health = buf.health(fs).withReadErrors(input.readErrors - errors0)
        if (!health.ok) throw CaptureGapException(health.text(fs))
        checkVolume(req, "while the noise played")
        progress("Level match: $label: ${DisplayFmt.db(reading.levelDb)} (±${"%.2f".format(java.util.Locale.US, reading.halfWidth95Db)}\u00A0dB, ${DisplayFmt.sec(reading.durationSeconds)})")
        return Measure(reading.levelDb, reading.halfWidth95Db, signalDbfs, snrDb)
    }

    private fun waitSamples(buf: CaptureBuffer, n: Int, timeoutMs: Long = 120_000) {
        val t0 = clock.nowMs()
        var last = buf.size; var lastChange = t0
        while (buf.size < n) {
            checkCancel()
            clock.sleep(20)
            val t = clock.nowMs()
            if (buf.size != last) { last = buf.size; lastChange = t }
            if (t - lastChange > 3_000) throw NoSignalException("The microphone stopped delivering audio.")
            if (t - t0 > timeoutMs) throw NoSignalException("Timed out waiting for audio.")
        }
    }

    /** Puts the speaker back as it was before the run; true when that worked. A failure is added to [failure] (or thrown when the run itself worked). */
    private fun restore(req: LevelMatchRequest, before: DspSnapshot, failure: Throwable?): Boolean {
        runCatching { player.stopAndClear() }
        return try {
            dsp.endComparison(req.playerId, before)
            progress("Level match: the speaker's DSP is back as it was before")
            true
        } catch (e: Throwable) {
            progress("Level match: could not put the speaker's DSP back: ${e.javaClass.simpleName}: ${e.message}")
            if (failure != null) failure.addSuppressed(e) else throw IllegalStateException(
                "The level match finished, but putting ${req.speaker}'s DSP back failed (${e.message ?: e.javaClass.simpleName}). Check the DSP in Music Assistant; the app switches its level-match gain off again when it next connects.", e,
            )
            false
        }
    }

    companion object {
        /** Recording length bounds per measurement (after the settle time): [LoudnessMeter.Reading.secondsNeededFor] is clamped to them. */
        const val MIN_SECONDS = 6.0
        const val MAX_SECONDS = 30.0
        /** Wanted 95 % half width of one level. */
        const val HALF_WIDTH_GOAL_DB = 0.1
        /** Skipped after the play command: start delay of Music Assistant and the fade-in of the file. */
        const val SETTLE_SECONDS = 3.0
        const val PRE_ROLL_SECONDS = 1.0
        const val MIN_SNR_DB = 20.0
        const val SETTLE_AFTER_SWITCH_MS = 500L
        /** Two measurements of one preset at 0 dB that differ by more than this are flagged. */
        const val REPEAT_LIMIT_DB = 0.1
    }
}
