package local.yajarvis.credential.vault

import local.yajarvis.remote.CredentialSlot

/*
 * The two platform ports of the credential vault (YJ-172). The vault engine is pure JVM: it sees bytes, record names
 * and results only. The Android adapters live in the module :credential-vault-android; tests use deterministic
 * doubles.
 */

/** The result of one [DurableFiles.read]. */
sealed interface ReadResult {
    /** The record does not exist. The platform confirmed it (for example ENOENT), it did not guess it. */
    data object Absent : ReadResult

    /** The record exists and is larger than the limit. Nothing was read. */
    data object TooLarge : ReadResult

    /** The record exists but cannot be read now (an I/O or permission error). */
    data object Unreadable : ReadResult

    /** The whole record. The vault owns the array. */
    class Bytes(val bytes: ByteArray) : ReadResult {
        override fun toString() = "Bytes(${bytes.size})"
    }
}

/** The result of one [DurableFiles.replace]. */
enum class WriteOutcome {
    /** The new content replaced the old one atomically and is durable, as far as the platform promises it. */
    DURABLE,

    /** The step failed before the old content could change. The record is certainly the old one. */
    NOT_APPLIED,

    /** The step failed at or after the atomic switch. The record can be the old one or the new one. */
    UNCERTAIN
}

/**
 * A small set of named records in one private directory. Only the vault writes it, from one process.
 *
 * Rules for every implementation:
 * - [replace] is atomic: a reader (also after a process death or a power loss) sees the old content or the new
 *   content, never a mix. It returns [WriteOutcome.DURABLE] only after the new content and the switch are durable.
 * - [read] checks the size before it reads, and never returns more than `maxBytes` bytes.
 * - [read] reports [ReadResult.Absent] only for a confirmed absence. Each other failure is [ReadResult.Unreadable].
 * - No temporary copy of a record leaves the directory. Only the vault names records (see [VaultFormat]).
 * - It may throw. The vault treats an exception from [read] as [ReadResult.Unreadable] and from [replace] as
 *   [WriteOutcome.UNCERTAIN].
 */
interface DurableFiles {
    fun read(name: String, maxBytes: Int): ReadResult

    fun replace(name: String, bytes: ByteArray): WriteOutcome
}

/** The output of one [SlotCipher.seal]: the nonce and the ciphertext with its authentication tag. */
class SealedBox(val iv: ByteArray, val body: ByteArray) {
    override fun toString() = "SealedBox(iv=${iv.size}, body=${body.size})"
}

/**
 * The crypto boundary: authenticated encryption with one key for each slot AND generation (YJ-185, YJ-180 M2). The
 * platform adapter uses a non-exportable AES-256-GCM key of the platform key store under an alias that names the slot
 * and the generation (see :credential-vault-android).
 *
 * Rules for every implementation:
 * - [seal] creates a NEW key for exactly ([slot], [generation]) and seals with it. When a key for that pair already
 *   exists, [seal] throws and seals nothing: a key is never used for a second value. It uses a fresh nonce for each
 *   call and binds [aad] to the ciphertext.
 * - [open] uses only the key of ([slot], [generation]). The key of one slot or one generation never opens the
 *   ciphertext of another slot or another generation.
 * - [open] returns null when the key is missing, the tag does not match, or [aad] differs from the sealed one. It
 *   never returns a partial plaintext.
 * - [destroyKeysBelow] deletes each key of [slot] with a generation below [bound], and no other key. The vault calls
 *   it only after a floor at or above [bound] is durable, or for a key that no record can use. It returns normally
 *   only when the key store reported each such key as deleted; for any failure (also a key that is still there after
 *   the delete) it throws. The vault then reports the slot as [KeyCleanup.PENDING] (YJ-194); a later change or an
 *   explicit `CredentialVault.retryKeyCleanup` deletes again.
 * - It keeps no copy of a plaintext after the call returns, writes nothing to a log and makes no network access.
 * - It may throw. The vault treats each exception as a failure of the step, with no plaintext.
 */
interface SlotCipher {
    fun seal(slot: CredentialSlot, generation: Long, aad: ByteArray, plaintext: ByteArray): SealedBox

    fun open(slot: CredentialSlot, generation: Long, aad: ByteArray, iv: ByteArray, body: ByteArray): ByteArray?

    fun destroyKeysBelow(slot: CredentialSlot, bound: Long)
}
