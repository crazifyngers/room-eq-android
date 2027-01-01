package app.roomeq.android.engine

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.sortedByFrequency
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.round

/**
 * The text the user can copy and share after a session. Curves are 1/12 octave (dB, 1 decimal). Never contains the token
 * or the MA URL's credentials (there are none in the URL).
 */
object SessionExport {
    /** The calibration file as the user picked it: the name the file picker shows and the file's first header line. */
    class CalFileInfo(
        val displayName: String?,
        val firstHeaderLine: String?,
        val points: Int,
        val minHz: Double,
        val maxHz: Double,
        val sensFactorDb: Double?,
    )

    class Context(
        /** versionName with a leading "v" (e.g. "v0.2.1"). */
        val appVersion: String,
        val phone: String,
        val captureInfo: String,
        val calInfo: String?,
        val maServer: String,
        val stimulusSweepUrl: String,
        val stimulusPinkUrl: String,
        val appVersionCode: Int? = null,
        val calFile: CalFileInfo? = null,
        /** The newest "HH:mm:ss ERROR ..." event, or null. */
        val lastError: String? = null,
        /** Connect / reconnect / lost-socket events since the app started (each stamped HH:mm:ss). */
        val connectionEvents: List<String> = emptyList(),
        /** What Music Assistant reported about the stream of the first test sound (see [StreamCheck]); null when not checked. */
        val stream: StreamCheckResult? = null,
        /** Set when the user chose "Measure anyway" although Music Assistant did not report how it processed the test sound: what was not confirmed. */
        val measureAnyway: String? = null,
        /** The -6 dB sweep URL (compression check) and the fit range the quality checks used. */
        val stimulusSweepM6Url: String = "",
        val rangeHz: Pair<Double, Double> = 20.0 to 20_000.0,
        /** "kept anyway" / "stopped" when the compression check fired, else null. */
        val compressionChoice: String? = null,
        /** What was done with the speaker's other EQ (null: not recorded, or the session was saved before 0.2.8). */
        val otherEq: OtherEqState? = null,
        /** Sha256 of the test sound files that were played (name -> hash). */
        val stimulusSha256: Map<String, String> = emptyMap(),
        /** The sample rates the session was measured with (falls back to the saved session's). */
        val sampleRate: SessionRate? = null,
        /** This export is made from a saved session that was opened again (its measurement is read from the file, not from this opening). */
        val reopened: Boolean = false,
        /** The configured Music Assistant address: its host is removed from the export even when no log line names it any more. */
        val maUrl: String = "",
    )

