package local.yajarvis.speech.vosk

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import local.yajarvis.speech.WakeOutcome

/**
 * Strict classifier for one completed-segment result of the constrained wake recognizer.
 * Input is the raw UTF-8 result of vosk_recognizer_result with max alternatives set to
 * [MAX_ALTERNATIVES] and word times off. The two accepted shapes of the pinned source are:
 *
 * - `{"alternatives": [{"confidence": <number>, "text": "<words>"}, ...]}` with 1..[MAX_ALTERNATIVES]
 *   entries, keys in any order, each key once;
 * - `{"text": ""}`, which the recognizer returns when it decoded no frame.
 *
 * Decision:
 * - [WakeOutcome.WAKE] only when every hypothesis is exactly the single word [WAKE_WORD];
 * - [WakeOutcome.NO_MATCH] when a hypothesis is empty, holds [UNKNOWN], or repeats the word, or
 *   when the hypotheses differ;
 * - [WakeOutcome.FAILURE] for more than [MAX_BYTES] bytes, invalid UTF-8, malformed JSON, an
 *   unknown or duplicate key, another value type, an escape or control character in a text,
 *   irregular spaces, or any word outside the grammar.
 *
 * The confidence value is checked as a JSON number and then ignored: it is a negative lattice
 * cost, not a calibrated probability. Never throws. Returns only an enum, so no text leaves.
 */
internal object WakeResultJson {
    /**
     * The Cyrillic wake word ("dzharvis", symbol ID 211934 in the pinned model), built from code
     * points U+0434 U+0436 U+0430 U+0440 U+0432 U+0438 U+0441, so a look-alike Latin letter cannot
     * enter through the source text.
     */
    val WAKE_WORD = String(intArrayOf(0x434, 0x436, 0x430, 0x440, 0x432, 0x438, 0x441), 0, 7)
    const val UNKNOWN = "[unk]"
    const val MAX_ALTERNATIVES = 2
    const val MAX_BYTES = 8 * 1024

    fun classify(utf8: ByteArray): WakeOutcome = try {
        if (utf8.size > MAX_BYTES) WakeOutcome.FAILURE else decide(parse(decode(utf8)))
    } catch (e: IllegalArgumentException) {
        WakeOutcome.FAILURE
    } catch (e: CharacterCodingException) {
        WakeOutcome.FAILURE
    }

    private fun decode(utf8: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(utf8))
        .toString()

    private fun decide(texts: List<String>): WakeOutcome {
        var allWake = true
        for (text in texts) {
            val words = if (text.isEmpty()) emptyList() else text.split(' ')
            for (word in words) {
                if (word != WAKE_WORD && word != UNKNOWN) throw IllegalArgumentException(MALFORMED)
            }
            if (words.size != 1 || words[0] != WAKE_WORD) allWake = false
        }
        return if (allWake && texts.isNotEmpty()) WakeOutcome.WAKE else WakeOutcome.NO_MATCH
    }

    private const val MALFORMED = "malformed wake result"

    /** Returns the hypothesis texts. Throws IllegalArgumentException with a fixed message. */
    private fun parse(json: String): List<String> {
        val p = Parser(json)
        p.space()
        val texts = p.top()
        p.space()
        p.require(p.pos == json.length)
        return texts
    }

    private class Parser(val s: String) {
        var pos = 0

        fun require(ok: Boolean) { if (!ok) throw IllegalArgumentException(MALFORMED) }
        fun peek(): Char { require(pos < s.length); return s[pos] }
        fun expect(c: Char) { require(peek() == c); pos++ }
        fun space() { while (pos < s.length && s[pos] in " \t\r\n") pos++ }

        fun top(): List<String> {
            var result: List<String>? = null
            members { key ->
                require(result == null)
                result = when (key) {
                    "alternatives" -> alternatives()
                    "text" -> listOf(string().also { require(it.isEmpty()) })
                    else -> throw IllegalArgumentException(MALFORMED)
                }
            }
            return result ?: throw IllegalArgumentException(MALFORMED)
        }

        fun alternatives(): List<String> {
            val texts = ArrayList<String>(MAX_ALTERNATIVES)
            expect('['); space()
            while (true) {
                require(texts.size < MAX_ALTERNATIVES)
                texts += alternative()
                space()
                if (peek() == ',') { pos++; space(); continue }
                expect(']')
                return texts
            }
        }

        fun alternative(): String {
            var text: String? = null
            var confidence = false
            members { key ->
                when (key) {
                    "text" -> { require(text == null); text = string() }
                    "confidence" -> { require(!confidence); number(); confidence = true }
                    else -> throw IllegalArgumentException(MALFORMED)
                }
            }
            require(confidence)
            return text ?: throw IllegalArgumentException(MALFORMED)
        }

        /** A non-empty object. The callback reads the value of each key. */
        fun members(member: (String) -> Unit) {
            expect('{')
            while (true) {
                space(); val key = string(); space(); expect(':'); space()
                member(key); space()
                if (peek() == ',') { pos++; continue }
                expect('}'); return
            }
        }

        fun number() {
            if (peek() == '-') pos++
            if (peek() == '0') pos++ else digits()
            if (pos < s.length && s[pos] == '.') { pos++; digits() }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                digits()
            }
        }

        fun digits() {
            val start = pos
            while (pos < s.length && s[pos] in '0'..'9') pos++
            require(pos > start)
        }

        /** No escapes: the grammar words and the keys contain none, so a backslash is malformed. */
        fun string(): String {
            expect('"')
            val start = pos
            while (true) {
                val c = peek()
                require(c >= ' ' && c != '\\')
                if (c == '"') break
                pos++
            }
            return s.substring(start, pos++)
        }
    }
}
