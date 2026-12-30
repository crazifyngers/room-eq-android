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
 *
 * [sources] are the lines the labels are learned from; [maUrls] are Music Assistant addresses known from the settings (the host is also
 * learned from a "MA connecting to" line, but that line can scroll out of the log while others still name the host).
 */
class ExportRedactor(private val sources: List<String>, maUrls: List<String> = emptyList()) {
    private val maHosts: List<String> = (sources.mapNotNull { MA_LINE.find(it)?.groupValues?.get(1) } + maUrls.map { it.trim() })
        .map { hostOf(it) }.filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    /** One regex per host, built once (a walk over an export calls [addresses] for every string). */
    private val hostPatterns: List<Regex> = maHosts.map { Regex("(?<![A-Za-z0-9.-])" + Regex.escape(it) + "(?![A-Za-z0-9-])") }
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
        for (re in hostPatterns) t = re.replace(t, "<ma-host>")
        t = IPV4.replace(t) { labels[it.value] ?: "<ip>" }
        return t.replace(CrashStore.SERVER_PATH, "/s/<redacted>")
    }

    /** Everything: [addresses] plus the token rules of [CrashStore.redact] (the test-sound path is replaced once, in [addresses]). */
    fun text(s: String): String = CrashStore.redactTokens(addresses(s))

    /** Redacts every string in [e]; strings under a key in [fullKeys] also get the token rules. Keys in [skipKeys] at the top level are kept as they are. */
    fun json(e: JsonObject, fullKeys: Set<String>, skipKeys: Set<String>): JsonObject = JsonObject(e.mapValues { (k, v) ->
        if (k in skipKeys) v else walk(v, k in fullKeys)
    })

    /**
     * Redacts a session record embedded in an export ([SessionFile.EXPORT_RECORD_KEY]). The record's packed curve data (base64 text, which can
     * contain "/s/") is left exactly as it is, so the record still imports. Strings under the log, event and stream keys at any depth get the token rules too; keys
     * in [skipKeys] at the top level are kept as they are. The identity keys (`player_id`, `id`, `speaker`) are never rewritten: the import finds the speaker and links
     * curves and fits by them.
     */
    fun record(e: JsonObject, skipKeys: Set<String>): JsonObject = JsonObject(e.mapValues { (k, v) ->
        if (k in skipKeys) v else walkRecord(v, k, k in RECORD_FULL_KEYS)
    })

    private fun walkRecord(e: JsonElement, key: String, full: Boolean): JsonElement = when (e) {
        is JsonPrimitive -> when {
            !e.isString -> e
            key in IDENTITY_KEYS -> e
            key in PACKED_KEYS && PACKED.matches(e.content) -> e
            else -> JsonPrimitive(if (full) text(e.content) else addresses(e.content))
        }
        is JsonArray -> JsonArray(e.map { walkRecord(it, key, full) })
        is JsonObject -> JsonObject(e.mapValues { (k, v) -> walkRecord(v, k, full || k in RECORD_FULL_KEYS) })
    }

    private fun walk(e: JsonElement, full: Boolean): JsonElement = when (e) {
        is JsonPrimitive -> if (e.isString) JsonPrimitive(if (full) text(e.content) else addresses(e.content)) else e
        is JsonArray -> JsonArray(e.map { walk(it, full) })
        is JsonObject -> JsonObject(e.mapValues { (_, v) -> walk(v, full) })
    }

    companion object {
        /** Keys whose string value is packed doubles ([SessionFile.PACKED_KEYS]): base64, never an address. */
        private val PACKED_KEYS = SessionFile.PACKED_KEYS
        /** Keys that tie a record to its speaker and its own parts (the import matches on them): never rewritten, whatever they hold. */
        private val IDENTITY_KEYS = setOf("player_id", "id", "speaker")
        private val PACKED = Regex("[A-Za-z0-9+/]*")
        /** Keys inside a session record that hold log lines or event text (token rules apply to everything below them). */
        private val RECORD_FULL_KEYS = setOf("log", "events", "stream", "measure_anyway", "detail")
        private val IPV4 = Regex("""(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d])""")
        private val MA_LINE = Regex("""MA connecting to (\S+)""")
        private val PHONE_LINE = Regex("""(?:serving over (?:plain )?https? on|started the https server at) ((?:\d{1,3}\.){3}\d{1,3})\b""")
        private val PEER_CONTEXT = Regex("""(from|to)\s*$""")
        private fun hostOf(url: String): String = url.substringAfter("://").substringBefore('/').substringBefore('?').let {
            if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':')
        }
    }
}