    fun build(
        ctx: Context, s: SessionSettings, level: LevelCheck?, prep: PrepareResult?, positions: List<PositionResult>,
        fit: FitOutcome?, events: List<String>, session: SavedSession? = null,
        /** Individual: the open curve's left and right fits (each written like [fit] under result.sides). */
        sideFits: Map<Side, FitOutcome>? = null,
        /** Level-match attempts made on the Compare screen that no session holds yet (none was open, or it was not drained); exported with the session's own. */
        pendingLevelMatches: List<LevelMatchRecord> = emptyList(),
    ): String {
        val o = buildJsonObject {
            put("format", "room-eq-session-1")
            putJsonObject("distortion_rule") {
                put("version", app.roomeq.android.core.analysis.Distortion.RULE_VERSION)
                put("saved_with", session?.savedDistortionRule ?: app.roomeq.android.core.analysis.Distortion.RULE_VERSION)
                put("text", "Rule 2: above ${app.roomeq.android.core.analysis.Distortion.H2_NOTE_BELOW_HZ.toInt()} Hz every harmonic over its limit is a warning. Below it H3, H4 and H5 warn over their limits; H2 over its limit is a note, and a warning only over ${app.roomeq.android.core.analysis.Distortion.H2_BASS_WARN_PCT.toInt()} % or when it is more than ${app.roomeq.android.core.analysis.Distortion.H2_RISE_RATIO.toInt()}x higher on the full-level sweep than on the -6 dB sweep. Judged again from the stored curves when a session is opened; the volume hint follows warnings only.")
            }
            put("app", ctx.appVersion)
            ctx.appVersionCode?.let { put("app_version_code", it) }
            put("phone", ctx.phone); put("ma_server", ctx.maServer)
            // the calibration the measurement used is the one stored with the session; the file the phone has loaded now is only a fallback
            val calFile = session?.cal?.let { sc -> CalFileInfo(sc.name, sc.headerLines.firstOrNull(), sc.freqHz.size, sc.freqHz.minOrNull() ?: 0.0, sc.freqHz.maxOrNull() ?: 0.0, sc.sensFactorDb) } ?: ctx.calFile
            val calInfo = calFile?.let { c -> CalNames.shown(c.displayName, c.firstHeaderLine) + " " + "%.2f-%.0f Hz".format(java.util.Locale.US, c.minHz, c.maxHz) } ?: ctx.calInfo
            put("capture", ctx.captureInfo.ifEmpty { session?.captureInfo ?: "" }); put("calibration", calInfo ?: "none (relative result)")
            calFile?.let { c ->
                putJsonObject("calibration_file") {
                    put("display_name", CalNames.shown(c.displayName, c.firstHeaderLine))
                    put("first_header_line", c.firstHeaderLine ?: "(none)")
                    put("points", c.points); put("min_hz", c.minHz); put("max_hz", c.maxHz)
                    c.sensFactorDb?.let { put("sens_factor_db", it) }
                }
            }
            put("last_error", ctx.lastError ?: "none")
            put("connection", strs(ctx.connectionEvents))
            ctx.stream?.let { put("stream", it.toJson()) }
            // the stream check line as it was stored with the measurement (a saved session has no live check object)
            session?.streamLine?.let { put("stream_text", it) }
            (ctx.measureAnyway ?: session?.measureAnyway)?.let { m -> putJsonObject("measure_anyway") { put("chosen", true); put("not_confirmed", m) } }
            put("stimuli", buildJsonObject { put("sweep", ctx.stimulusSweepUrl); put("pink", ctx.stimulusPinkUrl); if (ctx.stimulusSweepM6Url.isNotEmpty()) put("sweep_m6db", ctx.stimulusSweepM6Url)
                val h = ctx.stimulusSha256.ifEmpty { session?.stimuliSha256 ?: emptyMap() }
                if (h.isNotEmpty()) put("sha256", buildJsonObject { h.toSortedMap().forEach { (k, v) -> put(k, v) } }) })
            (ctx.sampleRate ?: session?.sampleRate)?.let { put("sample_rate", SessionFile.rateJson(it)) }
            // stereo (section 9 of the design): the channel mode and, for Individual, the side check and the level difference
            put("channel_mode", (session?.channelMode ?: ChannelMode.MONO).key)
            session?.outputChannels?.let { put("output_channels", it) }
            session?.speakerLayout?.let { put("speaker_layout", it) }
            session?.sideCheck?.let { put("side_check", SessionFile.sideCheckJson(it)) }
            session?.sideLevelDifference()?.let { d -> putJsonObject("side_level_difference") {
                put("right_minus_left_db", r2(d.meanDb)); put("per_spot_db", JsonArray(d.perSpotDb.map { JsonPrimitive(r2(it)) }))
                put("supported", d.supported); put("text", d.text()); put("range_hz", JsonArray(listOf(JsonPrimitive(d.loHz), JsonPrimitive(d.hiHz))))
            } }
            if (session?.channelMode == ChannelMode.COMBINED) put("combined_note", COMBINED_RESULTS_NOTE)
            putJsonObject("settings") {
                put("player_id", s.playerId); put("speaker", s.speakerName); put("target", s.target.name)
                if (s.targetImportText != null) put("target_import_lines", s.targetImportText.lines().size)
                put("mode", s.mode.name); put("sweeps_per_spot", s.sweepsPerSpot); put("moving_mic_s", s.movingMicSeconds)
                put("combine", s.combineMode.name); put("mlp_weight", s.mlpWeight); put("max_filters", s.maxFilters); put("max_boost_db", s.maxBoostDb); put("max_cut_db", s.maxCutDb)
                put("refine_max_new_filters", s.refineMaxNewFilters)
                put("flatness_db", s.flatnessDb); put("align_low_hz", s.alignLowHz); put("align_high_hz", s.alignHighHz)
                put("level_offset_db", s.levelOffsetDb); put("smoothing_scale", s.smoothingScale)
                put("allow_low_shelf", s.allowLowShelf); put("allow_high_shelf", s.allowHighShelf)
                put("shelf_max_cut_db", s.shelfMaxCutDb); put("shelf_max_boost_db", s.shelfMaxBoostDb)
                put("narrow_bass", s.narrowBass); put("rms_tolerance_db", s.rmsToleranceDb)
                put("peak_allow_db", s.peakAllowDb); put("peak_allow_goal_db", s.peakAllowGoal)
                put("distortion_limits_pct", buildJsonObject { put("h2", s.distH2Pct); put("h3", s.distH3Pct); put("h4_h5", s.distH45Pct) })
                // the protective high-pass every spot was measured with (Music Assistant high_low_pass filter); "off" when none
                put("highpass", s.highPass?.let { SessionFile.highPassJson(it, s.eqRateHz) } ?: JsonPrimitive("off"))
                // other EQ on the speaker: the setting, the filters switched off (they stay in its DSP list, switched off), the chain that ran, the gains
                put("other_eq", (ctx.otherEq ?: positions.lastOrNull { it.otherEq != null }?.otherEq)?.let { SessionFile.otherEqJson(it) }
                    ?: buildJsonObject { put("mode", s.otherEq.key); put("recorded", false) })
                put("adopt_user_high_pass", s.adoptUserHighPass)
            }
            val splScale = session?.spl?.scale()
            (session?.spl)?.let { r -> put("spl", r.toJson()) }
            if (level != null) putJsonObject("level_check") {
                put("noise_rms_dbfs", r1(level.noiseRmsDbfs)); put("peak_dbfs", r1(level.peakDbfs)); put("clipped", level.clippedSamples)
                put("rate", level.sampleRate); put("warnings", strs(level.warnings))
                splScale?.let { put("noise_rms_spl_db", r1(it.spl(level.noiseRmsDbfs))); put("peak_spl_db", r1(it.spl(level.peakDbfs))) }
            }
            if (prep != null) putJsonObject("prepare") {
                put("kind", prep.kind.name); put("disabled_ours", prep.disabledOurs); put("reenabled_ours", prep.reenabledOurs)
                put("stopped_playback", prep.stoppedPlayback); put("dsp_during", prep.dspDuring)
            }
            putJsonArray("positions") {
                for (p in positions) add(buildJsonObject {
                    put("name", p.name); put("mlp", p.isMlp); put("mode", p.mode.name)
                    p.side?.let { put("side", it.key) }
                    if (p.spotId != 0) put("spot_id", p.spotId)
                    if (p.leftOut) put("left_out", true)
                    put("peak_dbfs", r1(p.peakDbfs)); put("clipped", p.clippedSamples)
                    put("noise_rms_dbfs", r1(p.noiseRmsDbfs)); put("signal_rms_dbfs", r1(p.signalRmsDbfs))
                    splScale?.let { sc -> put("noise_rms_spl_db", r1(sc.spl(p.noiseRmsDbfs))); put("signal_rms_spl_db", r1(sc.spl(p.signalRmsDbfs))); put("peak_spl_db", r1(sc.spl(p.peakDbfs))) }
                    p.latencyMs?.let { put("latency_ms", it) }
                    p.spot?.let { sp -> put("sweeps_used", JsonArray(sp.usedIndices.map { JsonPrimitive(it) })); put("sweep_flags", JsonArray(sp.flags.map { JsonPrimitive(it.joinToString()) })) }
                    put("warnings", strs(p.warnings))
                    put("curve", curve(p.response.freqHz, p.response.levelDb))
                    quality(this, p, s, ctx)
                })
            }
            val individual = session?.channelMode == ChannelMode.INDIVIDUAL
            // a fit made from other spots than the ones in use would bring those back into the judged range
            // only the chosen fits: an earlier one that a later fit replaced stays made from the old spots
            val asFitted = session == null || (positions.none { it.leftOut } && session.nodesWithChangedSpots().isEmpty())
            if (!individual) judgedRangeJson(positions.filter { !it.leftOut }, fit.takeIf { asFitted }, s)?.let { put("judged_range", it) }
            // session level, not per spot
            if (!individual) (session?.compressionCheck?.result ?: positions.firstNotNullOfOrNull { it.compression })?.let { compressionCheck(this, it, ctx) }
            // Individual: usable range and compression per side
            if (individual) putJsonObject("sides_measured") {
                for (side in Side.entries) putJsonObject(side.key) {
                    val ps = positions.filter { it.side == side }
                    put("spots", ps.size)
                    judgedRangeJson(ps.filter { !it.leftOut }, sideFits?.get(side).takeIf { asFitted }, s)?.let { put("judged_range", it) }
                    (session!!.compressionBySide[side]?.result ?: ps.firstNotNullOfOrNull { it.compression })?.let { compressionCheck(this, it, ctx) }
                }
            }
            session?.let { put("tree", tree(it)) }
            // the level matches and the A/B / blind ABX runs of the session (a blind run only once it is finished)
            // an attempt is exported even when no spot, fit or saved level match exists
            val attempts = attemptsOf(session, pendingLevelMatches)
            if (attempts.isNotEmpty() || session?.comparisons?.isNotEmpty() == true) put("comparison", comparisonJson(attempts, session?.comparisons.orEmpty()))
            if (fit != null) putJsonObject("result") {
                result(this, fit)
                if (sideFits != null) putJsonObject("sides") { for ((side, f) in sideFits) putJsonObject(side.key) { result(this, f) } }
            }
            // the lines the phone's test-sound server wrote (address, requests served and refused), pulled out of the log
            put("serving_log", strs(events.filter { SERVING_LINE.containsMatchIn(it) }))
            put("measurement_record", measurementRecord(ctx, session, events))
            put("events", strs(events))
            // the whole saved session (the room-eq-session-4 record), so this file imports again as the full session
            if (session != null) put(SessionFile.EXPORT_RECORD_KEY, Json.parseToJsonElement(SessionFile.encode(session)))
            else put(SessionFile.EXPORT_NO_SESSION_KEY, true)
        }
        // addresses, the MA host and the test-sound token never leave the phone in a shared export
        val red = ExportRedactor(ctx.connectionEvents + events + listOfNotNull(ctx.lastError, ctx.stimulusSweepUrl, ctx.stimulusPinkUrl, ctx.stimulusSweepM6Url.ifEmpty { null }) + (session?.log ?: emptyList()),
            maUrls = listOf(ctx.maUrl))
        val fullKeys = setOf("connection", "serving_log", "measurement_record", "events", "last_error")
        val stim = o["stimuli"] as? JsonObject
        val record = o[SessionFile.EXPORT_RECORD_KEY] as? JsonObject
        val safe = red.json(o, fullKeys, skipKeys = setOf("phone", "ma_server", "app", "stimuli", SessionFile.EXPORT_RECORD_KEY))
        val safeStim = stim?.let { st -> JsonObject(st.mapValues { (k, v) -> if (k in setOf("sweep", "pink", "sweep_m6db") && v is JsonPrimitive && v.isString) JsonPrimitive(red.text(v.content)) else v }) }
        // the embedded record: addresses, the MA host and the token path leave its log and events like everything else; its packed curve data is not touched
        val safeRecord = record?.let { red.record(it, skipKeys = setOf("phone", "ma_server", "app")) }
        return JsonObject(safe + listOfNotNull(safeStim?.let { "stimuli" to it }, safeRecord?.let { SessionFile.EXPORT_RECORD_KEY to it })).toString()
    }

