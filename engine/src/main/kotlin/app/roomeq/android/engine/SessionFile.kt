package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.DistortionLimits
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.SpotResult
import app.roomeq.android.core.analysis.SweepFlag
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.LegacyRate
import app.roomeq.android.core.fit.sortedByFrequency
import app.roomeq.android.core.target.LegacyNames
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ma.SwitchedOffFilter
import app.roomeq.android.core.fit.BandType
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.util.Base64

/**
 * The file and the on-phone record of a saved session are the same text: versioned JSON, format "room-eq-session-4" (v0.2.9: the session
 * tree: root = the raw spots and the compression check, then curves, each with its fits, events and refine passes). Files of format
 * "room-eq-session-3" (v0.2.5-v0.2.8: one flat list of spots, fits and events) and "room-eq-session-2" (v0.2.3-v0.2.4) still open: v3 is
 * migrated into the tree on load (see [migrate]), v2 has no distortion or compression data ([SavedSession.olderFormatNote] says so).
 */
class SessionFileException(message: String) : Exception(message)

object SessionFile {
    const val FORMAT = "room-eq-session-4"
    const val V3_FORMAT = "room-eq-session-3"
    const val V2_FORMAT = "room-eq-session-2"
    private val READABLE = setOf(FORMAT, V3_FORMAT, V2_FORMAT)
    const val OLD_FORMAT = "room-eq-session-1"

    /**
     * The key under which an export ([SessionExport.build], format [OLD_FORMAT]) carries the whole saved session: the [FORMAT] record as a nested
     * object. Only exports made from a saved session have it. An export without it (every one made before this key existed) is the old
     * low-resolution export and is refused with [OLD_FORMAT_MESSAGE].
     */
    const val EXPORT_RECORD_KEY = "session_record"

    /** Set to true in an export made before any spot was kept: there was no saved session to embed, so it can only be read, not imported. */
    const val EXPORT_NO_SESSION_KEY = "no_saved_session"

    /** Shown when an export that holds no saved session ([EXPORT_NO_SESSION_KEY]) is imported. */
    const val NO_SESSION_MESSAGE =
        "This export was made before any spot was measured, so it holds no session to import. It is a report for reading only."

    /**
     * Keys whose string value is packed doubles ([packDoubles]), at any depth of a session record; the export redactor leaves these alone,
     * because base64 can contain "/s/" or a word equal to a host name. Every key that [encode] writes a packed array under must be here:
     * SessionFilePackedKeysTest walks the encoded fixtures and fails on a packed string under any other key.
     */
    val PACKED_KEYS: Set<String> = setOf("f", "fund", "snr", "repeat", "nf", "l", "freq_hz", "diff", "db", "harm", "noise")

    /** Shown when an old "Copy session export" is imported: refused (it only has 1/12-octave curves, too coarse to fit). */
    const val OLD_FORMAT_MESSAGE =
        "This is an old room-eq-session-1 export. It holds only low-resolution (1/12-oct) curves, for viewing: it can't be re-fitted. " +
            "Measure again to fit (new sessions are saved on the phone and can be exported as $FORMAT files)."

    private val json = Json { ignoreUnknownKeys = true }

    // ------------------------------------------------------------------ arrays: exact IEEE doubles, big-endian, base64

    fun packDoubles(a: DoubleArray): String {
        val b = ByteBuffer.allocate(a.size * 8)
        for (d in a) b.putDouble(d)
        return Base64.getEncoder().withoutPadding().encodeToString(b.array())
    }

    fun unpackDoubles(s: String): DoubleArray {
        val bytes = Base64.getDecoder().decode(s)
        require(bytes.size % 8 == 0) { "curve data is not a whole number of values" }
        val b = ByteBuffer.wrap(bytes)
        return DoubleArray(bytes.size / 8) { b.getDouble() }
    }

    // ------------------------------------------------------------------ encode

    fun encode(s: SavedSession): String = noNonFinite(buildJsonObject {
        s.syncTree()
        put("format", FORMAT)
        // v0.3.7: the distortion judging rule in force when this was saved (the file is judged again with the current rule on opening)
        put("distortion_rule", app.roomeq.android.core.analysis.Distortion.RULE_VERSION)
        put("id", s.id); put("created_ms", s.createdAtMs); put("updated_ms", s.updatedAtMs)
        put("app", s.appVersion); s.appVersionCode?.let { put("app_version_code", it) }
        put("player_id", s.playerId); put("speaker", s.speakerName); put("volume", s.volumeText)
        put("kind", s.kind.name); put("status", s.status.name)
        put("phone", s.phone); put("capture", s.captureInfo); put("ma_server", s.maServer)
        if (s.stimuliSha256.isNotEmpty()) put("stimuli_sha256", buildJsonObject { s.stimuliSha256.toSortedMap().forEach { (k, v) -> put(k, v) } })
        s.sampleRate?.let { put("sample_rate", rateJson(it)) }
        // v0.3.1 (additive): mono | combined | individual, Music Assistant's output_channels and the user's layout answer
        put("channel_mode", s.channelMode.key)
        s.outputChannels?.let { put("output_channels", it) }
        s.speakerLayout?.let { put("speaker_layout", it) }
        s.sideCheck?.let { put("side_check", sideCheckJson(it)) }
        // a header for the Sessions list: readable without decoding a curve
        put("summary", buildJsonObject {
            put("positions", s.positions.size); put("fits", s.fits.size); put("applied", s.applied)
            // for the list card: which option the last Apply wrote (key and words); absent in older files
            if (s.applied) s.events.lastOrNull { it.type == SavedSession.EVENT_APPLY }?.let { e ->
                e.option?.let { put("applied_option", it) }
                if (e.detail.startsWith("applied ") && e.detail.contains(": ")) put("applied_label", e.detail.removePrefix("applied ").substringBefore(": "))
            }
            put("target", s.fits.lastOrNull()?.params?.settings?.target?.name ?: s.settings.target.name)
            put("curves", s.curves.size); s.appliedNodeId?.let { put("applied_node", it) }
            // v0.3.1: when the node on the speaker was applied (the main screen marks the newest one per speaker "On speaker")
            s.appliedNodeId?.let { n -> s.appliedEventOf(n)?.let { put("applied_at_ms", it.atMs) } }
        })
        put("settings", settings(s.settings))
        s.cal?.let { c ->
            put("calibration", buildJsonObject {
                put("name", c.name ?: ""); put("header_lines", strs(c.headerLines))
                c.sensFactorDb?.let { put("sens_factor_db", it) }
                put("freq_hz", packDoubles(c.freqHz)); put("db", packDoubles(c.db))
            })
        }
        // v0.2.8 (additive): what was done with the speaker's other EQ (session level; each position has its own copy)
        s.otherEqState?.let { put("other_eq", otherEqJson(it)) }
        s.dspDuring?.let { put("dsp_during", it) }
        s.ourIndexDuring?.let { put("our_index_during", it) }
        put("our_filter_switched_off", s.ourFilterSwitchedOff)
        s.currentBands?.let { put("current_bands", bands(it)) }
        s.levelCheck?.let { l -> put("level_check", buildJsonObject {
            put("noise_rms_dbfs", l.noiseRmsDbfs); put("peak_dbfs", l.peakDbfs); put("clipped", l.clippedSamples); put("rate", l.sampleRate); put("warnings", strs(l.warnings))
        }) }
        s.spl?.let { put("spl", it.toJson()) }
        s.measureAnyway?.let { put("measure_anyway", it) }
        s.streamLine?.let { put("stream", it) }
        // v0.2.9: the root (the one raw measurement: its spots and the session's compression check), then the curves
        put("root", buildJsonObject {
            put("positions", buildJsonArray { s.positions.forEach { add(position(it, s.settings.distortionLimits)) } })
            (s.compressionCheck ?: s.positions.firstNotNullOfOrNull { p -> p.compression?.let { c -> CompressionCheck(c, p.quietSweep, p.repeatSweep) } })?.let { put("compression", compressionCheckJson(it)) }
            if (s.rootIsLegacyRefine) put("legacy_refine", true)
            // v0.3.1 Individual: the compression check of each side
            if (s.compressionBySide.isNotEmpty()) put("compression_sides", buildJsonObject { s.compressionBySide.forEach { (side, k) -> put(side.key, compressionCheckJson(k)) } })
        })
        put("curves", buildJsonArray { s.curves.forEach { c -> add(curveJson(s, c)) } })
        // events that belong to no node (the stale guard, the compression choice, ...)
        put("events", buildJsonArray { s.events.filter { s.nodeOfEvent(it) == null }.forEach { add(eventJson(it)) } })
        put("log", strs(s.log))
        // v0.4 (additive): level matches and A/B / blind ABX runs; absent when there are none (older files read as none)
        if (s.levelMatches.isNotEmpty() || s.comparisons.isNotEmpty()) put("comparison", ComparisonJson.section(s.levelMatches, s.comparisons))
    }).toString()

