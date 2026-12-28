package local.yajarvis.speech.vosk

import com.sun.jna.Pointer
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.vosk.LibVosk

class NativeRecognizerTest {
    @Test fun mapsOfficialReturnCodes() {
        assertTrue(NativeRecognizer.acceptCode(1))
        assertFalse(NativeRecognizer.acceptCode(0))
        for (code in listOf(-1, 2, -2, Int.MAX_VALUE, Int.MIN_VALUE)) {
            try {
                NativeRecognizer.acceptCode(code)
                fail("accepted $code")
            } catch (expected: NativeFailure) {
                assertEquals("vosk_recognizer_accept_waveform_s returned $code", expected.message)
            }
        }
    }

    @Test fun nullNativeResultIsFailure() {
        val recognizer = NativeRecognizer({ _, _ -> 0 }, { null }, { null }, {})
        for (call in listOf(recognizer::result, recognizer::finalResult)) {
            try {
                call()
                fail("null result accepted")
            } catch (expected: NativeFailure) {
            }
        }
    }

    @Test fun passesSamplesAndCountUnchanged() {
        val seen = mutableListOf<Pair<ShortArray, Int>>()
        val samples = shortArrayOf(1, 2, 3)
        NativeRecognizer({ s, n -> seen += s to n; 0 }, { "" }, { "" }, {}).accept(samples, 2)
        assertTrue(seen.single().first === samples)
        assertEquals(2, seen.single().second)
    }

    // Reflection only: these checks do not initialize the classes, so no native library loads.

    @Test fun typedBindingKeepsTheCIntReturn() {
        val method = VoskAccept::class.java.getDeclaredMethod(
            "vosk_recognizer_accept_waveform_s", Pointer::class.java, ShortArray::class.java, Int::class.javaPrimitiveType
        )
        assertEquals(Int::class.javaPrimitiveType, method.returnType)
        assertTrue(Modifier.isStatic(method.modifiers))
        assertTrue(Modifier.isNative(method.modifiers))
        val natives = VoskAccept::class.java.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        assertEquals("only one native call is rebound", listOf(method), natives)
    }

    @Test fun officialBindingStillDeclaresBoolean() {
        // If an upstream release changes this to int, re-check whether VoskAccept is still needed.
        val method = LibVosk::class.java.getDeclaredMethod(
            "vosk_recognizer_accept_waveform_s", Pointer::class.java, ShortArray::class.java, Int::class.javaPrimitiveType
        )
        assertEquals(Boolean::class.javaPrimitiveType, method.returnType)
    }
}
