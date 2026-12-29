package local.yajarvis.credential.vault

import java.util.Collections
import java.util.EnumMap
import java.util.IdentityHashMap
import local.yajarvis.connected.state.CredentialStore
import local.yajarvis.connected.state.FloorReservation
import local.yajarvis.connected.state.StageId
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.MonotonicClock

/**
 * The local credential vault (YJ-172, C3 of YJ-111): the [CredentialStore] of `ConnectedStateRepository` and the
 * value-if-generation lease of the future transport. Pure JVM over two ports: [DurableFiles] (atomic, durable
 * records) and [SlotCipher] (authenticated encryption with one key for each slot and generation). No network, no
 * log, no plaintext in a record, no plaintext in a String.
 *
 * Durable state of one slot, two separate records (see [VaultFormat]):
 * - the fence record holds the floor F, the highest generation that was ever reserved;
 * - the value record holds the envelope: status, generation G and, for a value, the ciphertext.
 *
 * Crash rule (F6): a value is usable only when G == F and the status is CONFIGURED_UNVERIFIED. Each change writes
 * F first ([reserveFloor]) and the value record second ([commitStaged] or [commit]), so after a durable F no older
 * value is usable again, whatever point a process death or a power loss hits.
 *
 * Keys (YJ-185, YJ-180 M2): the value at G is sealed with a new key for exactly (slot, G). A key is never used for a
 * second value. The vault deletes keys only after a durable floor makes their values unusable: each key below g
 * after a DURABLE [reserveFloor] at g, the key of g after a durable tombstone at g, and the key of g when a commit at
 * g certainly wrote no record. A floor write with an unknown result deletes no key. Key deletion is a crypto
 * tombstone for the app UID only; it is not a claim of physical erasure on the medium.
 *
 * Key cleanup (YJ-194, YJ-180 M2): a change is a LOGICAL revocation. The durable floor (and a durable tombstone)
 * makes each older value unusable through the vault, whatever happens to its key. Key destruction is a separate
 * result: [keyCleanup] reports it for each slot, without any secret. A deletion that fails does not fail the change,
 * but the slot then reports [KeyCleanup.PENDING] (older keys can remain) until a later deletion succeeds. A slot
 * also reports PENDING after the load when its floor is above 1, because an earlier process may have left older keys.
 * The vault never deletes a key at load and never in the background: only a change, or an explicit
 * [retryKeyCleanup] call of the owner, deletes keys. [retryKeyCleanup] is bounded: one deletion attempt for each call
 * and [MAX_CLEANUP_ATTEMPTS] calls for each slot until the slot is clean again, a change makes a new durable floor,
 * or the process restarts.
 * [KeyCleanup.CLEAN] means only that the key store reported each asked deletion as done; it is no claim of physical
 * erasure or of retention.
 *
 * Key of the current floor (YJ-203): the vault deletes the key of the floor F only with proof that no record uses it
 * (a durable tombstone at F, or a commit at F that certainly wrote nothing, both in this process). When a load finds
 * no value record at exactly F (F >= 1), or a value write at F has an unknown result, no such proof exists: the key of
 * F can remain, and a visible old or missing record does not show that the uncertain record cannot come back. The
 * slot then reports [KeyCleanup.NEEDS_ROTATION], also after each restart while the condition stays. No retry deletes
 * that key; only an owner change that makes a new durable floor above F deletes it. The vault makes no change by
 * itself to get there.
 *
 * Load rules ([loadStatus]), for each slot:
 * - F unknown (fence record missing after the vault was ready, damaged, unreadable): reported with generation -1, so
 *   the repository refuses each write (C2 review M2, L6). A lost record is never "never held".
 * - F known, no value record: F == 0 means "never held" (left out); F > 0 is STORAGE_UNAVAILABLE at F.
 * - F known, value record damaged or unreadable: STORAGE_UNAVAILABLE at F.
 * - F known, G == F: the stored status at F. G < F: STORAGE_UNAVAILABLE at F (a stale value or tombstone).
 * - G > F cannot happen in this protocol. It means that the fence record is not to be trusted: F unknown.
 * - The whole vault is unreadable (the ready record cannot be read, or the first set-up cannot be made durable):
 *   [loadStatus] throws, and the repository refuses every write until restart (YJ-111 F4).
 *
 * Runtime rules:
 * - Staged values live in RAM only ([stage]), one per slot, with a lifetime. A stage ID never repeats in one
 *   process, and the serial base is new for each process (C2 review L3). Each path erases the staged bytes. Each
 *   call erases the expired stages of all slots (YJ-180 L1); a timer for idle stages is a caller task (C5).
 * - [reserveFloor] reads the fence record again and writes F under the vault lock, so no lease runs while the result
 *   is unknown. A fence record that differs from the floor in RAM (another writer, a rollback, damage) fails the slot
 *   closed. An uncertain write ([WriteOutcome.UNCERTAIN] or an exception) blocks the slot until restart: no lease,
 *   no stage, no write, no [provenFloor].
 * - A commit writes only at the reserved F, and one reservation allows one commit attempt. An uncertain commit
 *   blocks leases of the slot until a new commit; the durable F already hides the old value.
 * - [leaseIfGeneration] reads the value record AND the fence record for each request, only when the RAM state shows
 *   G == F == the asked generation and no change is in progress. Both records must show the asked generation. It
 *   keeps no plaintext cache.
 * - Lock order: the writer lock of the repository, then the vault lock. The transport takes the vault lock only.
 * - One vault instance for each [DurableFiles] instance in a process: a second one throws at construction. One
 *   process and one [DurableFiles] for each directory is the rule of the composition (`AndroidCredentialVault`). The
 *   fence reads above are a second line: they stop a second writer that the composition did not stop, except for a
 *   write that runs at exactly the same time.
 */
