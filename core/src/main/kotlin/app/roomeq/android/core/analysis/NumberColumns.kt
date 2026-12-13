package app.roomeq.android.core.analysis

private val strongSeparators = Regex("[;\\t|\\s]+")
private val weakSeparators = Regex("[,\\s]+")

/**
 * Splits one line of a numeric text table: when the line has `;`, tab or `|` those and any spaces separate the columns and a comma is a
 * decimal comma; otherwise commas and whitespace separate them.
 */
internal fun splitNumberColumns(line: String): List<String> =
    if (line.contains(';') || line.contains('\t') || line.contains('|')) {
        line.trim().split(strongSeparators).map { it.replace(',', '.') }.filter { it.isNotEmpty() }
    } else {
        line.split(weakSeparators).filter { it.isNotEmpty() }
    }
