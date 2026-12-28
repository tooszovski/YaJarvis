package local.yajarvis.remote

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Limits of one strict parse. Depth counts nested objects and arrays; the root container has depth 1. */
class JsonLimits(val maxDepth: Int, val maxValues: Int) {
    init {
        require(maxDepth in 1..64 && maxValues > 0)
    }
}

/** A refused document. The message names only the kind and the offset, never content. */
class JsonFormatException internal constructor(val kind: Kind, val offset: Int) :
    Exception("JSON ${kind.name} at $offset") {
    enum class Kind { ENCODING, EMPTY, SYNTAX, STRING, NUMBER, DEPTH, TOO_MANY_VALUES, DUPLICATE_KEY, TRAILING_DATA }
}

/** A parsed value. [toString] never prints a string value or a key: both can hold user or provider text. */
sealed class Json {
    class Obj internal constructor(val fields: Map<String, Json>) : Json() {
        operator fun get(key: String): Json? = fields[key]
        override fun toString() = "Obj(${fields.size} fields)"
    }

    class Arr internal constructor(val items: List<Json>) : Json() {
        override fun toString() = "Arr(${items.size} items)"
    }

    class Str internal constructor(val value: String) : Json() {
        override fun toString() = "Str(length=${value.length})"
    }

    /** The exact literal. No conversion to a floating point value. */
    class Num internal constructor(val literal: String) : Json() {
        override fun toString() = "Num"
    }

    class Bool internal constructor(val value: Boolean) : Json() {
        override fun toString() = "Bool($value)"
    }

    data object Null : Json()
}

/**
 * A strict RFC 8259 parser without a dependency. It refuses: malformed UTF-8, a byte order mark, duplicate keys,
 * trailing data, lone surrogates, raw control characters in strings, non-standard numbers and literals, and any
 * document above [JsonLimits]. It never repairs input.
 */
object StrictJson {
    private const val BYTE_ORDER_MARK = 0xFEFF

    fun utf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw JsonFormatException(JsonFormatException.Kind.ENCODING, 0)
        }
        if (text.isNotEmpty() && text[0].code == BYTE_ORDER_MARK) {
            throw JsonFormatException(JsonFormatException.Kind.ENCODING, 0)
        }
        return text
    }

    fun parse(text: String, limits: JsonLimits): Json = StrictParser(text, limits).document()

    fun parse(bytes: ByteArray, limits: JsonLimits): Json = parse(utf8(bytes), limits)

    /** A JSON string literal of [value]. Escapes quotes, backslashes, every control character and U+2028/U+2029. */
    fun quote(value: String): String {
        require(wellFormedUtf16(value))
        val out = StringBuilder(value.length + 2).append('"')
        for (c in value) {
            val code = c.code
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                code < 0x20 || code == 0x7F || code == 0x2028 || code == 0x2029 ->
                    out.append("\\u").append(code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
        }
        return out.append('"').toString()
    }
}

/** Parses [bytes] or returns null. A decoder uses it, so a refused document is a protocol failure, not an exception. */
internal fun parseOrNull(bytes: ByteArray, limits: JsonLimits): Json? = try {
    StrictJson.parse(bytes, limits)
} catch (_: JsonFormatException) {
    null
}

internal fun Json?.obj(): Json.Obj? = this as? Json.Obj
internal fun Json?.arr(): List<Json>? = (this as? Json.Arr)?.items
internal fun Json?.str(): String? = (this as? Json.Str)?.value
internal fun Json?.bool(): Boolean? = (this as? Json.Bool)?.value
internal val Json?.isNullOrAbsent: Boolean get() = this == null || this === Json.Null

private class StrictParser(private val s: String, private val limits: JsonLimits) {
    private var i = 0
    private var values = 0

    fun document(): Json {
        skip()
        if (i >= s.length) fail(JsonFormatException.Kind.EMPTY)
        val value = value(1)
        skip()
        if (i != s.length) fail(JsonFormatException.Kind.TRAILING_DATA)
        return value
    }

    private fun fail(kind: JsonFormatException.Kind): Nothing = throw JsonFormatException(kind, i)

    private fun skip() {
        while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
    }

