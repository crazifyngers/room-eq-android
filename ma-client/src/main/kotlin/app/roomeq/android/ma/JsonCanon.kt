package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max

/**
 * JSON numbers are compared and hashed as numbers, never as text.
 *
 * Why: this app writes a DSP config as Kotlin/ART text ("1.0E-4", "30.0") and Music Assistant 2.10.14 parses it into Python
 * floats and returns them in Python's shortest repr ("0.0001", "30", or a different digit string for the same double). A text
 * comparison then calls an identical config "different": the read-back check fails, the app's own filter fingerprint is never
 * stored, and the next Apply would insert a second filter.
 *
 * Rules: numbers are equal when |a-b| <= max(1e-12, 1e-9 * max(|a|,|b|)); strings, booleans and null are exact; object key
 * order does not matter; a number never equals a string with the same digits. [formatNumber] is the one text form of a number
 * (hash input, digests): 9 significant digits, plain notation, no trailing zeros, values below 1e-12 are 0.
 */
object JsonCanon {
    const val RELATIVE_TOLERANCE = 1e-9
    const val ABSOLUTE_TOLERANCE = 1e-12
    private const val SIGNIFICANT_DIGITS = 9

    fun numbersEqual(a: Double, b: Double): Boolean {
        if (a == b) return true
        if (a.isNaN() || b.isNaN()) return a.isNaN() && b.isNaN()
        if (a.isInfinite() || b.isInfinite()) return false
        return abs(a - b) <= max(ABSOLUTE_TOLERANCE, RELATIVE_TOLERANCE * max(abs(a), abs(b)))
    }

    /** The value of a JSON number (not a string, not null), else null. */
    fun numberOf(e: JsonElement?): Double? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull || p.isString) return null
        return p.content.toDoubleOrNull()
    }

    /**
     * Structural equality with numeric tolerance. [ignoreTopLevelKeys] are skipped on the top-level object only
     * (the server clears `preset_id` on every DSP save).
     */
    fun equivalent(a: JsonElement?, b: JsonElement?, ignoreTopLevelKeys: Set<String> = emptySet()): Boolean = eq(a, b, ignoreTopLevelKeys)

    /**
     * Like [equivalent], but a key that only one side has is ignored, at every level. For comparing two serialisations of the same
     * model that may leave out defaults or carry extra fields (what Music Assistant reports it applies against what it stored).
     * Every value that both sides have must still be equal; arrays must have the same size.
     */
    fun compatible(a: JsonElement?, b: JsonElement?): Boolean = when {
        a == null || b == null -> a == null && b == null
        a is JsonObject && b is JsonObject -> a.keys.intersect(b.keys).all { compatible(a[it], b[it]) }
        a is JsonArray && b is JsonArray -> a.size == b.size && a.indices.all { compatible(a[it], b[it]) }
        a is JsonPrimitive && b is JsonPrimitive -> primitiveEq(a, b)
        else -> false
    }

    private fun eq(a: JsonElement?, b: JsonElement?, ignore: Set<String>): Boolean = when {
        a == null || b == null -> a == null && b == null
        a is JsonObject && b is JsonObject -> {
            val ka = a.keys - ignore
            val kb = b.keys - ignore
            ka == kb && ka.all { eq(a[it], b[it], emptySet()) }
        }
        a is JsonArray && b is JsonArray -> a.size == b.size && a.indices.all { eq(a[it], b[it], emptySet()) }
        a is JsonPrimitive && b is JsonPrimitive -> primitiveEq(a, b)
        else -> false
    }

    private fun primitiveEq(a: JsonPrimitive, b: JsonPrimitive): Boolean {
        if (a is JsonNull || b is JsonNull) return a is JsonNull && b is JsonNull
        val na = numberOf(a)
        val nb = numberOf(b)
        if (na != null && nb != null) return numbersEqual(na, nb)
        return a.isString == b.isString && a.content == b.content
    }

    /** The single text form of a number for hashing and digests: 9 significant digits, plain, no trailing zeros. */
    fun formatNumber(d: Double): String = when {
        d.isNaN() -> "NaN"
        d.isInfinite() -> if (d > 0) "Infinity" else "-Infinity"
        abs(d) < ABSOLUTE_TOLERANCE -> "0"
        else -> BigDecimal(d).round(MathContext(SIGNIFICANT_DIGITS, RoundingMode.HALF_EVEN)).stripTrailingZeros().toPlainString()
    }

    /**
     * SHA-256 (hex) of the canonical text of [e]: keys sorted, every number through [formatNumber]. Two configs that are
     * [equivalent] (apart from sub-1e-9 differences at a rounding edge) have the same digest.
     */
    fun digest(e: JsonElement, ignoreTopLevelKeys: Set<String> = emptySet()): String {
        val sb = StringBuilder()
        write(e, sb, ignoreTopLevelKeys)
        return MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun write(e: JsonElement, sb: StringBuilder, ignore: Set<String>) {
        when (e) {
            is JsonObject -> {
                sb.append('{')
                for (k in e.keys.filter { it !in ignore }.sorted()) {
                    sb.append(JsonPrimitive(k)).append(':'); write(e.getValue(k), sb, emptySet()); sb.append(',')
                }
                sb.append('}')
            }
            is JsonArray -> { sb.append('['); e.forEach { write(it, sb, emptySet()); sb.append(',') }; sb.append(']') }
            is JsonNull -> sb.append("null")
            is JsonPrimitive -> sb.append(numberOf(e)?.let { formatNumber(it) } ?: e.toString())
        }
    }
}
