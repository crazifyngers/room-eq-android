package app.roomeq.android.engine

import app.roomeq.android.ma.JsonCanon
import app.roomeq.android.ma.MaException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.abs

/** Music Assistant is altering the test sound (normalization, gain, crossfade, repeat, a wrong DSP plan, not a sound effect). The message says what to change. */
class StreamCheckException(message: String, val result: StreamCheckResult) : MaException(message)

/**
 * Music Assistant did not report how it processed the test sound (no audio_processing while the stream played), and the saved DSP is
 * on with filters MA would keep: it may have swallowed an error building the plan and played without DSP. The measurement stops and
 * the user chooses: Stop, or "Measure anyway" ([MeasurementEngine.acceptUnverifiedStream]).
 */
open class StreamUnconfirmedException(message: String, val result: StreamCheckResult) : MaException(message)

/**
 * v0.3.1: Music Assistant played the test sound at another rate than it was made at (it resampled it, [RateCheck.resampled]). The
 * measurement does not go on silently through a resampler: it stops and the user chooses: make the test sounds at [RateCheck.suggested]
 * ([MeasurementEngine.choosePlaybackRate], before the first capture) or "Measure anyway" ([MeasurementEngine.acceptUnverifiedStream]).
 * A [StreamUnconfirmedException], so an app that only knows that one offers "Measure anyway" with this message.
 */
class StreamResampledException(message: String, result: StreamCheckResult, val rate: RateCheck) : StreamUnconfirmedException(message, result)

/**
 * v0.3.1: the rates Music Assistant reports for the stream of a test sound made at [generated] Hz: the source it probed
 * (streamdetails.audio_format, models streamdetails.py:78), the queue's PCM stage (audio_processing.queue_processing.pcm_format,
 * models audio_processing.py:71-80) and what it sends the speaker (outputs[].output_format, :98-107), plus its own bit-perfect flag
 * (outputs[].fidelity.bit_perfect; false also when DSP or a lower bit depth is in the path, server streams/audio_processing.py:811-866,
 * so it is shown, not judged). Null rates were not reported.
 */
class RateCheck(val generated: Int, val source: Int?, val pcm: Int?, val output: Int?, val bitPerfect: Boolean?, val outputCodec: String?) {
    /** True when a reported stage runs at another rate than the file: MA converted the rate somewhere on the way. */
    val resampled: Boolean get() = listOfNotNull(source, pcm, output).any { it != generated }
    /** The rate to make the test sounds at so MA passes them through: what it sends the speaker. */
    val suggested: Int? get() = output?.takeIf { it != generated } ?: pcm?.takeIf { it != generated }
    val verified: Boolean get() = output != null
    fun text(): String {
        val k = app.roomeq.android.ma.NativeRate::khz
        val stages = listOfNotNull(source?.let { "read it as ${k(it)}" }, pcm?.let { "processed it at ${k(it)}" }, output?.let { "sent the speaker ${k(it)}" })
        return "the test sound was made at ${k(generated)}; Music Assistant ${stages.joinToString(", ").ifEmpty { "did not report the rates" }}"
    }
    fun toJson(): JsonObject = buildJsonObject {
        put("generated_hz", generated); source?.let { put("source_hz", it) }; pcm?.let { put("pcm_hz", it) }; output?.let { put("output_hz", it) }
        bitPerfect?.let { put("bit_perfect", it) }; outputCodec?.let { put("output_codec", it) }
        put("resampled", resampled); put("text", text())
    }
}

enum class StreamVerdict {
    /** MA reports a sound effect, no normalization, no gain, no crossfade, and the DSP plan it applies is the one saved: the stimulus is played as hosted. */
    OK,
    /** MA reports an alteration of the test sound or a DSP plan that is not the saved one (see [StreamCheckResult.problems]): the session is stopped. */
    STOP,
    /** MA did not report enough to tell (no streamdetails or audio_processing, mode unknown): recorded, nothing stopped, checked again next capture. */
    UNVERIFIED,
}

/**
 * What the speaker's DSP config says Music Assistant must apply to this capture: [config] is the config read right before it,
 * [ours] this app's own filter inside it (null when the chain has none), [kind] says whether it must be off (RAW) or on (REFINE).
 */
