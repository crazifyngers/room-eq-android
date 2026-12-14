package app.roomeq.android.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * v0.4, what a session keeps of its level matches and listening comparisons. Stored in the session file and the export as the top-level
 * `comparison` section (additive: an older file has none and opens as before).
 *
 * A blind run's X sequence is in no record until the run is over: a [ComparisonRunRecord] is made only from a finished (or ended) run,
 * and its trial log is the finished log of [app.roomeq.android.core.loudness.AbxSession.logJson].
 */
data class LevelMatchPresetRecord(
    val presetId: String,
    val name: String,
    /** The level (dB, relative, K-weighted) with the gain at 0 dB: the mean of the two measurements. */
    val levelAt0Db: Double,
    /** The matched gain (0 dB or lower). */
    val gainDb: Double,
    /** The level measured with [gainDb] enabled (the last verification). */
    val verifyLevelDb: Double,
    /** Difference between the two measurements at 0 dB. */
    val repeatabilityDb: Double,
    val repeatabilityFlagged: Boolean,
    /** 95 % half width of the longest measurement of this preset. */
    val halfWidthDb: Double,
    /** Verification measurements made of this preset. */
    val verifyMeasurements: Int,
    /** RMS level (dBFS, unweighted) the microphone recorded of the noise at 0 dB gain. NaN in a record made before 0.3.7rc4. */
    val signalDbfs: Double = Double.NaN,
    /** [signalDbfs] as dB SPL (an estimate unless the microphone was calibrated with an SPL meter); null when there was no SPL scale. */
    val splDb: Double? = null,
    /** Predicted level change against the reference curve (dB), worked out from the preset's filters. */
    val predictedChangeDb: Double = Double.NaN,
    /** Measured level change against the reference curve (dB). */
    val measuredChangeDb: Double = Double.NaN,
    /** The preset Music Assistant reported as live (read back) before this preset was measured. */
    val confirmedPreset: String = "",
    /** Smallest margin (dB) of the noise over the room noise. */
    val minSnrDb: Double = Double.NaN,
    /** The input this preset was recorded from (name, type, Android id); empty when the attempt stopped before it was measured. */
    val inputDevice: String = "",
    /** The calibration file applied to this preset's levels; null when none. */
    val micCalName: String? = null,
    /** Room noise (dBFS) before the test noise played, the loudest of this preset's measurements; NaN when it was not measured. */
    val noiseFloorDbfs: Double = Double.NaN,
)

/** How a level-match attempt ended ([LevelMatchRecord.outcome]). */
object LevelMatchOutcome {
    /** Finished and the gains were written into the presets. */
    const val SAVED = "saved"
    /** Finished, the user did not save the gains. */
    const val DISCARDED = "discarded"
    /** Finished; waiting for the user to save or discard (what is stored if the app is closed at that moment). */
    const val FINISHED = "finished"
    /** Stopped by the user. */
    const val CANCELLED = "canceled"
    /** The app would not trust or start the measurement (wrong microphone, preset not confirmed, levels did not change, too quiet, volume moved). */
    const val REFUSED = "refused"
    /** Something broke (lost microphone, capture gaps, connection). */
    const val ERROR = "error"

    /** What an exception that ended a level match means: stopped by the user, refused (the app would not trust or start it) or an error. */
    fun of(e: Throwable): String = when (e) {
        is LevelMatchCancelled -> CANCELLED
        is LevelMatchMicLostException -> ERROR
        is LevelMatchMicException, is PresetNotConfirmedException, is LevelMatchUntrustworthyException, is LevelMatchVolumeMovedException,
        is NoSignalException, is LevelMatchStaleException, is LevelMatchSetException, is IllegalArgumentException -> REFUSED
        else -> ERROR
    }

    fun label(o: String): String = when (o) {
        SAVED -> "saved"; DISCARDED -> "finished, not saved"; FINISHED -> "finished, not yet saved"
        CANCELLED -> "stopped by the user"; REFUSED -> "refused"; ERROR -> "failed"; else -> o
    }
}

/** How many level-match attempts a session keeps (the newest). */
const val LEVEL_MATCH_ATTEMPTS_KEPT = 10

/** Adds [r] to [list] (replacing an attempt that began at the same moment) and drops the oldest ones above [LEVEL_MATCH_ATTEMPTS_KEPT]. */
fun MutableList<LevelMatchRecord>.addAttempt(r: LevelMatchRecord) {
    removeAll { it.startedAtMs == r.startedAtMs && it.playerId == r.playerId }
    add(r)
    sortBy { it.startedAtMs }
    while (size > LEVEL_MATCH_ATTEMPTS_KEPT) removeAt(0)
}

