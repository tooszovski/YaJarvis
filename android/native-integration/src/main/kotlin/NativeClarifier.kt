package local.yajarvis.nativeintegration

import local.yajarvis.session.Clarifier
import local.yajarvis.session.CommandResult

object NativeClarifier : Clarifier {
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

    private external fun clarifyNative(text: String): String?

    override fun clarify(text: String): CommandResult {
        if (text.isBlank() || text.length > Clarifier.LIMIT) return CommandResult.Unsupported
        if (!loaded) return CommandResult.Unavailable
        val question = try {
            clarifyNative(text)
        } catch (_: UnsatisfiedLinkError) {
            null
        } ?: return CommandResult.Unavailable
        return if (question.isEmpty()) CommandResult.Unsupported else CommandResult.Reply(question)
    }
}