    /** The `comparison` section: the file's records plus the plain-words lines of each level match and run. */
    fun comparisonJson(s: SavedSession): JsonObject = comparisonJson(s.levelMatches, s.comparisons)

    /** The newest [LEVEL_MATCH_ATTEMPTS_KEPT] level-match attempts of [session] and [pending] (one per start time), oldest first. */
    fun attemptsOf(session: SavedSession?, pending: List<LevelMatchRecord>): List<LevelMatchRecord> {
        val all = ArrayList<LevelMatchRecord>()
        session?.levelMatches?.forEach { all.addAttempt(it) }
        pending.forEach { all.addAttempt(it) }
        return all
    }

    fun comparisonJson(levelMatches: List<LevelMatchRecord>, runs: List<ComparisonRunRecord>): JsonObject = SessionFile.noNonFinite(buildJsonObject {
        put("level_matches", buildJsonArray { levelMatches.forEach { add(ComparisonJson.levelMatch(it)) } })
        put("level_match_lines", buildJsonArray { levelMatches.forEach { add(JsonPrimitive(it.logLine())) } })
        put("runs", buildJsonArray { runs.forEach { add(ComparisonJson.run(it)) } })
    }) as JsonObject

    /**
     * An export of the level-match attempts alone, for the dialog of an attempt that failed: works with no session, no spot and no fit. Same
     * `comparison` section as a session export, plus the lines of [events].
     */
    fun levelMatchAttempts(appVersion: String, phone: String, speaker: String, attempts: List<LevelMatchRecord>, events: List<String>, maServer: String = "", maUrl: String = ""): String {
        val o = SessionFile.noNonFinite(buildJsonObject {
            put("format", "room-eq-level-match-attempts-1")
            put("app", appVersion); put("phone", phone); put("speaker", speaker)
            if (maServer.isNotEmpty()) put("ma_server", maServer)
            put("comparison", comparisonJson(attempts.takeLast(LEVEL_MATCH_ATTEMPTS_KEPT), emptyList()))
            put("events", strs(events))
        }) as JsonObject
        // the same redaction as a session export: the log lines carry the phone and peer addresses, the Music Assistant host and the test-sound path
        val red = ExportRedactor(events, maUrls = listOf(maUrl))
        return red.json(o, fullKeys = setOf("events"), skipKeys = setOf("app", "phone", "ma_server")).toString()
    }

