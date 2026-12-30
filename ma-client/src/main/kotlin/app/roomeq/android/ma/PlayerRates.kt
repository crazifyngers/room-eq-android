package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** One (sample rate, bit depth) pair a player plays, as Music Assistant lists it. */
data class RateBits(val rate: Int, val bits: Int)

/** Where the rate list came from. */
enum class RatesSource {
    /** The generic `sample_rates` player setting (server constants.py:621-646, CONF_ENTRY_SAMPLE_RATES). */
    SAMPLE_RATES_SETTING,
    /** A Sendspin player with a fixed `preferred_sendspin_format` (server providers/sendspin/player.py:1387-1408). */
    SENDSPIN_FIXED_FORMAT,
    /** A Sendspin player on "automatic": the formats the client lists (top codec, client order; player.py:1409-1412, 2405-2412). */
    SENDSPIN_FORMATS,
    /** The provider declares its rates inside the server and MA does not expose them over the API (config/players.py:694-695). */
    NOT_REPORTED,
}

/**
 * What Music Assistant reports about the sample rates a player takes and how it picks the output rate, read from
 * `config/players/get` (Music Assistant 2.10.15 / models 1.1.205; every rule cited in [NativeRate]).
 */
class PlayerRates(
    /** Supported (rate, bits), ascending by rate; null when MA does not report them ([RatesSource.NOT_REPORTED]). */
    val supported: List<RateBits>?,
    val source: RatesSource,
    /** Sendspin `codec:rate:bit:channels` formats the client lists, in its order (empty for other players). */
    val sendspinFormats: List<String> = emptyList(),
    /** Sendspin `preferred_sendspin_format` value ("automatic" or one format); null for other players. */
    val sendspinPreferred: String? = null,
    /** True when MA streams this player in flow mode (setting on, or enforced by the provider, or Sendspin). Null: not reported. */
    val flowMode: Boolean? = null,
    /** `flow_mode_sample_rate`: smart | bit_perfect | 48000 | 96000 | highest (server constants.py:388-407). Null: not reported. */
    val flowModeSampleRate: String? = null,
    /** `output_codec` (flac, wav, mp3, aac, pcm ...; server constants.py:186, 492-505). Null: not reported. */
    val outputCodec: String? = null,
    /** `playback_quality` of MA 2.11 (lossless_uncompressed | lossless_compressed | compressed). Null: not reported (MA 2.10). */
    val playbackQuality: String? = null,
) {
    val rates: List<Int>? get() = supported?.map { it.rate }?.distinct()?.sorted()

    /** One line for the event log and the export. */
    fun describe(): String = buildString {
        append(when (source) {
            RatesSource.SAMPLE_RATES_SETTING -> "sample_rates setting"
            RatesSource.SENDSPIN_FIXED_FORMAT -> "Sendspin format $sendspinPreferred"
            RatesSource.SENDSPIN_FORMATS -> "Sendspin formats ${sendspinFormats.joinToString(", ")}"
            RatesSource.NOT_REPORTED -> "rates not reported by Music Assistant"
        })
        supported?.let { s -> append("; rates ").append(s.joinToString(", ") { "${it.rate}/${it.bits}" }) }
        flowMode?.let { append("; flow mode ").append(if (it) "on" else "off") }
        flowModeSampleRate?.let { append("; flow_mode_sample_rate ").append(it) }
        outputCodec?.let { append("; output codec ").append(it) }
        playbackQuality?.let { append("; playback quality ").append(it) }
    }

    companion object {
        const val SENDSPIN_AUTOMATIC = "automatic"

        /**
         * Parses the result of `config/players/get`. `values` is key -> ConfigEntry (models config_entries.py:458-461), whose `value` is
         * null when the user never changed the default (`default_value`). The `sample_rates` entry is a multi-value SPLITTED_STRING list of
         * "<rate>||<bits>" (models config_entries.py:108 MULTI_VALUE_SPLITTER = "||"; constants.py:625-640); any non-digit separator is
         * accepted so an older ";" form parses too.
         */
        fun fromConfig(config: JsonObject?): PlayerRates {
            val values = config?.get("values") as? JsonObject ?: JsonObject(emptyMap())
            fun entry(k: String) = values[k] as? JsonObject
            fun value(k: String): JsonElement? = entry(k)?.let { e -> e["value"]?.takeIf { it !is JsonNull } ?: e["default_value"]?.takeIf { it !is JsonNull } }
            fun str(k: String) = (value(k) as? JsonPrimitive)?.contentOrNull

            val flowEntry = entry("flow_mode")
            val flowRateEntry = entry("flow_mode_sample_rate")
            val sendspin = entry("preferred_sendspin_format")
            // flow mode: the setting, or enforced (the provider requires it: the flow_mode entry is left out and flow_mode_sample_rate has no
            // depends_on, config/players.py:697-703), or Sendspin, which always builds its session format with select_flow_pcm_format
            // (providers/sendspin/player.py:1724-1741)
            val flow: Boolean? = when {
                sendspin != null -> true
                flowEntry != null -> (value("flow_mode") as? JsonPrimitive)?.booleanOrNull
                flowRateEntry != null && (flowRateEntry["depends_on"] == null || flowRateEntry["depends_on"] is JsonNull) -> true
                else -> null
            }
            val flowRate = str("flow_mode_sample_rate")
            val codec = str("output_codec")
            val quality = str("playback_quality")

            if (sendspin != null) {
                val formats = (sendspin["options"] as? JsonArray).orEmpty().mapNotNull { o ->
                    ((o as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull
                }.filter { it != SENDSPIN_AUTOMATIC && parseSendspin(it) != null }
                val pref = str("preferred_sendspin_format") ?: SENDSPIN_AUTOMATIC
                val fixed = parseSendspin(pref)?.takeIf { pref in formats }
                if (fixed != null) return PlayerRates(listOf(fixed.second), RatesSource.SENDSPIN_FIXED_FORMAT, formats, pref, flow, flowRate, codec, quality)
                // automatic: the rates of the client's top codec (player.py:1409-1412 with _top_codec_formats :2405-2412)
                val top = formats.firstOrNull()?.substringBefore(':')
                val rates = formats.filter { it.substringBefore(':') == top }.mapNotNull { parseSendspin(it)?.second }.distinct().sortedWith(compareBy({ it.rate }, { it.bits }))
                return PlayerRates(rates.ifEmpty { null }, if (rates.isEmpty()) RatesSource.NOT_REPORTED else RatesSource.SENDSPIN_FORMATS, formats, pref, flow, flowRate, codec, quality)
            }
            val sr = value("sample_rates")
            if (sr != null) {
                val items = when (sr) {
                    is JsonArray -> sr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    is JsonPrimitive -> listOfNotNull(sr.contentOrNull)
                    else -> emptyList()
                }
                val rates = items.mapNotNull { parseRateBits(it) }.distinct().sortedWith(compareBy({ it.rate }, { it.bits }))
                // an empty or unparsable setting falls back to 44.1 kHz/16 in the server (models/player.py:1496-1512)
                return PlayerRates(rates.ifEmpty { listOf(RateBits(44_100, 16)) }, RatesSource.SAMPLE_RATES_SETTING, flowMode = flow, flowModeSampleRate = flowRate, outputCodec = codec, playbackQuality = quality)
            }
            return PlayerRates(null, RatesSource.NOT_REPORTED, flowMode = flow, flowModeSampleRate = flowRate, outputCodec = codec, playbackQuality = quality)
        }

        /** "48000||16" (or "48000;16") -> RateBits; null when it does not parse. */
        fun parseRateBits(s: String): RateBits? {
            val n = Regex("\\d+").findAll(s).map { it.value }.toList()
            if (n.size < 2) return null
            val r = n[0].toIntOrNull() ?: return null; val b = n[1].toIntOrNull() ?: return null
            return if (r in 8_000..768_000 && b in 8..32) RateBits(r, b) else null
        }

        /** "flac:48000:16:1" -> (codec, RateBits); null when it does not parse (providers/sendspin/player.py:181-197). */
        fun parseSendspin(s: String): Pair<String, RateBits>? {
            val t = s.split(':')
            if (t.size != 4) return null
            val r = t[1].toIntOrNull() ?: return null; val b = t[2].toIntOrNull() ?: return null
            return t[0] to RateBits(r, b)
        }
    }
}

/** The rate the app makes its test sounds at, and why. */
class RatePick(
    val rate: Int,
    /** True when MA's report does not settle the speaker's native rate: the UI asks the user to confirm [rate] or pick from [candidates]. */
    val needsConfirm: Boolean,
    /** Plain-words reason (for the Setup fact and the log). */
    val reason: String,
    /** The rate Music Assistant will send to the speaker for a test sound made at [rate] (same as [rate] unless a setting forces another). */
    val maOutputRate: Int?,
    val candidates: List<Int>,
    val warnings: List<String>,
    val reported: PlayerRates,
    /** True once the user confirmed or chose it (set by [confirmed]). */
    val userConfirmed: Boolean = false,
) {
    fun confirmed(rate: Int = this.rate): RatePick =
        RatePick(rate, false, if (rate == this.rate) reason else "chosen by you (${NativeRate.khz(rate)})", NativeRate.outputRate(rate, reported), candidates, warnings, reported, true)
}

/**
 * The speaker's native output rate, by the rule Music Assistant itself uses to choose the stream's rate (server 2.10.15):
 *  - The player's supported rates: Player.get_supported_sample_rates(), models/player.py:1484-1512: the provider's declared list, else
 *    the `sample_rates` setting, else 44.1 kHz/16. MA exposes the setting (config/players/get) only for players that do not declare
 *    their own list (controllers/config/players.py:694-695); Sendspin's list is the formats its client advertises (providers/sendspin
 *    /player.py:1387-1413).
 *  - A single queue item (not flow mode): select_pcm_format, controllers/streams/audio.py:1306-1316, picks the highest supported rate
 *    <= the source rate; get_output_format :1250-1255 keeps the source rate when it is supported, else the highest supported.
 *  - Flow mode (and every Sendspin session, player.py:1724-1741): select_flow_pcm_format, audio.py:1373-1416: "highest" = max supported,
 *    "48000"/"96000" = the highest supported rate at or below 48/96 kHz (_snap_supported_rate_down, :268-273), and the default "smart"
 *    / "bit_perfect" anchor at the first track's rate, kept when supported, else the next higher supported rate (_snap_supported_rate_up,
 *    :257-265).
 *  - A lossy output codec (mp3, aac ...) caps the rate at 48 kHz and 16 bit (get_output_format, audio.py:1262-1265).
 * So a test sound made at a rate the player supports passes through unresampled, unless flow mode is fixed at another rate. The
 * speaker's NATIVE rate is the one rate it supports, the rate a fixed flow setting forces, or the Sendspin client's own first format
 * (its preference, player.py:2405-2412 "client priority order"). With several supported rates and nothing else to go on MA does not say
 * which is native: the pick is then the mic's rate when the speaker takes it (no rate conversion in the analysis), else the lowest
 * supported rate, and the user is asked to confirm.
 */
object NativeRate {
    private val LOSSY = setOf("mp3", "aac", "ogg", "opus", "vorbis", "m4a")
    /** MA's cap for a lossy output codec (audio.py:1265). */
    private const val LOSSY_CAP = 48_000
    private const val QUALITY_COMPRESSED = "compressed"
    /** The rates offered when Music Assistant does not say what the speaker takes. */
    val OFFERED_WHEN_NOT_REPORTED = listOf(44_100, 48_000, 96_000)

    fun khz(rate: Int): String = if (rate % 1000 == 0) "${rate / 1000}\u00A0kHz" else "${"%.1f".format(java.util.Locale.US, rate / 1000.0).trimEnd('0').trimEnd('.')}\u00A0kHz"

    private fun snapDown(target: Int, s: List<Int>) = if (target in s) target else s.filter { it < target }.maxOrNull() ?: s.min()
    private fun snapUp(target: Int, s: List<Int>): Int {
        if (target in s) return target
        s.filter { it > target }.minOrNull()?.let { return it }
        return s.filter { target % it == 0 }.maxOrNull() ?: s.max()
    }

    /** The rate MA streams a source made at [rate] to this player (null when MA does not report enough to tell). */
    fun outputRate(rate: Int, r: PlayerRates): Int? {
        val s = r.rates ?: return null
        if (s.isEmpty()) return null
        val out = if (r.flowMode == true) when (r.flowModeSampleRate) {
            "highest" -> s.max()
            "48000" -> snapDown(48_000, s)
            "96000" -> snapDown(96_000, s)
            else -> snapUp(rate, s)
        } else s.filter { it <= rate }.maxOrNull() ?: s.min()  // select_pcm_format's snap-down (audio.py:1312-1315), kept by get_output_format
        return if (r.outputCodec?.lowercase() in LOSSY) minOf(LOSSY_CAP, out) else out
    }

    fun pick(r: PlayerRates, captureRate: Int): RatePick {
        val warnings = ArrayList<String>()
        if (r.playbackQuality == QUALITY_COMPRESSED) warnings +=
            "Music Assistant sends this speaker compressed audio, a lossy format: set its \"playback quality\" setting to a lossless choice for a clean measurement."
        val lossy = r.outputCodec?.lowercase()?.takeIf { it in LOSSY }
        if (lossy != null) warnings += "Music Assistant sends this speaker $lossy, a lossy format, at no more than ${khz(LOSSY_CAP)}: set its output codec to FLAC or WAV for a clean measurement."
        var s = r.rates ?: emptyList()
        if (lossy != null && s.isNotEmpty()) s = s.filter { it <= LOSSY_CAP }.ifEmpty { listOf(LOSSY_CAP) }
        fun done(rate: Int, confirm: Boolean, why: String) = RatePick(rate, confirm, why, outputRate(rate, r), s, warnings, r)

        if (s.isEmpty()) {
            // MA 2.11 has no rate setting at all (its config has playback_quality instead): the user chooses, the stream check guards
            val who = if (r.playbackQuality != null) "This Music Assistant version" else "Music Assistant"
            return RatePick(
                captureRate, true,
                "$who does not report this speaker's sample rates; ${khz(captureRate)} (the microphone's rate) is used unless you choose another. The stream check shows the rate Music Assistant really sends.",
                null, OFFERED_WHEN_NOT_REPORTED, warnings, r,
            )
        }
        val fixed = if (r.flowMode == true) r.flowModeSampleRate?.takeIf { it in setOf("highest", "48000", "96000") } else null
        if (fixed != null) {
            val out = outputRate(s.first(), r)!!
            return done(out, false, "Music Assistant's flow-mode sample rate for this speaker is set to \"$fixed\", so it sends ${khz(out)} whatever the source")
        }
        if (r.source == RatesSource.SENDSPIN_FIXED_FORMAT) return done(s.first(), false, "the speaker's Sendspin format is set to ${r.sendspinPreferred} in Music Assistant")
        if (r.source == RatesSource.SENDSPIN_FORMATS) {
            val first = r.sendspinFormats.firstOrNull()?.let { PlayerRates.parseSendspin(it)?.second?.rate }?.takeIf { it in s }
            if (first != null) return done(first, false, "the speaker lists ${r.sendspinFormats.first()} first among its Sendspin formats (its own preference)")
        }
        if (s.size == 1) return done(s.single(), false, "the only sample rate Music Assistant lists for this speaker")
        val pick = if (captureRate in s) captureRate else s.min()
        return done(
            pick, true,
            "Music Assistant lists several rates for this speaker (${s.joinToString(", ") { khz(it) }}) and passes any of them through unchanged; " +
                "it does not say which is the speaker's own. ${khz(pick)} is used unless you choose another.",
        )
    }
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
