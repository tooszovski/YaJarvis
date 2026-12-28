package local.yajarvis.nativeintegration

import local.yajarvis.session.Clarifier
import local.yajarvis.session.CommandResult

/**
 * The Rust clarification core through JNI. The first call loads the library.
 * Call it off the main thread: the load and the call block.
 */
object NativeClarifier : Clarifier {
    // Failure codes in CommandResult.Failed. core/src/lib.rs and core/bridge.c use the same values.
    /** Input longer than the limit or a null pointer at the C ABI. */
    const val ARGUMENT = -1
    /** Input is not valid UTF-16. */
    const val UTF16 = -2
    /** The reply is longer than the output buffer. */
    const val CAPACITY = -3
    /** The core panicked. */
    const val PANIC = -4
    /** A JNI call in the bridge failed or the bridge returned an impossible length. */
    const val JNI = -5
    /** The library loaded, but it has no matching JNI function. */
    const val SYMBOL = -6

    private val loaded by lazy {
        try {
            System.loadLibrary("local_command")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private external fun clarifyNative(text: String, output: CharArray): Int

    /**
     * Calls the core without the input checks of [clarify]. Returns null if the library did not load,
     * else the reply length in [output], 0 for no clarification or a negative failure code.
     */
    internal fun call(text: String, output: CharArray): Int? {
        if (!loaded) return null
        return try {
            clarifyNative(text, output)
        } catch (_: UnsatisfiedLinkError) {
            SYMBOL
        }
    }

    override fun clarify(text: String): CommandResult {
        if (Clarifier.malformed(text)) return CommandResult.Malformed
        val output = CharArray(Clarifier.LIMIT)
        val count = call(text, output) ?: return CommandResult.Unavailable
        return when {
            count == 0 -> CommandResult.Unsupported
            count in 1..output.size -> CommandResult.Reply(String(output, 0, count))
            count < 0 -> CommandResult.Failed(count)
            else -> CommandResult.Failed(JNI)
        }
    }
}