    private val SERVING_LINE = Regex("""\bTest sounds[: ]""")

    /**
     * Where the measurement part of this export came from and what it lacks. A new session's export is made from the live
     * record. A reopened saved session's is made from the file, so anything the file never stored is listed in `missing` in plain words
     * (files saved before 0.3.1 lost their log when they were reopened).
     */
    private fun measurementRecord(ctx: Context, session: SavedSession?, events: List<String>): JsonObject = buildJsonObject {
        put("source", if (ctx.reopened) "saved session, reopened" else "live session")
        if (session == null) return@buildJsonObject
        put("stored_log_lines", session.log.size)
        if (!ctx.reopened) { put("missing", JsonArray(emptyList())); return@buildJsonObject }
        val missing = ArrayList<String>()
        if (events.none { it.contains("Level check") || (it.contains(" Spot ") && it.contains("done")) }) missing += "the measurement log (the file holds no lines from the measurement; an earlier version replaced them when the session was reopened)"
        if (session.streamLine == null) missing += "the stream check (what Music Assistant reported about the test sound)"
        if (session.cal == null) missing += "the microphone calibration (none was stored with the session)"
        if (events.none { SERVING_LINE.containsMatchIn(it) }) missing += "the test-sound server lines (address, requests served and refused)"
        if (session.sampleRate == null) missing += "the sample rates (the session was saved before 0.3.1: measured at 48 kHz)"
        put("missing", strs(missing))
    }

