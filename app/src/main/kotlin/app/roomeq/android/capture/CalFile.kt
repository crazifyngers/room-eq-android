package app.roomeq.android.capture

import kotlin.math.ln

/**
 * Microphone calibration file (REW / Dayton / UMIK style).
 *
 * TEMPORARY: a minimal parser local to the app. Card A's `MicCal` (in :core) should replace it
 * once on main.
 *
 * Rules (REW calfiles): numeric lines only, `freq dB [phase]`, separators space/tab/comma; lines that
 * do not start with a number (quoted "Sens Factor ..." header, `*1000Hz ...`, comments) are ignored.
 * The dB values are SUBTRACTED from the measurement.
 */
class CalFile(val freqs: DoubleArray, val db: DoubleArray, val header: String?) {
    val points get() = freqs.size
    val minHz get() = freqs.first()
    val maxHz get() = freqs.last()

    /** Correction in dB at [hz] (log-frequency linear interpolation, flat beyond the ends). */
    fun dbAt(hz: Double): Double {
        if (hz <= freqs.first()) return db.first()
        if (hz >= freqs.last()) return db.last()
        var lo = 0
        var hi = freqs.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (freqs[mid] <= hz) lo = mid else hi = mid
        }
        val t = (ln(hz) - ln(freqs[lo])) / (ln(freqs[hi]) - ln(freqs[lo]))
        return db[lo] + t * (db[hi] - db[lo])
    }

    fun summary(): String =
        "$points points, ${app.roomeq.android.core.DisplayFmt.hzRange(minHz, maxHz)}, header: ${header ?: "none"}"

    companion object {
        /** Returns null if the text holds fewer than 2 numeric lines. */
        fun parse(text: String): CalFile? {
            val f = ArrayList<Double>()
            val d = ArrayList<Double>()
            var header: String? = null
            for (raw in text.removePrefix("\uFEFF").lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val parts = line.split(Regex("[\\s,;]+"))
                val a = parts.getOrNull(0)?.toDoubleOrNull()
                val b = parts.getOrNull(1)?.toDoubleOrNull()
                if (a == null || b == null) {
                    if (header == null && f.isEmpty()) header = line.trim('"').take(120)
                    continue
                }
                if (a <= 0.0) continue
                f.add(a); d.add(b)
            }
            if (f.size < 2) return null
            val order = f.indices.sortedBy { f[it] }
            return CalFile(
                DoubleArray(order.size) { f[order[it]] },
                DoubleArray(order.size) { d[order[it]] },
                header,
            )
        }
    }
}
