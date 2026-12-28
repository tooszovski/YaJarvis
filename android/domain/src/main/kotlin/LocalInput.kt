package local.yajarvis.session

/**
 * The strict raw-text check for local commands. It reads the text exactly as the owner typed it or as the
 * recognizer returned it, before [Clarifier.accept] removes outer whitespace. It keeps no copy of the text.
 *
 * Eligible text:
 * - has at most [Clarifier.LIMIT] UTF-16 code units, outer padding included;
 * - has outer padding of U+0020 only. A tab, a line break, a no-break space, any other whitespace, a control or a
 *   format character at either end of the text without its U+0020 padding makes the text ineligible;
 * - is not blank.
 *
 * Eligibility only permits a later grammar check. It never changes what [Clarifier.accept] accepts for the
 * clarification, and it executes nothing.
 */
object LocalInput {
    fun eligible(raw: String): Boolean {
        if (raw.length > Clarifier.LIMIT) return false
        var start = 0
        var end = raw.length
        while (start < end && raw[start] == ' ') start++
        while (end > start && raw[end - 1] == ' ') end--
        if (start == end) return false
        return !edge(raw[start]) && !edge(raw[end - 1])
    }

    private fun edge(c: Char): Boolean =
        c.isWhitespace() || c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt()
}