    /** The fields of one fit outcome (mono / Combined: the result; Individual: each side under result.sides). */
    private fun result(o: kotlinx.serialization.json.JsonObjectBuilder, fit: FitOutcome) = with(o) {
                val c = fit.combined
                c.snrDb?.let { put("combined_snr_db", curve(c.freqHz, it)) }
                fit.exclusionNote?.let { put("excluded_from_fit", it) }
                put("kind", fit.kind.name)
                put("used_positions", strs(c.usedPositions)); put("outlier_positions", strs(c.outlierPositions))
                put("remeasure_mlp", c.remeasureMlp); put("remeasure_reasons", strs(c.remeasureReasons))
                put("combine_warnings", strs(c.warnings))
                put("combined", curve(c.freqHz, c.levelDb)); put("spread_db", curve(c.freqHz, c.spreadDb))
                put("smoothed", curve(fit.freqHz, fit.smoothedDb)); put("target", curve(fit.freqHz, fit.targetDb))
                put("eq", curve(fit.freqHz, fit.eqDb)); put("predicted", curve(fit.freqHz, fit.predictedDb))
                put("summed_eq_max_db", round(fit.summedEqMaxDb * 10000) / 10000); put("max_boost_db", fit.maxBoostDb); put("max_cut_db", fit.maxCutDb)
                put("fit_range_hz", JsonArray(listOf(JsonPrimitive(r1(fit.fitLowHz)), JsonPrimitive(r1(fit.fitHighHz)))))
                put("residual_rms_db", r2(fit.residualRmsDb)); put("residual_max_db", r2(fit.residualMaxDb)); put("residual_min_db", r2(fit.residualMinDb))
                put("bands", bands(fit.bands)); put("previous_bands", bands(fit.previousBands))
                put("apo", fit.apo); put("notes", strs(fit.notes)); put("calibrated", fit.calibrated)
                put("flatness_db", fit.flatnessDb); put("align_range_hz", JsonArray(listOf(JsonPrimitive(fit.alignLowHz), JsonPrimitive(fit.alignHighHz))))
                put("align_shift_db", r2(fit.alignShiftDb)); put("manual_offset_db", fit.manualOffsetDb); put("target_level_db", r2(fit.targetLevelDb))
                put("target_level", fit.levelDescription()); put("used_position_count", fit.usedPositionCount)
                put("warnings", strs(fit.warnings))
                if (fit.durationMs > 0) put("duration_ms", fit.durationMs)
                fit.stoppedEarly?.let { put("stopped_early", it) }
                if (fit.option.isNotEmpty()) {
                    put("option", fit.option); put("structure", fit.structureLabel); put("weighted_rms_db", r2(fit.weightedRmsDb))
                    put("t60_ms", JsonArray(fit.t60Seconds.map { JsonPrimitive(round(it * 1000)) }))
                    put("n_vs_rms", SessionFile.table(fit.searchTable))
                    put("option_label", fit.optionLabel())
                    putJsonArray("alternatives") { for (a in fit.alternatives) add(buildJsonObject {
                            put("option", a.option); put("option_label", a.optionLabel()); put("structure", a.structureLabel); put("weighted_rms_db", r2(a.weightedRmsDb))
                            put("residual_rms_db", r2(a.residualRmsDb)); put("residual_max_db", r2(a.residualMaxDb)); put("residual_min_db", r2(a.residualMinDb))
                            put("summed_eq_max_db", round(a.summedEqMaxDb * 10000) / 10000)
                            put("bands", bands(a.bands)); put("t60_ms", JsonArray(a.t60Seconds.map { JsonPrimitive(round(it * 1000)) }))
                    }) }
                }
    }