    private fun value(depth: Int): Json {
        if (++values > limits.maxValues) fail(JsonFormatException.Kind.TOO_MANY_VALUES)
        if (i >= s.length) fail(JsonFormatException.Kind.SYNTAX)
        return when (s[i]) {
            '{' -> obj(depth)
            '[' -> arr(depth)
            '"' -> Json.Str(string())
            't' -> literal("true", Json.Bool(true))
            'f' -> literal("false", Json.Bool(false))
            'n' -> literal("null", Json.Null)
            else -> if (s[i] == '-' || s[i] in '0'..'9') number() else fail(JsonFormatException.Kind.SYNTAX)
        }
    }

    private fun obj(depth: Int): Json {
        if (depth > limits.maxDepth) fail(JsonFormatException.Kind.DEPTH)
        i++
        val fields = LinkedHashMap<String, Json>()
        skip()
        if (i < s.length && s[i] == '}') {
            i++
            return Json.Obj(fields)
        }
        while (true) {
            skip()
            if (i >= s.length || s[i] != '"') fail(JsonFormatException.Kind.SYNTAX)
            val keyAt = i
            val key = string()
            if (key in fields) {
                i = keyAt
                fail(JsonFormatException.Kind.DUPLICATE_KEY)
            }
            skip()
            if (i >= s.length || s[i] != ':') fail(JsonFormatException.Kind.SYNTAX)
            i++
            skip()
            fields[key] = value(depth + 1)
            skip()
            if (i >= s.length) fail(JsonFormatException.Kind.SYNTAX)
            when (s[i]) {
                ',' -> i++
                '}' -> {
                    i++
                    return Json.Obj(fields)
                }
                else -> fail(JsonFormatException.Kind.SYNTAX)
            }
        }
    }

    private fun arr(depth: Int): Json {
        if (depth > limits.maxDepth) fail(JsonFormatException.Kind.DEPTH)
        i++
        val items = ArrayList<Json>()
        skip()
        if (i < s.length && s[i] == ']') {
            i++
            return Json.Arr(items)
        }
        while (true) {
            skip()
            items += value(depth + 1)
            skip()
            if (i >= s.length) fail(JsonFormatException.Kind.SYNTAX)
            when (s[i]) {
                ',' -> i++
                ']' -> {
                    i++
                    return Json.Arr(items)
                }
                else -> fail(JsonFormatException.Kind.SYNTAX)
            }
        }
    }

    private fun string(): String {
        i++
        val out = StringBuilder()
        while (true) {
            if (i >= s.length) fail(JsonFormatException.Kind.STRING)
            val c = s[i++]
            when {
                c == '"' -> break
                c == '\\' -> {
                    if (i >= s.length) fail(JsonFormatException.Kind.STRING)
                    when (s[i++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append(8.toChar())
                        'f' -> out.append(12.toChar())
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> out.append(hex4())
                        else -> fail(JsonFormatException.Kind.STRING)
                    }
                }
                c.code < 0x20 -> fail(JsonFormatException.Kind.STRING)
                else -> out.append(c)
            }
        }
        // Escapes can form a lone surrogate. The decoded UTF-8 itself is already well formed.
        if (!wellFormedUtf16(out)) fail(JsonFormatException.Kind.STRING)
        return out.toString()
    }

    private fun hex4(): Char {
        if (i + 4 > s.length) fail(JsonFormatException.Kind.STRING)
        var code = 0
        repeat(4) {
            val c = s[i++]
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> fail(JsonFormatException.Kind.STRING)
            }
            code = code * 16 + digit
        }
        return code.toChar()
    }

    private fun number(): Json {
        val start = i
        if (s[i] == '-') i++
        if (i >= s.length) fail(JsonFormatException.Kind.NUMBER)
        when (s[i]) {
            '0' -> i++
            in '1'..'9' -> while (i < s.length && s[i] in '0'..'9') i++
            else -> fail(JsonFormatException.Kind.NUMBER)
        }
        if (i < s.length && s[i] == '.') {
            i++
            digits()
        }
        if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
            i++
            if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
            digits()
        }
        if (i - start > MAX_NUMBER_CHARS) fail(JsonFormatException.Kind.NUMBER)
        return Json.Num(s.substring(start, i))
    }

    private fun digits() {
        val start = i
        while (i < s.length && s[i] in '0'..'9') i++
        if (i == start) fail(JsonFormatException.Kind.NUMBER)
    }

    private fun literal(word: String, value: Json): Json {
        if (!s.startsWith(word, i)) fail(JsonFormatException.Kind.SYNTAX)
        i += word.length
        return value
    }

    private companion object {
        const val MAX_NUMBER_CHARS = 64
    }
}
