package local.yajarvis.connected.session

import local.yajarvis.remote.CredentialSlot

/**
 * The credential buffer of the embedded keyboard (YJ-111 section 5). One fixed [CharArray] owned by the session: never
 * a String, never UI state, never saved state and never shared. Guarded by the session lock.
 *
 * - Only `a–z`, `A–Z`, `0–9`, `-`, `_`, `.`, from 1 to [MAX_LENGTH] characters.
 * - [erase] overwrites every position. [takeCopy] gives an exact-length copy for the writer and erases the buffer at
 *   once; the writer erases the copy after the vault staged it.
 * - [toString] shows the slot and the length only.
 */
internal class CredentialEntry(val slot: CredentialSlot, now: Long) {
    var step: EntryStep = EntryStep.NOTICE
    var lastInputAt: Long = now
        private set

    private val buffer = CharArray(MAX_LENGTH)

    var length: Int = 0
        private set

    fun append(c: Char, now: Long): Boolean {
        if (step != EntryStep.TYPING || length >= MAX_LENGTH || !allowed(c)) return false
        buffer[length] = c
        length += 1
        lastInputAt = now
        return true
    }

    fun deleteLast(now: Long): Boolean {
        if (step != EntryStep.TYPING || length == 0) return false
        length -= 1
        buffer[length] = '\u0000'
        lastInputAt = now
        return true
    }

    fun touch(now: Long) {
        lastInputAt = now
    }

    fun idle(now: Long): Boolean = now - lastInputAt >= IDLE_MILLIS

    /** An exact-length copy for the writer. The buffer is erased before the return. */
    fun takeCopy(): CharArray {
        val copy = buffer.copyOf(length)
        erase()
        return copy
    }

    fun erase() {
        buffer.fill('\u0000')
        length = 0
    }

    /** The buffer itself, for erasure checks in tests only. */
    internal fun bufferForErasureCheck(): CharArray = buffer

    override fun toString() = "CredentialEntry($slot, $step, length=$length)"

    companion object {
        const val MAX_LENGTH = 512
        const val IDLE_MILLIS = 120_000L

        fun allowed(c: Char): Boolean =
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.'
    }
}
