package app.roomeq.android.core.analysis

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * Sound pressure level (dB SPL) from the level the microphone recorded (dBFS).
 *
 * dBFS convention (the same as REW's default): the RMS of the samples, so a sine whose peaks reach digital full scale reads
 * -3.01 dBFS and a square wave at full scale reads 0 dBFS. Every dBFS number in this app is that RMS (peaks are sample peaks).
 *
 * An ESTIMATE comes from the Sens Factor in the mic calibration file. REW's description of that number (calfiles help): "the input
 * dBFS reading the mic will produce when driven by a 94 dB calibrator with the input volume set to maximum". So
 * `dB SPL = dBFS + (94 - sensFactor)`; a file with Sens Factor -25.014 dB gives dBFS + 119.014. It is only right while the mic
 * gain is what it was when the Sens Factor applies (Android cannot read or set a USB mic's gain), so it is always shown as an estimate.
 * A CALIBRATED scale replaces the estimate: offset = what an SPL meter read minus the dBFS the mic recorded at the same time.
 */
class SplScale private constructor(
    val method: Method, val offsetDb: Double, val calibratedAtMs: Long?, val sensFactorDb: Double?, val micId: String?,
) {
    enum class Method(val key: String) { ESTIMATE("estimate_from_sens_factor"), CALIBRATED("calibrated_with_spl_meter") }

    /** dB SPL for a recorded level in dBFS. */
    fun spl(dbfs: Double): Double = dbfs + offsetDb

    val calibrated: Boolean get() = method == Method.CALIBRATED

    /** " (estimate)" or " (calibrated Dec 7, 2026)". */
    val tag: String get() = if (calibrated) " (calibrated ${dateText(calibratedAtMs!!)})" else " (estimate)"

    /** "≈ 87 dB SPL (estimate)" or "87 dB SPL (calibrated Dec 7, 2026)"; "—" for a level that is not a number. */
    fun text(dbfs: Double): String = if (!dbfs.isFinite() || dbfs < -150.0) "\u2014" else "${number(dbfs)}\u00A0dB\u00A0SPL$tag"

    /** The number alone, with the approximation sign for an estimate ("≈ 87" / "87"). */
    fun number(dbfs: Double): String = (if (calibrated) "" else "\u2248\u00A0") + Math.round(spl(dbfs)).toString()

    /** The column title for tables: "Signal (dB SPL, estimate)". */
    fun unitTag(): String = if (calibrated) "dB SPL, calibrated" else "dB SPL, estimate"

    /** One sentence for the screen: how the numbers were made. */
    fun methodLine(): String = if (calibrated)
        "dB SPL is calibrated: the microphone level plus ${"%.1f".format(Locale.US, offsetDb)}\u00A0dB, set against an SPL meter on ${dateText(calibratedAtMs!!)}."
    else
        "dB SPL is an estimate from the Sens Factor in the mic calibration file (${"%.1f".format(Locale.US, sensFactorDb)}\u00A0dB): the microphone level plus ${"%.1f".format(Locale.US, offsetDb)}\u00A0dB. It is right only if the mic gain is the one the file was made at. Calibrate with an SPL meter to remove the doubt."

    companion object {
        /** The level a calibrator makes (dB SPL) in REW's definition of the Sens Factor. */
        const val CALIBRATOR_DB = 94.0

        /** The estimate from a Sens Factor; null when the file has none (then only dBFS is shown). */
        fun estimate(sensFactorDb: Double?): SplScale? =
            sensFactorDb?.takeIf { it.isFinite() }?.let { SplScale(Method.ESTIMATE, CALIBRATOR_DB - it, null, it, null) }

        fun calibrated(c: SplCalibration): SplScale = SplScale(Method.CALIBRATED, c.offsetDb, c.atMs, null, c.micId)

        /** A stored calibration wins; else the Sens Factor's estimate; else null. */
        fun choose(sensFactorDb: Double?, cal: SplCalibration?): SplScale? = cal?.let { calibrated(it) } ?: estimate(sensFactorDb)

        /** Rebuilds a scale from what a session file stored. */
        fun restore(method: String, offsetDb: Double, calibratedAtMs: Long?, sensFactorDb: Double?): SplScale? = when (method) {
            Method.CALIBRATED.key -> calibratedAtMs?.let { SplScale(Method.CALIBRATED, offsetDb, it, null, null) }
            Method.ESTIMATE.key -> SplScale(Method.ESTIMATE, offsetDb, null, sensFactorDb ?: (CALIBRATOR_DB - offsetDb), null)
            else -> null
        }

        fun dateText(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US).format(Instant.ofEpochMilli(ms).atZone(zone))
    }
}

/**
 * The offset the user's SPL meter gave for one mic: [offsetDb] = [readingDb] (meter, C- or Z-weighted, slow) minus [measuredDbfs]
 * (the dBFS the mic recorded of the same noise). [micId] is the calibration file's serial number, else the input's own key.
 */
data class SplCalibration(val micId: String, val offsetDb: Double, val atMs: Long, val readingDb: Double, val measuredDbfs: Double) {
    companion object {
        /** Meter readings outside this range cannot be a phone-speaker test (the meter was misread or the wrong thing was typed). */
        val READING_RANGE = 30.0..130.0
        fun of(micId: String, readingDb: Double, measuredDbfs: Double, atMs: Long): SplCalibration {
            require(readingDb in READING_RANGE) { "The meter reading must be between ${READING_RANGE.start.toInt()} and ${READING_RANGE.endInclusive.toInt()}\u00A0dB." }
            require(measuredDbfs.isFinite() && measuredDbfs > -150.0) { "The microphone level was not measured." }
            return SplCalibration(micId, readingDb - measuredDbfs, atMs, readingDb, measuredDbfs)
        }
    }
}

/**
 * Has the mic's gain changed? A session's room noise (dBFS, from the level check) is compared with the median of earlier
 * sessions of the same mic (same serial) in similar conditions (same sample rate and input). The noise of a room is not exactly
 * the same every time, so the limit is [LIMIT_DB] and at least [MIN_EARLIER] earlier sessions are needed: with fewer there is nothing to compare.
 */
object MicDrift {
    const val LIMIT_DB = 6.0
    const val MIN_EARLIER = 2
    const val NOTE = "Mic gain may have changed; SPL estimates may be off."

    /** One session's record: [key] is the session, [noiseDbfs] the room noise of its level check (what the mic check reads), [noiseSplEstimate] the same as dB SPL under the scale in force then (null: none), [peakDbfs] the peak of that check. */
    data class Entry(
        val key: String, val micId: String, val conditions: String, val atMs: Long, val noiseDbfs: Double,
        val noiseSplEstimate: Double? = null, val peakDbfs: Double? = null,
    )

    fun conditions(sampleRate: Int, inputKey: String) = "$sampleRate Hz|$inputKey"

    fun median(v: List<Double>): Double? {
        if (v.isEmpty()) return null
        val s = v.sorted(); val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    class Verdict(val medianDbfs: Double, val earlierCount: Int, val differenceDb: Double)

    /** The comparison, or null when there are too few earlier sessions of this mic in these conditions. */
    fun compare(earlier: List<Entry>, now: Entry): Verdict? {
        val same = earlier.filter { it.key != now.key && it.micId == now.micId && it.conditions == now.conditions && it.noiseDbfs.isFinite() && it.noiseDbfs > -150.0 }
        if (same.size < MIN_EARLIER || !now.noiseDbfs.isFinite()) return null
        val m = median(same.map { it.noiseDbfs })!!
        return Verdict(m, same.size, now.noiseDbfs - m)
    }

    /** The note to show, or null (no difference over the limit, or nothing to compare with). */
    fun note(earlier: List<Entry>, now: Entry): String? = compare(earlier, now)?.takeIf { abs(it.differenceDb) > LIMIT_DB }?.let { NOTE }
}