    /**
     * The speaker's usable range {lf_hz, lf_minus6_hz, top_limit, from}. "combined" once there are two or more
     * spots (taken from the averaged response of the fit, or a plain combine of the spots): nulls move between spots, the roll-off
     * does not. "spot" = the only spot. Each spot's own range is in positions[i].quality / compression_check. Null with no spot.
     */
    fun judgedRangeJson(positions: List<PositionResult>, fit: FitOutcome?, s: SessionSettings): JsonObject? {
        val r = SessionMath.judgedRange(positions, fit?.combined, s) ?: return null
        return buildJsonObject {
            put("lf_hz", r1(r.first.lfHz))
            put("lf_minus6_hz", r1(r.first.lfMinus6Hz)); put("from", r.second)
            // no hf_hz / hf_minus6_hz: there is no top-end roll-off rule (user request); the top is judged up to the SNR and calibration limits
            put("top_limit", "none from the response: judged up to where the SNR is too low or the mic calibration ends")
        }
    }

    /** Per-position level data: per-frequency SNR, noise floor, the broadband figure (export only), distortion, compression, hint. */
    private fun quality(o: kotlinx.serialization.json.JsonObjectBuilder, p: PositionResult, s: SessionSettings, ctx: Context) = with(o) {
        put("pre_roll_s", p.preRollSec ?: 1.0)
        put("broadband_snr_db", r1(p.signalRmsDbfs - p.noiseRmsDbfs))
        p.response.snrDb?.let { put("snr_db", curve(p.response.freqHz, it)) }
        p.response.noiseFloorDb()?.let { put("noise_floor_db", curve(p.response.freqHz, it)) }
        if (p.analysisMs.isNotEmpty()) put("analysis_ms", buildJsonObject { p.analysisMs.forEach { (k, v) -> put(k, v) } })
        if (p.silences.isNotEmpty()) put("silent_stretch_s", JsonArray(p.silences.map { JsonPrimitive(r2(it.seconds)) }))
        // per sweep, the timing reference (found at, clock offset ppm, corrected) or the sound-level fallback
        if (p.timing.isNotEmpty()) put("timing", SessionFile.timingJson(p.timing))
        val q = SpotQuality.report(p, s, ctx.rangeHz, s.speakerName)
        put("level_warnings", strs(q.lines))
        q.hint?.let { put("volume_hint", it) }
        q.headroom?.let { h -> put("distortion_headroom_db", r1(h.first)); put("distortion_headroom_harmonic", h.second) }
        // the same ranges as the session file's positions[i].quality
        put("quality", SessionFile.qualityJson(p, s.distortionLimits, s.highPass))
        p.distortion?.let { d ->
            putJsonObject("distortion") {
                put("method", "Farina log-sweep harmonics, dB re the fundamental at f (Hk read at k*f, mic cal applied there); reported only >= ${app.roomeq.android.core.analysis.Distortion.BELOW_NOISE_MARGIN_DB.toInt()} dB above the noise floor")
                for (k in d.harmonics) putJsonObject("h$k") {
                    put("db", curve(d.freqHz, d.relativeDb(k)))
                    put("below_noise_hz", spans(d.freqHz) { d.status(k, it) == app.roomeq.android.core.analysis.HarmonicStatus.BELOW_NOISE })
                    put("out_of_range_hz", spans(d.freqHz) { d.status(k, it) == app.roomeq.android.core.analysis.HarmonicStatus.OUT_OF_RANGE })
                }
                put("thd_db", curve(d.freqHz, d.thdDb()))
                // judged against the 1-octave smoothed fundamental, inside the speaker's usable range only
                put("judged_against", "1-octave power-smoothed fundamental")
                put("judged_range_hz", JsonArray(listOf(JsonPrimitive(r1(q.judgedLoHz)), JsonPrimitive(r1(q.judgedHiHz)))))
                put("not_judged", "below ${r1(q.judgedLoHz)} Hz the speaker is rolling off; above ${r1(q.judgedHiHz)} Hz the fit range (mic calibration) ends; points below the noise are not judged either: shown, not judged")
                for (k in d.harmonics) putJsonObject("h${k}_judged") { put("db", curve(d.freqHz, d.judgedRelativeDb(k))) }
                put("warnings", JsonArray(q.distortionWarnings.map { w -> JsonPrimitive("H${w.k} > ${w.limitPct} %% at ${w.fromHz.toInt()}-${w.toHz.toInt()} Hz, max %.2f %% at %.0f Hz, %.0f %% of the range".format(java.util.Locale.US, w.maxPct, w.atHz, w.fraction * 100) + (if (w.risesWithLevel) " (rises sharply with level)" else "")) }))
                put("notes", JsonArray(q.distortionNotes.map { n -> JsonPrimitive(SpotQuality.noteText(n) + " (H2 > ${n.limitPct} %% at ${n.fromHz.toInt()}-${n.toHz.toInt()} Hz)".format(java.util.Locale.US)) }))
            }
        }
    }

