package local.yajarvis.speech.vosk

import java.io.File
import java.lang.reflect.Modifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pins, native names and the shape of the wake path. Reflection uses Class.forName(name, false, …),
 * so no static initializer runs and libvosk never loads. Gradle runs these tests in android/speech.
 */
class WakeBindingTest {
    private fun load(name: String): Class<*> = Class.forName(name, false, javaClass.classLoader)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    // Pins

    @Test fun pinsEqualTheModelLock() {
        val lines = File("model/vosk-model-small-ru-0.22.lock").readLines().map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        assertEquals("vosk-model 1", lines[0])
        val archive = lines[1].split(" ")
        assertEquals("archive", archive[0])
        assertEquals(WakePins.ARCHIVE_SHA, archive[1])
        val files = lines.drop(2).associate { line -> line.split(" ").let { it[3] to it[1] } }
        assertEquals(files, WakePins.FILES)
    }

    @Test fun pinnedGraphIsTheRuntimeGrammarShape() {
        assertTrue("graph/HCLr.fst" in WakePins.FILES)
        assertTrue("graph/Gr.fst" in WakePins.FILES)
        for (absent in listOf("graph/HCLG.fst", "graph/words.txt", "words.txt", "graph/G.fst", "graph/phones.txt")) {
            assertFalse(absent, absent in WakePins.FILES)
        }
        assertEquals(14, WakePins.FILES.size)
    }

    @Test fun wordIdsAndGrammarAreFixed() {
        assertEquals(211_934, WakePins.WAKE_ID)
        assertEquals(249_971, WakePins.UNKNOWN_ID)
        assertEquals("[\"${WakeResultJson.WAKE_WORD}\", \"[unk]\"]", WakePins.GRAMMAR)
        assertEquals("5b22d0b4d0b6d0b0d180d0b2d0b8d181222c20225b756e6b5d225d",
            hex(WakePins.GRAMMAR.toByteArray(Charsets.UTF_8)))
        assertFalse(WakePins.GRAMMAR.replace(" ", "") == "[]")
    }

    @Test fun lookupWordsAreFreshNulTerminatedUtf8() {
        assertEquals("d0b4d0b6d0b0d180d0b2d0b8d18100", hex(WakePins.wakeWordC()))
        assertEquals("5b756e6b5d00", hex(WakePins.unknownC()))
        val first = WakePins.wakeWordC()
        first.fill(1)
        assertEquals("d0b4d0b6d0b0d180d0b2d0b8d18100", hex(WakePins.wakeWordC()))
    }

    // Native names and the pinned Java binding

    @Test fun boundCallsAreResolvedByNameNotByMethodName() {
        assertEquals("vosk", WakeNatives.LIBRARY)
        assertEquals("vosk_model_find_word", WakeNatives.FIND_WORD)
        assertEquals("vosk_recognizer_result", WakeNatives.RESULT)
        assertTrue(WakeNatives::class.java.declaredMethods.none { Modifier.isNative(it.modifiers) })
        // The pinned binding still lacks find_word, so the own binding is needed.
        assertTrue(load("org.vosk.LibVosk").declaredMethods.none { it.name == "vosk_model_find_word" })
    }

    @Test fun pinnedJavaBindingHasTheConstrainedConstructor() {
        val model = load("org.vosk.Model")
        val recognizer = load("org.vosk.Recognizer")
        recognizer.getConstructor(model, Float::class.javaPrimitiveType, String::class.java)
        recognizer.getMethod("setMaxAlternatives", Int::class.javaPrimitiveType)
        assertTrue(load("org.vosk.LibVosk").declaredMethods.any { it.name == "vosk_recognizer_new_grm" })
    }

    // Bounded copy of the native result

    private fun cString(bytes: ByteArray): (Int) -> Byte = { i ->
        if (i > bytes.size) fail("read past the NUL at $i")
        if (i == bytes.size) 0 else bytes[i]
    }

    @Test fun boundedCopyStopsAtTheNul() {
        assertArrayEquals(ByteArray(0), WakeNatives.boundedCString(8, cString(ByteArray(0))))
        assertArrayEquals("abc".toByteArray(), WakeNatives.boundedCString(8, cString("abc".toByteArray())))
        assertArrayEquals(ByteArray(8) { 7 }, WakeNatives.boundedCString(8, cString(ByteArray(8) { 7 })))
    }

    @Test fun boundedCopyRejectsLongerStringsAfterLimitPlusOneReads() {
        var reads = 0
        try {
            WakeNatives.boundedCString(8) { reads++; 'x'.code.toByte() }
            fail("oversized result accepted")
        } catch (expected: OversizedResult) {
            assertEquals("vosk_recognizer_result exceeds the bound", expected.message)
        }
        assertEquals(9, reads)
        try {
            WakeNatives.boundedCString(8, cString(ByteArray(9) { 7 }))
            fail("oversized result accepted")
        } catch (expected: OversizedResult) {
        }
    }

    // Source policy: the wake path has one constructor and no transcript, grammar or log call.

    private fun source(name: String) = File("src/main/kotlin/local/yajarvis/speech/vosk/$name").readText()

    @Test fun wakeSourcesUseOnlyTheConstrainedConstructorAndNoForbiddenCall() {
        val wake = source("VoskWake.kt")
        val constructors = Regex("""\bRecognizer\(""").findAll(wake).map { it.value }.toList()
        assertEquals(1, constructors.size)
        assertTrue(wake.contains("Recognizer(model, WakeFormat.SAMPLE_RATE.toFloat(), WakePins.GRAMMAR)"))
        val forbidden = listOf(
            "setGrammar", "finalResult", "FinalResult", "partialResult", "PartialResult", "setWords",
            "setPartialWords", "vosk_recognizer_new(", "reset()", "Log.", "println", "printStackTrace",
            "Transcript"
        )
        for (name in listOf("VoskWake.kt", "WakeNatives.kt", "WakeResultJson.kt")) {
            val text = source(name)
            for (call in forbidden) assertFalse("$name contains $call", text.contains(call))
            assertFalse("$name invokes the unrestricted Decoder", Regex("""\bDecoder\(""").containsMatchIn(text))
        }
    }
}
