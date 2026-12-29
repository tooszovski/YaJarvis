package local.yajarvis.credential.vault

import local.yajarvis.remote.CredentialSlot

/**
 * One decrypted credential for one request (YJ-172). The narrow, ephemeral lease of the transport contract
 * (`RemoteTransport` step 3): the vault creates it only when the value record, the durable floor and [generation]
 * match. It is single-use and holds the only plaintext copy that the vault made.
 *
 * Rules:
 * - [consumeInto] copies the value once into a buffer of the caller (the request head) and then erases the lease.
 * - [close] erases the lease. Close it on every path; a lease that was consumed is already erased.
 * - No accessor returns a String, a CharArray or the internal array. [toString] shows the slot and the generation.
 * - The caller erases its own buffer after the write (YJ-111 D1 step 9). The lease never logs and never persists.
 */
class CredentialLease internal constructor(
    val slot: CredentialSlot,
    val generation: Long,
    plaintext: ByteArray
) : AutoCloseable {
    private val lock = Any()
    private var value: ByteArray? = plaintext

    /** The number of value bytes, or 0 after a consume or a close. */
    val length: Int
        get() = synchronized(lock) { value?.size ?: 0 }

    /**
     * Copies the value into [target] at [offset] and erases the lease. Returns the number of bytes copied. When the
     * lease is already consumed or closed, or [target] has no room, it copies nothing, erases the lease and throws
     * [IllegalStateException]. The exception carries no part of the value.
     */
    fun consumeInto(target: ByteArray, offset: Int): Int = synchronized(lock) {
        val held = value ?: throw IllegalStateException("lease already used")
        try {
            if (offset < 0 || offset > target.size - held.size) throw IllegalStateException("no room for the lease")
            held.copyInto(target, offset)
            held.size
        } finally {
            held.fill(0)
            value = null
        }
    }

    override fun close() {
        synchronized(lock) {
            value?.fill(0)
            value = null
        }
    }

    override fun toString() = "CredentialLease($slot, generation=$generation)"
}
