package local.yajarvis.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictJsonTest {
    private val limits = JsonLimits(16, 1_000)

    private fun parse(text: String) = StrictJson.parse(text, limits)

    private fun refused(text: String): JsonFormatException.Kind =
        assertThrows(JsonFormatException::class.java) { parse(text) }.kind

    @Test
    fun acceptsStandardDocument() {
        val root = parse("""{"a":[1,-2.5e3,true,false,null],"b":{"c":"x\"\\\/\nЖ"}}""").obj()!!
        assertEquals(2, root.fields.size)
        val items = root["a"].arr()!!
        assertEquals("-2.5e3", (items[1] as Json.Num).literal)
        assertEquals(true, items[2].bool())
        assertTrue(items[4].isNullOrAbsent)
        assertEquals("x\"\\/\nЖ", root["b"].obj()!!["c"].str())
    }

    @Test
    fun refusesDuplicateKeysTrailingDataAndEmptyInput() {
        assertEquals(JsonFormatException.Kind.DUPLICATE_KEY, refused("""{"a":1,"a":2}"""))
        assertEquals(JsonFormatException.Kind.TRAILING_DATA, refused("""{"a":1} {"a":2}"""))
        assertEquals(JsonFormatException.Kind.TRAILING_DATA, refused("01"))
        assertEquals(JsonFormatException.Kind.EMPTY, refused("  "))
        assertEquals(JsonFormatException.Kind.SYNTAX, refused("""{"a":1,}"""))
        assertEquals(JsonFormatException.Kind.SYNTAX, refused("[1,]"))
        assertEquals(JsonFormatException.Kind.SYNTAX, refused("{a:1}"))
        assertEquals(JsonFormatException.Kind.SYNTAX, refused("TRUE"))
        assertEquals(JsonFormatException.Kind.SYNTAX, refused("NaN"))
    }

    @Test
    fun refusesNonStandardNumbers() {
        for (text in listOf("1.", ".5", "-", "1e", "+1", "--1", "1e+")) {
            val kind = assertThrows(JsonFormatException::class.java) { parse(text) }.kind
            assertTrue(text, kind == JsonFormatException.Kind.NUMBER || kind == JsonFormatException.Kind.SYNTAX)
        }
        assertEquals(JsonFormatException.Kind.NUMBER, refused("1" + "0".repeat(70)))
    }

    @Test
    fun refusesBadStrings() {
        assertEquals(JsonFormatException.Kind.STRING, refused("\"a" + 1.toChar() + "b\""))
        assertEquals(JsonFormatException.Kind.STRING, refused("""["\x"]"""))
        assertEquals(JsonFormatException.Kind.STRING, refused("""["\u12G4"]"""))
        // A lone high surrogate, a lone low surrogate and a reversed pair.
        assertEquals(JsonFormatException.Kind.STRING, refused("""["\uD800"]"""))
        assertEquals(JsonFormatException.Kind.STRING, refused("""["\uDC00"]"""))
        assertEquals(JsonFormatException.Kind.STRING, refused("""["\uDC00\uD800"]"""))
        // A correct escaped pair is accepted. The backslashes are built here so the source holds only ASCII.
        val backslash = '\\'
        val escapedPair = "[\"${backslash}uD83D${backslash}uDE00\"]"
        assertEquals(String(Character.toChars(0x1F600)), parse(escapedPair).arr()!![0].str())
        assertEquals(JsonFormatException.Kind.STRING, refused("\"open"))
    }

    @Test
    fun depthLimitCountsContainers() {
        val sixteen = "[".repeat(16) + "]".repeat(16)
        parse(sixteen)
        assertEquals(JsonFormatException.Kind.DEPTH, refused("[".repeat(17) + "]".repeat(17)))
        assertEquals(JsonFormatException.Kind.DEPTH, refused("{\"a\":".repeat(17) + "1" + "}".repeat(17)))
    }

    @Test
    fun valueLimitIsEnforced() {
        val small = JsonLimits(16, 3)
        StrictJson.parse("[1,2]", small)
        assertEquals(
            JsonFormatException.Kind.TOO_MANY_VALUES,
            assertThrows(JsonFormatException::class.java) { StrictJson.parse("[1,2,3]", small) }.kind
        )
    }

    @Test
    fun refusesMalformedUtf8AndByteOrderMark() {
        val malformed = byteArrayOf('"'.code.toByte(), 0xC3.toByte(), '"'.code.toByte())
        assertEquals(
            JsonFormatException.Kind.ENCODING,
            assertThrows(JsonFormatException::class.java) { StrictJson.parse(malformed, limits) }.kind
        )
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), '1'.code.toByte())
        assertNull(parseOrNull(bom, limits))
    }

    @Test
    fun quoteEscapesEveryControlCharacter() {
        val raw = "a\"b\\c\n" + 0.toChar() + 0x7F.toChar() + 0x2028.toChar() + 0x2029.toChar() + "Ж"
        val quoted = StrictJson.quote(raw)
        assertEquals("\"a\\\"b\\\\c\\u000a\\u0000\\u007f\\u2028\\u2029Ж\"", quoted)
        assertEquals(raw, parse("[$quoted]").arr()!![0].str())
        assertThrows(IllegalArgumentException::class.java) { StrictJson.quote("a" + 0xD800.toChar()) }
    }

    @Test
    fun errorsAndValuesNeverPrintContent() {
        val error = assertThrows(JsonFormatException::class.java) { parse("""{"$USER_CANARY":1,"$USER_CANARY":2}""") }
        assertFalse(error.message.orEmpty().contains(USER_CANARY))
        val error2 = assertThrows(JsonFormatException::class.java) { parse("""["$USER_CANARY" x]""") }
        assertFalse(error2.message.orEmpty().contains(USER_CANARY))
        val value = parse("""{"$USER_CANARY":"$USER_CANARY"}""")
        assertFalse(value.toString().contains(USER_CANARY))
        assertFalse(value.obj()!![USER_CANARY].toString().contains(USER_CANARY))
    }
}
