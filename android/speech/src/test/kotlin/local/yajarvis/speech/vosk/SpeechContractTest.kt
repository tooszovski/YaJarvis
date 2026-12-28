package local.yajarvis.speech.vosk

import local.yajarvis.speech.SpeechInput
import local.yajarvis.speech.Transcript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechContractTest {
    @Test fun inputBounds() {
        assertTrue(SpeechInput(ShortArray(1), 1, 16_000, 1).isValid)
        assertTrue(SpeechInput(ShortArray(80_000), 80_000, 16_000, 1).isValid)
        assertFalse(SpeechInput(ShortArray(80_001), 80_001, 16_000, 1).isValid)
        assertFalse(SpeechInput(ShortArray(1), 0, 16_000, 1).isValid)
        assertFalse(SpeechInput(ShortArray(1), -1, 16_000, 1).isValid)
        assertFalse(SpeechInput(ShortArray(1), 2, 16_000, 1).isValid)
        assertFalse(SpeechInput(ShortArray(1), 1, 48_000, 1).isValid)
        assertFalse(SpeechInput(ShortArray(2), 1, 16_000, 2).isValid)
    }

    @Test fun textNeverAppearsInToString() {
        assertEquals("Text(length=6)", Transcript.Text("привет").toString())
        assertFalse(SpeechInput(shortArrayOf(1234), 1, 16_000, 1).toString().contains("1234"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankTextIsNotAText() {
        Transcript.Text(" ")
    }
}
