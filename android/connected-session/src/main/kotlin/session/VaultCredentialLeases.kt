package local.yajarvis.connected.session

import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import local.yajarvis.connected.transport.CredentialLeases
import local.yajarvis.credential.vault.CredentialVault
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.CredentialStatusSource
import local.yajarvis.connected.transport.CredentialLease as TransportLease

/**
 * The credential lease port of the bounded transport over the real vault (YJ-184; C4 Fable lease finding).
 *
 * The transport asks for a lease (its step 3) before DNS, TCP and TLS, and copies the value only after the TLS checks
 * (its step 7). This adapter splits the two steps:
 * 1. [leaseIfGeneration] reads only the published repository state: the slot must be CONFIGURED_UNVERIFIED at exactly
 *    the asked generation. It takes no vault lock, decrypts nothing and keeps no plaintext. A stale generation gives
 *    null, so the transport opens no connection.
 * 2. [TransportLease.copyInto] makes one vault lease for exactly the pinned slot and generation, copies the value once
 *    into the buffer of the transport and erases the vault lease. The vault lock is held only for that local read and
 *    decrypt, never over DNS, TCP or TLS, and no plaintext exists during them.
 *
 * Pinned generation: the vault lease compares the asked generation with its records and its durable floor in one
 * operation. A replacement, a removal or a rejection after step 1 therefore never gives the value of another
 * generation: the copy returns -1 and the transport ends with `CREDENTIAL_CHANGED, mayHaveBeenSent = false`. A
 * replacement can never produce a new generation here: the adapter only reads.
 *
 * When the vault refuses the lease while the published state still shows the same configured generation (a lost key,
 * a damaged record, a fence contradiction), [LeaseHealth] records the slot and the generation. The vault cannot tell
 * the writer (C3 README, gate 7); the session shows it to the owner instead.
 */
class VaultCredentialLeases(
    private val vault: CredentialVault,
    private val published: CredentialStatusSource,
    private val health: LeaseHealth = LeaseHealth()
) : CredentialLeases {

    override fun leaseIfGeneration(slot: CredentialSlot, generation: Long): TransportLease? {
        if (!configuredAt(slot, generation)) return null
        return PinnedLease(slot, generation)
    }

    override fun toString() = "VaultCredentialLeases"

    private fun configuredAt(slot: CredentialSlot, generation: Long): Boolean {
        val state = published.state(slot)
        return state.status == CredentialStatus.CONFIGURED_UNVERIFIED && state.generation == generation
    }

    /** A handle on (slot, generation). It holds no plaintext; only [copyInto] decrypts, once. */
    private inner class PinnedLease(private val slot: CredentialSlot, private val generation: Long) : TransportLease {
        private val used = AtomicBoolean(false)

        override fun copyInto(target: ByteArray, offset: Int, maxLength: Int): Int {
            if (!used.compareAndSet(false, true)) return -1
            val lease = try {
                vault.leaseIfGeneration(slot, generation)
            } catch (_: Exception) {
                null
            }
            if (lease == null) {
                // Read the published state after the refusal: a change that is in progress moves it away from this
                // generation, and the session then ignores the mark.
                if (configuredAt(slot, generation)) health.mark(slot, generation)
                return -1
            }
            return lease.use { held ->
                val size = held.length
                if (size < 1 || size > maxLength || offset < 0 || offset > target.size - size) {
                    -1
                } else {
                    try {
                        held.consumeInto(target, offset)
                    } catch (_: IllegalStateException) {
                        -1
                    }
                }
            }
        }

        override fun close() {
            used.set(true)
        }

        override fun toString() = "PinnedLease($slot, generation=$generation)"
    }
}

/**
 * The last generation of each slot whose vault lease failed while the published state still showed it configured.
 * A number only, never a value. Shared by [VaultCredentialLeases] (writes) and [ConnectedSession] (reads). RAM only.
 */
class LeaseHealth {
    private val lock = Any()
    private val marks = EnumMap<CredentialSlot, Long>(CredentialSlot::class.java)

    internal fun mark(slot: CredentialSlot, generation: Long) {
        synchronized(lock) { marks[slot] = generation }
    }

    /** The generation of [slot] that the vault could not read, or null. */
    fun unreadableGeneration(slot: CredentialSlot): Long? = synchronized(lock) { marks[slot] }

    override fun toString() = synchronized(lock) { "LeaseHealth(${marks.keys})" }
}
