package local.yajarvis.command

import local.yajarvis.session.Clarifier
import local.yajarvis.session.LocalInput

/**
 * The strict grammar of local commands. Typed text and Vosk transcripts take the same path.
 *
 * Accepted phrases, whole text only, one command:
 * - "который час", "сколько времени";
 * - "таймер на N <unit>", "поставь таймер на N <unit>", 1..600 seconds in total;
 * - "статус таймера", "сколько осталось";
 * - "отмени таймер".
 *
 * N is either one token of ASCII digits without a leading zero (at most three digits), or a cardinal from the
 * finite word table: [hundreds] [tens [units] | teen | units], for example "сто двадцать пять". <unit> is a form of
 * "секунда" or "минута". The parser does not check grammatical agreement between N and <unit>; the proposal shows the
 * parsed duration before anything runs.
 *
 * Normalization is narrow on purpose. The raw text first passes [LocalInput.eligible]: at most [Clarifier.LIMIT]
 * UTF-16 code units with its padding, and outer padding of U+0020 only. An outer tab, line break, no-break space or
 * control character rejects the text before any trim. Then the text passes [Clarifier.accept]. One final '.', '!' or '?' is removed.
 * Upper-case Cyrillic becomes lower case, and "ё" becomes "е". Runs of U+0020 separate words. Any other character
 * rejects the whole text: a sign ("-5" never becomes "5"), a decimal mark, a non-ASCII digit, a Latin look-alike,
 * a control or invisible character, a tab, a line break or an emoji. No fuzzy match, no substring match, no lead
 * words ("джарвис"), no "пожалуйста", no chains.
 */
object IntentParser {
    /** More words than the longest accepted phrase ("поставь таймер на пятьсот девяносто девять секунд"). */
    private const val MAX_WORDS = 8
    private const val TERMINALS = ".!?"

    private val UNITS = mapOf(
        "секунда" to 1, "секунду" to 1, "секунды" to 1, "секунд" to 1,
        "минута" to 60, "минуту" to 60, "минуты" to 60, "минут" to 60,
    )
    private val ONES = mapOf(
        "один" to 1, "одна" to 1, "одну" to 1, "два" to 2, "две" to 2, "три" to 3, "четыре" to 4,
        "пять" to 5, "шесть" to 6, "семь" to 7, "восемь" to 8, "девять" to 9,
    )
    private val TEENS = mapOf(
        "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14,
        "пятнадцать" to 15, "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18, "девятнадцать" to 19,
    )
    private val TENS = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50,
        "шестьдесят" to 60, "семьдесят" to 70, "восемьдесят" to 80, "девяносто" to 90,
    )
    private val HUNDREDS = mapOf(
        "сто" to 100, "двести" to 200, "триста" to 300, "четыреста" to 400, "пятьсот" to 500, "шестьсот" to 600,
    )

    /**
     * Returns the one intent that the whole raw [text] expresses, or null. Never throws for any input.
     * [text] must be the raw input; [CommandCoordinator] parses an accepted [local.yajarvis.session.Answer.text] only
     * when the raw path marked it [local.yajarvis.session.Answer.localEligible].
     */
    fun parse(text: String): AssistantIntent? {
        if (!LocalInput.eligible(text)) return null
        val accepted = Clarifier.accept(text) ?: return null
        val words = words(accepted) ?: return null
        return match(words)
    }

    private fun words(text: String): List<String>? {
        val body = if (text.last() in TERMINALS) text.dropLast(1) else text
        val out = StringBuilder(body.length)
        for (c in body) {
            out.append(
                when (c) {
                    ' ' -> ' '
                    in '0'..'9' -> c
                    in 'а'..'я' -> c
                    in 'А'..'Я' -> c + ('а' - 'А')
                    'ё', 'Ё' -> 'е'
                    else -> return null
                }
            )
        }
        val words = out.split(' ').filter { it.isNotEmpty() }
        return words.takeIf { it.isNotEmpty() && it.size <= MAX_WORDS }
    }

    private fun match(words: List<String>): AssistantIntent? {
        when (words) {
            listOf("который", "час"), listOf("сколько", "времени") -> return AssistantIntent.CurrentTime
            listOf("статус", "таймера"), listOf("сколько", "осталось") -> return AssistantIntent.TimerStatus
            listOf("отмени", "таймер") -> return AssistantIntent.CancelTimer
        }
        val rest = if (words.first() == "поставь") words.drop(1) else words
        if (rest.size < 4 || rest[0] != "таймер" || rest[1] != "на") return null
        val unit = UNITS[rest.last()] ?: return null
        val amount = number(rest.subList(2, rest.size - 1)) ?: return null
        val seconds = amount.toLong() * unit
        if (seconds < AssistantIntent.MIN_SECONDS || seconds > AssistantIntent.MAX_SECONDS) return null
        return AssistantIntent.StartTimer(seconds.toInt())
    }

    /** A positive cardinal below 1000, or null. */
    private fun number(tokens: List<String>): Int? {
        if (tokens.size == 1 && tokens[0][0] in '0'..'9') return digits(tokens[0])
        if (tokens.isEmpty() || tokens.size > 3) return null
        var i = 0
        var value = 0
        fun take(table: Map<String, Int>): Boolean {
            val part = tokens.getOrNull(i)?.let(table::get) ?: return false
            value += part
            i++
            return true
        }
        take(HUNDREDS)
        if (take(TENS)) take(ONES) else if (!take(TEENS)) take(ONES)
        return value.takeIf { i == tokens.size && value > 0 }
    }

    private fun digits(token: String): Int? =
        if (token.length > 3 || token[0] == '0' || token.any { it !in '0'..'9' }) null else token.toInt()
}
