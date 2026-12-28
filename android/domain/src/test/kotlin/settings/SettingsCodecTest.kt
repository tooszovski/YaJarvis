package local.yajarvis.settings

import org.junit.Assert.*
import org.junit.Test

class SettingsCodecTest {
    private val defaultsText =
        "yajarvis-settings 1\n" +
            "revision=0\n" +
            "display.text_scale=normal\n" +
            "display.digits_row=true\n" +
            "display.answer_seconds=keep\n" +
            "commands.clarify_time=true\n" +
            "commands.clarify_youtube=true\n" +
            "commands.clarify_playlist=true\n" +
            "diagnostics.audio_screen=true\n" +
            "diagnostics.tts=true\n" +
            "diagnostics.background_probe=true\n"

    @Test
    fun encodeIsTheFixedLineFormat() {
        assertEquals(defaultsText, SettingsCodec.encode(SettingsSnapshot.defaults()))
    }

    @Test
    fun roundTrip() {
        val repo = SettingsRepository(MemoryStore())
        repo.update(0, mapOf("display.text_scale" to choice("huge"), "diagnostics.tts" to flag(false)), Writer.NATIVE)
        val snapshot = repo.current()
        assertEquals(snapshot, SettingsCodec.decode(SettingsCodec.encode(snapshot)))
    }

    @Test
    fun missingKeysGetDefaults() {
        val decoded = SettingsCodec.decode("yajarvis-settings 1\nrevision=4\ndisplay.digits_row=false\n")!!
        assertEquals(4L, decoded.revision)
        assertFalse(decoded.flag(SettingsRegistry.DIGITS_ROW))
        assertEquals("normal", decoded.choice(SettingsRegistry.TEXT_SCALE))
    }

    @Test
    fun strictDecodeRejectsEachDefect() {
        val bad = listOf(
            "",
            "\n",
            defaultsText.removeSuffix("\n"),
            defaultsText.replace("yajarvis-settings 1", "yajarvis-settings 2"),
            defaultsText.replace("revision=0", "revision=-1"),
            defaultsText.replace("revision=0", "revision=01"),
            defaultsText.replace("revision=0", "revision="),
            defaultsText.replace("revision=0", "revision=1234567890123456789"),
            defaultsText.replace("revision=0", "revision=1.5"),
            defaultsText.replace("revision=0\n", ""),
            defaultsText.replace("display.digits_row=true", "display.digits_row=yes"),
            defaultsText.replace("display.digits_row=true", "display.digits_row=TRUE"),
            defaultsText.replace("display.text_scale=normal", "display.text_scale=tiny"),
            defaultsText.replace("display.text_scale=normal", "display.text_scale="),
            defaultsText + "display.digits_row=false\n",
            defaultsText + "yandex_token=x\n",
            defaultsText + "\n",
            defaultsText + "=true\n",
            defaultsText.replace("\n", "\r\n"),
            defaultsText.replace("diagnostics.tts=true", "diagnostics.tts = true"),
            defaultsText + "#".repeat(SettingsCodec.MAX_CHARS) + "\n"
        )
        for (text in bad) assertNull(text, SettingsCodec.decode(text))
    }

    @Test
    fun everyAnswerOptionDecodes() {
        for (option in listOf("keep", "5", "10", "20", "30")) {
            val decoded = SettingsCodec.decode(defaultsText.replace("display.answer_seconds=keep", "display.answer_seconds=$option"))
            assertEquals(option, decoded!!.choice(SettingsRegistry.ANSWER_SECONDS))
        }
        assertNull(SettingsCodec.decode(defaultsText.replace("display.answer_seconds=keep", "display.answer_seconds=KEEP")))
    }

    @Test
    fun corruptTextFallsBackInRepository() {
        val repo = SettingsRepository(MemoryStore(defaultsText.replace("display.digits_row=true", "display.digits_row=false").replace("revision=0", "revision=x")))
        assertEquals(LoadStatus.CORRUPT, repo.loadStatus)
        assertTrue(repo.current().flag(SettingsRegistry.DIGITS_ROW))
    }
}
