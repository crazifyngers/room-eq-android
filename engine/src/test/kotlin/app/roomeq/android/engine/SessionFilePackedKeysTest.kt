package app.roomeq.android.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * The export redactor leaves packed curve data alone by key ([SessionFile.PACKED_KEYS]). A packed array that the encoder writes under a key outside
 * that set would be redacted and the import would fail, so every packed-looking string in every encoded fixture must sit under a key in the set.
 */
class SessionFilePackedKeysTest {
    /** True for text that [SessionFile.packDoubles] could have made: base64 with no padding that decodes to a whole number of doubles. */
    private fun looksPacked(s: String): Boolean {
        if (s.length < 11 || !Regex("[A-Za-z0-9+/]+").matches(s)) return false
        if (Regex("[0-9a-f]{64}").matches(s)) return false   // a SHA-256 in hex (a stimulus hash), not curve data
        val bytes = runCatching { Base64.getDecoder().decode(s) }.getOrNull() ?: return false
        return bytes.isNotEmpty() && bytes.size % 8 == 0
    }

    private fun walk(e: JsonElement, key: String, inText: Boolean, out: MutableList<Pair<String, String>>, seen: MutableSet<String>) {
        when (e) {
            is JsonPrimitive -> if (e.isString && !inText && looksPacked(e.content)) { if (key in SessionFile.PACKED_KEYS) seen += key else out += key to e.content.take(24) }
            is JsonArray -> e.forEach { walk(it, key, inText, out, seen) }
            is JsonObject -> e.forEach { (k, v) -> walk(v, k, inText || k in setOf("log", "events", "stream", "measure_anyway", "detail"), out, seen) }
        }
    }

    @Test fun `every packed array in an encoded session sits under a key the redactor skips`() {
        val sessions = listOf("example-room-1.json", "example-room-2.json", "example-room-3.json").mapNotNull { Fixtures.session(it) }
        assertEquals(3, sessions.size)
        val offenders = mutableListOf<Pair<String, String>>(); val seen = mutableSetOf<String>()
        for (s in sessions) walk(Json.parseToJsonElement(SessionFile.encode(s)), "", false, offenders, seen)
        assertEquals(emptyList<Pair<String, String>>(), offenders, "packed data under a key that is not in SessionFile.PACKED_KEYS")
        // the fixtures really exercise the packed arrays (a walk that saw nothing would pass for the wrong reason)
        for (k in listOf("f", "l", "fund", "harm", "noise")) assertTrue(k in seen, "the fixtures hold no packed data under \"$k\"; seen: $seen")
    }
}
