package local.yajarvis.command

import local.yajarvis.session.Clarifier
import local.yajarvis.session.LocalInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentParserTest {
    private fun timer(seconds: Int) = AssistantIntent.StartTimer(seconds)

    /** Builds a sample from code points, so invisible and look-alike characters stay exact in the source. */
    private fun cp(code: Int) = Char(code).toString()

    @Test fun exactPhrases() {
        val cases = mapOf<String, AssistantIntent>(
            "который час" to AssistantIntent.CurrentTime,
            "сколько времени" to AssistantIntent.CurrentTime,
            "статус таймера" to AssistantIntent.TimerStatus,
            "сколько осталось" to AssistantIntent.TimerStatus,
            "отмени таймер" to AssistantIntent.CancelTimer,
            "таймер на 5 минут" to timer(300),
            "поставь таймер на 5 минут" to timer(300),
            "таймер на 30 секунд" to timer(30),
        )
        for ((text, intent) in cases) assertEquals(text, intent, IntentParser.parse(text))
    }

    @Test fun typedTextAndTranscriptGiveTheSameIntent() {
        val pairs = listOf(
            "Который час?" to "который час",
            "Сколько времени?" to "сколько времени",
            "Поставь таймер на 5 минут." to "поставь таймер на пять минут",
            "Таймер на 90 секунд" to "таймер на девяносто секунд",
            "ТАЙМЕР НА 10 МИНУТ" to "таймер на десять минут",
            "таймер  на  45   секунд" to "таймер на сорок пять секунд",
            "Таймер на 1 минуту" to "таймер на одну минуту",
            " Статус таймера " to "статус таймера",
            "Сколько осталось?" to "сколько осталось",
            "Отмени таймер!" to "отмени таймер",
            "Сколько вр" + cp(0x0451) + "мени" to "сколько времени",
            "СКОЛЬКО ВР" + cp(0x0401) + "МЕНИ" to "сколько времени",
        )
        for ((typed, spoken) in pairs) {
            val intent = IntentParser.parse(typed)
            assertNotNull(typed, intent)
            assertEquals(typed, intent, IntentParser.parse(spoken))
        }
    }

    @Test fun numericEdges() {
        val accepted = mapOf(
            "таймер на 1 секунду" to 1,
            "таймер на одну секунду" to 1,
            "таймер на 600 секунд" to 600,
            "таймер на 10 минут" to 600,
            "таймер на шестьсот секунд" to 600,
            "таймер на пятьсот девяносто девять секунд" to 599,
            "таймер на сто одиннадцать секунд" to 111,
            "таймер на сто десять секунд" to 110,
            "таймер на двести секунд" to 200,
            "таймер на две минуты" to 120,
            "таймер на девятнадцать секунд" to 19,
            "таймер на 59 секунд" to 59,
            "поставь таймер на пятьсот девяносто девять секунд" to 599,
        )
        for ((text, seconds) in accepted) assertEquals(text, timer(seconds), IntentParser.parse(text))
        val rejected = listOf(
            "таймер на 0 секунд", "таймер на 0 минут", "таймер на ноль секунд",
            "таймер на 601 секунду", "таймер на 11 минут", "таймер на шестьсот одну секунду",
            "таймер на одиннадцать минут", "таймер на 1000 секунд", "таймер на 99999999999999999999 секунд",
            "таймер на 007 секунд", "таймер на 05 минут",
            "таймер на -5 минут", "таймер на +5 минут", "таймер на минус пять минут",
            "таймер на 5.5 минуты", "таймер на 5,5 минуты", "таймер на 1e2 секунд",
            "таймер на " + cp(0x00BD) + " минуты", // vulgar fraction one half
            "таймер на " + cp(0xFF15) + " минут", // fullwidth digit five
            "таймер на " + cp(0x0665) + " минут", // Arabic-Indic digit five
            "таймер на " + cp(0x2075) + " минут", // superscript five
            "таймер на 1 0 секунд", "таймер на 5минут",
            "таймер на двадцать десять секунд", "таймер на пять двадцать секунд", "таймер на сто сто секунд",
            "таймер на десять пять секунд", "таймер на сто двадцать пять тысяч секунд",
            "таймер на минуту", "таймер на 5", "таймер на пять", "таймер на 5 часов", "таймер на 5 мин",
            "таймер на полминуты", "таймер на полторы минуты",
        )
        for (text in rejected) assertNull(text, IntentParser.parse(text))
    }

    @Test fun extraInputAndSeveralCommandsAreRejected() {
        val rejected = listOf(
            "джарвис который час", "алиса который час", "который час пожалуйста", "который сейчас час",
            "поставь таймер", "таймер", "таймер на", "поставь таймер на",
            "таймер на 5 минут и 10 секунд", "таймер на 5 минут и который час", "таймер на 5 минут таймер на 5 минут",
            "поставь поставь таймер на 5 минут", "отмени таймер пожалуйста", "отмени все таймеры",
            "статус таймера статус таймера", "который час?!", "который час??", "?", "...",
            "включи музыку", "запусти сценарий один", "часы", "время",
        )
        for (text in rejected) assertNull(text, IntentParser.parse(text))
    }

    @Test fun unsafeCharactersAreRejected() {
        val rejected = listOf(
            "т" + cp(0x0061) + "ймер на 5 минут", // Latin small a
            "таймер" + cp(0x00A0) + "на 5 минут", // no-break space
            "таймер на 5 минут" + cp(0x200B), // zero width space
            "таймер на 5" + cp(0x200B) + "минут",
            "таймер" + cp(0x0009) + "на 5 минут", // tab
            "таймер на 5 минут" + cp(0x0000),
            "таймер на 5 минут" + cp(0xD83D) + cp(0xDD70), // emoji
            cp(0xD800) + "таймер на 5 минут",
            "таймер на 5 минут" + cp(0x000A) + "который час",
            "таймер_на_5_минут",
            "который час;",
            "который-час",
        )
        for (text in rejected) assertNull(text, IntentParser.parse(text))
    }

    @Test fun lengthLimitMatchesTheClarifier() {
        val atLimit = "таймер" + " ".repeat(240) + "на 5 минут"
        assertEquals(Clarifier.LIMIT, atLimit.length)
        assertEquals(timer(300), IntentParser.parse(atLimit))
        val overLimit = "таймер" + " ".repeat(241) + "на 5 минут"
        assertEquals(Clarifier.LIMIT + 1, overLimit.length)
        assertNull(IntentParser.parse(overLimit))
        for (text in listOf("", " ", cp(0xDC00))) assertNull(IntentParser.parse(text))
    }

    @Test fun onlySpaceIsAllowedAsOuterPadding() {
        val text = "таймер на 5 минут"
        for (raw in listOf(" $text", "$text ", "   $text   ")) {
            assertEquals(raw, timer(300), IntentParser.parse(raw))
            assertTrue(raw, LocalInput.eligible(raw))
        }
        val trimmedByTheClarifier = listOf(
            cp(0x000A) + text + cp(0x0009), // the review case: line break, then tab
            cp(0x0009) + text, text + cp(0x0009),
            cp(0x000A) + text, text + cp(0x000A),
            cp(0x000D) + cp(0x000A) + text,
            cp(0x00A0) + text, text + cp(0x00A0), // no-break space
            " " + cp(0x0009) + text + " ", " " + text + cp(0x000A) + " ",
            cp(0x2003) + text, // em space
            cp(0x3000) + text, // ideographic space
            cp(0x2028) + text, // line separator
            cp(0x000B) + text, cp(0x000C) + text, cp(0x001F) + text,
        )
        for (raw in trimmedByTheClarifier) {
            assertNull(raw, IntentParser.parse(raw))
            assertFalse(raw, LocalInput.eligible(raw))
            // The 0.4 check of the clarification still takes the trimmed text: only the local grammar is stricter.
            assertEquals(raw, text, Clarifier.accept(raw))
        }
        val notTrimmed = listOf(
            cp(0x0000) + text, text + cp(0x0000), cp(0x0085) + text, // NUL, next line
            cp(0xFEFF) + text, text + cp(0x200B), cp(0x200E) + text, // BOM, zero width space, LRM
        )
        for (raw in notTrimmed) {
            assertNull(raw, IntentParser.parse(raw))
            assertFalse(raw, LocalInput.eligible(raw))
        }
    }

    @Test fun theLimitCountsTheOuterPadding() {
        val text = "таймер на 5 минут"
        val atLimit = " ".repeat(Clarifier.LIMIT - text.length) + text
        assertEquals(Clarifier.LIMIT, atLimit.length)
        assertEquals(timer(300), IntentParser.parse(atLimit))
        val split = " ".repeat(100) + text + " ".repeat(Clarifier.LIMIT - text.length - 100)
        assertEquals(Clarifier.LIMIT, split.length)
        assertEquals(timer(300), IntentParser.parse(split))
        for (over in listOf(" $atLimit", "$atLimit ", " $split")) {
            assertEquals(Clarifier.LIMIT + 1, over.length)
            assertNull(IntentParser.parse(over))
            assertFalse(LocalInput.eligible(over))
            // The clarification still trims first and accepts it, as in 0.4.
            assertEquals(text, Clarifier.accept(over))
        }
        assertFalse(LocalInput.eligible(" ".repeat(Clarifier.LIMIT * 4) + text))
        for (blank in listOf("", " ", "   ")) assertFalse(LocalInput.eligible(blank))
    }

    @Test fun startTimerKeepsItsBounds() {
        assertThrows(IllegalArgumentException::class.java) { AssistantIntent.StartTimer(0) }
        assertThrows(IllegalArgumentException::class.java) { AssistantIntent.StartTimer(601) }
        assertEquals(600, AssistantIntent.StartTimer(600).seconds)
    }
}
