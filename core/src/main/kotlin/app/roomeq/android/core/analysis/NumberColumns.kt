package app.roomeq.android.core.analysis

/**
 * Splits one line of a numeric text table: when the line has `;`, tab or `|` those separate the columns and a comma is a decimal comma;
 * otherwise commas and whitespace separate them.
 */
internal fun splitNumberColumns(line: String): List<String> =
    if (line.contains(';') || line.contains('\t') || line.contains('|')) {
        line.split(Regex("[;\t|]+")).map { it.trim().replace(',', '.') }.filter { it.isNotEmpty() }
    } else {
        line.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
    }
