package local.yajarvis.session

sealed interface CommandResult {
    data class Reply(val text: String) : CommandResult
    data object Unsupported : CommandResult
    data object Unavailable : CommandResult
}

fun interface Clarifier {
    fun clarify(text: String): CommandResult

    companion object {
        const val LIMIT = 256
    }
}
