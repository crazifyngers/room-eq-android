package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Numbers in JSON are numbers: the same value in a different text form is the same value; a real change is still a change. */
class JsonCanonTest {
    private fun j(s: String) = Json.parseToJsonElement(s)
    private fun o(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test fun theSameNumberInDifferentTextFormsIsEqual() {
        for ((a, b) in listOf(
            "1.0E-4" to "0.0001", "1.0E-4" to "1.0e-04", "0.0001" to "0.00010000000000000000",
            "30" to "30.0", "30.0" to "3.0E1", "63.0" to "6.3000000000000000E+01",
            "0.1" to "0.10000000000000001", "-4.5" to "-4.50", "0" to "-0.0", "1E3" to "1000",
        )) {
            assertTrue(JsonCanon.equivalent(j(a), j(b)), "$a vs $b")
        }
    }

    @Test fun aSeventeenDigitFormOfTheSameDoubleIsEqual() {
        // 0.1 + 0.2 = 0.30000000000000004: its 17-digit text and its shortest text are the same double
        val d = 0.1 + 0.2
        assertTrue(JsonCanon.equivalent(j(d.toString()), j("0.30000000000000004")))
        assertTrue(JsonCanon.equivalent(j("0.30000000000000004"), j("0.3")), "and 0.3 is within 1e-9 relative")
    }

    @Test fun theToleranceIsOneNanoRelativeOrOnePicoAbsolute() {
        assertTrue(JsonCanon.numbersEqual(1000.0, 1000.0 + 5e-7))       // 5e-10 relative
        assertFalse(JsonCanon.numbersEqual(1000.0, 1000.0 + 2e-6))      // 2e-9 relative
        assertTrue(JsonCanon.numbersEqual(0.0, 5e-13))                  // below 1e-12 absolute
        assertFalse(JsonCanon.numbersEqual(0.0, 5e-12))
        assertTrue(JsonCanon.numbersEqual(1e-13, 9e-13))
        assertFalse(JsonCanon.numbersEqual(-4.5, -4.49))                // a gain off by 0.01 is a real change
        assertFalse(JsonCanon.numbersEqual(63.0, 63.01))
        assertTrue(JsonCanon.numbersEqual(Double.NaN, Double.NaN))
        assertFalse(JsonCanon.numbersEqual(Double.POSITIVE_INFINITY, 1e308))
    }

    @Test fun stringsBooleansAndNullAreExact() {
        assertFalse(JsonCanon.equivalent(j("\"30\""), j("30")), "a string is not a number")
        assertFalse(JsonCanon.equivalent(j("\"30.0\""), j("\"30\"")))
        assertTrue(JsonCanon.equivalent(j("\"peak\""), j("\"peak\"")))
        assertFalse(JsonCanon.equivalent(j("\"peak\""), j("\"Peak\"")))
        assertFalse(JsonCanon.equivalent(j("true"), j("false")))
        assertFalse(JsonCanon.equivalent(j("true"), j("\"true\"")))
        assertTrue(JsonCanon.equivalent(j("null"), j("null")))
        assertFalse(JsonCanon.equivalent(j("null"), j("0")))
    }

    @Test fun objectsIgnoreKeyOrderButNotKeysOrArrayOrder() {
        assertTrue(JsonCanon.equivalent(o("""{"a":1,"b":[1,2]}"""), o("""{"b":[1.0,2.0],"a":1}""")))
        assertFalse(JsonCanon.equivalent(o("""{"a":1,"b":[1,2]}"""), o("""{"a":1,"b":[2,1]}""")))
        assertFalse(JsonCanon.equivalent(o("""{"a":1}"""), o("""{"a":1,"c":2}""")))
        assertFalse(JsonCanon.equivalent(o("""{"a":1,"x":1}"""), o("""{"a":1,"y":1}""")))
    }

    @Test fun onlyTheTopLevelPresetIdIsIgnored() {
        val a = o("""{"enabled":true,"preset_id":null,"filters":[{"preset_id":"x"}]}""")
        val b = o("""{"enabled":true,"preset_id":"abc","filters":[{"preset_id":"x"}]}""")
        assertTrue(JsonCanon.equivalent(a, b, setOf("preset_id")))
        assertFalse(JsonCanon.equivalent(a, b))
        val c = o("""{"enabled":true,"preset_id":null,"filters":[{"preset_id":"y"}]}""")
        assertFalse(JsonCanon.equivalent(a, c, setOf("preset_id")), "a nested preset_id still counts")
    }

    @Test fun oneTextFormPerNumber() {
        assertEquals("0.0001", JsonCanon.formatNumber(1.0E-4))
        assertEquals("30", JsonCanon.formatNumber(30.0))
        assertEquals("-4.5", JsonCanon.formatNumber(-4.5))
        assertEquals("0", JsonCanon.formatNumber(-0.0))
        assertEquals("0", JsonCanon.formatNumber(3e-13))
        assertEquals("0.3", JsonCanon.formatNumber(0.1 + 0.2))
        assertEquals("1234.56789", JsonCanon.formatNumber(1234.56789))
        assertEquals("1234.56789", JsonCanon.formatNumber(1234.567890004))   // 9 significant digits
        assertEquals("20000", JsonCanon.formatNumber(20000.0))
        assertEquals("100000", JsonCanon.formatNumber(1.0E5))
    }

    @Test fun digestIsTheSameForTheSameValuesInAnyTextFormAndKeyOrder() {
        val a = o("""{"enabled":true,"preset_id":null,"filters":[{"type":"parametric_eq","preamp":-3.0,"bands":[{"frequency":30.0,"gain":1.0E-4,"q":0.7}]}]}""")
        val b = o("""{"filters":[{"bands":[{"q":0.7000000000000000,"gain":0.0001,"frequency":30}],"preamp":-3,"type":"parametric_eq"}],"preset_id":"p1","enabled":true}""")
        assertEquals(JsonCanon.digest(a, setOf("preset_id")), JsonCanon.digest(b, setOf("preset_id")))
        val c = o("""{"enabled":true,"preset_id":null,"filters":[{"type":"parametric_eq","preamp":-3.0,"bands":[{"frequency":30.0,"gain":0.0101,"q":0.7}]}]}""")
        assertNotEquals(JsonCanon.digest(a, setOf("preset_id")), JsonCanon.digest(c, setOf("preset_id")))
        val d: JsonObject = o("""{"enabled":false,"preset_id":null,"filters":[]}""")
        assertNotEquals(JsonCanon.digest(a), JsonCanon.digest(d))
    }

    @Test fun compatibleIgnoresKeysOnlyOneSideHasButNotValuesBothHave() {
        assertTrue(JsonCanon.compatible(o("""{"type":"gain","gain":1.0}"""), o("""{"type":"gain","gain":1,"x":[1]}""")))
        assertTrue(JsonCanon.compatible(o("""{"bands":[{"f":1.0,"c":"ALL"}]}"""), o("""{"bands":[{"f":1}]}""")), "nested too")
        assertFalse(JsonCanon.compatible(o("""{"type":"gain","gain":1.0}"""), o("""{"type":"gain","gain":1.01}""")))
        assertFalse(JsonCanon.compatible(o("""{"bands":[{"f":1.0}]}"""), o("""{"bands":[{"f":1.0},{"f":2.0}]}""")), "arrays keep their size")
        assertFalse(JsonCanon.compatible(o("""{"type":"gain"}"""), o("""{"type":"balance"}""")))
        assertFalse(JsonCanon.equivalent(o("""{"type":"gain","gain":1.0}"""), o("""{"type":"gain","gain":1,"x":[1]}""")), "equivalent stays strict")
    }
}