class CredentialVault internal constructor(
    private val files: DurableFiles,
    private val cipher: SlotCipher,
    private val clock: MonotonicClock,
    stageSerialBase: Long,
    private val stageLifetimeMillis: Long,
    private val stageBuffer: (Int) -> ByteArray
) : CredentialStore {

    constructor(
        files: DurableFiles,
        cipher: SlotCipher,
        clock: MonotonicClock,
        stageSerialBase: Long,
        stageLifetimeMillis: Long = DEFAULT_STAGE_LIFETIME_MILLIS
    ) : this(files, cipher, clock, stageSerialBase, stageLifetimeMillis, { size -> ByteArray(size) })

    init {
        require(stageSerialBase >= 0 && stageLifetimeMillis > 0)
        synchronized(CLAIMED) {
            check(CLAIMED.add(files)) { "a vault already uses these files" }
        }
    }

    /** What this process knows about the value record of one slot. */
    private sealed interface Value {
        /** No value record. */
        data object None : Value

        /** Damaged, unreadable or uncertain: never leased in this process. */
        data object Unusable : Value

        class Stored(val status: CredentialStatus, val generation: Long) : Value
    }

    private enum class Mode {
        /** No change in progress. A lease is possible when the value record matches the floor. */
        READY,

        /** A floor write is in progress. No lease. */
        FENCING,

        /** The floor at [SlotState.floor] is durable and waits for its one commit attempt. No lease. */
        RESERVED,

        /**
         * A floor write had an unknown result, or the fence record contradicted the floor in RAM. No lease, stage or
         * write until restart.
         */
        UNCERTAIN
    }

    private class Staged(val id: StageId, val bytes: ByteArray, val deadline: Long)

    private class SlotState {
        /** The durable floor that this process knows, or [UNKNOWN_FLOOR]. */
        var floor = UNKNOWN_FLOOR

        /** The fence record could not be read at load (I/O). [provenFloor] may read it once more. */
        var fenceUnreadable = false
        var mode = Mode.READY
        var value: Value = Value.Unusable
        var stage: Staged? = null

        /**
         * Keys of the slot below this bound can remain: a deletion failed, or the floor came from an earlier process.
         * 0 when no such key is known. Each bound here was safe to delete when it was set, and the floor only rises.
         */
        var cleanupBound = 0L

        /** Counted [retryKeyCleanup] attempts since the slot was last clean or the floor last rose in this process. */
        var cleanupAttempts = 0

        /** This process made [floor] durable with its own DURABLE fence write (a loaded floor is only visible). */
        var floorDurable = false

        /**
         * The key of [floor] itself can remain with no record that uses it, and this process has no durable proof
         * either way (YJ-203): a load or a proof found no value record at exactly the floor, or a value write at the
         * floor had an unknown result. No deletion in this process includes the key of [floor] while this is true;
         * only a DURABLE [reserveFloor] above it clears it. Invariant: while true, [cleanupBound] <= [floor].
         */
        var floorKeyUnresolved = false
    }

    /** The vault cannot be read or set up. No message and no cause: nothing leaves the vault through it. */
    private class VaultUnavailable : RuntimeException()

    private val lock = Any()
    private val slots = EnumMap<CredentialSlot, SlotState>(CredentialSlot::class.java)

    // Guarded by lock.
    private var report: Map<CredentialSlot, CredentialState>? = null
    private var lastSerial = stageSerialBase

    // CredentialStore.

    override fun loadStatus(): Map<CredentialSlot, CredentialState> = synchronized(lock) {
        report?.let { return it }
        slots.clear()
        val ready = when (read(VaultFormat.READY, VaultFormat.READY_BYTES)) {
            ReadResult.Absent -> false
            // A damaged ready record still shows that the vault was set up: each missing fence record is then lost.
            is ReadResult.Bytes, ReadResult.TooLarge -> true
            ReadResult.Unreadable -> throw VaultUnavailable()
        }
        val fresh = mutableListOf<CredentialSlot>()
        val result = LinkedHashMap<CredentialSlot, CredentialState>()
        for (slot in CredentialSlot.entries) {
            val state = SlotState()
            slots[slot] = state
            val fence = read(VaultFormat.fenceName(slot), VaultFormat.FENCE_BYTES)
            val value = read(VaultFormat.valueName(slot), VaultFormat.MAX_RECORD_BYTES)
            state.value = classify(slot, value)
            when (fence) {
                is ReadResult.Bytes -> {
                    state.floor = VaultFormat.decodeFence(slot, fence.bytes) ?: UNKNOWN_FLOOR
                    // An earlier set-up stopped after this record: write it again, so that it is durable before the
                    // ready record (a process death can leave it visible but not synced).
                    if (!ready && state.floor == 0L && value == ReadResult.Absent) {
                        state.value = Value.None
                        fresh += slot
                    }
                }
                ReadResult.Absent -> if (!ready && value == ReadResult.Absent) {
                    // Before the first set-up only: a slot that never held anything starts at floor 0.
                    state.floor = 0
                    state.value = Value.None
                    fresh += slot
                }
                ReadResult.Unreadable -> state.fenceUnreadable = true
                ReadResult.TooLarge -> Unit
            }
            reportOf(state)?.let { result[slot] = it }
            // An earlier process may have failed to delete the keys below its floor, or may have left the key of the
            // floor with no record. No deletion here: the floor that a load reads is visible, not proven durable
            // ([retryKeyCleanup] makes it durable first).
            markLoadedFloorForCleanup(state, state.value)
        }
        if (!ready) {
            for (slot in fresh) {
                if (write(VaultFormat.fenceName(slot), VaultFormat.encodeFence(slot, 0)) != WriteOutcome.DURABLE) {
                    throw VaultUnavailable()
                }
            }
            if (write(VaultFormat.READY, VaultFormat.encodeReady()) != WriteOutcome.DURABLE) throw VaultUnavailable()
        }
        val done = result.toMap()
        report = done
        done
    }

    override fun reserveFloor(slot: CredentialSlot, generation: Long): FloorReservation = synchronized(lock) {
        val state = loadedSlot(slot) ?: return FloorReservation.NOT_WRITTEN
        val before = state.mode
        // A slot that failed closed: its durable state is not known here.
        if (before == Mode.UNCERTAIN) return FloorReservation.UNCERTAIN
        if (before == Mode.FENCING || state.floor < 0 || generation <= state.floor || generation == Long.MAX_VALUE) return FloorReservation.NOT_WRITTEN
        // Other threads wait on the lock; FENCING also stops a lease that a port call makes on this thread.
        state.mode = Mode.FENCING
        // The authoritative floor (YJ-180 M1): the fence record must still show the floor in RAM.
        when (fenceShows(slot, state.floor)) {
            null -> {
                // Nothing was written: the old fence record is in place, as far as this process knows.
                state.mode = before
                return FloorReservation.NOT_WRITTEN
            }
            false -> {
                failClosed(state)
                return FloorReservation.UNCERTAIN
            }
            true -> Unit
        }
        when (write(VaultFormat.fenceName(slot), VaultFormat.encodeFence(slot, generation))) {
            WriteOutcome.DURABLE -> {
                state.floor = generation
                state.floorDurable = true
                state.mode = Mode.RESERVED
                // A new floor starts a new cleanup: the retry limit counts for one floor.
                state.cleanupAttempts = 0
                // The old floor key is now below a floor that this process made durable (YJ-203): the deletion below
                // includes it, and a failed deletion keeps it in the bound below.
                state.floorKeyUnresolved = false
                // F is durable: no value below it is usable again, so its key can go (YJ-180 M2).
                destroyKeysBelow(state, slot, generation)
                FloorReservation.DURABLE
            }
            // The old fence record is certainly in place. The old value stays usable if it was.
            WriteOutcome.NOT_APPLIED -> {
                state.mode = before
                FloorReservation.NOT_WRITTEN
            }
            // The floor may or may not be durable: no key is deleted.
            WriteOutcome.UNCERTAIN -> {
                failClosed(state)
                FloorReservation.UNCERTAIN
            }
        }
    }

    override fun holdsStage(stage: StageId): Boolean = synchronized(lock) {
        val state = loadedSlot(stage.slot) ?: return false
        state.stage?.id == stage
    }

    override fun commitStaged(stage: StageId, generation: Long): Boolean = synchronized(lock) {
        val slot = stage.slot
        val state = loadedSlot(slot) ?: return false
        // Whatever the result, no staged value of the slot remains after this call.
        val staged = state.stage
        state.stage = null
        try {
            if (staged == null || staged.id != stage || clock.nowMillis() >= staged.deadline) return false
            if (!reservedAt(state, generation)) return false
            // One commit attempt for each reservation: the key of this generation is never made twice.
            state.mode = Mode.READY
            val bodyBytes = staged.bytes.size + VaultFormat.TAG_BYTES
            val header = VaultFormat.header(slot, CredentialStatus.CONFIGURED_UNVERIFIED, generation, VaultFormat.IV_BYTES, bodyBytes)
            val box = try {
                cipher.seal(slot, generation, header, staged.bytes)
            } catch (_: Exception) {
                null
            }
            if (box == null || box.iv.size != VaultFormat.IV_BYTES || box.body.size != bodyBytes) {
                // No record uses the key of this generation.
                destroyKeysBelow(state, slot, above(generation))
                return false
            }
            val record = VaultFormat.encodeValue(header, box.iv, box.body)
            val outcome = writeValue(state, slot, record, CredentialStatus.CONFIGURED_UNVERIFIED, generation)
            // NOT_APPLIED: the old record is certainly in place, so no record uses the new key. UNCERTAIN: the new
            // record may be visible after a restart, so its key stays, and no proof tells whether a record uses it
            // (YJ-203): only a new durable floor deletes it.
            when (outcome) {
                WriteOutcome.NOT_APPLIED -> destroyKeysBelow(state, slot, above(generation))
                WriteOutcome.UNCERTAIN -> state.floorKeyUnresolved = true
                WriteOutcome.DURABLE -> Unit
            }
            outcome == WriteOutcome.DURABLE
        } finally {
            staged?.bytes?.fill(0)
        }
    }

    override fun commit(slot: CredentialSlot, state: CredentialState): Boolean = synchronized(lock) {
        val held = loadedSlot(slot) ?: return false
        if (state.status != CredentialStatus.MISSING && state.status != CredentialStatus.REJECTED) return false
        if (!reservedAt(held, state.generation)) return false
        held.mode = Mode.READY
        val header = VaultFormat.header(slot, state.status, state.generation, 0, 0)
        val outcome = writeValue(held, slot, VaultFormat.encodeValue(header, EMPTY, EMPTY), state.status, state.generation)
        // A durable tombstone at G == F: no key of the slot has a use.
        if (outcome == WriteOutcome.DURABLE) destroyKeysBelow(held, slot, above(state.generation))
        outcome == WriteOutcome.DURABLE
    }

    override fun discardStaged(stage: StageId) {
        synchronized(lock) {
            val state = loadedSlot(stage.slot) ?: return
            if (state.stage?.id == stage) erase(state)
        }
    }

    /**
     * A floor only from the fence record, which is separate from the value record, and only for a slot whose fence
     * record could not be read at load because of an I/O error. A new read, no guess: while the read still fails,
     * the slot stays unknown and a later call may read again; once the record is read, its result is final. Never
     * for a slot that an uncertain write hit in this process, and never for a damaged or missing record. The slot
     * then stays unusable for leases until a new commit, because its value record was not checked against this
     * floor at load.
     */
    override fun provenFloor(slot: CredentialSlot): Long? = synchronized(lock) {
        val state = loadedSlot(slot) ?: return null
        if (state.mode == Mode.UNCERTAIN || state.floor >= 0 || !state.fenceUnreadable) return null
        val again = read(VaultFormat.fenceName(slot), VaultFormat.FENCE_BYTES)
        if (again == ReadResult.Unreadable) return null
        state.fenceUnreadable = false
        val record = again as? ReadResult.Bytes ?: return null
        val floor = VaultFormat.decodeFence(slot, record.bytes) ?: return null
        val value = state.value
        if (value is Value.Stored && value.generation > floor) return null
        state.floor = floor
        state.value = Value.Unusable
        markLoadedFloorForCleanup(state, value)
        floor
    }

    // Provisioning and transport.

    /**
     * Stages a copy of [secret] for [slot] in RAM and returns its ID, or null. The caller erases [secret] after the
     * call; the vault never changes it. Null when the value is not 1 to 4096 characters of `0x21..0x7E`, when the
     * vault is not loaded, or when the slot has an unknown floor or an uncertain write. A new stage erases the older
     * stage of the slot. A stage ends after [stageLifetimeMillis]. It takes the vault lock: not for the main thread.
     */
    fun stage(slot: CredentialSlot, secret: CharArray): StageId? {
        if (secret.size !in VaultFormat.MIN_SECRET..VaultFormat.MAX_SECRET) return null
        for (c in secret) if (c.code !in PRINTABLE) return null
        val bytes = stageBuffer(secret.size)
        for (i in secret.indices) bytes[i] = secret[i].code.toByte()
        return synchronized(lock) {
            val state = loadedSlot(slot)
            if (state == null || state.mode == Mode.UNCERTAIN || state.floor < 0 || lastSerial == Long.MAX_VALUE) {
                bytes.fill(0)
                return null
            }
            erase(state)
            lastSerial += 1
            val id = StageId(slot, lastSerial)
            val now = clock.nowMillis()
            val deadline = if (now > Long.MAX_VALUE - stageLifetimeMillis) Long.MAX_VALUE else now + stageLifetimeMillis
            state.stage = Staged(id, bytes, deadline)
            id
        }
    }

    /** Erases every staged value. For the owner leaving provisioning (C2 review L4) and for a process stop. */
    fun discardAllStages() {
        synchronized(lock) { for (state in slots.values) erase(state) }
    }

    /**
     * The atomic value-if-generation read of the transport contract (YJ-111 D1 step 3). Returns a single-use lease
     * only when this process knows that the value record of [slot] has exactly [generation], the durable floor is
     * [generation], the status is CONFIGURED_UNVERIFIED and no change is in progress. It then reads and checks the
     * value record, reads the fence record again (YJ-180 M1), and decrypts with the key of [generation] only. Each
     * mismatch, damage or failure gives null. A damaged record, a failed tag or a fence record that contradicts the
     * floor also blocks leases of the slot (until a new commit, or until restart for the fence).
     */
    fun leaseIfGeneration(slot: CredentialSlot, generation: Long): CredentialLease? = synchronized(lock) {
        val state = loadedSlot(slot) ?: return null
        val value = state.value
        if (state.mode != Mode.READY || value !is Value.Stored || value.status != CredentialStatus.CONFIGURED_UNVERIFIED) return null
        if (value.generation != generation || state.floor != generation) return null
        val record = read(VaultFormat.valueName(slot), VaultFormat.MAX_RECORD_BYTES) as? ReadResult.Bytes ?: return null
        val envelope = VaultFormat.decodeValue(slot, record.bytes)
        if (envelope == null || envelope.status != CredentialStatus.CONFIGURED_UNVERIFIED || envelope.generation != generation) {
            state.value = Value.Unusable
            return null
        }
        when (fenceShows(slot, generation)) {
            // An I/O error now: no lease, the slot is not blocked.
            null -> return null
            false -> {
                failClosed(state)
                return null
            }
            true -> Unit
        }
        val plaintext = try {
            cipher.open(slot, generation, envelope.header, envelope.iv, envelope.body)
        } catch (_: Exception) {
            return null
        }
        if (plaintext == null) {
            state.value = Value.Unusable
            return null
        }
        if (plaintext.size != envelope.body.size - VaultFormat.TAG_BYTES) {
            plaintext.fill(0)
            state.value = Value.Unusable
            return null
        }
        CredentialLease(slot, generation, plaintext)
    }

    // Key cleanup (YJ-194). Non-secret results only.

    /**
     * Whether older keys of [slot], or the key of an unresolved floor ([KeyCleanup.NEEDS_ROTATION]), can remain in the
     * key store. No port call. [KeyCleanup.PENDING] before the load, for an unknown floor and for a slot that failed
     * closed: the vault then cannot tell which keys are older.
     */
    fun keyCleanup(slot: CredentialSlot): KeyCleanup = synchronized(lock) {
        val state = loadedSlot(slot) ?: return KeyCleanup.PENDING
        cleanupOf(state)
    }

    /**
     * One explicit attempt to delete the keys of [slot] that [keyCleanup] reports as pending. The owner calls it; the
     * vault never calls it by itself and runs no timer. Bounded: at most one deletion for each call, and at most
     * [MAX_CLEANUP_ATTEMPTS] counted calls for each slot until the slot is clean again, a change makes a new durable
     * floor, or the process restarts. After that limit, the call reports [KeyCleanup.RETRY_LIMIT] and touches nothing.
     *
     * Only for a slot with no change in progress and a known floor. When this process did not make the floor durable
     * itself (a loaded or proven floor), the call first checks the fence record and writes the same floor again; only
     * a DURABLE result allows the deletion. A fence record that shows another floor fails the slot closed, as a lease
     * does (no lease until restart; the repository learns it at its next write, as after a lease). A write with another
     * result deletes nothing: the record holds the same floor in either case. The values of the deleted keys are
     * already unusable through the vault, so apart from that fail-closed case this call never changes a lease.
     *
     * For a slot that reports [KeyCleanup.NEEDS_ROTATION], the call can delete the keys below the floor, but never the
     * key of the floor, and it still reports [KeyCleanup.NEEDS_ROTATION] (YJ-203).
     */
    fun retryKeyCleanup(slot: CredentialSlot): KeyCleanup = synchronized(lock) {
        val state = loadedSlot(slot) ?: return KeyCleanup.PENDING
        if (state.mode != Mode.READY || state.floor < 0 || state.cleanupBound == 0L) return cleanupOf(state)
        if (state.cleanupAttempts >= MAX_CLEANUP_ATTEMPTS) return cleanupOf(state)
        state.cleanupAttempts += 1
        when (fenceShows(slot, state.floor)) {
            null -> return cleanupOf(state)
            false -> {
                failClosed(state)
                return cleanupOf(state)
            }
            true -> Unit
        }
        if (!state.floorDurable && !makeFloorDurable(state, slot)) return cleanupOf(state)
        // Never the key of an unresolved floor (YJ-203): the bound stops at the floor. By the invariant of
        // [SlotState.floorKeyUnresolved] the bound is already there; this is a second line.
        val bound = if (state.floorKeyUnresolved) minOf(state.cleanupBound, state.floor) else state.cleanupBound
        destroyKeysBelow(state, slot, bound)
        cleanupOf(state)
    }

    override fun toString(): String = synchronized(lock) {
        "CredentialVault(" + slots.entries.joinToString { (slot, s) -> "$slot=${s.mode}/${s.floor}" } + ")"
    }

    // Steps. Each runs under lock.

    /** The state of [slot], or null before the load. Each call first erases the expired stages of all slots. */
    private fun loadedSlot(slot: CredentialSlot): SlotState? {
        if (report == null) return null
        dropExpired()
        return slots[slot]
    }

    private fun reservedAt(state: SlotState, generation: Long): Boolean =
        state.mode == Mode.RESERVED && state.floor == generation

    /**
     * True when the fence record shows exactly [floor], false when it shows anything else (another floor, damage,
     * no record), null when it cannot be read now.
     */
    private fun fenceShows(slot: CredentialSlot, floor: Long): Boolean? =
        when (val fence = read(VaultFormat.fenceName(slot), VaultFormat.FENCE_BYTES)) {
            ReadResult.Unreadable -> null
            is ReadResult.Bytes -> VaultFormat.decodeFence(slot, fence.bytes) == floor
            ReadResult.Absent, ReadResult.TooLarge -> false
        }

    /** The slot stops until restart: no lease, no stage, no write, no proof. No key is deleted. */
    private fun failClosed(state: SlotState) {
        state.mode = Mode.UNCERTAIN
        state.value = Value.Unusable
        erase(state)
    }

    private fun writeValue(state: SlotState, slot: CredentialSlot, record: ByteArray, status: CredentialStatus, generation: Long): WriteOutcome {
        val outcome = write(VaultFormat.valueName(slot), record)
        when (outcome) {
            WriteOutcome.DURABLE -> state.value = Value.Stored(status, generation)
            // The old value record stays. It is below the durable floor, so it is never leased again.
            WriteOutcome.NOT_APPLIED -> Unit
            WriteOutcome.UNCERTAIN -> state.value = Value.Unusable
        }
        return outcome
    }

    /**
     * Deletes the keys of [slot] below [bound]. A failure does not fail the change (the durable floor already makes
     * the values of these keys unusable through the vault), but it is recorded: the slot reports
     * [KeyCleanup.PENDING] until a deletion at or above the recorded bound succeeds. Never a claim of erasure.
     */
    private fun destroyKeysBelow(state: SlotState, slot: CredentialSlot, bound: Long) {
        val done = try {
            cipher.destroyKeysBelow(slot, bound)
            true
        } catch (_: Exception) {
            false
        }
        if (!done) {
            if (bound > state.cleanupBound) state.cleanupBound = bound
        } else if (bound >= state.cleanupBound) {
            state.cleanupBound = 0
            state.cleanupAttempts = 0
        }
    }

    /**
     * After a load or a proof, with [value] as the load classified it. Keys below a floor above 1 can remain from an
     * earlier process (no key below 1). The key of the floor F >= 1 can also remain (YJ-203): an earlier process can
     * have made it and then failed or died before a durable value record at F, and a deletion of it can have failed.
     * Only a value record at exactly F settles it: a value at F uses that key, and a tombstone at F shows that the one
     * commit attempt at F was a tombstone, which makes no key. A missing, older, damaged or unreadable value record
     * gives no proof, so the key of F stays unresolved until a new durable floor.
     */
    private fun markLoadedFloorForCleanup(state: SlotState, value: Value) {
        if (state.floor > 1 && state.floor > state.cleanupBound) state.cleanupBound = state.floor
        if (state.floor >= 1 && !(value is Value.Stored && value.generation == state.floor)) state.floorKeyUnresolved = true
    }

    private fun cleanupOf(state: SlotState): KeyCleanup = when {
        state.mode == Mode.UNCERTAIN || state.floor < 0 -> KeyCleanup.PENDING
        state.floorKeyUnresolved -> KeyCleanup.NEEDS_ROTATION
        state.cleanupBound == 0L -> KeyCleanup.CLEAN
        state.cleanupAttempts >= MAX_CLEANUP_ATTEMPTS -> KeyCleanup.RETRY_LIMIT
        else -> KeyCleanup.PENDING
    }

    /**
     * Writes the floor in RAM again, so that it is durable before a deletion below it (a loaded floor is only
     * visible). True only for a DURABLE write over a fence record that showed exactly that floor.
     */
    private fun makeFloorDurable(state: SlotState, slot: CredentialSlot): Boolean {
        state.mode = Mode.FENCING
        when (fenceShows(slot, state.floor)) {
            null -> {
                state.mode = Mode.READY
                return false
            }
            false -> {
                failClosed(state)
                return false
            }
            true -> Unit
        }
        val outcome = write(VaultFormat.fenceName(slot), VaultFormat.encodeFence(slot, state.floor))
        // NOT_APPLIED or UNCERTAIN: the record holds the same floor in either case, so the slot stays usable; only the
        // durability is not proven, so nothing is deleted.
        state.mode = Mode.READY
        if (outcome != WriteOutcome.DURABLE) return false
        state.floorDurable = true
        return true
    }

    private fun classify(slot: CredentialSlot, read: ReadResult): Value = when (read) {
        ReadResult.Absent -> Value.None
        ReadResult.TooLarge, ReadResult.Unreadable -> Value.Unusable
        is ReadResult.Bytes -> {
            val envelope = VaultFormat.decodeValue(slot, read.bytes)
            if (envelope == null) Value.Unusable else Value.Stored(envelope.status, envelope.generation)
        }
    }

    /** The load report of one slot, or null for "never held". Sets the floor unknown when G > F. */
    private fun reportOf(state: SlotState): CredentialState? {
        val floor = state.floor
        if (floor < 0) return UNKNOWN
        return when (val value = state.value) {
            Value.None -> if (floor == 0L) null else CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, floor)
            Value.Unusable -> CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, floor)
            is Value.Stored -> when {
                value.generation == floor -> CredentialState(value.status, floor)
                value.generation < floor -> CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, floor)
                else -> {
                    state.floor = UNKNOWN_FLOOR
                    UNKNOWN
                }
            }
        }
    }

    /** Erases the expired stage of each slot (YJ-180 L1). */
    private fun dropExpired() {
        val now = clock.nowMillis()
        for (state in slots.values) {
            val staged = state.stage ?: continue
            if (now >= staged.deadline) erase(state)
        }
    }

    private fun erase(state: SlotState) {
        state.stage?.bytes?.fill(0)
        state.stage = null
    }

    private fun read(name: String, maxBytes: Int): ReadResult {
        val result = try {
            files.read(name, maxBytes)
        } catch (_: Exception) {
            ReadResult.Unreadable
        }
        return if (result is ReadResult.Bytes && result.bytes.size > maxBytes) ReadResult.TooLarge else result
    }

    private fun write(name: String, bytes: ByteArray): WriteOutcome = try {
        files.replace(name, bytes)
    } catch (_: Exception) {
        WriteOutcome.UNCERTAIN
    }

    companion object {
        /** The stage lifetime: the idle limit of the credential entry screen (YJ-111 section 5). */
        const val DEFAULT_STAGE_LIFETIME_MILLIS = 120_000L

        /** The counted [retryKeyCleanup] calls of one slot for one floor in one process. */
        const val MAX_CLEANUP_ATTEMPTS = 3

        private const val UNKNOWN_FLOOR = -1L
        private val UNKNOWN = CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, UNKNOWN_FLOOR)
        private val PRINTABLE = 0x21..0x7E
        private val EMPTY = ByteArray(0)

        /**
         * Each [DurableFiles] instance that a vault of this process uses, by identity. The vault keeps its files for
         * its whole life, so an entry is never released; a process has one vault (see `AndroidCredentialVault`).
         */
        private val CLAIMED: MutableSet<DurableFiles> = Collections.newSetFromMap(IdentityHashMap())

        /** The bound just above [generation], for a deletion that includes the key of [generation]. */
        private fun above(generation: Long): Long = if (generation == Long.MAX_VALUE) generation else generation + 1
    }
}