data class LevelMatchRecord(
    val startedAtMs: Long,
    val endedAtMs: Long,
    val playerId: String,
    val speaker: String,
    /** The player volume the noise was played at (0-100); null when it was not reported. */
    val volume: Double?,
    val referencePresetId: String,
    val referenceName: String,
    val presets: List<LevelMatchPresetRecord>,
    val adjustmentPasses: Int,
    val verificationPasses: Int,
    val matched: Boolean,
    /** Largest minus smallest verification level of the last pass (dB). */
    val finalSpreadDb: Double,
    val loHz: Double,
    val hiHz: Double,
    val rateHz: Int,
    val noiseFile: String?,
    val noiseSha256: String?,
    val summary: String,
    /** Whether the gains were written into the presets (the user confirmed), and when. */
    val saved: Boolean = false,
    val savedAtMs: Long? = null,
    val notes: List<String> = emptyList(),
    /** The input the measurements were recorded from (name, type, Android id). Empty in a record made before 0.3.7rc4. */
    val inputDevice: String = "",
    /** The calibration file applied to the levels; null when none. */
    val micCalName: String? = null,
    /** The curve the predicted and measured changes of the presets are against. */
    val trustReference: String = "",
    /** How the attempt ended ([LevelMatchOutcome]); empty in a record made before 0.3.7rc4 (read it with [outcomeText]). */
    val outcome: String = "",
    /**
     * Why it was refused or failed: the exception's message, for the session log and the export; empty for a finished attempt. Mostly
     * the words the user saw, but not always: a capture gap keeps its sample counts here, while the screen says it in plain words (PlainError).
     */
    val reason: String = "",
    /** The microphone the attempt asked for (the one picked on the mic step) and, when it differs, the session's. */
    val requestedMic: String = "",
    /** Room noise (dBFS), the loudest measured; NaN when no measurement was made. */
    val noiseFloorDbfs: Double = Double.NaN,
) {
    /** [outcome], or what an older record implies. */
    val outcomeKey: String get() = outcome.ifEmpty { if (saved) LevelMatchOutcome.SAVED else LevelMatchOutcome.DISCARDED }

    /** One plain line for the session log and the export, e.g. "Level match 9:41 PM: refused - Levels did not change ...". */
    fun logLine(zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String = buildString {
        val f = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).apply { timeZone = zone }
        append("Level match attempt ").append(f.format(java.util.Date(startedAtMs))).append(": ").append(LevelMatchOutcome.label(outcomeKey))
        if (reason.isNotEmpty()) append(" - ").append(reason.replace('\n', ' ').take(240))
        append("; input ").append(inputDevice.ifEmpty { requestedMic.ifEmpty { "not known" } })
        append("; calibration ").append(micCalName ?: "none")
        volume?.let { append("; volume ").append(Math.round(it)).append(" %") }
        append("; ").append(presets.count { it.levelAt0Db.isFinite() }).append(" of ").append(presets.size).append(" presets measured")
        if (noiseFloorDbfs.isFinite()) append("; room noise ").append("%.1f".format(java.util.Locale.US, noiseFloorDbfs)).append(" dBFS")
    }

    companion object {
        /** A record of an attempt that stopped without a [LevelMatchResult] (nothing or only part of the set was measured). */
        fun stopped(
            playerId: String, speaker: String, startedAtMs: Long, endedAtMs: Long, outcome: String, reason: String, volume: Double?,
            requestedMic: String = "", inputDevice: String = "", micCalName: String? = null, presets: List<LevelMatchPresetRecord> = emptyList(),
            notes: List<String> = emptyList(), referenceName: String = "", loHz: Double = 0.0, hiHz: Double = 0.0, rateHz: Int = 0,
            noiseFloorDbfs: Double = Double.NaN, trustReference: String = "",
        ) = LevelMatchRecord(startedAtMs, endedAtMs, playerId, speaker, volume, "", referenceName, presets, 0, 0, false, Double.NaN, loHz, hiHz, rateHz, null, null,
            reason.ifEmpty { LevelMatchOutcome.label(outcome) }, false, null, notes, inputDevice, micCalName, trustReference, outcome, reason, requestedMic, noiseFloorDbfs)
    }
}

