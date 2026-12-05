package app.roomeq.android.core.target

/**
 * Imports house-curve files. Formats (sources: REW and Room EQ Wizard curve-file documentation):
 * - REW house curve (help housecurve.html): lines starting with a number are data, `freq dB` separated by space, tab or
 *   comma; others ignored; ascending frequency.
 * - HouseCurve .txt/.frd: `freq gain [phase]` separated by space/tab/comma; non-numeric lines ignored.
 * - AutoEq CSV: header `frequency,raw` (or headerless), separators `, ; tab |`, decimal comma allowed with `;`/tab.
 * - Dirac `.targetcurve`: upper-case section keys (NAME, DEVICENAME, BREAKPOINTS, LOWLIMITHZ, HIGHLIMITHZ), values on the
 *   following lines, BREAKPOINTS strictly ascending `freq dB` (layout as read and written by teolbb/curveforge, MIT).
 * Values are kept as written (no re-anchoring); the level is fitted to the measurement later.
 */
object CurveImporter {
    enum class Format { DIRAC_TARGETCURVE, TEXT_COLUMNS }

    class ImportedCurve(val curve: TabulatedCurve, val format: Format, val lowLimitHz: Double? = null, val highLimitHz: Double? = null)

    fun parse(text: String, name: String = "Imported curve"): ImportedCurve {
        val lines = text.removePrefix("\uFEFF").lines()
        return if (lines.any { it.trim() == "BREAKPOINTS" }) parseDirac(lines, name) else parseColumns(lines, name)
    }

    private fun parseDirac(lines: List<String>, fallbackName: String): ImportedCurve {
        val sections = linkedMapOf<String, MutableList<String>>()
        var current: String? = null
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val capsWord = line.all { it.isUpperCase() || it.isDigit() || it == '_' } && line.any { it.isLetter() }
            // A value such as an upper-case NAME is not a key: unknown keys only count once the open section has a value.
            if (line in DIRAC_KEYS || (capsWord && (current == null || sections.getValue(current).isNotEmpty()))) {
                current = line
                sections.getOrPut(line) { mutableListOf() }
                continue
            }
            val c = current ?: throw IllegalArgumentException("Dirac target curve: data before any section: '$line'")
            sections.getValue(c) += line
        }
        val bp = sections["BREAKPOINTS"] ?: throw IllegalArgumentException("Dirac target curve has no BREAKPOINTS")
        val f = mutableListOf<Double>()
        val v = mutableListOf<Double>()
        for (l in bp) {
            val p = l.split(Regex("\\s+"))
            require(p.size >= 2) { "Dirac breakpoint must be 'freq dB': '$l'" }
            f += p[0].toDouble(); v += p[1].toDouble()
        }
        val name = sections["NAME"]?.firstOrNull() ?: fallbackName
        return ImportedCurve(
            TabulatedCurve(name, f.toDoubleArray(), v.toDoubleArray(), "Imported Dirac .targetcurve"),
            Format.DIRAC_TARGETCURVE,
            sections["LOWLIMITHZ"]?.firstOrNull()?.toDoubleOrNull(),
            sections["HIGHLIMITHZ"]?.firstOrNull()?.toDoubleOrNull(),
        )
    }

    private val DIRAC_KEYS = setOf(
        "NAME", "DEVICENAME", "BREAKPOINTS", "LOWLIMITHZ", "HIGHLIMITHZ",
        "HPSLOPEON", "HPCUTOFF", "HPORDER", "LPSLOPEON", "LPCUTOFF", "LPORDER",
    )

    private val numberStart = Regex("""^[+-]?(\d|\.\d)""")

    private fun parseColumns(lines: List<String>, name: String): ImportedCurve {
        var gainColumn = 1
        val f = mutableListOf<Double>()
        val v = mutableListOf<Double>()
        for ((n, raw) in lines.withIndex()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (!numberStart.containsMatchIn(line)) {
                // AutoEq-style header: pick the "raw" column if present.
                val header = split(line).map { it.lowercase() }
                if (header.firstOrNull() == "frequency") {
                    val i = header.indexOf("raw")
                    if (i > 0) gainColumn = i
                }
                continue
            }
            val tokens = split(line)
            require(tokens.size > gainColumn) { "Line ${n + 1} has fewer than ${gainColumn + 1} columns: '$raw'" }
            val freq = tokens[0].toDoubleOrNull() ?: throw IllegalArgumentException("Line ${n + 1}: bad frequency in '$raw'")
            val gain = tokens[gainColumn].toDoubleOrNull() ?: throw IllegalArgumentException("Line ${n + 1}: bad gain in '$raw'")
            if (f.isNotEmpty()) require(freq > f.last()) { "Line ${n + 1}: frequencies must be ascending ($freq after ${f.last()})" }
            f += freq; v += gain
        }
        require(f.size >= 2) { "Curve file needs at least 2 data lines" }
        return ImportedCurve(TabulatedCurve(name, f.toDoubleArray(), v.toDoubleArray(), "Imported curve file"), Format.TEXT_COLUMNS)
    }

    /** Split on ; tab | (then a comma is a decimal comma) or else on comma/whitespace. */
    private fun split(line: String): List<String> =
        if (line.contains(';') || line.contains('\t') || line.contains('|')) {
            line.split(Regex("[;\t|]+")).map { it.trim().replace(',', '.') }.filter { it.isNotEmpty() }
        } else {
            line.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
        }
}
