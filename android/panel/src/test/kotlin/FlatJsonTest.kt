package local.yajarvis.panel

import org.junit.Assert.*
import org.junit.Test

class FlatJsonTest {
    private fun parse(text: String) = FlatJson.parse(text.toByteArray(Charsets.UTF_8))

    private fun assertError(error: JsonError, text: String) = assertEquals(text, FlatJsonResult.Err(error), parse(text))

    @Test
    fun acceptsFlatObjectInOrder() {
        val result = parse(" {\n\t\"revision\" : 12 , \"display.digits_row\":false,\"display.text_scale\":\"large\",\"b\":true }\r\n")
        result as FlatJsonResult.Ok
        assertEquals(listOf("revision", "display.digits_row", "display.text_scale", "b"), result.members.keys.toList())
        assertEquals(JsonValue.Num(12), result.members["revision"])
        assertEquals(JsonValue.Bool(false), result.members["display.digits_row"])
        assertEquals(JsonValue.Str("large"), result.members["display.text_scale"])
        assertEquals(JsonValue.Bool(true), result.members["b"])
    }

    @Test
    fun acceptsEmptyObjectZeroAndEmptyString() {
        assertEquals(FlatJsonResult.Ok(emptyMap()), parse("{}"))
        assertEquals(FlatJsonResult.Ok(mapOf("a" to JsonValue.Num(0))), parse("{\"a\":0}"))
        assertEquals(FlatJsonResult.Ok(mapOf("" to JsonValue.Str(""))), parse("{\"\":\"\"}"))
        assertEquals(FlatJsonResult.Ok(mapOf("a" to JsonValue.Num(999_999_999_999_999_999))), parse("{\"a\":999999999999999999}"))
    }

    @Test
    fun sizeLimitIsExact() {
        val base = "{\"a\":true}"
        val atLimit = base + " ".repeat(FlatJson.MAX_BYTES - base.length)
        assertEquals(FlatJson.MAX_BYTES, atLimit.length)
        assertTrue(parse(atLimit) is FlatJsonResult.Ok)
        assertError(JsonError.TOO_LARGE, "$atLimit ")
        assertEquals(FlatJsonResult.Err(JsonError.EMPTY), FlatJson.parse(ByteArray(0)))
    }

    @Test
    fun rejectsNonAsciiAndBom() {
        assertError(JsonError.NOT_ASCII, "{\"a\":\"Джарвис\"}")
        assertEquals(
            FlatJsonResult.Err(JsonError.NOT_ASCII),
            FlatJson.parse(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "{}".toByteArray())
        )
    }

    @Test
    fun rejectsNonObjectTopLevel() {
        for (text in listOf("[]", "true", "1", "\"a\"", "null", " ")) assertError(JsonError.NOT_OBJECT, text)
    }

    @Test
    fun rejectsNestingAndArrays() {
        assertError(JsonError.NESTED, "{\"a\":{}}")
        assertError(JsonError.NESTED, "{\"a\":{\"b\":1}}")
        assertError(JsonError.NESTED, "{\"a\":[]}")
        assertError(JsonError.NESTED, "{\"a\":[true]}")
    }

    @Test
    fun rejectsNullFractionsNegativesAndBadNumbers() {
        assertError(JsonError.NULL_VALUE, "{\"a\":null}")
        assertError(JsonError.FRACTION, "{\"a\":1.0}")
        assertError(JsonError.FRACTION, "{\"a\":1e3}")
        assertError(JsonError.FRACTION, "{\"a\":1E3}")
        assertError(JsonError.NEGATIVE, "{\"a\":-1}")
        assertError(JsonError.NEGATIVE, "{\"a\":-0}")
        assertError(JsonError.LEADING_ZERO, "{\"a\":01}")
        assertError(JsonError.LEADING_ZERO, "{\"a\":00}")
        assertError(JsonError.NUMBER_TOO_LONG, "{\"a\":1234567890123456789}")
        assertError(JsonError.BAD_TOKEN, "{\"a\":+1}")
        assertError(JsonError.BAD_TOKEN, "{\"a\":1x}")
        assertError(JsonError.BAD_TOKEN, "{\"a\":0x10}")
    }

