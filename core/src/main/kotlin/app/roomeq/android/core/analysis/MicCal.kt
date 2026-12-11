package app.roomeq.android.core.analysis

import kotlin.math.ln

/**
 * Microphone calibration file (REW / Dayton UMM-6 / miniDSP UMIK-1 / iMM-6 layouts).
 *
 * Rules (REW calfiles.html): only lines that start with a number are data,
 * `freq dB [phase]` separated by space, tab, comma or semicolon; every other line (the quoted `"Sens Factor =...` header,
 * `*1000Hz<TAB>-40.0`, blank lines, comments) is ignored; CRLF/LF/BOM tolerated. The dB values are SUBTRACTED from the measurement.
 * The Sens Factor never changes the measured response (relative measurements); it only gives the dB SPL estimate ([SplScale]).
 */
class MicCal(val freqHz: DoubleArray, val db: DoubleArray, val headerLines: List<String> = emptyList(), val sensFactorDb: Double? = null) {
    init {
        require(freqHz.size >= 2) { "calibration needs at least two points" }
        require(freqHz.size == db.size)
        for (i in 1 until freqHz.size) require(freqHz[i] > freqHz[i - 1]) { "frequencies must ascend" }
        require(freqHz[0] > 0)
    }

    /** The mic's serial number from the header ("SERNO: 8001234" with or without spaces or a colon); null when the file has none. */
    val serial: String? get() = serialOf(headerLines)

    val minHz: Double get() = freqHz.first()
    val maxHz: Double get() = freqHz.last()

    /** Cal range as (lowest Hz, highest Hz). Outside it the end values are held; use [inRange] to flag it. */
    val rangeHz: Pair<Double, Double> get() = minHz to maxHz
    fun inRange(f: Double): Boolean = f >= minHz && f <= maxHz

    /** Cal value at [f] Hz: linear in dB versus log f; end values held outside the range. */
    fun dbAt(f: Double): Double {
        if (f <= freqHz.first()) return db.first()
        if (f >= freqHz.last()) return db.last()
        var lo = 0; var hi = freqHz.size - 1
        while (hi - lo > 1) { val mid = (lo + hi) ushr 1; if (freqHz[mid] <= f) lo = mid else hi = mid }
        val t = (ln(f) - ln(freqHz[lo])) / (ln(freqHz[hi]) - ln(freqHz[lo]))
        return db[lo] + t * (db[hi] - db[lo])
    }

    /** Measured dB minus cal dB at each frequency (REW rule). */
    fun subtractFrom(freqs: DoubleArray, levelDb: DoubleArray): DoubleArray =
        DoubleArray(levelDb.size) { levelDb[it] - dbAt(freqs[it]) }

    fun apply(r: FrequencyResponse): FrequencyResponse = r.copy(levelDb = subtractFrom(r.freqHz, r.levelDb))

    companion object {
        private val sensRegex = Regex("""Sens\s*Factor\s*=\s*([-+]?[0-9]*\.?[0-9]+)\s*dB""", RegexOption.IGNORE_CASE)
        private val serialRegex = Regex("""SER\s*NO\s*[:=]?\s*([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)

        /** The serial number in the first header line that has one. */
        fun serialOf(header: List<String>): String? = header.firstNotNullOfOrNull { serialRegex.find(it)?.groupValues?.get(1) }

        /** @throws IllegalArgumentException when fewer than two numeric lines are found or frequencies do not ascend after sorting. */
        fun parse(text: String): MicCal {
            val f = ArrayList<Double>(); val d = ArrayList<Double>(); val header = ArrayList<String>()
            for (raw in text.removePrefix("\uFEFF").split('\n')) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val c = line[0]
                if (!(c.isDigit() || c == '-' || c == '+' || c == '.')) { header.add(line); continue }
                val tok = splitNumberColumns(line)
                val hz = tok.getOrNull(0)?.toDoubleOrNull()
                val g = tok.getOrNull(1)?.toDoubleOrNull()
                if (hz == null || g == null || !hz.isFinite() || !g.isFinite()) { header.add(line); continue }
                if (hz <= 0.0) continue
                f.add(hz); d.add(g)
            }
            require(f.size >= 2) { "no calibration data lines found" }
            val order = f.indices.sortedBy { f[it] }
            val ff = ArrayList<Double>(); val dd = ArrayList<Double>()
            for (i in order) { if (ff.isNotEmpty() && f[i] <= ff.last()) continue; ff.add(f[i]); dd.add(d[i]) }
            val sens = header.firstNotNullOfOrNull { sensRegex.find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
            return MicCal(ff.toDoubleArray(), dd.toDoubleArray(), header, sens)
        }
    }
}
