package local.yajarvis.speech.vosk

import java.io.File
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The org.vosk binding must come from the pinned source archive, compiled by this module.
 * Class.forName(name, false, …) does not run static initializers, so libvosk never loads here.
 */
class VoskSourceBindingTest {
    private val loader = javaClass.classLoader

    private fun load(name: String): Class<*> = Class.forName(name, false, loader)

    private fun location(type: Class<*>) = File(type.protectionDomain!!.codeSource.location.toURI())

    @Test fun bindingIsCompiledByThisModuleNotTakenFromADependency() {
        // The module's own classes (directory or its bundled classes.jar) also hold VoskSpeech.
        val own = location(VoskSpeech::class.java)
        assertTrue("own classes at $own", own.invariantSeparatorsPath.contains("/speech/build/"))
        for (name in listOf("LibVosk", "LogLevel", "Model", "Recognizer", "SpeakerModel", "TextProcessor")) {
            assertEquals(name, own, location(load("org.vosk.$name")))
        }
    }

    @Test fun mavenOnlyClassesAreAbsent() {
        for (name in listOf("org.vosk.android.SpeechService", "org.vosk.android.StorageService")) {
            try {
                load(name)
                fail("$name is on the classpath")
            } catch (expected: ClassNotFoundException) {
            }
        }
    }

    @Test fun libVoskDeclaresTheSourceNatives() {
        val natives = load("org.vosk.LibVosk").declaredMethods
            .filter { Modifier.isNative(it.modifiers) && Modifier.isStatic(it.modifiers) }
            .map { it.name }.sorted()
        assertEquals(EXPECTED_NATIVES.sorted(), natives)
    }

    @Test fun engineSignaturesExist() {
        val model = load("org.vosk.Model")
        val recognizer = load("org.vosk.Recognizer")
        model.getConstructor(String::class.java)
        recognizer.getConstructor(model, Float::class.javaPrimitiveType)
        assertEquals(String::class.java, recognizer.getMethod("getResult").returnType)
        assertEquals(String::class.java, recognizer.getMethod("getFinalResult").returnType)
        assertTrue(AutoCloseable::class.java.isAssignableFrom(model))
        assertTrue(AutoCloseable::class.java.isAssignableFrom(recognizer))
        assertEquals("com.sun.jna.PointerType", recognizer.superclass.name)
    }

    private companion object {
        /** The 26 JNA natives of android/lib/src/main/java/org/vosk/LibVosk.java at 625e44c. */
        val EXPECTED_NATIVES = listOf(
            "vosk_set_log_level", "vosk_model_new", "vosk_model_free", "vosk_spk_model_new", "vosk_spk_model_free",
            "vosk_recognizer_new", "vosk_recognizer_new_spk", "vosk_recognizer_new_grm",
            "vosk_recognizer_set_max_alternatives", "vosk_recognizer_set_words", "vosk_recognizer_set_partial_words",
            "vosk_recognizer_set_spk_model", "vosk_recognizer_accept_waveform", "vosk_recognizer_accept_waveform_s",
            "vosk_recognizer_accept_waveform_f", "vosk_recognizer_result", "vosk_recognizer_final_result",
            "vosk_recognizer_partial_result", "vosk_recognizer_set_grm", "vosk_recognizer_reset",
            "vosk_recognizer_set_endpointer_mode", "vosk_recognizer_set_endpointer_delays", "vosk_recognizer_free",
            "vosk_text_processor_new", "vosk_text_processor_free", "vosk_text_processor_itn"
        )
    }
}
