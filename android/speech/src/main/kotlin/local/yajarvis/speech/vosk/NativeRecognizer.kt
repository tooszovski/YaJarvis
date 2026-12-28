package local.yajarvis.speech.vosk

import com.sun.jna.Native
import com.sun.jna.Pointer

/** A native call reported a failure. The message holds only the call name and the code. */
internal class NativeFailure(message: String) : IllegalStateException(message)

/**
 * Typed adapter over one native recognizer. The official C API returns 1 (segment complete),
 * 0 (decoding continues) or -1 (native exception) from vosk_recognizer_accept_waveform_s.
 * Any other value is also a failure. After a failure the decoder reads no result and only frees.
 */
internal class NativeRecognizer(
    private val acceptWaveform: (ShortArray, Int) -> Int,
    private val result: () -> String?,
    private val finalResult: () -> String?,
    private val free: () -> Unit
) : EngineRecognizer {
    override fun accept(samples: ShortArray, count: Int): Boolean = acceptCode(acceptWaveform(samples, count))
    override fun result(): String = result.invoke() ?: throw NativeFailure("vosk_recognizer_result returned null")
    override fun finalResult(): String =
        finalResult.invoke() ?: throw NativeFailure("vosk_recognizer_final_result returned null")
    override fun close() = free()

    companion object {
        fun acceptCode(code: Int): Boolean = when (code) {
            1 -> true
            0 -> false
            else -> throw NativeFailure("vosk_recognizer_accept_waveform_s returned $code")
        }
    }
}

/**
 * JNA direct mapping of the one call that the official org.vosk.LibVosk 0.3.75 binding declares
 * as boolean. JNA maps any non-zero int to true, so -1 would read as a complete segment.
 * This binding keeps the C int. Call [register] after org.vosk.LibVosk has loaded libvosk.
 */
internal object VoskAccept {
    @Volatile private var registered = false

    fun register() {
        if (registered) return
        synchronized(this) {
            if (!registered) {
                Native.register(VoskAccept::class.java, "vosk")
                registered = true
            }
        }
    }

    @Suppress("FunctionName")
    @JvmStatic
    external fun vosk_recognizer_accept_waveform_s(recognizer: Pointer, data: ShortArray, length: Int): Int
}
