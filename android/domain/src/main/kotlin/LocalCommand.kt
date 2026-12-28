package local.yajarvis.session

/** The result of one clarification request. No result executes the command. */
sealed interface CommandResult {
    /** The core asks this question. */
    data class Reply(val text: String) : CommandResult

    /** The core has no question for this text. */
    data object Unsupported : CommandResult

    /** The text is malformed (see [Clarifier.malformed]). The core does not receive it. */
    data object Malformed : CommandResult

    /** The core did not load: no library for this ABI, no library file or a load error. */
    data object Unavailable : CommandResult

    data object Error : CommandResult

    /** The core loaded, but the call failed. The implementation defines [code] for diagnostics. */
    data class Failed(val code: Int) : CommandResult
}

fun interface Clarifier {
    fun clarify(text: String): CommandResult

    companion object {
        /** The input limit in UTF-16 code units. */
        const val LIMIT = 256

        /**
         * Malformed input is blank text, text longer than [LIMIT] UTF-16 code units,
         * or text with an unpaired surrogate. A clarifier returns [CommandResult.Malformed] for it.
         */
        /**
         * The one input check of typed text and transcripts. Removes outer whitespace and keeps the
         * interior text. Returns null if the result is [malformed]. Never truncates.
         */
        fun accept(text: String): String? = text.trim().takeUnless(::malformed)

        fun malformed(text: String): Boolean {
            if (text.isBlank() || text.length > LIMIT) return true
            var i = 0
            while (i < text.length) {
                when {
                    text[i].isLowSurrogate() -> return true
                    !text[i].isHighSurrogate() -> i++
                    i + 1 < text.length && text[i + 1].isLowSurrogate() -> i += 2
                    else -> return true
                }
            }
            return false
        }
    }
}
