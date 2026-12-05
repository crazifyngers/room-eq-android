package app.roomeq.android.core

import java.util.Locale
import kotlin.math.abs

/**
 * The number formats for every user-visible string built in core and engine (the app's screens use the same rules in
 * `ui/Fmt.kt`, which engine and core cannot call). Always '.' decimal point; a NON-BREAKING space (U+00A0) between a number and
 * its unit so a line wrap never splits them: "20 Hz", "5 dB", "1.0 %", "2.35 kHz".
 *
 * Hz: below 100 one decimal ("45.3 Hz"), 100-999 whole ("120 Hz"), 1 kHz and up as kHz with up to 2 decimals ("2.35 kHz", "20 kHz").
 */
object DisplayFmt {
    private val L = Locale.US

    /** Non-breaking space: goes between every number and its unit. */
    const val NB = "\u00A0"

    private fun f(pattern: String, v: Double): String = String.format(L, pattern, v).let { if (it.matches(Regex("-0(\\.0+)?"))) it.substring(1) else it }

    /** Hz as a plain number (one decimal below 100, whole from 100 up to 999.4, "-" when not finite). */
    fun hzNumber(v: Double): String = if (!v.isFinite()) "-" else if (abs(v) >= 99.95) f("%.0f", v) else f("%.1f", v)

    /** "45.3 Hz" / "120 Hz" / "2.35 kHz" / "20 kHz". */
    fun hz(v: Double): String = if (!v.isFinite()) "-" else if (abs(v) >= 999.5) "${khzNumber(v / 1000)}${NB}kHz" else "${hzNumber(v)}${NB}Hz"

    private fun khzNumber(k: Double): String = f("%.2f", k).trimEnd('0').trimEnd('.')

    /** A whole value below 100 Hz drops the ".0" ("10 Hz"), 28.3 Hz keeps its decimal: for ranges and settings text, not table cells. */
    fun hzWhole(v: Double): String = if (v.isFinite() && abs(v) < 99.95 && abs(v - Math.rint(v)) < 0.05) "${f("%.0f", v)}${NB}Hz" else hz(v)

    /** "10 Hz to 20 kHz", "28.3 Hz to 1.34 kHz". */
    fun hzRange(a: Double, b: Double): String = "${hzWhole(a)}${NB}to${NB}${hzWhole(b)}"

    /** "25 to 45 Hz" style span (both ends in the same unit when both are below 1 kHz or both above). */
    fun hzSpan(a: Double, b: Double): String {
        val ka = abs(a) >= 999.5; val kb = abs(b) >= 999.5
        return when {
            !ka && !kb -> "${hzNumber(a)} to ${hzNumber(b)}${NB}Hz"
            ka && kb -> "${khzNumber(a / 1000)} to ${khzNumber(b / 1000)}${NB}kHz"
            else -> "${hz(a)} to ${hz(b)}"
        }
    }

    fun withUnit(number: String, unit: String): String = "$number$NB$unit"

    /** dB with one decimal ("-3.2", "0.0"). */
    fun dbNumber(v: Double): String = if (!v.isFinite()) "-" else f("%.1f", v)
    fun db(v: Double): String = if (!v.isFinite()) "-" else "${dbNumber(v)}${NB}dB"
    /** dB without decimals ("20 dB"), for round thresholds. */
    fun dbWhole(v: Double): String = if (!v.isFinite()) "-" else "${f("%.0f", v)}${NB}dB"
    fun dbSigned(v: Double): String = if (!v.isFinite()) "-" else f("%.1f", v).let { if (v > 0 && it != "0.0") "+$it" else it }.let { "$it${NB}dB" }
    fun dbfs(v: Double): String = if (!v.isFinite()) "-" else "${dbNumber(v)}${NB}dBFS"

    /** Percent: one decimal from 1 %, two below ("3.0 %", "0.50 %"); whole numbers stay whole when [trim] ("3 %"). */
    fun pct(v: Double, trim: Boolean = false): String {
        if (!v.isFinite()) return "-"
        val s = if (trim && v == Math.floor(v)) f("%.0f", v) else if (abs(v) >= 1) f("%.1f", v) else f("%.2f", v)
        return "$s${NB}%"
    }

    /** Seconds with the unit ("3 s", "1.5 s"): whole numbers without decimals. */
    fun sec(v: Double): String = if (!v.isFinite()) "-" else "${if (v == Math.floor(v)) f("%.0f", v) else f("%.1f", v)}${NB}s"
    fun ms(v: Double): String = if (!v.isFinite()) "-" else "${f("%.0f", v)}${NB}ms"
    /** v0.3.1: a clock offset, "+14.1 ppm". */
    fun ppm(v: Double): String = if (!v.isFinite()) "-" else "${f("%+.1f", v)}${NB}ppm"

    /** A volume as Music Assistant reports it ("32", or "?" when it reports none): "32 %" / "unknown". Never a bare number. */
    fun volume(text: String): String = text.trim().toDoubleOrNull()?.let { "${f("%.0f", it)}${NB}%" } ?: "unknown"
}