    /** The compression check is a result of the session (measured once, spot 1 sweeps 1, 1b, 1c), written once at the root of the export. */
    private fun compressionCheck(o: kotlinx.serialization.json.JsonObjectBuilder, c: app.roomeq.android.core.analysis.CompressionResult, ctx: Context) = with(o) {
        putJsonObject("compression_check") {
                put("fired", c.fired); put("max_shape_change_db", r2(c.maxAbsDb)); if (c.atHz.isFinite()) put("at_hz", round(c.atHz))
                // max_shape_change_db is the worst DROP (full-level sweep below the quiet one), not the largest |change|
                c.worstDropText()?.let { put("worst_drop", it) }
                if (c.judgedLoHz.isFinite()) {
                    put("judged_range_hz", JsonArray(listOf(JsonPrimitive(r1(c.judgedLoHz)), JsonPrimitive(r1(c.judgedHiHz)))))
                    c.rangeText()?.let { put("judged_range_text", it) }
                    if (c.marginAtWorstDb.isFinite()) put("margin_at_worst_drop_db", r2(c.marginAtWorstDb))
                    if (c.worstMarginDb.isFinite()) put("worst_margin_db", r2(c.worstMarginDb))
                } else if (c.beforeRangeRule) put("range_note", app.roomeq.android.core.analysis.CompressionResult.BEFORE_RANGE_RULE_TEXT)
                put("points_compared", c.compared); put("step_db", c.stepDb); put("limit_db", c.limitDb)
                put("diff_db", curve(c.freqHz, c.diffDb))
                // the decision and the repeat sweep's difference (|sweep 1 - sweep 1b|, 1/3-octave smoothed)
                put("decision", c.status.key); put("decision_text", c.decisionText())
                c.repeatDb?.let { put("repeat_db", curve(c.freqHz, it)) }
                if (c.maxRepeatDb.isFinite()) put("max_repeat_db", r2(c.maxRepeatDb))
                ctx.compressionChoice?.let { put("choice", it) }
        }
    }

    /**
     * The session tree: the root (the one raw measurement), each curve (target, fit settings that matter, its fits, the chosen one,
     * whether it is on the speaker) and its refine passes, in the order they chain.
     */
    fun tree(s: SavedSession): JsonObject {
        s.syncTree()
        fun oneFit(f: StoredFit) = buildJsonObject {
            put("id", f.id); put("option", f.option); put("filters", f.bands.size); put("max_boost_db", f.params.settings.maxBoostDb); put("max_cut_db", f.params.settings.maxCutDb)
            put("summed_eq_max_db", round(f.summedEqMaxDb * 10000) / 10000); put("rms_db", r2(f.residualRmsDb)); put("max_db", r2(f.residualMaxDb))
            put("spot_ids", JsonArray(f.params.spotIds.map { JsonPrimitive(it) })); put("bands", bands(f.bands))
        }
        /** [StoredFit.option]/bands are the fit's first choice (fewest filters, peaks within the first limit); the node's chosen choice is
         *  written next to it with exactly the bands Apply writes for it ([StoredFit.eqFor]); an Individual fit has both sides. */
        fun fitJ(f: StoredFit, node: TreeNode) = buildJsonObject {
            oneFit(f).forEach { (k, v) -> put(k, v) }
            f.right?.let { r -> putJsonObject("sides") { put("L", oneFit(f)); put("R", oneFit(r)) } }
            if (f.sideGainDb.isNotEmpty()) put("side_gain_db", buildJsonObject { f.sideGainDb.toSortedMap().forEach { (k, v) -> put(k.key, v) } })
            if (node.chosenFitId == f.id || (node.chosenFitId == null && s.fitsOf(node.id).lastOrNull() == f)) {
                val key = node.chosenOption ?: f.option
                put("chosen_option", key); eqJson(this, f.eqFor(key), "chosen")
            }
        }
        /** The Apply that put [n] on the speaker last (fit, choice, time and exactly the bands written), or nothing when it never was. */
        fun appliedJ(n: TreeNode, o: kotlinx.serialization.json.JsonObjectBuilder) {
            val e = s.events.lastOrNull { it.type == SavedSession.EVENT_APPLY && s.nodeOfFit(it.fitId)?.id == n.id } ?: return
            val f = s.fits.firstOrNull { it.id == e.fitId } ?: return
            o.putJsonObject("last_apply") {
                put("fit", f.id); put("at_ms", e.atMs); put("option", e.option ?: f.option)
                eqJson(this, f.eqFor(e.option ?: f.option), "applied")
                put("undone", s.appliedNodeId != n.id)
            }
        }
        return buildJsonObject {
            putJsonObject("root") {
                put("spots", s.spotIds().size); put("kind", if (s.rootIsLegacyRefine) "legacy_refine" else "raw")
                put("measured_with", buildJsonObject {
                    put("volume", s.volumeText); put("mode", s.settings.mode.name)
                    put("highpass", s.settings.highPass?.let { SessionFile.highPassJson(it, s.settings.eqRateHz) } ?: JsonPrimitive("off"))
                    put("other_eq", s.settings.otherEq.key)
                })
                put("compression_check", s.compressionCheck != null || s.positions.any { it.compression != null })
            }
            put("applied_node", s.appliedNodeId?.let { JsonPrimitive(it) } ?: JsonPrimitive("none"))
            putJsonArray("curves") {
                for (c in s.curves) add(buildJsonObject {
                    put("id", c.id); put("name", c.name); put("target", c.targetName); put("legacy", c.legacy)
                    if (c.settings.targetImportText != null) put("target_import_lines", c.settings.targetImportText!!.lines().size)
                    put("max_boost_db", c.settings.maxBoostDb); put("max_cut_db", c.settings.maxCutDb); put("max_filters", c.settings.maxFilters); put("flatness_db", c.settings.flatnessDb)
                    put("display_name", s.displayName(c)); c.customName?.let { put("custom_name", it) }
                    if (s.channelMode == ChannelMode.INDIVIDUAL) { put("max_filters_per_side", c.settings.maxFilters); put("match_side_levels", c.settings.matchSideLevels) }
                    c.chosenFitId?.let { put("chosen_fit", it) }; c.chosenOption?.let { put("chosen_option", it) }
                    put("on_speaker", s.appliedNodeId == c.id)
                    appliedJ(c, this)
                    putJsonArray("fits") { s.fitsOf(c.id).forEach { add(fitJ(it, c)) } }
                    putJsonArray("passes") { for (p in s.passesOf(c.id)) add(buildJsonObject {
                        put("id", p.id); put("spots", p.positions.map { it.spotId }.distinct().size); put("applied_bands", bands(p.appliedBands))
                        p.appliedRight?.let { put("applied_right", bands(it)) }
                        put("measured_with", buildJsonObject { put("volume", p.conditions.volumeText); put("other_eq", p.conditions.otherEq.key) })
                        p.chosenFitId?.let { put("chosen_fit", it) }; p.chosenOption?.let { put("chosen_option", it) }
                        put("on_speaker", s.appliedNodeId == p.id)
                        appliedJ(p, this)
                        putJsonArray("fits") { s.fitsOf(p.id).forEach { add(fitJ(it, p)) } }
                    }) }
                })
            }
        }
    }