    @Test
    fun rejectsBadLiterals() {
        for (text in listOf("{\"a\":tru}", "{\"a\":True}", "{\"a\":fals}", "{\"a\":nul}", "{\"a\":NaN}", "{\"a\":undefined}", "{\"a\":'x'}")) {
            assertError(JsonError.BAD_TOKEN, text)
        }
    }

    @Test
    fun rejectsEscapesAndControlCharacters() {
        assertError(JsonError.ESCAPE, "{\"a\":\"x\\\"y\"}")
        assertError(JsonError.ESCAPE, "{\"a\":\"\\u0041\"}")
        assertError(JsonError.ESCAPE, "{\"a\\n\":1}")
        assertError(JsonError.CONTROL_CHAR, "{\"a\":\"x\ty\"}")
        assertError(JsonError.CONTROL_CHAR, "{\"a\":\"x\u0000y\"}")
        assertError(JsonError.CONTROL_CHAR, "{\"a\":\"x\u007Fy\"}")
    }

    @Test
    fun stringLengthLimitIsExact() {
        val ok = "a".repeat(FlatJson.MAX_STRING)
        assertTrue(parse("{\"$ok\":\"$ok\"}") is FlatJsonResult.Ok)
        assertError(JsonError.STRING_TOO_LONG, "{\"a\":\"${ok}b\"}")
        assertError(JsonError.STRING_TOO_LONG, "{\"${ok}b\":true}")
    }

    @Test
    fun rejectsDuplicateKeys() {
        assertError(JsonError.DUPLICATE_KEY, "{\"a\":true,\"a\":true}")
        assertError(JsonError.DUPLICATE_KEY, "{\"revision\":1,\"x\":1,\"revision\":2}")
    }

    @Test
    fun memberLimitIsExact() {
        val sixteen = (1..FlatJson.MAX_MEMBERS).joinToString(",", "{", "}") { "\"k$it\":true" }
        assertTrue(parse(sixteen) is FlatJsonResult.Ok)
        val seventeen = (1..FlatJson.MAX_MEMBERS + 1).joinToString(",", "{", "}") { "\"k$it\":true" }
        assertError(JsonError.TOO_MANY_MEMBERS, seventeen)
    }

    @Test
    fun rejectsTrailingDataAndBrokenSyntax() {
        assertError(JsonError.TRAILING_DATA, "{}{}")
        assertError(JsonError.TRAILING_DATA, "{\"a\":1} x")
        assertError(JsonError.TRAILING_DATA, "{}\u0000")
        assertError(JsonError.BAD_TOKEN, "{\"a\":1,}")
        assertError(JsonError.BAD_TOKEN, "{,}")
        assertError(JsonError.BAD_TOKEN, "{\"a\" 1}")
        assertError(JsonError.BAD_TOKEN, "{\"a\":1")
        assertError(JsonError.BAD_TOKEN, "{\"a\":\"x")
        assertError(JsonError.BAD_TOKEN, "{a:1}")
        assertError(JsonError.BAD_TOKEN, "{\"a\":1;\"b\":2}")
        assertError(JsonError.BAD_TOKEN, "{\"a\":}")
    }

    @Test
    fun writerEscapesToAscii() {
        val text = StringBuilder().appendJsonString("Джарвис \"<a>&\\\n").toString()
        assertEquals("\"\\u0414\\u0436\\u0430\\u0440\\u0432\\u0438\\u0441 \\\"\\u003ca\\u003e\\u0026\\\\\\u000a\"", text)
        assertTrue(text.all { it.code in 0x20..0x7E })
    }
}
