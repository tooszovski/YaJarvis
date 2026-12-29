package local.yajarvis.remote

import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainTextTest {
    private fun problem(raw: String): PlainText.Problem? = when (val result = TypedDraft.fromAiKeyboard(raw)) {
        is DraftResult.Valid -> null
        is DraftResult.Invalid -> result.problem
    }

    @Test
    fun draftBoundsCountUtf16Units() {
        assertNull(problem("я".repeat(256)))
        assertEquals(PlainText.Problem.TOO_LONG, problem("я".repeat(257)))
        // A surrogate pair counts as two units: 128 emoji fit, 129 do not.
        val emoji = String(Character.toChars(0x1F600))
        assertNull(problem(emoji.repeat(128)))
        assertEquals(PlainText.Problem.TOO_LONG, problem(emoji.repeat(129)))
        // The raw length counts before trim, so padding cannot hide an oversized input.
        assertEquals(PlainText.Problem.TOO_LONG, problem(" ".repeat(200) + "я".repeat(100)))
    }

    @Test
    fun draftRefusesEmptyMalformedAndHiddenCharacters() {
        assertEquals(PlainText.Problem.EMPTY, problem(""))
        assertEquals(PlainText.Problem.EMPTY, problem("   "))
        assertEquals(PlainText.Problem.MALFORMED_UTF16, problem("a" + 0xD800.toChar() + "b"))
        assertEquals(PlainText.Problem.MALFORMED_UTF16, problem("a" + 0xDC00.toChar()))
        for (hidden in listOf(0x0A, 0x09, 0x00, 0x7F, 0x200B, 0x202E, 0x2028, 0x2029, 0xFEFF, 0xFFFF)) {
            assertEquals(hidden.toString(16), PlainText.Problem.CONTROL_OR_FORMAT, problem("a" + hidden.toChar() + "b"))
        }
    }

    @Test
    fun draftIsTrimmedBeforePreview() {
        val draft = (TypedDraft.fromAiKeyboard("  Привет, Джарвис  ") as DraftResult.Valid).draft
        assertEquals("Привет, Джарвис", draft.text)
        assertTrue(draft.toString().startsWith("TypedDraft(length="))
    }

    @Test
    fun displayableReplacesControlCharacters() {
        assertEquals("a b\nc\td", PlainText.displayable("a" + 7.toChar() + "b\nc\td"))
    }
}
