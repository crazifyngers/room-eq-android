package app.roomeq.android.engine

import app.roomeq.android.core.analysis.MicDrift
import app.roomeq.android.core.analysis.SplCalibration
import app.roomeq.android.core.analysis.SplScale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The offset a user's SPL meter gave for a mic (v0.3.7). One entry per mic id ([SplCalibration.micId]); stored in the app's key-value store. */
class SplCalibrationStore(private val kv: KeyValuePort) {
    fun get(micId: String): SplCalibration? = runCatching {
        val o = Json.parseToJsonElement(kv.get(key(micId)) ?: return null).jsonObject
        SplCalibration(micId, (o["offset_db"] as JsonPrimitive).content.toDouble(), (o["at_ms"] as JsonPrimitive).content.toLong(),
            (o["reading_db"] as JsonPrimitive).content.toDouble(), (o["measured_dbfs"] as JsonPrimitive).content.toDouble())
    }.getOrNull()

    fun put(c: SplCalibration) = kv.put(key(c.micId), buildJsonObject {
        put("offset_db", c.offsetDb); put("at_ms", c.atMs); put("reading_db", c.readingDb); put("measured_dbfs", c.measuredDbfs)
    }.toString())

    fun clear(micId: String) = kv.remove(key(micId))

    private fun key(micId: String) = "spl_cal.$micId"
}

/** The room noise of past sessions per mic, for [MicDrift]: the last [KEEP] entries of each mic id, one per session key. */
class MicDriftStore(private val kv: KeyValuePort) {
    fun entries(micId: String): List<MicDrift.Entry> = runCatching {
        (Json.parseToJsonElement(kv.get(key(micId)) ?: return emptyList()) as JsonArray).map { e ->
            val o = e.jsonObject
            MicDrift.Entry(
                (o["key"] as JsonPrimitive).content, micId, (o["cond"] as JsonPrimitive).content, (o["at_ms"] as JsonPrimitive).content.toLong(),
                (o["noise_dbfs"] as JsonPrimitive).content.toDouble(), (o["noise_spl_est"] as? JsonPrimitive)?.doubleOrNull, (o["peak_dbfs"] as? JsonPrimitive)?.doubleOrNull,
            )
        }
    }.getOrDefault(emptyList())

    /** Adds [e], or replaces the entry of the same session key (a second level check in one session, spots measured since). */
    fun record(e: MicDrift.Entry) {
        val all = entries(e.micId).filter { it.key != e.key } + e
        kv.put(key(e.micId), buildJsonArray {
            all.sortedBy { it.atMs }.takeLast(KEEP).forEach { x ->
                add(buildJsonObject {
                    put("key", x.key); put("cond", x.conditions); put("at_ms", x.atMs); put("noise_dbfs", x.noiseDbfs)
                    x.noiseSplEstimate?.let { put("noise_spl_est", it) }; x.peakDbfs?.let { put("peak_dbfs", it) }
                })
            }
        }.toString())
    }

    /** Records [now] and returns the note when it is over the limit from the earlier sessions (see [MicDrift.note]). */
    fun recordAndCheck(now: MicDrift.Entry): String? {
        val earlier = entries(now.micId)
        record(now)
        return MicDrift.note(earlier, now)
    }

    private fun key(micId: String) = "mic_drift.$micId"
    companion object { const val KEEP = 30 }
}

/** What a session file and the export say about how the dB SPL numbers were made. */
class SplRecord(
    val method: String, val offsetDb: Double, val sensFactorDb: Double?, val calibratedAtMs: Long?, val micId: String?, val driftNote: String? = null,
) {
    fun scale(): SplScale? = SplScale.restore(method, offsetDb, calibratedAtMs, sensFactorDb)

    fun toJson(): JsonObject = buildJsonObject {
        put("method", method); put("offset_db", offsetDb)
        sensFactorDb?.let { put("sens_factor_db", it) }; calibratedAtMs?.let { put("calibrated_at_ms", it) }
        micId?.let { put("mic_id", it) }; driftNote?.let { put("drift_note", it) }
        put("dbfs_convention", DBFS_CONVENTION)
        put("text", if (method == SplScale.Method.CALIBRATED.key) "dB SPL = dBFS + offset; the offset is an SPL meter's reading minus the dBFS the mic recorded of the same noise."
            else "Estimate: dB SPL = dBFS + (94 - Sens Factor), the Sens Factor read as REW describes it (the dBFS the mic reads for a 94\u00A0dB calibrator at full input gain). Right only while the mic gain is unchanged.")
    }

    companion object {
        const val DBFS_CONVENTION = "RMS of the samples: a full-scale sine reads -3.01\u00A0dBFS (REW's default), a full-scale square wave 0\u00A0dBFS"
        fun of(scale: SplScale, micId: String?, driftNote: String? = null) = SplRecord(scale.method.key, scale.offsetDb, scale.sensFactorDb, scale.calibratedAtMs, micId ?: scale.micId, driftNote)
        fun fromJson(o: JsonObject): SplRecord? {
            val m = (o["method"] as? JsonPrimitive)?.contentOrNull ?: return null
            val off = (o["offset_db"] as? JsonPrimitive)?.doubleOrNull ?: return null
            return SplRecord(m, off, (o["sens_factor_db"] as? JsonPrimitive)?.doubleOrNull, (o["calibrated_at_ms"] as? JsonPrimitive)?.longOrNull,
                (o["mic_id"] as? JsonPrimitive)?.contentOrNull, (o["drift_note"] as? JsonPrimitive)?.contentOrNull)
        }
    }
}