    /**
     * v0.2.7: a number that is NaN or infinite is written as null, never as a bare NaN (not valid JSON). The packed arrays
     * ([packDoubles]) are base64 text, so a NaN inside them (a harmonic above the reported range: "no value") is valid JSON
     * and reads back exactly; this covers every plain number field.
     */
    internal fun noNonFinite(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { noNonFinite(it.value) })
        is JsonArray -> JsonArray(e.map { noNonFinite(it) })
        is JsonPrimitive -> if (!e.isString && e !is JsonNull && (e.content == "NaN" || e.content.endsWith("Infinity"))) JsonNull else e
    }

    private fun strs(l: List<String>) = JsonArray(l.map { JsonPrimitive(it) })

    private fun bands(b: List<Band>): JsonElement = JsonArray(b.sortedByFrequency().map { x ->
        buildJsonObject { put("type", x.type.maName); put("f", x.frequency); put("gain", x.gain); put("q", x.q); put("on", x.enabled) }
    })

    private fun settings(s: SessionSettings) = buildJsonObject {
        put("player_id", s.playerId); put("speaker", s.speakerName)
        put("target", s.target.name); s.targetImportText?.let { put("target_import_text", it) }
        put("mode", s.mode.name); put("sweeps_per_spot", s.sweepsPerSpot); put("moving_mic_s", s.movingMicSeconds)
        put("combine", s.combineMode.name); put("mlp_weight", s.mlpWeight); put("max_filters", s.maxFilters); put("max_boost_db", s.maxBoostDb)
        put("refine_max_new_filters", s.refineMaxNewFilters); put("nudge_pause_ms", s.nudgePauseMs)
        put("flatness_db", s.flatnessDb); put("align_low_hz", s.alignLowHz); put("align_high_hz", s.alignHighHz)
        put("level_offset_db", s.levelOffsetDb); put("smoothing_scale", s.smoothingScale)
        put("allow_low_shelf", s.allowLowShelf); put("allow_high_shelf", s.allowHighShelf)
        put("shelf_max_cut_db", s.shelfMaxCutDb); put("shelf_max_boost_db", s.shelfMaxBoostDb)
        put("narrow_bass", s.narrowBass); put("rms_tolerance_db", s.rmsToleranceDb)
        put("peak_allow_db", s.peakAllowDb); s.peakAllowGoalDb?.let { put("peak_allow_goal_db", it) }
        put("dist_h2_pct", s.distH2Pct); put("dist_h3_pct", s.distH3Pct); put("dist_h45_pct", s.distH45Pct)
        s.fitTimeLimitSec?.let { put("fit_time_limit_s", it) }
        // v0.2.8 (additive): the protective high-pass every spot was measured with; absent = none (older files)
        s.highPass?.let { put("highpass", highPassJson(it, s.eqRateHz)) }
        // the sample rate every EQ calculation of the session runs at; absent (older files) = the rate of the high-pass, else LegacyRate
        put("eq_rate_hz", s.eqRateHz)
        // v0.2.8 (additive): "off" | "keep"; an older file has none and is read as "keep"
        put("other_eq", s.otherEq.key); put("adopt_user_high_pass", s.adoptUserHighPass)
        // v0.3.1 (additive): the level-match switch of an Individual curve; absent = off
        if (s.matchSideLevels) put("match_side_levels", true)
    }

    /** v0.3.1: the side check after the first Individual spot (section 3 of the stereo design). */
    fun sideCheckJson(c: SideCheck) = buildJsonObject {
        put("result", c.kind.key); c.quietSide?.let { put("quiet_side", it.key) }
        put("level_diff_db", Math.round(c.levelDiffDb * 100) / 100.0); put("max_shape_diff_db", Math.round(c.maxShapeDiffDb * 100) / 100.0)
        put("repeat_db", Math.round(c.repeatDb * 100) / 100.0); put("lo_hz", c.loHz); put("hi_hz", c.hiHz)
        c.text()?.let { put("text", it) }
    }

    private fun readSideCheck(o: JsonObject?): SideCheck? {
        o ?: return null
        val kind = SideCheck.Kind.entries.firstOrNull { it.key == o.str("result") } ?: return null
        return SideCheck(kind, Side.of(o.str("quiet_side")), o.optDbl("level_diff_db") ?: Double.NaN, o.optDbl("max_shape_diff_db") ?: Double.NaN,
            o.optDbl("repeat_db") ?: Double.NaN, o.optDbl("lo_hz") ?: SideCheck.LO_HZ, o.optDbl("hi_hz") ?: SideCheck.HI_HZ)
    }

    private fun gainJson(g: Map<Side, Double>) = buildJsonObject { g.toSortedMap().forEach { (k, v) -> put(k.key, v) } }
    private fun readGain(o: JsonObject?): Map<Side, Double> = o?.entries?.mapNotNull { (k, v) -> Side.of(k)?.let { s -> (v as? JsonPrimitive)?.doubleOrNull?.let { s to it } } }?.toMap() ?: emptyMap()

    /** v0.2.8: {mode, filters_switched_off:[{index,type,hash,description}], filters_kept:[...], chain:[...], gains:[...]}. */
    fun otherEqJson(e: OtherEqState) = buildJsonObject {
        put("mode", e.mode.key)
        put("filters_switched_off", filtersJson(e.switchedOff))
        if (e.kept.isNotEmpty()) put("filters_kept", filtersJson(e.kept))
        put("chain", strs(e.activeChain)); put("gains", strs(e.gains))
    }

    private fun filtersJson(l: List<SwitchedOffFilter>) = buildJsonArray {
        l.forEach { f -> add(buildJsonObject { put("index", f.index); put("type", f.type); put("hash", f.hash); put("description", f.description) }) }
    }

    private fun readFilters(a: JsonElement?): List<SwitchedOffFilter> = (a as? JsonArray)?.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        SwitchedOffFilter((o["index"] as? JsonPrimitive)?.intOrNull ?: -1, o.str("type") ?: return@mapNotNull null, o.str("hash") ?: return@mapNotNull null, o.str("description") ?: "")
    } ?: emptyList()

    private fun readOtherEq(o: JsonObject?): OtherEqState? {
        if (o == null) return null
        val mode = OtherEqMode.of(o.str("mode")) ?: return null
        return OtherEqState(mode, readFilters(o["filters_switched_off"]), o.strList("chain"), o.strList("gains"), readFilters(o["filters_kept"]))
    }

    /** v0.2.8: {type, mode, slope_db_oct, freq_hz, rate_hz}: Music Assistant's high_low_pass filter and the sample rate the model used. */
    fun highPassJson(h: HighPass, rateHz: Double?) = buildJsonObject {
        put("type", "high_low_pass"); put("mode", "high_pass"); put("slope_db_oct", h.slopeDb); put("freq_hz", h.frequencyHz); rateHz?.let { put("rate_hz", it) }
    }

    private fun readHighPass(o: JsonObject?): HighPass? {
        if (o == null) return null
        val slope = (o["slope_db_oct"] as? JsonPrimitive)?.intOrNull ?: return null
        val f = (o["freq_hz"] as? JsonPrimitive)?.doubleOrNull ?: return null
        return runCatching { HighPass(slope, f) }.getOrNull()
    }

    private fun response(r: FrequencyResponse) = buildJsonObject {
        put("f", packDoubles(r.freqHz)); put("l", packDoubles(r.levelDb)); r.snrDb?.let { put("snr", packDoubles(it)) }
    }

    private fun position(p: PositionResult, limits: DistortionLimits) = buildJsonObject {
        put("name", p.name); put("mlp", p.isMlp); put("mode", p.mode.name)
        p.side?.let { put("side", it.key) }
        put("response", response(p.response))
        put("sweeps", buildJsonArray { p.sweeps.forEach { add(response(it)) } })
        p.spot?.let { sp -> put("spot", buildJsonObject {
            put("response", response(sp.response)); put("used", JsonArray(sp.usedIndices.map { JsonPrimitive(it) }))
            put("flags", JsonArray(sp.flags.map { f -> strs(f.map { it.name }) })); put("usable", sp.usable); put("warnings", strs(sp.warnings))
        }) }
        put("warnings", strs(p.warnings))
        // v0.2.8 (additive): the high-pass this position was measured with; absent = none
        p.highPass?.let { put("highpass", highPassJson(it, null)) }
        p.otherEq?.let { put("other_eq", otherEqJson(it)) }
        put("peak_dbfs", p.peakDbfs); put("clipped", p.clippedSamples); put("noise_rms_dbfs", p.noiseRmsDbfs); put("signal_rms_dbfs", p.signalRmsDbfs)
        p.latencyMs?.let { put("latency_ms", it) }
        p.preRollSec?.let { put("pre_roll_s", it) }
        p.distortion?.let { d -> put("distortion", buildJsonObject {
            put("f", packDoubles(d.freqHz)); put("fund", packDoubles(d.fundamentalDb))
            put("harm", JsonArray(d.harmonicDb.map { JsonPrimitive(packDoubles(it)) })); put("noise", JsonArray(d.noiseDb.map { JsonPrimitive(packDoubles(it)) }))
        }) }
        p.quietDistortion?.let { d -> put("distortion_quiet", buildJsonObject {
            put("f", packDoubles(d.freqHz)); put("fund", packDoubles(d.fundamentalDb))
            put("harm", JsonArray(d.harmonicDb.take(1).map { JsonPrimitive(packDoubles(it)) })); put("noise", JsonArray(d.noiseDb.take(1).map { JsonPrimitive(packDoubles(it)) }))
        }) }
        if (p.silences.isNotEmpty()) put("silences", buildJsonArray { p.silences.forEach { x -> add(buildJsonObject { put("s", x.seconds); x.noiseFloorDb?.let { put("nf", packDoubles(it)) } }) } })
        if (p.analysisMs.isNotEmpty()) put("analysis_ms", buildJsonObject { p.analysisMs.forEach { (k, v) -> put(k, v) } })
        // v0.2.7 (additive): how each sweep was placed (timing reference + clock offset, or sound level)
        if (p.timing.isNotEmpty()) put("timing", timingJson(p.timing))
        // v0.2.7 (additive, computed from the data above and the distortion limits): where this spot's data is noisy or distorted
        put("quality", qualityJson(p, limits))
    }

    /** The ranges of [SpotQuality.ranges] as {lo_hz, hi_hz, kind (snr|h2|h3|h45), worst (dB for snr, % else), limit}, values to 1 decimal. */
    fun qualityJson(p: PositionResult, limits: DistortionLimits, highPass: app.roomeq.android.ma.HighPass? = null): JsonArray = buildJsonArray {
        SpotQuality.ranges(p, limits, highPass, includeNotes = true).forEach { r -> add(buildJsonObject {
            put("lo_hz", r1(r.loHz)); put("hi_hz", r1(r.hiHz)); put("kind", r.kind); put("worst", r1(r.worst)); put("limit", r1(r.limit))
            if (r.note) put("note", true)
        }) }
    }

    private fun r1(x: Double) = Math.round(x * 10) / 10.0

    /** v0.2.9: the compression check of the session (root level): the result, and its sweeps 1b and 1c. */
    private fun compressionCheckJson(k: CompressionCheck) = buildJsonObject {
        k.quietSweep?.let { put("quiet_sweep", response(it)) }
        k.repeatSweep?.let { put("repeat_sweep", response(it)) }
        put("result", compressionJson(k.result))
    }

    private fun compressionJson(c: CompressionResult) = buildJsonObject {
            put("f", packDoubles(c.freqHz)); put("diff", packDoubles(c.diffDb)); put("max_db", c.maxAbsDb)
            if (c.atHz.isFinite()) put("at_hz", c.atHz)
            put("compared", c.compared); put("step_db", c.stepDb); put("limit_db", c.limitDb)
            // v0.2.7 (additive): the decision, the repeat sweep's difference and why a check did not run
            put("status", c.status.key); c.note?.let { put("note", it) }
            c.repeatDb?.let { put("repeat", packDoubles(it)) }
            if (c.maxRepeatDb.isFinite()) put("max_repeat_db", c.maxRepeatDb)
            // v0.2.8 (additive): the range that was judged and the worst drop's margin; absent in older files (range rule did not exist)
            if (c.judgedLoHz.isFinite()) put("judged_lo_hz", c.judgedLoHz)
            if (c.judgedHiHz.isFinite()) put("judged_hi_hz", c.judgedHiHz)
            if (c.lfMinus6Hz.isFinite()) put("lf_minus6_hz", c.lfMinus6Hz)
            if (c.hfMinus6Hz.isFinite()) put("hf_minus6_hz", c.hfMinus6Hz)
            if (c.marginAtWorstDb.isFinite()) put("margin_at_worst_db", c.marginAtWorstDb)
            if (c.worstMarginDb.isFinite()) put("worst_margin_db", c.worstMarginDb)
            if (c.fitLowHz.isFinite()) put("fit_low_hz", c.fitLowHz)
            if (c.fitHighHz.isFinite()) put("fit_high_hz", c.fitHighHz)
        }

    private fun readCompressionCheck(o: JsonObject): CompressionCheck? {
        val c = (o["result"] as? JsonObject)?.let { readCompression(it) } ?: return null
        return CompressionCheck(c, (o["quiet_sweep"] as? JsonObject)?.let { readResponse(it) }, (o["repeat_sweep"] as? JsonObject)?.let { readResponse(it) })
    }

    private fun readCompression(c: JsonObject) = CompressionResult(unpackDoubles(c.str("f")!!), unpackDoubles(c.str("diff")!!), c.dbl("max_db"), c.optDbl("at_hz") ?: Double.NaN, c.int("compared"), c.dbl("step_db"), c.dbl("limit_db"),
                    repeatDb = c.str("repeat")?.let { unpackDoubles(it) },
                    // a v0.2.5/v0.2.6 file has no repeat sweep: it was never judged by the new rule
                    status = CompressionStatus.of(c.str("status")) ?: CompressionStatus.NOT_JUDGED, note = c.str("note"),
                    maxRepeatDb = c.optDbl("max_repeat_db") ?: Double.NaN,
                    judgedLoHz = c.optDbl("judged_lo_hz") ?: Double.NaN, judgedHiHz = c.optDbl("judged_hi_hz") ?: Double.NaN,
                    lfMinus6Hz = c.optDbl("lf_minus6_hz") ?: Double.NaN, hfMinus6Hz = c.optDbl("hf_minus6_hz") ?: Double.NaN,
                    marginAtWorstDb = c.optDbl("margin_at_worst_db") ?: Double.NaN, worstMarginDb = c.optDbl("worst_margin_db") ?: Double.NaN,
                    fitLowHz = c.optDbl("fit_low_hz") ?: Double.NaN, fitHighHz = c.optDbl("fit_high_hz") ?: Double.NaN)

    private fun fit(f: StoredFit): JsonObject = buildJsonObject {
        put("id", f.id); put("at_ms", f.atMs); put("kind", f.kind.name)
        put("settings", settings(f.params.settings)); put("positions", JsonArray(f.params.includedPositions.map { JsonPrimitive(it) }))
        put("bands", bands(f.bands)); put("previous_bands", bands(f.previousBands))
        put("summed_eq_max_db", f.summedEqMaxDb); put("fit_low_hz", f.fitLowHz); put("fit_high_hz", f.fitHighHz)
        put("rms", f.residualRmsDb); put("max", f.residualMaxDb); put("min", f.residualMinDb)
        put("notes", strs(f.notes)); put("warnings", strs(f.warnings)); put("apo", f.apo); put("calibrated", f.calibrated)
        if (f.option.isNotEmpty()) put("option", f.option)
        if (f.structureLabel.isNotEmpty()) put("structure", f.structureLabel)
        if (f.weightedRmsDb.isFinite()) put("weighted_rms", f.weightedRmsDb)
        if (f.table.isNotEmpty()) put("table", table(f.table))
        if (f.alternatives.isNotEmpty()) put("alternatives", buildJsonArray { f.alternatives.forEach { add(fit(it)) } })
        // v0.2.7 (additive): how long the fit took, and the note when it was ended early
        if (f.durationMs > 0) put("duration_ms", f.durationMs)
        f.stoppedEarly?.let { put("stopped_early", it) }
        // v0.3.1 Individual: this is the left side's fit; the right side's is nested whole, with the per-side gain
        f.side?.let { put("side", it.key) }
        f.right?.let { put("right", fit(it)) }
        if (f.sideGainDb.isNotEmpty()) put("side_gain_db", gainJson(f.sideGainDb))
    }

    fun table(t: List<SearchRow>): JsonElement = JsonArray(t.map { r ->
        buildJsonObject {
            put("structure", r.structure); put("n", r.n); put("weighted_rms", r.weightedRmsDb); put("rms", r.rmsDb)
            put("max", r.maxDb); put("min", r.minDb); put("summed_max", r.summedMaxDb)
            if (r.bands.isNotEmpty()) put("bands", SessionExport.bands(r.bands))
        }
    })

    private fun SavedSession.nodeOfEvent(e: SessionEvent): TreeNode? = e.fitId?.let { nodeOfFit(it) }

    private fun eventJson(e: SessionEvent) = buildJsonObject {
        put("at_ms", e.atMs); put("type", e.type); e.fitId?.let { put("fit", it) }; put("detail", e.detail); e.option?.let { put("option", it) }
    }

    private fun nodeJson(s: SavedSession, n: TreeNode, o: kotlinx.serialization.json.JsonObjectBuilder) = with(o) {
        put("id", n.id); put("at_ms", n.atMs)
        n.chosenFitId?.let { put("chosen_fit", it) }; n.chosenOption?.let { put("chosen_option", it) }
        put("fits", buildJsonArray { s.fits.filter { it.nodeId == n.id }.forEach { add(fit(it)) } })
        put("events", buildJsonArray { s.events.filter { s.nodeOfEvent(it)?.id == n.id }.forEach { add(eventJson(it)) } })
    }

    private fun curveJson(s: SavedSession, c: Curve) = buildJsonObject {
        put("name", c.name); put("legacy", c.legacy)
        c.customName?.let { put("custom_name", it) }
        put("target", c.settings.target.name); c.settings.targetImportText?.let { put("target_import_text", it) }
        put("settings", settings(c.settings))
        c.preset?.let { put("preset", it) }
        nodeJson(s, c, this)
        put("passes", buildJsonArray { s.passesOf(c.id).forEach { p -> add(buildJsonObject {
            put("curve", p.curveId)
            put("applied_bands", bands(p.appliedBands))
            p.appliedRight?.let { put("applied_right", bands(it)) }
            if (p.appliedGainDb.isNotEmpty()) put("applied_gain_db", gainJson(p.appliedGainDb))
            put("conditions", conditionsJson(p.conditions))
            put("positions", buildJsonArray { p.positions.forEach { add(position(it, s.settings.distortionLimits)) } })
            nodeJson(s, p, this)
        }) } })
    }

    private fun conditionsJson(c: SessionConditions) = buildJsonObject {
        put("volume", c.volumeText); c.highPass?.let { put("highpass", highPassJson(it, c.eqRateHz)) }; put("other_eq", c.otherEq.key)
    }

    private fun readConditions(o: JsonObject) = SessionConditions(
        o.str("volume") ?: "?", readHighPass(o["highpass"] as? JsonObject),
        ((o["highpass"] as? JsonObject)?.get("rate_hz") as? JsonPrimitive)?.doubleOrNull ?: LegacyRate.HZ, OtherEqMode.of(o.str("other_eq")) ?: OtherEqMode.KEEP,
    )

    // ------------------------------------------------------------------ decode

    /** Reads a session file or on-phone record. Refuses anything that is not [FORMAT]; the old export gets [OLD_FORMAT_MESSAGE]. */
    fun decode(text: String): SavedSession {
        val parsed = try { json.parseToJsonElement(text).jsonObject } catch (e: Exception) { throw SessionFileException("This is not a session file (not valid JSON).") }
        val o = recordOf(parsed)
        val fmt = o.str("format")
        when (fmt) {
            FORMAT, V3_FORMAT, V2_FORMAT -> {}
            OLD_FORMAT -> throw SessionFileException(if ((o[EXPORT_NO_SESSION_KEY] as? JsonPrimitive)?.booleanOrNull == true) NO_SESSION_MESSAGE else OLD_FORMAT_MESSAGE)
            null -> throw SessionFileException("This is not a Room EQ session file (no \"format\" field).")
            else -> throw SessionFileException("Unknown session format \"$fmt\" (this app reads $FORMAT). Update the app, or measure again.")
        }
        return try { read(o, fmt!!).also { it.readFormat = fmt!!; it.savedDistortionRule = (o["distortion_rule"] as? JsonPrimitive)?.intOrNull ?: 1 } } catch (e: SessionFileException) { throw e } catch (e: Exception) {
            throw SessionFileException("The session file is damaged or incomplete: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** The session record inside an export that carries one ([EXPORT_RECORD_KEY]); anything else as it is. */
    private fun recordOf(o: JsonObject): JsonObject =
        if (o.str("format") == OLD_FORMAT) (o[EXPORT_RECORD_KEY] as? JsonObject) ?: o else o

    /** The list row of a session record without decoding its curves; null when the text is not a readable session. */
    fun summary(text: String): SessionSummary? = runCatching {
        val o = recordOf(json.parseToJsonElement(text).jsonObject)
        if (o.str("format") !in READABLE) return null
        val sm = o["summary"]!!.jsonObject
        SessionSummary(
            o.str("id")!!, o.long("created_ms"), o.long("updated_ms"), o.str("speaker")!!, o.str("player_id")!!,
            MeasureKind.valueOf(o.str("kind")!!), SessionStatus.valueOf(o.str("status")!!),
            sm["positions"]!!.jsonPrimitive.intOrNull ?: 0, LegacyNames.migrate(sm.str("target") ?: "?"), sm["applied"]!!.jsonPrimitive.booleanOrNull == true,
            sm["fits"]!!.jsonPrimitive.intOrNull ?: 0, o.str("app") ?: "?",
            appliedOption = sm.str("applied_option")?.let { SessionMath.normaliseOption(it) },
            appliedLabel = sm.str("applied_label")?.let { LegacyNames.migrate(it) },
            curves = (sm["curves"] as? JsonPrimitive)?.intOrNull ?: (o["curves"] as? kotlinx.serialization.json.JsonArray)?.size,
            appliedAtMs = (sm["applied_at_ms"] as? JsonPrimitive)?.longOrNull,
        )
    }.getOrNull()

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.long(k: String) = this[k]!!.jsonPrimitive.longOrNull!!
    /** A number; null (how a NaN is written) reads as NaN. */
    private fun JsonObject.dbl(k: String) = this[k]!!.jsonPrimitive.let { if (it is JsonNull) Double.NaN else it.doubleOrNull!! }
    private fun JsonObject.int(k: String) = this[k]!!.jsonPrimitive.intOrNull!!
    private fun JsonObject.bool(k: String) = this[k]!!.jsonPrimitive.booleanOrNull!!
    private fun JsonObject.strList(k: String) = (this[k] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList()

    private fun read(o: JsonObject, fmt: String): SavedSession {
        val s = SavedSession(
            id = o.str("id")!!, createdAtMs = o.long("created_ms"), updatedAtMs = o.long("updated_ms"),
            appVersion = o.str("app") ?: "?", appVersionCode = (o["app_version_code"] as? JsonPrimitive)?.intOrNull,
            playerId = o.str("player_id")!!, speakerName = o.str("speaker")!!, volumeText = o.str("volume") ?: "?",
            kind = MeasureKind.valueOf(o.str("kind")!!), status = SessionStatus.valueOf(o.str("status")!!),
            settings = readSettings(o["settings"]!!.jsonObject),
        )
        s.phone = o.str("phone") ?: ""; s.captureInfo = o.str("capture") ?: ""; s.maServer = o.str("ma_server") ?: ""
        (o["stimuli_sha256"] as? JsonObject)?.let { h -> s.stimuliSha256 = h.entries.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap() }
        s.sampleRate = (o["sample_rate"] as? JsonObject)?.let { readRate(it) }
        (o["calibration"] as? JsonObject)?.let { c ->
            s.cal = SavedCal(c.str("name")?.takeIf { it.isNotEmpty() }, c.strList("header_lines"), unpackDoubles(c.str("freq_hz")!!), unpackDoubles(c.str("db")!!), (c["sens_factor_db"] as? JsonPrimitive)?.doubleOrNull)
        }
        s.otherEqState = readOtherEq(o["other_eq"] as? JsonObject)
        s.otherEqRecorded = (o["settings"] as? JsonObject)?.containsKey("other_eq") == true
        s.dspDuring = o["dsp_during"] as? JsonObject
        s.ourIndexDuring = (o["our_index_during"] as? JsonPrimitive)?.intOrNull
        s.ourFilterSwitchedOff = (o["our_filter_switched_off"] as? JsonPrimitive)?.booleanOrNull == true
        s.currentBands = (o["current_bands"] as? JsonArray)?.let { readBands(it, s.settings.eqRateHz) }
        (o["spl"] as? JsonObject)?.let { s.spl = SplRecord.fromJson(it) }
        (o["level_check"] as? JsonObject)?.let { l -> s.levelCheck = LevelCheck(l.dbl("noise_rms_dbfs"), l.dbl("peak_dbfs"), l.int("clipped"), l.int("rate"), l.strList("warnings")) }
        s.measureAnyway = o.str("measure_anyway"); s.streamLine = o.str("stream")
        // v0.3.1: older files have no channel mode: they open as mono (combined when Music Assistant's setting was recorded as stereo)
        s.outputChannels = o.str("output_channels")
        s.channelMode = ChannelMode.of(o.str("channel_mode")) ?: ChannelMode.forOldFile(s.outputChannels)
        s.speakerLayout = o.str("speaker_layout")
        s.sideCheck = readSideCheck(o["side_check"] as? JsonObject)
        if (fmt == FORMAT) readTree(o, s) else readFlat(o, s)
        s.log = o.strList("log")
        ComparisonJson.read(o["comparison"] as? JsonObject, s.levelMatches, s.comparisons)
        return s
    }

    private fun readEvent(it: JsonObject) = SessionEvent(it.long("at_ms"), it.str("type")!!, it.str("fit"), LegacyNames.migrate(it.str("detail") ?: ""), it.str("option")?.let { k -> SessionMath.normaliseOption(k) })

    /** The compression sits on the session (root) in memory too; the first spot carries a copy of it for the per-spot quality warnings. */
    private fun withSessionCompression(s: SavedSession) {
        // v0.3.1 Individual: each side's first block carries its side's check
        for ((side, k) in s.compressionBySide) {
            val i = s.positions.indexOfFirst { it.side == side }.takeIf { it >= 0 } ?: continue
            if (s.positions[i].compression == null) s.positions[i] = s.positions[i].copy(compression = k.result, quietSweep = k.quietSweep, repeatSweep = k.repeatSweep)
        }
        val k = s.compressionCheck ?: return
        val p = s.positions.firstOrNull() ?: return
        if (p.compression == null) s.positions[0] = p.copy(compression = k.result, quietSweep = k.quietSweep, repeatSweep = k.repeatSweep)
    }

    /** v0.2.9 file: root, curves (fits, events, chosen fit, passes), session-level events. */
    private fun readTree(o: JsonObject, s: SavedSession) {
        val root = o["root"]!!.jsonObject
        root["positions"]!!.jsonArray.forEach { s.positions += readPosition(it.jsonObject) }
        s.compressionCheck = (root["compression"] as? JsonObject)?.let { readCompressionCheck(it) }
        (root["compression_sides"] as? JsonObject)?.forEach { (k, v) -> Side.of(k)?.let { side -> (v as? JsonObject)?.let { readCompressionCheck(it) }?.let { s.compressionBySide[side] = it } } }
        withSessionCompression(s)
        val fits = ArrayList<StoredFit>(); val events = ArrayList<SessionEvent>()
        fun node(n: JsonObject, node: TreeNode) {
            node.chosenFitId = n.str("chosen_fit"); node.chosenOption = n.str("chosen_option")
            n["fits"]!!.jsonArray.forEach { f -> fits += readFit(f.jsonObject, (node as? RefinePass)?.id).also { it.nodeId = node.id; it.alternatives.forEach { a -> a.nodeId = node.id } } }
            n["events"]!!.jsonArray.forEach { events += readEvent(it.jsonObject) }
        }
        for (cj in o["curves"]!!.jsonArray.map { it.jsonObject }) {
            val c = Curve(cj.str("id")!!, cj.long("at_ms"), readSettings(cj["settings"]!!.jsonObject), cj.bool("legacy"), LegacyNames.migrate(cj.str("name") ?: ""))
            cj.str("preset")?.let { c.preset = it }
            c.customName = cj.str("custom_name")
            s.curves += c; node(cj, c)
            for (pj in (cj["passes"] as? JsonArray)?.map { it.jsonObject } ?: emptyList()) {
                val p = RefinePass(pj.str("id")!!, c.id, pj.long("at_ms"), pj["positions"]!!.jsonArray.map { readPosition(it.jsonObject) }.toMutableList(),
                    readBands(pj["applied_bands"]!!.jsonArray, c.settings.eqRateHz), readConditions(pj["conditions"]!!.jsonObject),
                    (pj["applied_right"] as? JsonArray)?.let { readBands(it, c.settings.eqRateHz) }, readGain(pj["applied_gain_db"] as? JsonObject))
                s.passes += p; node(pj, p)
            }
        }
        o["events"]!!.jsonArray.forEach { events += readEvent(it.jsonObject) }
        s.fits += fits.sortedBy { it.id.substringAfterLast('-').toIntOrNull() ?: Int.MAX_VALUE }
        s.events += events.sortedBy { it.atMs }   // stable: events at the same time keep their file order
        s.syncTree()
    }

    /** v0.2.5-v0.2.8 / v2 file: one flat list of spots, fits and events; migrated into the tree (see [migrate]). */
    private fun readFlat(o: JsonObject, s: SavedSession) {
        o["positions"]!!.jsonArray.forEach { s.positions += readPosition(it.jsonObject) }
        o["fits"]!!.jsonArray.forEach { s.fits += readFit(it.jsonObject) }
        o["events"]!!.jsonArray.forEach { e -> s.events += readEvent(e.jsonObject) }
        migrate(s)
    }

    /**
     * v3 -> v4. A raw session becomes the root (its spots and conditions) and one curve per target it was fitted to (normally one): its
     * fits, chosen fit (the last Apply's) and apply history. With no fit yet there is still one curve, of the target chosen at the start.
     * A refine session becomes a root that is a legacy refine measurement (it has an EQ in it) with one legacy curve: it can be refitted,
     * applied and undone as before, and no new curve branches from it. The compression result moves from the first spot to the session.
     */
    fun migrate(s: SavedSession) {
        s.migratedFromV3 = true
        s.compressionCheck = s.positions.firstNotNullOfOrNull { p -> p.compression?.let { c -> CompressionCheck(c, p.quietSweep, p.repeatSweep) } }
        s.syncTree()
        if (s.curves.isEmpty()) s.curves += Curve("curve-1", s.createdAtMs, s.fits.lastOrNull()?.params?.settings ?: s.settings, legacy = s.rootIsLegacyRefine)
    }

    /** v0.2.8: sorted low to high on load, so a session saved by an older build (fitter order) shows in the new order. */
    private fun readBands(a: JsonArray, rateHz: Double? = null) = a.mapIndexed { i, e ->
        val b = e as? JsonObject ?: throw SessionFileException("Band ${i + 1} is not an object.")
        val typeName = b.str("type") ?: throw SessionFileException("Band ${i + 1} has no \"type\".")
        val type = BandType.entries.firstOrNull { it.maName == typeName } ?: throw SessionFileException("Band ${i + 1} has an unknown type \"$typeName\".")
        fun num(k: String): Double {
            val v = b[k] as? JsonPrimitive ?: throw SessionFileException("Band ${i + 1} (${type.maName}) has no \"$k\".")
            val d = if (v is JsonNull) Double.NaN else v.doubleOrNull ?: throw SessionFileException("Band ${i + 1} (${type.maName}): \"$k\" is not a number.")
            if (!d.isFinite()) throw SessionFileException("Band ${i + 1} (${type.maName}): \"$k\" is not a finite number.")
            return d
        }
        val f = num("f"); val gain = num("gain"); val q = num("q")
        val on = (b["on"] as? JsonPrimitive)?.booleanOrNull ?: throw SessionFileException("Band ${i + 1} (${type.maName}) has no \"on\" flag.")
        if (rateHz != null && f >= rateHz / 2) throw SessionFileException("Band ${i + 1} (${type.maName}) is at ${f.toInt()}\u00A0Hz, at or above half the fit rate (${rateHz.toInt()}\u00A0Hz).")
        try { Band(type, f, gain, q, on) } catch (e: IllegalArgumentException) { throw SessionFileException("Band ${i + 1} (${type.maName}) is out of range: ${e.message}") }
    }.sortedByFrequency()

    fun readSettings(o: JsonObject): SessionSettings {
        val name = o.str("target")!!
        val text = o.str("target_import_text")
        // the rate the session's EQ model runs at: stored since 0.3.2; before that only inside the high-pass; else the labelled fallback
        val rawRate = o["eq_rate_hz"] as? JsonPrimitive
        val eqRate = if (rawRate != null && rawRate !is JsonNull) {
            rawRate.doubleOrNull ?: throw SessionFileException("The session's eq_rate_hz (\"${rawRate.content}\") is not a number.")
        } else ((o["highpass"] as? JsonObject)?.get("rate_hz") as? JsonPrimitive)?.doubleOrNull ?: LegacyRate.HZ
        if (!eqRate.isFinite() || eqRate < 8000.0 || eqRate > 768000.0)
            throw SessionFileException("The session's eq_rate_hz ($eqRate) is not a usable sample rate (8000 to 768000\u00A0Hz).")
        return SessionSettings(
            o.str("player_id")!!, o.str("speaker")!!, TargetResolver.resolve(name, text, eqRate), text,
            MeasureMode.valueOf(o.str("mode")!!), o.int("sweeps_per_spot"), o.dbl("moving_mic_s"),
            CombineMode.valueOf(o.str("combine")!!), o.dbl("mlp_weight"), o.int("max_filters"), o.int("refine_max_new_filters"), o.long("nudge_pause_ms"),
            o.dbl("flatness_db"), o.dbl("align_low_hz"), o.dbl("align_high_hz"), o.dbl("level_offset_db"), o.dbl("smoothing_scale"),
            // v0.2.4 fields; a v0.2.3 session has none of them and gets the defaults.
            allowLowShelf = o.optBool("allow_low_shelf") ?: true, allowHighShelf = o.optBool("allow_high_shelf") ?: true,
            shelfMaxCutDb = o.optDbl("shelf_max_cut_db") ?: SessionSettings.DEFAULT_MAX_CUT_DB,
            shelfMaxBoostDb = o.optDbl("shelf_max_boost_db") ?: SessionSettings.DEFAULT_MAX_BOOST_DB,
            narrowBass = o.optBool("narrow_bass") ?: true,
            rmsToleranceDb = o.optDbl("rms_tolerance_db") ?: SessionSettings.DEFAULT_RMS_TOLERANCE_DB,
            // v0.2.7 fields; older sessions get 1.0 dB and "follow the flatness goal".
            peakAllowDb = o.optDbl("peak_allow_db") ?: SessionSettings.DEFAULT_PEAK_ALLOW_DB, peakAllowGoalDb = o.optDbl("peak_allow_goal_db"),
            // v0.2.5 fields; older sessions get the defaults.
            distH2Pct = o.optDbl("dist_h2_pct") ?: 3.0, distH3Pct = o.optDbl("dist_h3_pct") ?: 1.0, distH45Pct = o.optDbl("dist_h45_pct") ?: 0.5,
            // v0.2.7: the optional fit time limit; older sessions have none (wait for the search).
            fitTimeLimitSec = (o["fit_time_limit_s"] as? JsonPrimitive)?.intOrNull,
            // v0.2.8: older sessions were measured without one
            highPass = readHighPass(o["highpass"] as? JsonObject),
            eqRateHz = eqRate,
            // v0.2.8: a file without the key was measured with the other EQ left on
            otherEq = OtherEqMode.of(o.str("other_eq")) ?: OtherEqMode.KEEP,
            adoptUserHighPass = o.optBool("adopt_user_high_pass") ?: true,
            // v0.2.9: older sessions were fitted with the fixed 3 dB limit
            maxBoostDb = o.optDbl("max_boost_db") ?: SessionSettings.DEFAULT_MAX_BOOST_DB,
            matchSideLevels = o.optBool("match_side_levels") ?: false,
        )
    }

    /**
     * v0.2.7: per sweep {sweep, method "reference"|"level", at_ms, ref_db, ppm, corrected, end_ref_db}. at_ms is after the play command;
     * with method "reference" every sweep's analysed stretch starts at the same point after its reference (the same t=0).
     */
    fun timingJson(t: List<SweepTiming>) = buildJsonArray {
        for (x in t) add(buildJsonObject {
            put("sweep", x.sweep); put("method", x.method); put("at_ms", Math.round(x.atMs * 100) / 100.0)
            x.scoreDb?.let { put("ref_db", Math.round(it * 10) / 10.0) }
            x.ppm?.let { put("ppm", Math.round(it * 1000) / 1000.0) }
            put("corrected", x.corrected)
            x.endScoreDb?.let { put("end_ref_db", Math.round(it * 10) / 10.0) }
            put("text", x.text().replace('\u00A0', ' '))
            // v0.3.1: the capture check per sweep (chirp_ppm is the same number as ppm, under the name the 0.3.1 spec asked for)
            x.captureGaps?.let { put("capture_gaps", it) }
            x.samplesExpected?.let { put("samples_expected", it) }
            x.samplesGot?.let { put("samples_got", it) }
            if (x.captureGaps != null) put("chirp_ppm", x.ppm?.let { Math.round(it * 1000) / 1000.0 })   // null: the end reference was not found
            x.redoReason?.let { put("redo_reason", it) }
            x.timingNote?.let { put("timing_note", it) }
        })
    }

    private fun readTiming(a: JsonArray): List<SweepTiming> = a.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        SweepTiming(
            o.str("sweep") ?: "", o.str("method") ?: SweepTiming.LEVEL, o.optDbl("at_ms") ?: Double.NaN, o.optDbl("ref_db"),
            o.optDbl("ppm"), o.optBool("corrected") ?: false, o.optDbl("end_ref_db"),
            o.optDbl("capture_gaps")?.toInt(), o.optDbl("samples_expected")?.toLong(), o.optDbl("samples_got")?.toLong(), o.str("redo_reason"), o.str("timing_note"),
        )
    }

    /** v0.3.1: [SessionRate] as JSON (session file and export; the same field names). */
    fun rateJson(r: SessionRate): JsonObject = buildJsonObject {
        put("play_hz", r.playHz); put("capture_hz", r.captureHz); put("source", r.source); put("reason", r.reason)
        r.maReport?.let { put("ma_report", it) }; r.maOutputHz?.let { put("ma_output_hz", it) }
        r.streamOutputHz?.let { put("stream_output_hz", it) }; r.resampled?.let { put("resampled", it) }
        r.resampleAccepted?.let { put("resample_accepted", it) }
        put("measured_with", r.measuredWith())
    }

    fun readRate(o: JsonObject): SessionRate? {
        val play = (o["play_hz"] as? JsonPrimitive)?.intOrNull ?: return null
        return SessionRate(
            play, (o["capture_hz"] as? JsonPrimitive)?.intOrNull ?: 0, o.str("source") ?: SessionRate.DEFAULT, o.str("reason") ?: "",
            o.str("ma_report"), (o["ma_output_hz"] as? JsonPrimitive)?.intOrNull, (o["stream_output_hz"] as? JsonPrimitive)?.intOrNull,
            o.optBool("resampled"), o.str("resample_accepted"),
        )
    }

    private fun JsonObject.optBool(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.optDbl(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

    private fun readResponse(o: JsonObject) = FrequencyResponse(unpackDoubles(o.str("f")!!), unpackDoubles(o.str("l")!!), o.str("snr")?.let { unpackDoubles(it) })

    private fun readPosition(o: JsonObject): PositionResult {
        val spot = (o["spot"] as? JsonObject)?.let { sp ->
            SpotResult(
                readResponse(sp["response"]!!.jsonObject), sp["used"]!!.jsonArray.map { it.jsonPrimitive.int() },
                sp["flags"]!!.jsonArray.map { f -> f.jsonArray.map { SweepFlag.valueOf(it.jsonPrimitive.content) }.toSet() },
                sp.bool("usable"), sp.strList("warnings"),
            )
        }
        return PositionResult(
            o.str("name")!!, o.bool("mlp"), MeasureMode.valueOf(o.str("mode")!!), readResponse(o["response"]!!.jsonObject),
            o["sweeps"]!!.jsonArray.map { readResponse(it.jsonObject) }, spot, o.strList("warnings"),
            o.dbl("peak_dbfs"), o.int("clipped"), o.dbl("noise_rms_dbfs"), o.dbl("signal_rms_dbfs"), (o["latency_ms"] as? JsonPrimitive)?.longOrNull,
            distortion = (o["distortion"] as? JsonObject)?.let { d ->
                DistortionResult(
                    unpackDoubles(d.str("f")!!), unpackDoubles(d.str("fund")!!),
                    d["harm"]!!.jsonArray.map { unpackDoubles(it.jsonPrimitive.content) }, d["noise"]!!.jsonArray.map { unpackDoubles(it.jsonPrimitive.content) },
                )
            },
            quietDistortion = (o["distortion_quiet"] as? JsonObject)?.let { d ->
                DistortionResult(
                    unpackDoubles(d.str("f")!!), unpackDoubles(d.str("fund")!!),
                    d["harm"]!!.jsonArray.map { unpackDoubles(it.jsonPrimitive.content) }, d["noise"]!!.jsonArray.map { unpackDoubles(it.jsonPrimitive.content) },
                )
            },
            silences = (o["silences"] as? JsonArray)?.map { e -> e.jsonObject.let { x -> SilentStretch(x.dbl("s"), x.str("nf")?.let { unpackDoubles(it) }) } } ?: emptyList(),
            quietSweep = (o["quiet_sweep"] as? JsonObject)?.let { readResponse(it) },
            compression = (o["compression"] as? JsonObject)?.let { c ->
                CompressionResult(unpackDoubles(c.str("f")!!), unpackDoubles(c.str("diff")!!), c.dbl("max_db"), c.optDbl("at_hz") ?: Double.NaN, c.int("compared"), c.dbl("step_db"), c.dbl("limit_db"),
                    repeatDb = c.str("repeat")?.let { unpackDoubles(it) },
                    // a v0.2.5/v0.2.6 file has no repeat sweep: it was never judged by the new rule
                    status = CompressionStatus.of(c.str("status")) ?: CompressionStatus.NOT_JUDGED, note = c.str("note"),
                    maxRepeatDb = c.optDbl("max_repeat_db") ?: Double.NaN,
                    judgedLoHz = c.optDbl("judged_lo_hz") ?: Double.NaN, judgedHiHz = c.optDbl("judged_hi_hz") ?: Double.NaN,
                    lfMinus6Hz = c.optDbl("lf_minus6_hz") ?: Double.NaN, hfMinus6Hz = c.optDbl("hf_minus6_hz") ?: Double.NaN,
                    marginAtWorstDb = c.optDbl("margin_at_worst_db") ?: Double.NaN, worstMarginDb = c.optDbl("worst_margin_db") ?: Double.NaN,
                    fitLowHz = c.optDbl("fit_low_hz") ?: Double.NaN, fitHighHz = c.optDbl("fit_high_hz") ?: Double.NaN)
            },
            repeatSweep = (o["repeat_sweep"] as? JsonObject)?.let { readResponse(it) },
            analysisMs = (o["analysis_ms"] as? JsonObject)?.let { m -> m.entries.associate { (k, v) -> k to ((v as JsonPrimitive).longOrNull ?: 0L) } } ?: emptyMap(),
            timing = (o["timing"] as? JsonArray)?.let { readTiming(it) } ?: emptyList(),
            preRollSec = o.optDbl("pre_roll_s"),
            highPass = readHighPass(o["highpass"] as? JsonObject),
            otherEq = readOtherEq(o["other_eq"] as? JsonObject),
            side = Side.of(o.str("side")),
        )
    }

    private fun JsonPrimitive.int() = intOrNull!!

    /** [passId]: the refine pass the fit sits under (the file stores the fit under its pass, not the id in its params). */
    private fun readFit(o: JsonObject, passId: String? = null): StoredFit = readFit(o, passId, readSettings(o["settings"]!!.jsonObject))

    private fun readFit(o: JsonObject, passId: String?, fitSettings: SessionSettings): StoredFit = StoredFit(
        o.str("id")!!, o.long("at_ms"), MeasureKind.valueOf(o.str("kind")!!),
        FitParams(fitSettings, o["positions"]!!.jsonArray.map { it.jsonPrimitive.int() }, passId),
        readBands(o["bands"]!!.jsonArray, fitSettings.eqRateHz), readBands(o["previous_bands"]!!.jsonArray, fitSettings.eqRateHz),
        o.dbl("summed_eq_max_db"), o.dbl("fit_low_hz"), o.dbl("fit_high_hz"), o.dbl("rms"), o.dbl("max"), o.dbl("min"),
        o.strList("notes"), o.strList("warnings"), o.str("apo") ?: "", o.bool("calibrated"),
        (o.str("option") ?: "").let { SessionMath.normaliseOption(it) }, o.str("structure") ?: "", o.optDbl("weighted_rms") ?: Double.NaN,
        (o["table"] as? JsonArray)?.map { e ->
            val r = e.jsonObject
            SearchRow(r.str("structure") ?: "", r.int("n"), r.dbl("weighted_rms"), r.dbl("rms"), r.dbl("max"), r.dbl("min"), r.dbl("summed_max"),
                (r["bands"] as? JsonArray)?.let { readBands(it, fitSettings.eqRateHz) } ?: emptyList())
        } ?: emptyList(),
        // v0.2.7 writes "alternatives"; v0.2.4-v0.2.6 wrote one "alternative" (the Best fit)
        (o["alternatives"] as? JsonArray)?.map { readFit(it.jsonObject, passId) } ?: listOfNotNull((o["alternative"] as? JsonObject)?.let { readFit(it, passId) }),
        durationMs = (o["duration_ms"] as? JsonPrimitive)?.longOrNull ?: 0, stoppedEarly = o.str("stopped_early"),
        side = Side.of(o.str("side")), right = (o["right"] as? JsonObject)?.let { readFit(it, passId) }, sideGainDb = readGain(o["side_gain_db"] as? JsonObject),
    )
}
