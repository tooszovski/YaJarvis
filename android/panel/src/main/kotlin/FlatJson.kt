package local.yajarvis.panel

/** A value of a flat object member. No null, no fraction, no nested value exists. */
sealed interface JsonValue {
    data class Str(val value: String) : JsonValue
    data class Bool(val value: Boolean) : JsonValue
    /** A non-negative integer with at most [FlatJson.MAX_DIGITS] digits. */
    data class Num(val value: Long) : JsonValue
}

enum class JsonError(val id: String) {
    EMPTY("empty"),
    TOO_LARGE("too_large"),
    NOT_ASCII("not_ascii"),
    NOT_OBJECT("not_object"),
    BAD_TOKEN("bad_token"),
    NESTED("nested"),
    NULL_VALUE("null_value"),
    FRACTION("fraction"),
    NEGATIVE("negative"),
    LEADING_ZERO("leading_zero"),
    NUMBER_TOO_LONG("number_too_long"),
    ESCAPE("escape"),
    CONTROL_CHAR("control_char"),
    STRING_TOO_LONG("string_too_long"),
    DUPLICATE_KEY("duplicate_key"),
    TOO_MANY_MEMBERS("too_many_members"),
    TRAILING_DATA("trailing_data")
}

sealed interface FlatJsonResult {
    /** Members in input order. */
    data class Ok(val members: Map<String, JsonValue>) : FlatJsonResult
    data class Err(val error: JsonError) : FlatJsonResult
}

/**
 * A strict reader for one flat object, for example `{"revision":3,"display.digits_row":false}`.
 * Accepted: printable ASCII only, one top-level object, members with a string key and a string, `true`,
 * `false` or non-negative integer value, JSON whitespace between tokens.
 * Rejected: more than [MAX_BYTES] bytes, any byte above 0x7F (also a BOM), any backslash escape, control
 * characters in strings, nested objects and arrays, `null`, fractions and exponents, negative numbers, leading
 * zeros, duplicate keys, more than [MAX_MEMBERS] members, strings above [MAX_STRING] characters and trailing data.
 * The reader never throws to the caller.
 */
object FlatJson {
    const val MAX_BYTES = 2048
    const val MAX_MEMBERS = 16
    const val MAX_STRING = 64
    const val MAX_DIGITS = 18

    fun parse(bytes: ByteArray): FlatJsonResult {
        if (bytes.isEmpty()) return FlatJsonResult.Err(JsonError.EMPTY)
        if (bytes.size > MAX_BYTES) return FlatJsonResult.Err(JsonError.TOO_LARGE)
        if (bytes.any { it < 0 }) return FlatJsonResult.Err(JsonError.NOT_ASCII)
        return try {
            FlatJsonResult.Ok(Reader(bytes).readDocument())
        } catch (fail: Fail) {
            FlatJsonResult.Err(fail.error)
        }
    }

    private class Fail(val error: JsonError) : RuntimeException(error.id, null, false, false)

    private class Reader(private val b: ByteArray) {
        private var i = 0

        fun readDocument(): Map<String, JsonValue> {
            skipWhitespace()
            if (peek() != '{'.code) throw Fail(JsonError.NOT_OBJECT)
            i++
            val members = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}'.code) {
                i++
            } else {
                while (true) {
                    skipWhitespace()
                    if (peek() != '"'.code) throw Fail(JsonError.BAD_TOKEN)
                    i++
                    val key = readStringBody()
                    skipWhitespace()
                    if (peek() != ':'.code) throw Fail(JsonError.BAD_TOKEN)
                    i++
                    skipWhitespace()
                    val value = readValue()
                    if (members.containsKey(key)) throw Fail(JsonError.DUPLICATE_KEY)
                    members[key] = value
                    if (members.size > MAX_MEMBERS) throw Fail(JsonError.TOO_MANY_MEMBERS)
                    skipWhitespace()
                    when (peek()) {
                        ','.code -> i++
                        '}'.code -> { i++; break }
                        else -> throw Fail(JsonError.BAD_TOKEN)
                    }
                }
            }
            skipWhitespace()
            if (i != b.size) throw Fail(JsonError.TRAILING_DATA)
            return members
        }

        private fun peek(): Int = if (i < b.size) b[i].toInt() else -1

        private fun skipWhitespace() {
            while (i < b.size) {
                when (b[i].toInt()) {
                    ' '.code, '\t'.code, '\n'.code, '\r'.code -> i++
                    else -> return
                }
            }
        }

        private fun readValue(): JsonValue = when (val c = peek()) {
            '"'.code -> { i++; JsonValue.Str(readStringBody()) }
            '{'.code, '['.code -> throw Fail(JsonError.NESTED)
            't'.code -> { literal("true"); JsonValue.Bool(true) }
            'f'.code -> { literal("false"); JsonValue.Bool(false) }
            'n'.code -> { literal("null"); throw Fail(JsonError.NULL_VALUE) }
            '-'.code -> throw Fail(JsonError.NEGATIVE)
            else -> if (c in '0'.code..'9'.code) readNumber() else throw Fail(JsonError.BAD_TOKEN)
        }

        private fun literal(word: String) {
            for (ch in word) {
                if (peek() != ch.code) throw Fail(JsonError.BAD_TOKEN)
                i++
            }
        }

        private fun readNumber(): JsonValue {
            val start = i
            while (peek() in '0'.code..'9'.code) i++
            val digits = i - start
            when (peek()) {
                '.'.code, 'e'.code, 'E'.code -> throw Fail(JsonError.FRACTION)
            }
            if (digits > 1 && b[start].toInt() == '0'.code) throw Fail(JsonError.LEADING_ZERO)
            if (digits > MAX_DIGITS) throw Fail(JsonError.NUMBER_TOO_LONG)
            return JsonValue.Num(String(b, start, digits, Charsets.US_ASCII).toLong())
        }

        /** Reads after the opening quote up to and including the closing quote. */
        private fun readStringBody(): String {
            val sb = StringBuilder()
            while (true) {
                val c = peek()
                when {
                    c == -1 -> throw Fail(JsonError.BAD_TOKEN)
                    c == '"'.code -> { i++; return sb.toString() }
                    c == '\\'.code -> throw Fail(JsonError.ESCAPE)
                    c < 0x20 || c == 0x7F -> throw Fail(JsonError.CONTROL_CHAR)
                }
                sb.append(c.toChar())
                if (sb.length > MAX_STRING) throw Fail(JsonError.STRING_TOO_LONG)
                i++
            }
        }
    }
}

/** Appends [s] as a JSON string. Output is ASCII only; `<`, `>`, `&` and each non-ASCII character are `\u` escapes. */
internal fun StringBuilder.appendJsonString(s: String): StringBuilder {
    append('"')
    for (c in s) {
        when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c.code < 0x20 || c.code > 0x7E || c == '<' || c == '>' || c == '&' -> {
                append("\\u")
                val hex = "0123456789abcdef"
                for (shift in intArrayOf(12, 8, 4, 0)) append(hex[(c.code shr shift) and 0xF])
            }
            else -> append(c)
        }
    }
    return append('"')
}