class DspExpectation(
    val config: JsonObject, val ours: JsonObject?, val kind: MeasureKind?,
    /** v0.2.8: the app's high-pass filter in [config] (null when there is none) and whether the session is measured with one: it must be in the plan MA reports. */
    val hp: JsonObject? = null, val hpExpected: Boolean = false,
)

/**
 * What Music Assistant reported about the stream of a test sound, for the session export, and whether it altered it.
 * [currentItem] is the queue's `current_item` exactly as MA sent it (without its library metadata).
 */
class StreamCheckResult(
    val url: String,
    val verdict: StreamVerdict,
    val problems: List<String>,
    /** What to change, one entry per problem. */
    val remedies: List<String>,
    val notes: List<String>,
    /** Things worth knowing that do not stop anything (for example an output sample rate other than 48000 Hz). */
    val warnings: List<String>,
    /** "sound effect", "normalization disabled", "crossfade disabled", "DSP enabled with 3 filters", "48000 Hz". */
    val parts: List<String>,
    /** The values the verdict was made from (see [StreamCheck] for where each one comes from). */
    val fields: JsonObject,
    val currentItem: JsonObject?,
    /** v0.2.8: the filters of the saved DSP config that were ON during this capture, in chain order ("parametric EQ (this app)"); null when not known. Empty: none ran. */
    val activeFilters: List<String>? = null,
    /** v0.3.1: the sample rates of the stream against the rate the test sound was made at; null when the check was not given that rate. */
    val rate: RateCheck? = null,
) {
    /** "Filters on during this capture (saved DSP config): high-pass ... (this app), safety limiter"; null when not known. */
    fun filtersLine(): String? = activeFilters?.let { "Filters on during this capture (saved DSP config): " + if (it.isEmpty()) "none" else it.joinToString(", ") }

    val stop: Boolean get() = verdict == StreamVerdict.STOP

    /** Why the check could not say OK (null unless [verdict] is UNVERIFIED). */
    val unverifiedBecause: String? get() = if (verdict == StreamVerdict.UNVERIFIED) notes.firstOrNull() ?: "no details reported" else null

    /**
     * The line for the event log and the result screen. OK reads: "OK: sound effect, normalization disabled, crossfade disabled,
     * DSP enabled with 3 filters, 48000 Hz".
     */
    fun line(): String = when (verdict) {
        StreamVerdict.OK -> "OK: " + parts.joinToString(", ") + (if (warnings.isEmpty()) "" else " (warning: ${warnings.joinToString("; ")})")
        StreamVerdict.STOP -> "STOPPED: " + problems.joinToString("; ")
        StreamVerdict.UNVERIFIED -> "UNVERIFIED (${unverifiedBecause})" + (if (parts.isEmpty()) "" else ": " + parts.joinToString(", "))
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("checked_url", url)
        put("verdict", verdict.name.lowercase())
        put("line", line())
        putJsonArray("problems") { problems.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("warnings") { warnings.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("notes") { notes.forEach { add(JsonPrimitive(it)) } }
        put("reported", fields)
        activeFilters?.let { l -> putJsonArray("active_filters") { l.forEach { add(JsonPrimitive(it)) } }; put("filters_line", filtersLine()) }
        rate?.let { put("sample_rate", it.toJson()) }
        put("current_item_raw", rawForExport(currentItem))
    }

    private fun rawForExport(o: JsonObject?): JsonElement = when {
        o == null -> JsonNull
        o.toString().length <= MAX_RAW_CHARS -> o
        else -> JsonPrimitive(o.toString().take(MAX_RAW_CHARS) + "...(cut)")
    }

    companion object {
        const val MAX_RAW_CHARS = 12_000

        /** A check that could not even read the queue: kept in the export as "unverified" with the reason. */
        fun unread(url: String, why: String) =
            StreamCheckResult(url, StreamVerdict.UNVERIFIED, emptyList(), emptyList(), listOf(why), emptyList(), emptyList(), JsonObject(emptyMap()), null)

        /** The queue item without its media_item (library metadata, images): the stream details are what matter. */
        fun trimmed(item: JsonObject?): JsonObject? = item?.let { o ->
            JsonObject(o.mapValues { (k, v) -> if ((k == "media_item" || k == "image") && v !is JsonNull) JsonPrimitive("(left out of the export)") else v })
        }
    }
}

/**
 * Reads what Music Assistant says about the stream it plays and decides whether it changed the test sound.
 *
 * Why: MA can normalise loudness, crossfade, loop a queue, or run a different DSP plan than the one saved, and any of these makes
 * a frequency-response measurement describe Music Assistant, not the room. v0.2.0 never looked.
 *
 * Field names, all for MA server 2.10.14, which pins music-assistant-models 1.1.205 (server pyproject.toml:29,
 * requirements_all.txt:54). Read with `player_queues/get {queue_id}` (server controllers/player_queues/controller.py:269-273 returns
 * the PlayerQueue):
 *  - PlayerQueue.state (models player_queue.py:70), .repeat_mode (:36: "off" | "one" | "all"), .crossfade_enabled (:37),
 *    .flow_mode (:78), .current_item (:71)
 *  - QueueItem.streamdetails (models queue_item.py:33)
 *  - StreamDetails.media_type (models streamdetails.py:79; MediaType.SOUND_EFFECT = "sound_effect", enums.py:45). The builtin
 *    provider turns a URL without music tags into a SoundEffect (server providers/builtin/__init__.py:701-711) and a SoundEffect
 *    always gets normalization DISABLED (server helpers/audio.py:892-894). A queue-level "normalization off" gives the same
 *    mode, so `volume_normalization_mode == disabled` alone does not prove the sound is treated as a sound effect.
 *  - StreamDetails.audio_format (models streamdetails.py:78) = AudioFormat content_type, codec_type, sample_rate, bit_depth, channels
 *    (models media_items/audio_format.py:19-25)
 *  - StreamDetails.volume_normalization_mode (streamdetails.py:215) = "disabled" | "dynamic" | "measurement_only" |
 *    "fallback_fixed_gain" | "fixed_gain" | "fallback_dynamic" | "source" | "unknown" (models enums.py:874-894); the server picks
 *    "disabled" when normalization is off for the queue (server helpers/audio.py:881-883)
 *  - StreamDetails.volume_normalization_gain_correct (:216), .loudness (:212), .target_loudness (:217)
 *  - StreamDetails.audio_processing (:97) = AudioProcessingChain (models audio_processing.py:111-117): queue_processing
 *    (AudioQueueProcessing :71-80: pcm_format, normalization, playback_speed, crossfade_mode "disabled"|"smart_crossfade"|
 *    "standard_crossfade"|"source"|"unknown", overlay_active) and outputs[] (AudioOutputDetails :98-107: dsp, output_format,
 *    fidelity). `normalization` (AudioNormalizationDetails :55-67: mode, measurement_source, target_lufs, measured_lufs,
 *    applied_gain_db) is null when the mode is disabled/unknown (server controllers/streams/audio_processing.py:673-711).
 *    The chain is NULL until the stream runs: it is attached by _publish_item (same file :546-577) and cleared when playback stops
 *    or a session starts (:108-120, :611-640), so it is polled for after the sound is heard.
 *  - outputs[].dsp (AudioDSPDetails :84-94): state "enabled" | "disabled" | "disabled_by_unsupported_group" | "unknown"
 *    (models dsp.py:401-412), input_gain, output_gain, preset_id, and filters = the ENABLED filters of the resolved DSP config
 *    whose ffmpeg parameters are not empty, in chain order (server controllers/streams/audio.py:1138-1166: a neutral filter,
 *    for example a gain filter at 0 dB or a parametric_eq without enabled bands, is left out; a safety_limiter and any
 *    parametric_eq with a band are always in). If building the plan raises, the Sendspin provider swallows it, plays without
 *    DSP and never publishes the output (server providers/sendspin/playback.py:1224-1233): audio_processing then stays null.
 *  - StreamDetails.fade_in (models streamdetails.py:220-225) is serialize="omit": MA never sends it to clients, so a fade-in
 *    CANNOT be seen through the API. play_media(replace) starts with fade_in=False (server queue_loader.py:153 -> play_index
 *    default fade_in=False, controller.py:957-966); fade-in is only on for a resume after a long idle (controller.py:939-944).
 *    It is reported as not readable, not as absent.
 *
 * Stop rule: repeat is not off; the stream is not a sound effect; the effective normalization mode (streamdetails or
 * audio_processing) is anything but disabled/unknown/source; a normalization gain is not 0; playback speed is not 1.0; an audio
 * overlay is mixed in; the crossfade mode is reported and not "disabled"; the DSP plan MA reports differs from the saved DSP config
 * (state, gains, enabled filters, and this app's filter off for a raw capture / on for a refine capture). Nothing else stops a
 * session: DSP is supposed to be in the path.
 */
object StreamCheck {
    private val NO_NORMALIZATION = setOf("disabled", "unknown", "source")
    const val GAIN_EPSILON_DB = 0.005

    /**
     * [queue] is the result of `player_queues/get` (null when MA does not know the queue). [speaker] is only used in messages.
     * [expect] is the DSP the capture should have; without it the DSP plan is recorded but not compared.
     */
    fun evaluate(
        queue: JsonObject?, url: String, speaker: String, expect: DspExpectation? = null, playerId: String? = null,
        /** v0.3.1: the rate the test sound was made at; every rate MA reports for the stream is compared with it ([RateCheck]). */
        expectedRate: Int? = null,
    ): StreamCheckResult {
        val item = queue?.obj("current_item")
        val sd = item?.obj("streamdetails")
        val ap = sd?.obj("audio_processing")
        val qp = ap?.obj("queue_processing")
        val norm = qp?.obj("normalization")
        val problems = ArrayList<String>()
        val remedies = ArrayList<String>()
        val notes = ArrayList<String>()
        val warnings = ArrayList<String>()
        fun stop(problem: String, remedy: String) { problems += problem; remedies += remedy }

        // queue level
        val repeat = queue?.str("repeat_mode")
        if (repeat != null && repeat != "off") stop("repeat is on (player_queues repeat_mode = $repeat)", "Turn off repeat for $speaker in Music Assistant.")

        // what MA made of the URL
        val mediaType = sd?.str("media_type")
        if (mediaType != null && mediaType != "sound_effect") {
            stop(
                "Music Assistant treated the test sound as $mediaType, not a sound effect",
                "The test sound must be a plain https URL of a WAV file without title/artist tags, otherwise Music Assistant treats it as music and may normalize it. Check the hosted files.",
            )
        }

        // loudness normalization and gain
        val modeSd = sd?.str("volume_normalization_mode")
        val modeAp = norm?.str("mode")
        val gainSd = sd?.num("volume_normalization_gain_correct")
        val gainAp = norm?.num("applied_gain_db")
        for ((where, mode) in listOf("streamdetails.volume_normalization_mode" to modeSd, "audio_processing.queue_processing.normalization.mode" to modeAp)) {
            if (mode != null && mode !in NO_NORMALIZATION) {
                stop(
                    "volume normalization is on ($where = $mode)",
                    "Turn off volume normalization for $speaker in Music Assistant (Settings > Players > $speaker > Audio > Volume normalization; " +
                        "also check the same option in the Streams core settings), then start the measurement again.",
                )
            }
        }
        for ((where, g) in listOf("streamdetails.volume_normalization_gain_correct" to gainSd, "audio_processing.queue_processing.normalization.applied_gain_db" to gainAp)) {
            if (g != null && abs(g) >= GAIN_EPSILON_DB) {
                stop("a normalization gain of %+.2f dB is applied ($where)".format(g), "Turn off volume normalization for $speaker in Music Assistant.")
            }
        }

        // other queue processing
        val speed = qp?.num("playback_speed")
        if (speed != null && abs(speed - 1.0) > 1e-6) stop("playback speed is $speed (audio_processing.queue_processing.playback_speed)", "Reset the playback speed of $speaker's queue to 1.0.")
        if (qp?.bool("overlay_active") == true) stop("an audio overlay is mixed into the queue (audio_processing.queue_processing.overlay_active)", "Turn off the audio overlay for $speaker in Music Assistant.")
        val crossfade = qp?.str("crossfade_mode")
        if (crossfade != null && crossfade != "disabled" && crossfade != "unknown") {
            stop("crossfade is on (audio_processing.queue_processing.crossfade_mode = $crossfade)", "Turn off crossfade for $speaker in Music Assistant.")
        } else if (crossfade == "unknown") notes += "crossfade mode is reported as unknown"

        // the DSP plan MA applies, against the saved DSP config
        val outputs = ap?.get("outputs") as? JsonArray
        val out = pickOutput(outputs, playerId)
        val dspDetails = out?.obj("dsp")
        var dspCompared = false
        if (expect != null && dspDetails != null) {
            dspCompared = true
            for ((p, r) in compareDsp(expect, dspDetails, speaker)) stop(p, r)
        }

        // output format
        val outFormat = out?.obj("output_format")
        val outRate = outFormat?.num("sample_rate")?.toInt()
        // v0.3.1: the rates of every stage against the rate the file was made at (a resample is a warning here; the engine stops on it)
        val rateCheck = expectedRate?.let {
            RateCheck(it, sd?.obj("audio_format")?.num("sample_rate")?.toInt(), qp?.obj("pcm_format")?.num("sample_rate")?.toInt(), outRate,
                out?.obj("fidelity")?.bool("bit_perfect"), outFormat?.str("content_type"))
        }
        if (rateCheck?.resampled == true) warnings += "Music Assistant resampled the test sound: ${rateCheck.text()}"

        // what could not be seen
        when {
            queue == null -> notes += "player_queues/get returned no queue for this player"
            item == null -> notes += "the queue has no current_item although the sound is playing"
            sd == null -> notes += "current_item has no streamdetails"
            ap == null -> notes += "streamdetails.audio_processing did not attach while the sound played (it is null until the stream runs; " +
                "if DSP is on for this speaker, Music Assistant may have dropped its DSP plan: the Sendspin provider swallows plan errors)"
            outputs == null || out == null -> notes += "audio_processing has no outputs"
            dspDetails == null -> notes += "the output has no dsp details"
            modeSd == null && modeAp == null -> notes += "streamdetails.volume_normalization_mode is not set"
            modeSd == "unknown" && modeAp == null -> notes += "streamdetails.volume_normalization_mode is unknown"
        }
        if (mediaType == null && sd != null) notes += "streamdetails.media_type is not set"
        notes += "fade-in: Music Assistant does not report it (StreamDetails.fade_in is serialize=omit, models streamdetails.py:220-225); " +
            "play_media(replace) starts with fade_in=False (server queue_loader.py:153, controller.py:957-966)"
        if (crossfade != null && crossfade != "disabled" && crossfade != "unknown") notes += "queue crossfade mode: $crossfade"
        if (modeSd == "source" || modeAp == "source") notes += "the audio source levels its own audio (normalization mode source)"
        if (rateCheck != null && !rateCheck.verified) notes += "the output sample rate was not reported, so a resample cannot be ruled out"
        val looksLikeOurs = listOfNotNull(item?.text("name"), sd?.text("item_id"), item?.obj("media_item")?.text("uri"), item?.obj("media_item")?.text("name"))
            .any { it.contains("roomeq-") }
        if (item != null && !looksLikeOurs) {
            notes += "current_item does not look like the test sound (name=${item.text("name")}, item_id=${sd?.text("item_id")}): " +
                "the values here describe whatever the queue is playing"
        }

        // one-line summary parts
        val parts = ArrayList<String>()
        mediaType?.let { parts += it.replace('_', ' ') }
        (modeSd ?: modeAp)?.let { parts += "normalization $it" }
        crossfade?.let { parts += "crossfade $it" }
        dspDetails?.let { d ->
            val n = (d["filters"] as? JsonArray)?.size ?: 0
            parts += "DSP ${d.str("state") ?: "state unknown"} with $n ${if (n == 1) "filter" else "filters"}"
        }
        outRate?.let { parts += app.roomeq.android.core.DisplayFmt.hz(it.toDouble()) }

        val verdict = when {
            problems.isNotEmpty() -> StreamVerdict.STOP
            sd == null || ap == null || out == null -> StreamVerdict.UNVERIFIED
            modeSd == "disabled" && mediaType == "sound_effect" && crossfade == "disabled" && (expect == null || dspCompared) -> StreamVerdict.OK
            else -> StreamVerdict.UNVERIFIED
        }
        return StreamCheckResult(url, verdict, problems, remedies, notes, warnings, parts, reported(queue, sd, ap, out), StreamCheckResult.trimmed(item), expect?.let { activeFilters(it) }, rateCheck)
    }

    /**
     * v0.2.8: the filters of the saved DSP config that run during a capture: the enabled ones of an enabled config (empty when DSP is off), in order,
     * the app's two marked "(this app)". A filter that is switched off (other EQ the app switched off, this app's EQ in a raw measurement) is not listed,
     * and so cannot raise a problem.
     */
    fun activeFilters(exp: DspExpectation): List<String> {
        if ((exp.config["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return emptyList()
        fun same(a: JsonObject, b: JsonObject?) = b != null && JsonCanon.compatible(JsonObject(a - "enabled"), JsonObject(b - "enabled"))
        return (exp.config["filters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { enabledFlag(it) }.map { f ->
            val mine = (exp.ours != null && same(f, exp.ours)) || (exp.hp != null && same(f, exp.hp))
            val type = f.str("type") ?: "unknown filter"
            val what = when (type) {
                "high_low_pass" -> app.roomeq.android.ma.HighPass.fromFilterJson(f)?.let { "high-pass ${it.text()}" } ?: "${f.str("mode")?.replace('_', ' ') ?: "high/low-pass"} filter"
                "parametric_eq" -> "parametric EQ"
                "safety_limiter" -> "safety limiter"
                else -> type.replace('_', ' ')
            }
            what + if (mine) " (this app)" else ""
        }
    }

    /** The message when the check stops a session: what MA does and what to switch off. */
    fun stopMessage(r: StreamCheckResult, speaker: String): String {
        val body = r.problems.joinToString("; ")
        val head = if (r.problems.size == 1 && r.problems[0].startsWith("Music Assistant ")) "$body." else "Music Assistant is changing the test sound on $speaker: $body."
        return head + " A measurement through it would show Music Assistant's processing, not the room. " +
            r.remedies.distinct().joinToString(" ") + " Nothing was measured."
    }

    /** Whether the queue's current item is the test sound: true / false, or null when the queue reports no current item to judge. */
    fun queueItemIs(queue: JsonObject?, fileName: String): Boolean? {
        val item = queue?.obj("current_item") ?: return null
        val sd = item.obj("streamdetails")
        val media = item.obj("media_item")
        return listOfNotNull(item.text("name"), sd?.text("item_id"), media?.text("item_id"), media?.text("uri"), media?.text("name")).any { it.contains(fileName) }
    }

    /**
     * How many of the saved config's enabled filters Music Assistant would certainly keep in its DSP plan (0 when the saved DSP is off):
     * the filters whose ffmpeg parameters are never empty. This is what a swallowed DSP plan error would silently take away.
     */
    fun expectedKeptFilters(exp: DspExpectation): Int {
        val cfg = exp.config
        if ((cfg["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return 0
        return (cfg["filters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.count { enabledFlag(it) && !maybeNeutral(it) }
    }

    /** The text of [StreamUnconfirmedException]; [why] says what went wrong when the queue could not even be read. */
    fun unconfirmedMessage(speaker: String, keptFilters: Int, kind: MeasureKind?, why: String?): String {
        val without = when (kind) {
            MeasureKind.RAW -> "a raw measurement would then be of $speaker without its own filters"
            MeasureKind.REFINE -> "a refine measurement would then be of $speaker without this app's fit"
            null -> "this measurement would then be of $speaker without its fit"
        }
        return "Music Assistant didn't report how it processed the test sound, so I can't confirm $speaker's fit was applied" +
            (if (why != null) " ($why)" else "") + ". " +
            "When Music Assistant cannot build a speaker's DSP plan it plays without any DSP and says nothing (its log may show a DSP error), " +
            "and $without ($keptFilters enabled filter${if (keptFilters == 1) "" else "s"} would be missing). Nothing was measured."
    }

    /** What the queue's current item is called, for messages. */
    fun currentItemName(queue: JsonObject?): String? = queue?.obj("current_item")?.text("name")

    /** The queue item id of the current item (MA makes a new one for every item it queues), or null. */
    fun currentItemId(queue: JsonObject?): String? = queue?.obj("current_item")?.text("queue_item_id")

    /** Has the stream's processing chain attached yet? */
    fun hasAudioProcessing(queue: JsonObject?): Boolean = queue?.obj("current_item")?.obj("streamdetails")?.get("audio_processing") is JsonObject

    /**
     * Did Music Assistant report the DSP plan it applies to [playerId]'s output (`audio_processing.outputs[].dsp`)? False when the
     * chain never attached (null until the stream runs; a plan error that MA swallows leaves it null) or has no DSP section.
     */
    fun dspPlanReported(queue: JsonObject?, playerId: String?): Boolean {
        val ap = queue?.obj("current_item")?.obj("streamdetails")?.obj("audio_processing") ?: return false
        return pickOutput(ap["outputs"] as? JsonArray, playerId)?.get("dsp") is JsonObject
    }

    // ---- DSP plan ---------------------------------------------------------------------------------------------------------

    private fun pickOutput(outputs: JsonArray?, playerId: String?): JsonObject? {
        val list = outputs?.mapNotNull { it as? JsonObject } ?: return null
        if (playerId != null) list.firstOrNull { o -> (o["player_ids"] as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull == playerId } == true }?.let { return it }
        return list.firstOrNull()
    }

    private fun enabledFlag(f: JsonObject) = (f["enabled"] as? JsonPrimitive)?.booleanOrNull != false

    /** Problems (text, remedy) between the DSP plan MA reports and the saved DSP config. */
    private fun compareDsp(exp: DspExpectation, dsp: JsonObject, speaker: String): List<Pair<String, String>> {
        val probs = ArrayList<Pair<String, String>>()
        val cfg = exp.config
        val expectedState = if ((cfg["enabled"] as? JsonPrimitive)?.booleanOrNull == true) "enabled" else "disabled"
        val state = dsp.str("state")
        val fix = "Check $speaker's DSP in Music Assistant (Settings > Players > $speaker > DSP) and the Music Assistant log for a DSP error, then start again."
        if (state == "disabled_by_unsupported_group") {
            probs += "Music Assistant switched DSP off for $speaker because it is grouped" to "Ungroup $speaker in Music Assistant and measure again."
            return probs
        }
        if (state != null && state != "unknown" && state != expectedState) {
            probs += "Music Assistant's output plan has DSP $state on $speaker but the saved DSP config says $expectedState" to fix
            return probs
        }
        if (exp.hpExpected && state == "disabled") probs += "Music Assistant's output plan has DSP disabled on $speaker, so the high-pass of this session is not applied" to fix
        if (state != "enabled") return probs   // disabled and expected disabled (or not reported): nothing more to compare

        val reported = (dsp["filters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val live = (cfg["filters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val enabledLive = live.filter { enabledFlag(it) }
        val ours = exp.ours
        // the plan and the config are two serialisations of the same filter models: a key that only one side carries is not a
        // difference, every value both carry must be equal (as numbers)
        fun sameFilter(a: JsonObject, b: JsonObject) = JsonCanon.compatible(JsonObject(a - "enabled"), JsonObject(b - "enabled"))
        fun isOurs(f: JsonObject) = ours != null && sameFilter(f, ours)
        // whether ours is ON comes from the saved config itself (the copy of it in [exp] may carry another enabled flag)
        val oursOn = live.any { isOurs(it) && enabledFlag(it) }

        for ((k, name) in listOf("input_gain" to "input gain", "output_gain" to "output gain")) {
            val a = cfg.num(k) ?: 0.0
            val b = dsp.num(k) ?: 0.0
            if (!JsonCanon.numbersEqual(a, b)) probs += "Music Assistant applies a $name of $b dB on $speaker but the saved DSP config says $a dB" to fix
        }
        when (exp.kind) {
            MeasureKind.RAW -> {
                if (oursOn) probs += "this app's fit is switched on in $speaker's DSP while a raw measurement runs" to "Switch it off again (or end the session and start a new measurement)."
                if (reported.any { isOurs(it) }) probs += "Music Assistant is still applying this app's fit on $speaker during a raw measurement" to fix
            }
            MeasureKind.REFINE -> {
                if (!oursOn) probs += "this app's fit is not switched on in $speaker's DSP while a refine measurement runs" to "Start the refine again (it switches the fit on first)."
                else if (reported.none { isOurs(it) }) probs += "Music Assistant is not applying this app's fit on $speaker during a refine measurement" to fix
            }
            null -> {}
        }
        // v0.2.8: a session measured with the high-pass needs it in the plan Music Assistant applies (it changes the output the sweep is measured at)
        if (exp.hpExpected) {
            val hp = exp.hp
            if (hp == null || !enabledFlag(hp)) probs += "the high-pass of this session is not switched on in $speaker's DSP while a measurement runs" to "Switch the high-pass back on in $speaker's DSP, or start a new session."
            else if (reported.none { sameFilter(it, hp) }) probs += "Music Assistant is not applying the high-pass (${app.roomeq.android.ma.HighPass.fromFilterJson(hp)?.text() ?: "high/low-pass"}) on $speaker during the measurement" to fix
        }
        // the plan lists the enabled, non-neutral filters in chain order: every reported one must be a saved enabled one, in order,
        // and every saved enabled one that is missing must be one that can be neutral
        var j = 0
        enabledLive.forEachIndexed { i, f ->
            if (j < reported.size && sameFilter(reported[j], f)) j++
            else if (!maybeNeutral(f)) probs += "Music Assistant's output plan on $speaker lacks the ${f.str("type") ?: "?"} filter (#${i + 1} of the enabled ones) that the saved DSP config has" to fix
        }
        if (j < reported.size) probs += "Music Assistant's output plan on $speaker has ${reported.size - j} filter(s) that the saved DSP config does not have enabled, or in another order" to fix
        return probs
    }

    /** Filters whose ffmpeg parameters can be empty, so MA leaves them out of the plan (server helpers/dsp.py:70-260). */
    private fun maybeNeutral(f: JsonObject): Boolean = when (f.str("type")) {
        "parametric_eq" -> (f["bands"] as? JsonArray).orEmpty().none { (it as? JsonObject)?.let { b -> enabledFlag(b) } == true } &&
            (f.num("preamp") ?: 0.0) == 0.0 && ((f["per_channel_preamp"] as? JsonObject)?.values.orEmpty().all { (it as? JsonPrimitive)?.doubleOrNull in listOf(null, 0.0) })
        "tone_control" -> listOf("bass_level", "mid_level", "treble_level").all { (f.num(it) ?: 0.0) == 0.0 }
        "gain" -> (f.num("gain") ?: 0.0) == 0.0
        "transpose" -> (f.num("semitones") ?: 0.0) == 0.0
        "compressor" -> (f.num("ratio") ?: 1.0) == 1.0 && (f.num("makeup") ?: 0.0) == 0.0
        // these always give ffmpeg parameters (server helpers/dsp.py:70-260): a safety limiter, a high/low-pass
        "safety_limiter", "high_low_pass" -> false
        // balance, stereo width and crossfeed depend on the channel count, a convolution on a stored impulse response; a type this
        // app does not know may be neutral too: leaving it out of the plan is not a mismatch
        else -> true
    }

    private fun reported(queue: JsonObject?, sd: JsonObject?, ap: JsonObject?, out: JsonObject?): JsonObject = buildJsonObject {
        put("queue", buildJsonObject {
            put("state", queue?.get("state") ?: JsonNull)
            put("repeat_mode", queue?.get("repeat_mode") ?: JsonNull)
            put("crossfade_enabled", queue?.get("crossfade_enabled") ?: JsonNull)
            put("flow_mode", queue?.get("flow_mode") ?: JsonNull)
            put("current_index", queue?.get("current_index") ?: JsonNull)
        })
        put("media_type", sd?.get("media_type") ?: JsonNull)
        put("audio_format", sd?.get("audio_format") ?: JsonNull)
        put("output_format", out?.get("output_format") ?: JsonNull)
        put("volume_normalization_mode", sd?.get("volume_normalization_mode") ?: JsonNull)
        put("volume_normalization_gain_correct", sd?.get("volume_normalization_gain_correct") ?: JsonNull)
        put("loudness", sd?.get("loudness") ?: JsonNull)
        put("target_loudness", sd?.get("target_loudness") ?: JsonNull)
        put("fade_in", "not reported by Music Assistant (StreamDetails.fade_in is serialize=omit, models streamdetails.py:220-225)")
        val dsp = out?.obj("dsp")
        put("dsp", if (dsp == null) JsonNull else buildJsonObject {
            put("state", dsp["state"] ?: JsonNull)
            put("filters", (dsp["filters"] as? JsonArray)?.size ?: 0)
            put("input_gain", dsp["input_gain"] ?: JsonNull)
            put("output_gain", dsp["output_gain"] ?: JsonNull)
            put("preset_id", dsp["preset_id"] ?: JsonNull)
        })
        put("audio_processing", ap ?: JsonNull)
    }

    private fun JsonObject.obj(k: String): JsonObject? = this[k] as? JsonObject
    private fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.str(k: String): String? = text(k)?.lowercase()
    private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
    private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull
}