data class ComparisonRunRecord(
    /** "ab" (sighted) or "abx" (blind). */
    val kind: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val playerId: String,
    val speaker: String,
    val presetAId: String,
    val presetAName: String,
    val presetBId: String,
    val presetBName: String,
    /** True when every planned trial was answered (always false for a sighted A/B). */
    val completed: Boolean,
    val trialsPlanned: Int,
    val trialsAnswered: Int,
    val correct: Int,
    val pValue: Double?,
    val verdict: String?,
    /** Presses of A, B and X (sighted: A and B). */
    val switches: Int,
    /** [app.roomeq.android.core.loudness.AbxSession.logJson] of the finished run (null for a sighted A/B). */
    val trialLogJson: String?,
) {
    val isBlind: Boolean get() = kind == KIND_ABX

    companion object {
        const val KIND_AB = "ab"
        const val KIND_ABX = "abx"
    }
}

/** The `comparison` section of the session file and the export. */
object ComparisonJson {
    fun section(levelMatches: List<LevelMatchRecord>, runs: List<ComparisonRunRecord>): JsonObject = buildJsonObject {
        put("level_matches", buildJsonArray { levelMatches.takeLast(LEVEL_MATCH_ATTEMPTS_KEPT).forEach { add(levelMatch(it)) } })
        put("runs", buildJsonArray { runs.forEach { add(run(it)) } })
    }

    fun levelMatch(r: LevelMatchRecord): JsonObject = buildJsonObject {
        put("started_ms", r.startedAtMs); put("ended_ms", r.endedAtMs)
        put("player_id", r.playerId); put("speaker", r.speaker)
        r.volume?.let { put("volume", it) }
        put("reference_preset_id", r.referencePresetId); put("reference", r.referenceName)
        put("presets", buildJsonArray { r.presets.forEach { p -> add(buildJsonObject {
            put("preset_id", p.presetId); put("name", p.name)
            put("level_at_0db", p.levelAt0Db); put("gain_db", p.gainDb); put("verify_level", p.verifyLevelDb)
            put("repeatability_db", p.repeatabilityDb); put("repeatability_flagged", p.repeatabilityFlagged)
            put("half_width_db", p.halfWidthDb); put("verify_measurements", p.verifyMeasurements)
            if (p.signalDbfs.isFinite()) put("signal_dbfs", p.signalDbfs)
            p.splDb?.takeIf { it.isFinite() }?.let { put("spl_db_estimate", it) }
            if (p.minSnrDb.isFinite()) put("min_snr_db", p.minSnrDb)
            if (p.inputDevice.isNotEmpty()) put("input_device", p.inputDevice)
            p.micCalName?.let { put("mic_cal", it) }
            if (p.noiseFloorDbfs.isFinite()) put("noise_floor_dbfs", p.noiseFloorDbfs)
            if (p.predictedChangeDb.isFinite()) put("predicted_change_db", p.predictedChangeDb)
            if (p.measuredChangeDb.isFinite()) put("measured_change_db", p.measuredChangeDb)
            if (p.confirmedPreset.isNotEmpty()) put("confirmed_by_read_back", p.confirmedPreset)
        }) } })
        put("adjustment_passes", r.adjustmentPasses); put("verification_passes", r.verificationPasses)
        put("matched", r.matched); put("final_spread_db", r.finalSpreadDb)
        put("band_hz", JsonArray(listOf(JsonPrimitive(r.loHz), JsonPrimitive(r.hiHz)))); put("rate_hz", r.rateHz)
        r.noiseFile?.let { put("noise_file", it) }; r.noiseSha256?.let { put("noise_sha256", it) }
        put("summary", r.summary); put("saved", r.saved); r.savedAtMs?.let { put("saved_ms", it) }
        if (r.notes.isNotEmpty()) put("notes", JsonArray(r.notes.map { JsonPrimitive(it) }))
        if (r.inputDevice.isNotEmpty()) put("input_device", r.inputDevice)
        r.micCalName?.let { put("mic_cal", it) }
        if (r.trustReference.isNotEmpty()) put("change_reference", r.trustReference)
        if (r.outcome.isNotEmpty()) put("outcome", r.outcome); put("outcome_text", LevelMatchOutcome.label(r.outcomeKey))
        if (r.reason.isNotEmpty()) put("reason", r.reason)
        if (r.requestedMic.isNotEmpty()) put("requested_mic", r.requestedMic)
        if (r.noiseFloorDbfs.isFinite()) put("noise_floor_dbfs", r.noiseFloorDbfs)
        put("log_line", r.logLine())
    }

