package app.roomeq.android.engine

import app.roomeq.android.ma.FakeMaServer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

/**
 * `player_queues/get` results in the shape Music Assistant 2.10.14 serialises (models 1.1.205) for a playing URL item, with the
 * stream's audio_processing as the server builds it: outputs[0].dsp lists the ENABLED filters of the saved DSP config that are not
 * neutral, in chain order (server controllers/streams/audio.py:1138-1166).
 */
object QueueFixtures {
    const val PID = "up_test1"
    const val URL = "https://ha.example.invalid/local/room-eq/roomeq-sweep-48k-5s-ref-v2.wav?v=c370a5a9cf2c"

    private fun enabled(f: JsonObject) = (f["enabled"] as? JsonPrimitive)?.booleanOrNull != false

    private fun num(f: JsonObject, k: String) = (f[k] as? JsonPrimitive)?.doubleOrNull ?: 0.0

    /** Enabled filters whose ffmpeg parameters are empty: MA leaves them out of the plan (server helpers/dsp.py:70-260). */
    private fun neutral(f: JsonObject): Boolean = when ((f["type"] as? JsonPrimitive)?.content) {
        "parametric_eq" -> (f["bands"] as? JsonArray).orEmpty().none { (it as? JsonObject)?.let { b -> enabled(b) } == true } && num(f, "preamp") == 0.0
        "gain" -> num(f, "gain") == 0.0
        "tone_control" -> num(f, "bass_level") == 0.0 && num(f, "mid_level") == 0.0 && num(f, "treble_level") == 0.0
        else -> false
    }

    /** AudioDSPDetails as MA reports it for [config] (the server's effective-filter rule). */
    fun dspDetails(config: JsonObject, state: String? = null): String {
        val on = (config["enabled"] as? JsonPrimitive)?.booleanOrNull == true
        val filters = if (on) (config["filters"] as? JsonArray).orEmpty().map { it.jsonObject }.filter { enabled(it) && !neutral(it) } else emptyList()
        val st = state ?: if (on) "enabled" else "disabled"
        val ig = if (on) (config["input_gain"] as? JsonPrimitive)?.content ?: "0.0" else "0.0"
        val og = if (on) (config["output_gain"] as? JsonPrimitive)?.content ?: "0.0" else "0.0"
        return """{"state":"$st","input_gain":$ig,"filters":[${filters.joinToString(",")}],"output_gain":$og,"preset_id":null}"""
    }

    fun queue(
        mode: String? = "disabled", mediaType: String? = "sound_effect", gain: String = "null", apNorm: String = "null",
        apPresent: Boolean = true, speed: Double = 1.0, overlay: Boolean = false, crossfade: String? = "disabled",
        streamdetails: Boolean = true, currentItem: Boolean = true, itemName: String = "roomeq-sweep-48k-5s-ref-v2.wav", itemId: String = URL,
        mediaItem: String = "null", repeat: String = "off", dsp: JsonObject? = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP),
        dspJson: String? = null, outputs: Boolean = true, outputRate: Int = 48000, sourceRate: Int = 48000, pcmRate: Int = 48000, state: String = "playing", queueItemId: String = "q1",
    ): JsonObject {
        val modeJson = if (mode == null) "null" else "\"$mode\""
        val mediaJson = if (mediaType == null) "null" else "\"$mediaType\""
        val cfJson = if (crossfade == null) "null" else "\"$crossfade\""
        val dspText = dspJson ?: dsp?.let { dspDetails(it) } ?: """{"state":"disabled","input_gain":0.0,"filters":[],"output_gain":0.0,"preset_id":null}"""
        val outs = if (!outputs) "[]" else """[{"player_ids":["$PID"],"dsp":$dspText,"source_channel":null,
              "output_format":{"content_type":"flac","codec_type":"flac","sample_rate":$outputRate,"bit_depth":16,"channels":1,"output_format_str":"flac","bit_rate":null},
              "fidelity":{"quality":"lossless","bit_perfect":false}}]"""
        val ap = if (!apPresent) "null" else """{"input_fidelity":{"quality":"lossless","bit_perfect":null},
            "queue_processing":{"pcm_format":{"content_type":"pcm_f32le","codec_type":"pcm_f32le","sample_rate":$pcmRate,"bit_depth":32,"channels":1,"output_format_str":"pcm;codec=pcm;rate=$pcmRate;bitrate=32;channels=1","bit_rate":null},
              "normalization":$apNorm,"playback_speed":$speed,"crossfade_mode":$cfJson,"overlay_active":$overlay},
            "outputs":$outs}"""
        val sd = if (!streamdetails) "null" else """{"provider":"builtin","item_id":"$itemId","audio_format":{"content_type":"wav","codec_type":"pcm_s16le","sample_rate":$sourceRate,"bit_depth":16,"channels":1,"output_format_str":"wav;rate=$sourceRate;bitrate=16;channels=1","bit_rate":null},
            "media_type":$mediaJson,"stream_type":"http","duration":5,"size":null,"stream_metadata":null,"audio_processing":$ap,
            "loudness":null,"loudness_album":null,"prefer_album_loudness":false,"volume_normalization_mode":$modeJson,
            "volume_normalization_gain_correct":$gain,"target_loudness":-17.0,"stream_title":null}"""
        val item = if (!currentItem) "null" else """{"queue_id":"$PID","queue_item_id":"$queueItemId","name":"$itemName","duration":5,"sort_index":0,"streamdetails":$sd,"media_item":$mediaItem,"image":null,"index":0,"available":true,"extra_attributes":{}}"""
        return FakeMaServer.obj("""{"queue_id":"$PID","active":true,"display_name":"Living Room","available":true,"items":1,"shuffle_enabled":false,"repeat_mode":"$repeat","state":"$state","crossfade_enabled":false,"flow_mode":false,"current_index":0,"current_item":$item}""")
    }

    fun norm(mode: String, gain: String) = """{"mode":"$mode","measurement_source":"live","target_lufs":-17.0,"measured_lufs":null,"applied_gain_db":$gain}"""
}
