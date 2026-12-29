package local.yajarvis.remote

/** Validation of plain text at a remote boundary. A value out of bounds is refused, never truncated. */
object PlainText {
    enum class Problem { EMPTY, TOO_LONG, MALFORMED_UTF16, CONTROL_OR_FORMAT }

    /**
     * Returns null when [text] is acceptable: 1..[maxUnits] UTF-16 units, paired surrogates, and no control,
     * format (zero-width, bidirectional), line or paragraph separator, or noncharacter code point.
     */
    fun problem(text: String, maxUnits: Int): Problem? {
        if (text.isEmpty()) return Problem.EMPTY
        if (text.length > maxUnits) return Problem.TOO_LONG
        if (!wellFormedUtf16(text)) return Problem.MALFORMED_UTF16
        var k = 0
        while (k < text.length) {
            val cp = text.codePointAt(k)
            if (forbidden(cp)) return Problem.CONTROL_OR_FORMAT
            k += Character.charCount(cp)
        }
        return null
    }

    /** Provider text for a plain text view: control characters other than line feed and tab become spaces. */
    internal fun displayable(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) out.append(if (c == '\n' || c == '\t' || !Character.isISOControl(c)) c else ' ')
        return out.toString()
    }

    private fun forbidden(cp: Int): Boolean {
        if (cp in 0xFDD0..0xFDEF || (cp and 0xFFFE) == 0xFFFE) return true
        return when (Character.getType(cp)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt() -> true
            else -> false
        }
    }
}

/** True when every high surrogate has a low surrogate after it and no low surrogate stands alone. */
internal fun wellFormedUtf16(value: CharSequence): Boolean {
    var k = 0
    while (k < value.length) {
        val c = value[k]
        when {
            c.isHighSurrogate() -> {
                if (k + 1 >= value.length || !value[k + 1].isLowSurrogate()) return false
                k += 2
            }
            c.isLowSurrogate() -> return false
            else -> k++
        }
    }
    return true
}