    fun run(r: ComparisonRunRecord): JsonObject = buildJsonObject {
        put("kind", r.kind); put("started_ms", r.startedAtMs); put("ended_ms", r.endedAtMs)
        put("player_id", r.playerId); put("speaker", r.speaker)
        put("preset_a_id", r.presetAId); put("preset_a", r.presetAName); put("preset_b_id", r.presetBId); put("preset_b", r.presetBName)
        put("completed", r.completed); put("trials_planned", r.trialsPlanned); put("trials_answered", r.trialsAnswered); put("correct", r.correct)
        r.pValue?.let { put("p_value", it) }; r.verdict?.let { put("verdict", it) }
        put("switches", r.switches)
        r.trialLogJson?.let { put("trial_log", Json.parseToJsonElement(it)) }
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.dbl(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
    private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.lng(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull

    /** Reads the section; every field missing or damaged in one record drops that record only. */
    fun read(o: JsonObject?, levelMatches: MutableList<LevelMatchRecord>, runs: MutableList<ComparisonRunRecord>) {
        if (o == null) return
        (o["level_matches"] as? JsonArray)?.forEach { e -> runCatching { readLevelMatch(e as JsonObject) }.getOrNull()?.let { levelMatches += it } }
        while (levelMatches.size > LEVEL_MATCH_ATTEMPTS_KEPT) levelMatches.removeAt(0)
        (o["runs"] as? JsonArray)?.forEach { e -> runCatching { readRun(e as JsonObject) }.getOrNull()?.let { runs += it } }
    }

    private fun readLevelMatch(o: JsonObject): LevelMatchRecord {
        val band = o["band_hz"] as? JsonArray
        return LevelMatchRecord(
            o.lng("started_ms")!!, o.lng("ended_ms")!!, o.str("player_id")!!, o.str("speaker") ?: "", o.dbl("volume"),
            o.str("reference_preset_id")!!, o.str("reference") ?: "",
            (o["presets"] as JsonArray).map { pe -> val p = pe as JsonObject
                LevelMatchPresetRecord(p.str("preset_id")!!, p.str("name") ?: "", p.dbl("level_at_0db") ?: Double.NaN, p.dbl("gain_db") ?: 0.0,
                    p.dbl("verify_level") ?: Double.NaN, p.dbl("repeatability_db") ?: Double.NaN, p.bool("repeatability_flagged") == true,
                    p.dbl("half_width_db") ?: Double.NaN, p.int("verify_measurements") ?: 0,
                    p.dbl("signal_dbfs") ?: Double.NaN, p.dbl("spl_db_estimate"), p.dbl("predicted_change_db") ?: Double.NaN, p.dbl("measured_change_db") ?: Double.NaN,
                    p.str("confirmed_by_read_back") ?: "", p.dbl("min_snr_db") ?: Double.NaN,
                    p.str("input_device") ?: "", p.str("mic_cal"), p.dbl("noise_floor_dbfs") ?: Double.NaN)
            },
            o.int("adjustment_passes") ?: 0, o.int("verification_passes") ?: 0, o.bool("matched") == true, o.dbl("final_spread_db") ?: Double.NaN,
            (band?.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: 0.0, (band?.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: 0.0, o.int("rate_hz") ?: 0,
            o.str("noise_file"), o.str("noise_sha256"), o.str("summary") ?: "", o.bool("saved") == true, o.lng("saved_ms"),
            (o["notes"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList(),
            o.str("input_device") ?: "", o.str("mic_cal"), o.str("change_reference") ?: "",
            o.str("outcome") ?: "", o.str("reason") ?: "", o.str("requested_mic") ?: "", o.dbl("noise_floor_dbfs") ?: Double.NaN,
        )
    }

    private fun readRun(o: JsonObject) = ComparisonRunRecord(
        o.str("kind")!!, o.lng("started_ms")!!, o.lng("ended_ms")!!, o.str("player_id")!!, o.str("speaker") ?: "",
        o.str("preset_a_id")!!, o.str("preset_a") ?: "", o.str("preset_b_id")!!, o.str("preset_b") ?: "",
        o.bool("completed") == true, o.int("trials_planned") ?: 0, o.int("trials_answered") ?: 0, o.int("correct") ?: 0,
        o.dbl("p_value"), o.str("verdict"), o.int("switches") ?: 0, (o["trial_log"] as? JsonElement)?.takeIf { it !is JsonNull }?.toString(),
    )
}