    /** Spans (Hz) of the grid where [pred] holds. */
    private fun spans(f: DoubleArray, pred: (Int) -> Boolean): JsonElement {
        val out = ArrayList<JsonElement>()
        var a = -1
        for (i in f.indices) {
            if (pred(i) && a < 0) a = i
            if (!pred(i) && a >= 0) { out.add(JsonArray(listOf(JsonPrimitive(r1(f[a])), JsonPrimitive(r1(f[i - 1]))))); a = -1 }
        }
        if (a >= 0) out.add(JsonArray(listOf(JsonPrimitive(r1(f[a])), JsonPrimitive(r1(f.last()))))) 
        return JsonArray(out)
    }

    /** An EQ as \"<prefix>_bands\" (mono) or \"<prefix>_sides\" {L, R} with each side's bands and gain, plus its filter count per side. */
    private fun eqJson(o: kotlinx.serialization.json.JsonObjectBuilder, e: AppEq, prefix: String) = with(o) {
        if (!e.stereo) { put("${prefix}_bands", bands(e.bands)); put("${prefix}_filters", e.bands.size); return@with }
        put("${prefix}_sides", buildJsonObject { for (side in Side.entries) put(side.key, buildJsonObject {
            put("filters", e.side(side).size); put("gain_db", e.gain(side)); put("bands", bands(e.side(side)))
        }) })
    }

    fun bands(b: List<Band>): JsonElement = JsonArray(b.sortedByFrequency().map { x ->
        buildJsonObject { put("type", x.type.maName); put("f", x.frequency); put("gain", x.gain); put("q", x.q); put("on", x.enabled) }
    })

    private fun curve(f: DoubleArray, db: DoubleArray): JsonElement {
        val ok = f.indices.filter { db[it].isFinite() && db[it] > -250 }
        if (ok.size < 2) return JsonArray(emptyList())
        val (g, v) = SessionMath.decimate(ok.map { f[it] }.toDoubleArray(), ok.map { db[it] }.toDoubleArray())
        return JsonArray(g.indices.map { JsonArray(listOf(JsonPrimitive(r1(g[it]).let { x -> if (g[it] >= 100) round(g[it]) else x }), JsonPrimitive(r1(v[it])))) })
    }

    private fun strs(l: List<String>) = JsonArray(l.map { JsonPrimitive(it) })
    private fun r1(x: Double) = round(x * 10) / 10
    private fun r2(x: Double) = round(x * 100) / 100
}
