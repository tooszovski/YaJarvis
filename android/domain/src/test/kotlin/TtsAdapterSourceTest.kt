package local.yajarvis.session

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * Source policy of the Android TTS adapter (T8). `:audio` has no host test source set, so this test reads the
 * adapter source. android/domain/build.gradle.kts passes the adapter path in the system property [SOURCE] and
 * declares the file as a test input, so an adapter-only change reruns :domain:test. The port shape is checked
 * by reflection.
 */
class TtsAdapterSourceTest {
    private val source: String by lazy {
        val path = requireNotNull(System.getProperty(SOURCE)) { "Gradle must set $SOURCE" }
        val file = File(path)
        assertEquals("AndroidTts.kt", file.name)
        assertEquals("audio", file.parentFile.parentFile.parentFile.parentFile.name)
        assertTrue("adapter source not found at ${file.absolutePath}", file.isFile)
        file.readText()
    }

    private fun count(pattern: String) = Regex(pattern).findAll(source).count()

    @Test fun theOnlySpeechCallSendsTheFixedPhraseWithNullParams() {
        assertEquals(1, count("""\.speak\("""))
        assertTrue(source.contains("tts.speak(PHRASE, TextToSpeech.QUEUE_FLUSH, null, utterance)"))
        assertEquals(1, count("""\bconst val PHRASE\b"""))
        assertTrue(source.contains("const val PHRASE = \"Проверка русского голоса завершена.\""))
        // Outside KDoc links, PHRASE occurs only in the speech call and its own declaration.
        assertEquals(2, count("""(?<!\[)\bPHRASE\b"""))
    }

    @Test fun theAdapterUsesOnlyTheDefaultEngineConstructor() {
        assertEquals(1, count("""\bTextToSpeech\("""))
        assertTrue(source.contains("TextToSpeech(context) {"))
    }

    @Test fun theAdapterHasNoOtherTransmissionInstallOrLogCall() {
        val forbidden = listOf(
            "synthesizeToFile", "setLanguage", "Intent", "startActivity", "Bundle", "addSpeech", "addEarcon",
            "playEarcon", "playSilentUtterance", "setEngineByPackageName", "getEngines", ".engines", "ACTION_",
            "CHECK_TTS_DATA", "INSTALL_TTS_DATA", "QUEUE_ADD", "Log.", "println", "printStackTrace"
        )
        for (call in forbidden) assertFalse("AndroidTts.kt contains $call", source.contains(call))
    }

    @Test fun thePortTakesNoText() {
        val speak = TtsEngine::class.java.declaredMethods.filter { it.name == "speak" }
        assertEquals(1, speak.size)
        assertEquals(listOf(String::class.java), speak.single().parameterTypes.toList())
        // The only String parameters of the port are the utterance ID and a voice name of the engine's own list.
        val stringParameters = (TtsEngine::class.java.declaredMethods + TtsPlatform::class.java.declaredMethods)
            .filter { method -> method.parameterTypes.any { it == String::class.java } }
            .map { it.name }
            .sorted()
        assertEquals(listOf("select", "speak"), stringParameters)
    }

    private companion object {
        const val SOURCE = "yajarvis.ttsAdapterSource"
    }
}
