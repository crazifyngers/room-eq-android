package app.roomeq.android.engine

/** What the calibration file is called in the UI and the export. */
object CalNames {
    private val OPAQUE = Regex("""^[A-Za-z]{1,12}:\d{1,12}$|^\d{1,12}$""")

    /** A provider id like "msf:2128" or "1000012345": what the picker's URI ends in when the file's real name was not read. */
    fun isOpaque(name: String?): Boolean = name == null || name.isBlank() || OPAQUE.matches(name.trim())

    /** [queried] = OpenableColumns.DISPLAY_NAME from the ContentResolver (null when the provider gave none), [segment] = the URI's last path segment. */
    fun pick(queried: String?, segment: String?): String =
        queried?.takeIf { it.isNotBlank() } ?: segment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"

    /** The name to show: the real name, or for an opaque id the id marked as such plus the file's own header line (it names the mic: "SERNO: ..."). */
    fun shown(name: String?, headerLine: String?): String {
        if (!isOpaque(name)) return name!!.trim()
        val h = headerLine?.take(80)?.takeIf { it.isNotBlank() }
        return "calibration file (name not available${name?.let { ": picker id \"$it\"" } ?: ""}${h?.let { "; header: $it" } ?: ""})"
    }
}
