package local.yajarvis.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCommandTest {
    @Test fun wellFormedInput() {
        for (text in listOf("a", " таймер ", "таймер\u0000", "🕰", "a🕰b", "x".repeat(Clarifier.LIMIT), "🕰".repeat(128))) {
            assertFalse(text, Clarifier.malformed(text))
        }
    }

    @Test fun malformedInput() {
        val samples = listOf(
            "", " ", "\t\n", "x".repeat(Clarifier.LIMIT + 1), "🕰".repeat(128) + "x",
            "\uD800", "\uDC00", "a\uD800", "\uD800b", "\uDC00\uD800", "🕰\uDD70",
        )
        for (text in samples) assertTrue(text, Clarifier.malformed(text))
    }

    @Test fun acceptTrimsOuterWhitespaceOnly() {
        assertEquals("поставь  таймер", Clarifier.accept(" \t поставь  таймер \n"))
        assertEquals("таймер\u0000", Clarifier.accept("таймер\u0000"))
        assertEquals("x".repeat(Clarifier.LIMIT), Clarifier.accept(" " + "x".repeat(Clarifier.LIMIT) + " "))
        for (text in listOf("", "  ", "x".repeat(Clarifier.LIMIT + 1), " a\uD800 ", "\uDC00")) {
            assertNull(text, Clarifier.accept(text))
        }
    }

    @Test fun resultsStayDistinct() {
        val results = listOf(
            CommandResult.Reply("?"), CommandResult.Unsupported, CommandResult.Malformed,
            CommandResult.Unavailable, CommandResult.Failed(-1), CommandResult.Failed(-2),
        )
        assertEquals(results.size, results.toSet().size)
        assertEquals(CommandResult.Failed(-4), CommandResult.Failed(-4))
        assertNotEquals(CommandResult.Unavailable, CommandResult.Failed(-6))
    }
}
