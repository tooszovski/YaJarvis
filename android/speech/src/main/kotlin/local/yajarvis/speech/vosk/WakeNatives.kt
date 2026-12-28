package local.yajarvis.speech.vosk

import com.sun.jna.Function
import com.sun.jna.Pointer

/** A result longer than the bound. The message holds no content. */
internal class OversizedResult : IllegalStateException("vosk_recognizer_result exceeds the bound")

/**
 * Explicit JNA bindings for the two C calls of the wake path that the pinned org.vosk binding
 * does not provide with the needed types:
 *
 * - `int vosk_model_find_word(VoskModel *model, const char *word)` (src/vosk_api.h at 625e44c) is
 *   absent from the pinned Java binding. The word goes in as caller-built NUL-terminated UTF-8
 *   bytes, so no JNA string encoding applies. Returns the symbol ID, -1 when absent, 0 for epsilon.
 * - `const char *vosk_recognizer_result(VoskRecognizer *)` is read as a pointer and copied byte by
 *   byte up to a bound, so an oversized result is rejected before any decoding, and the caller
 *   decodes it as strict UTF-8.
 *
 * Both symbols are resolved by name through [Function.getFunction], so R8 renaming does not apply
 * and a missing export fails with UnsatisfiedLinkError at [resolve], before any model is opened.
 * Call [resolve] after org.vosk.LibVosk has loaded libvosk. stage_vosk.py checks both exports.
 */
internal class WakeNatives private constructor(
    private val findWordFunction: Function,
    private val resultFunction: Function
) {
    /** [word] must end with one NUL byte and hold no other NUL byte. */
    fun findWord(model: Pointer, word: ByteArray): Int {
        require(word.isNotEmpty() && word.last() == 0.toByte() && word.indexOf(0.toByte()) == word.size - 1)
        return findWordFunction.invokeInt(arrayOf<Any>(model, word))
    }

    /** Returns the result bytes without the NUL, or null for a null pointer. Throws [OversizedResult]. */
    fun result(recognizer: Pointer, limit: Int): ByteArray? {
        val text = resultFunction.invokePointer(arrayOf<Any>(recognizer)) ?: return null
        return boundedCString(limit) { text.getByte(it.toLong()) }
    }

    companion object {
        const val LIBRARY = "vosk"
        const val FIND_WORD = "vosk_model_find_word"
        const val RESULT = "vosk_recognizer_result"

        @Volatile private var resolved: WakeNatives? = null

        fun resolve(): WakeNatives = resolved ?: synchronized(this) {
            resolved ?: WakeNatives(
                Function.getFunction(LIBRARY, FIND_WORD, Function.C_CONVENTION),
                Function.getFunction(LIBRARY, RESULT, Function.C_CONVENTION)
            ).also { resolved = it }
        }

        /**
         * Copies a NUL-terminated byte string of at most [limit] bytes. Reads at most [limit] + 1
         * bytes and never reads past the NUL. Throws [OversizedResult] when no NUL comes in time.
         */
        fun boundedCString(limit: Int, byteAt: (Int) -> Byte): ByteArray {
            val buffer = ByteArray(limit)
            for (i in 0..limit) {
                val b = byteAt(i)
                if (b == 0.toByte()) return buffer.copyOf(i).also { buffer.fill(0) }
                if (i == limit) break
                buffer[i] = b
            }
            buffer.fill(0)
            throw OversizedResult()
        }
    }
}
