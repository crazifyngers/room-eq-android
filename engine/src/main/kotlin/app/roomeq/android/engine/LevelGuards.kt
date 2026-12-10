package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.loudness.LevelPrediction
import app.roomeq.android.ma.JsonCanon
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** The level match cannot use the microphone it was given (not the session's USB mic, or not connected). Nothing was changed or played. */
open class LevelMatchMicException(message: String) : IllegalStateException(message)

/** A preset was asked for but Music Assistant does not report it as the live chain, so it is not measured. */
class PresetNotConfirmedException(message: String) : IllegalStateException(message)

/** One preset's predicted and measured level change against the reference, for the refusal and the summary. */
class TrustRow(val curve: String, val predictedDb: Double, val measuredDb: Double)

/**
 * The measured levels did not move the way the filters say they must, so the measurement is not trustworthy. Nothing was saved.
 * [rows] are relative to [referenceCurve] (Uncorrected when the set has it).
 */
class LevelMatchUntrustworthyException(val referenceCurve: String, val rows: List<TrustRow>) :
    IllegalStateException(message(referenceCurve, rows)) {
    companion object {
        const val TITLE = "Levels did not change between presets"
        fun message(ref: String, rows: List<TrustRow>): String = buildString {
            append("Levels did not change between presets, so the measurement is not trustworthy. Nothing was saved.\n\n")
            append("The filters of these presets should change the level of the test noise by the amounts below (against $ref), but the microphone measured almost no difference:")
            rows.forEach { append("\n${it.curve}: predicted ${DisplayFmt.dbSigned(it.predictedDb)}, measured ${DisplayFmt.dbSigned(it.measuredDb)}") }
            append("\n\nCheck that the USB measurement microphone is the one picked, that it faces the speaker, and that the speaker is playing the test noise through its sound settings. Then run the level match again.")
        }
    }
}

/** Where the filters of a preset are read for the prediction, and how a live read-back is compared with a preset. */
object LevelGuards {
    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.dbl(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

    private fun filters(cfg: JsonObject): List<JsonObject> = (cfg["filters"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

    /** The total preamp (dB) of one parametric_eq filter: its preamp plus the mean of its per-channel preamps. */
    private fun preampOf(f: JsonObject): Double {
        val base = f.dbl("preamp") ?: 0.0
        val pc = (f["per_channel_preamp"] as? JsonObject)?.values?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }.orEmpty()
        return base + if (pc.isEmpty()) 0.0 else pc.average()
    }

    /** Predicted change (dB) of [config]'s enabled parametric EQ on the level-match noise, against no EQ. 0 when the chain is off. */
    fun predictedChangeDb(config: JsonObject, rate: Int, loHz: Double, hiHz: Double, micCal: MicCal?): Double {
        if (config.bool("enabled") == false) return 0.0
        var preamp = 0.0
        val bands = ArrayList<Band>()
        for (f in filters(config)) {
            if (f.bool("enabled") == false || f.str("type") != "parametric_eq") continue
            preamp += preampOf(f)
            (f["bands"] as? JsonArray)?.forEach { e ->
                val b = e as? JsonObject ?: return@forEach
                if (b.bool("enabled") == false) return@forEach
                val type = runCatching { BandType.fromMaName(b.str("type") ?: "peak") }.getOrNull() ?: return@forEach
                val fr = b.dbl("frequency") ?: return@forEach
                val q = b.dbl("q") ?: 0.7071
                val g = b.dbl("gain") ?: 0.0
                if (fr <= 0.0 || fr > 100_000.0 || q !in 0.01..100.0 || g !in -60.0..60.0) return@forEach
                bands += Band(type, fr, g, q, true)
            }
        }
        return LevelPrediction.changeDb(bands, preamp, rate, loHz, hiHz, micCal)
    }

    /** Every filter of [cfg] except the app's level-match gain. */
    private fun withoutGain(cfg: JsonObject): JsonArray = JsonArray(filters(cfg).filter { it.str("type") != "gain" })

    /**
     * True when the live config [live] (read back from Music Assistant) is switched on, holds the chain of [preset] (every filter but the app's
     * gain; fields only one side reports are ignored) and has its level-match gain OFF ([gainDb] null) or ON at [gainDb].
     */
    fun liveIs(live: JsonObject, preset: JsonObject, gainDb: Double?): Boolean {
        if (live.bool("enabled") != true) return false
        if (!JsonCanon.compatible(withoutGain(live), withoutGain(preset))) return false
        val g = filters(live).firstOrNull { it.str("type") == "gain" }
        return if (gainDb == null) g == null || g.bool("enabled") != true
        else g != null && g.bool("enabled") == true && kotlin.math.abs((g.dbl("gain") ?: Double.NaN) - gainDb) < 0.05
    }

    /** The USB input to measure with: the one the session picked ([sessionKey]), else the only USB input. Throws [LevelMatchMicException] with a plain message. */
    fun chooseMic(devices: List<InputDeviceId>, sessionKey: String?): InputDeviceId {
        val usb = devices.filter { it.usb }
        if (sessionKey != null) {
            val d = devices.firstOrNull { it.key == sessionKey }
            if (d == null) throw LevelMatchMicException("The microphone this session measures with (${sessionKey.substringBefore('|')}) is not connected. Plug it in, then run the level match again. The phone's own microphone is never used for a level match.")
            if (!d.usb) throw LevelMatchMicException("The session's microphone is ${d.text}, which is not a USB microphone. The level match needs the USB measurement microphone. Plug it in, pick it in the session, then run the level match again.")
            return d
        }
        return usb.firstOrNull() ?: throw LevelMatchMicException("No USB measurement microphone is connected. Plug it in, then run the level match again. The phone's own microphone is never used for a level match.")
    }
}
