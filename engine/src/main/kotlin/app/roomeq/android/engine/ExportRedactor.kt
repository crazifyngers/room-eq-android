package app.roomeq.android.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Removes network identifiers from the text a user copies and shares: IPv4 addresses become stable labels within one export
 * (`<phone>`, `<peer-1>`, `<ip-1>`), the Music Assistant host becomes `<ma-host>`, and the test-sound token in `/s/<token>/` and
 * token-like strings are removed (as in [CrashStore.redact]). Ports and file names stay: they help debugging and identify nothing.
 * Only the export goes through this; the saved session file the app reopens is never touched.
 */
class ExportRedactor(private val sources: List<String>) {
    private val maHosts: List<String> = sources.mapNotNull { MA_LINE.find(it)?.groupValues?.get(1) }
        .map { hostOf(it) }.filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    private val labels = LinkedHashMap<String, String>()

    init {
        val maSet = maHosts.toSet()
        var peers = 0; var others = 0
        val phone = sources.firstNotNullOfOrNull { PHONE_LINE.find(it)?.groupValues?.get(1) }
        if (phone != null && phone !in maSet) labels[phone] = "<phone>"
        for (src in sources) for (m in IPV4.findAll(src)) {
            val ip = m.value
            if (ip in labels || ip in maSet) continue
            val before = src.substring(maxOf(0, m.range.first - 40), m.range.first)
            labels[ip] = if (PEER_CONTEXT.containsMatchIn(before)) "<peer-${++peers}>" else "<ip-${++others}>"
        }
    }

    /** Addresses, the MA host and the token path only (safe for any text that is not a log line or URL). */
    fun addresses(s: String): String {
        var t = s
        for (h in maHosts) t = t.replace(Regex("(?<![A-Za-z0-9.-])" + Regex.escape(h) + "(?![A-Za-z0-9-])"), "<ma-host>")
        t = IPV4.replace(t) { labels[it.value] ?: "<ip>" }
        return t.replace(SERVER_PATH, "/s/<redacted>")
    }

    /** Everything: [addresses] plus the token rules of [CrashStore.redact]. */
    fun text(s: String): String = CrashStore.redact(addresses(s))

    /** Redacts every string in [e]; strings under a key in [fullKeys] also get the token rules. Keys in [skipKeys] at the top level are kept as they are. */
    fun json(e: JsonObject, fullKeys: Set<String>, skipKeys: Set<String>): JsonObject = JsonObject(e.mapValues { (k, v) ->
        if (k in skipKeys) v else walk(v, k in fullKeys)
    })

    private fun walk(e: JsonElement, full: Boolean): JsonElement = when (e) {
        is JsonPrimitive -> if (e.isString) JsonPrimitive(if (full) text(e.content) else addresses(e.content)) else e
        is JsonArray -> JsonArray(e.map { walk(it, full) })
        is JsonObject -> JsonObject(e.mapValues { (_, v) -> walk(v, full) })
    }

    companion object {
        private val IPV4 = Regex("""(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d])""")
        private val MA_LINE = Regex("""MA connecting to (\S+)""")
        private val PHONE_LINE = Regex("""(?:serving over https on|started the https server at) ((?:\d{1,3}\.){3}\d{1,3})\b""")
        private val PEER_CONTEXT = Regex("""(from|to)\s*$""")
        private val SERVER_PATH = Regex("/s/[0-9A-Za-z]+")
        private fun hostOf(url: String): String = url.substringAfter("://").substringBefore('/').substringBefore('?').let {
            if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':')
        }
    }
}
