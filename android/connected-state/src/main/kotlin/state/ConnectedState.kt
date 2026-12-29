package local.yajarvis.connected.state

import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.ai.AiConfiguration
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.scenario.BindRefusal
import local.yajarvis.remote.scenario.ScenarioAllowlist

/*
 * Types of the connected state writer (YJ-101). No credential value, no request, no network. The value of a
 * credential stays behind [CredentialStore]; this module sees only its status, its generation and a stage ID.
 */

/**
 * The synchronous invalidation of one coordinator. Wire the scenario target to
 * `ScenarioCoordinator.allowlistOrCredentialChanged()` and the AI target to `ExternalAiCoordinator.invalidate()`.
 * It must not block, must not wait for a transport and must not write to the repository.
 */
fun interface InvalidationTarget {
    fun invalidate(): Revocation
}

/**
 * The identity of one value that provisioning staged in the [CredentialStore] for [slot] (YJ-157, C2 review M3).
 * The store creates it when it stages a value; the repository commits exactly this stage and never "the value that
 * is staged now". [serial] must be unique for the slot in one process. It is an identifier, not a secret: it holds
 * no part of the value, and [toString] shows the slot and the serial only.
 */
data class StageId(val slot: CredentialSlot, val serial: Long) {
    override fun toString() = "StageId($slot, #$serial)"
}

/**
 * The storage side of a credential change. Status, generation and stage ID only: the value never passes through
 * this module. A future store holds the staged values and the atomic value-if-generation lease that the transport
 * needs. The repository calls it under its writer lock, so it does bounded local work only, never network work.
 *
 * Rules for every implementation:
 * - A staged value lives in RAM only. It never survives a process restart, and [loadStatus] never reports it.
 * - The store holds at most one staged value for each slot. A new stage destroys the older staged value of its slot.
 * - A commit refuses (false) a generation that is not higher than the highest one that the store holds durably for
 *   the slot (the floor), so that a value of an older generation never comes back.
 * - After false or an exception from a commit, the store never leases an older value of that slot again.
 */
interface CredentialStore {
    /**
     * Status and generation of the slots, read once by [ConnectedStateRepository.open]. Never a value, never a stage.
     *
     * - Throw when the store as a whole cannot be read. The repository then refuses every write until restart.
     * - Leave a slot out when it never held a credential: it opens as MISSING at generation 0.
     * - Report one corrupt slot as [CredentialStatus.STORAGE_UNAVAILABLE] with the highest generation that the store
     *   knows durably for it, so that the next change continues above it.
     * - Report a negative generation (or a null entry) when the floor of a slot is unknown. The slot then opens
     *   unavailable with [ConnectedSnapshot.floorUnknown] true, and the repository refuses every credential write
     *   to it until [provenFloor] proves a floor (YJ-157, C2 review M2).
     */
    fun loadStatus(): Map<CredentialSlot, CredentialState>

    /** True when the store holds a staged value under exactly [stage]. A read only: it changes nothing. */
    fun holdsStage(stage: StageId): Boolean

    /**
     * Durably commits the value staged under exactly [stage] as `stage.slot` at [generation], with the status
     * [CredentialStatus.CONFIGURED_UNVERIFIED]. True only after the commit.
     *
     * After this call returns or throws, the slot holds no staged value, whatever the result. Return false when the
     * slot holds no staged value, or one under another stage ID; that other value is destroyed too.
     */
    fun commitStaged(stage: StageId, generation: Long): Boolean

    /**
     * Durably moves [slot] to [state]. [CredentialStatus.MISSING] deletes the value and keeps `state.generation` as
     * a tombstone; [CredentialStatus.REJECTED] keeps the slot blocked. The repository never calls it with
     * [CredentialStatus.CONFIGURED_UNVERIFIED] (see [commitStaged]); refuse that status with false. True only after
     * the commit. A staged value of the slot is not changed.
     */
    fun commit(slot: CredentialSlot, state: CredentialState): Boolean

    /**
     * Destroys the value staged under exactly [stage], if the store still holds it. A staged value under another
     * stage ID stays. The repository calls it for each replacement that does not end as
     * [MutationReceipt.Applied].
     */
    fun discardStaged(stage: StageId)

    /**
     * The generation floor of [slot] that the store can prove, or null. Only for a slot that [loadStatus] reported
     * with an unknown floor. A proof is a durable record that is independent of the corrupt slot data (for example
     * a separate monotonic counter) and that no generation of the slot ever exceeded. Never guess: when there is no
     * proof, return null, and the slot stays refused until the process restarts with a readable floor.
     */
    fun provenFloor(slot: CredentialSlot): Long? = null
}

/**
 * The AI consent text that the UI shows at one moment (YJ-157, C2 review M1). Take it from
 * [ConnectedSnapshot.aiConsentPrompt] and render the consent text from [provider] of this prompt (its label and its
 * host), not from another read. Give the same instance to [ConnectedStateRepository.grantAiConsent] at the tap.
 * The grant applies only while the AI selection is still the one that the prompt shows.
 */
class AiConsentPrompt internal constructor(
    val provider: AiProvider,
    internal val aiGeneration: Long,
    internal val origin: Any
) {
    override fun toString() = "AiConsentPrompt($provider, generation=$aiGeneration)"
}

/**
 * One published state: the scenario allowlist, the AI selection and the status of each credential slot. Immutable.
 * A reader keeps the instance it got; a later write publishes a new instance with a higher [version].
 * The allowlist is RAM-only and always belongs to the current Yandex token generation. [open] is true only while
 * the repository accepts writes: false before the open, after a failed load and after a failed announcement.
 */
class ConnectedSnapshot internal constructor(
    val version: Long,
    val open: Boolean,
    val allowlist: ScenarioAllowlist,
    val ai: AiConfiguration,
    states: Map<CredentialSlot, CredentialState>,
    unknownFloors: Set<CredentialSlot>,
    internal val origin: Any
) {
    private val credentials: Map<CredentialSlot, CredentialState> =
        CredentialSlot.entries.associateWith { states[it] ?: UNAVAILABLE }
    internal val unknownFloors: Set<CredentialSlot> = unknownFloors.toSet()

    fun credential(slot: CredentialSlot): CredentialState = credentials.getValue(slot)

    /**
     * True when the store could not report a generation floor for [slot]. The repository refuses every credential
     * write to it; [ConnectedStateRepository.recoverCredentialFloor] is the only way out in this process.
     */
    fun floorUnknown(slot: CredentialSlot): Boolean = slot in unknownFloors

    /** The consent text of the current AI selection. See [AiConsentPrompt]. */
    fun aiConsentPrompt(): AiConsentPrompt = AiConsentPrompt(ai.provider, ai.generation, origin)

    internal fun next(
        allowlist: ScenarioAllowlist = this.allowlist,
        ai: AiConfiguration = this.ai,
        change: Pair<CredentialSlot, CredentialState>? = null,
        unknownFloors: Set<CredentialSlot> = this.unknownFloors
    ): ConnectedSnapshot = ConnectedSnapshot(
        version + 1, open, allowlist, ai, if (change == null) credentials else credentials + change, unknownFloors, origin
    )

    /** The fail-closed state after a failed announcement: every slot unavailable, AI disabled, not open. */
    internal fun closed(): ConnectedSnapshot = ConnectedSnapshot(
        version + 1, false, allowlist, ai.copy(enabled = false),
        credentials.mapValues { CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, it.value.generation) },
        unknownFloors, origin
    )

    override fun toString() =
        "ConnectedSnapshot(version=$version, open=$open, $allowlist, $ai, ${credentials.values}, unknownFloors=$unknownFloors)"

    internal companion object {
        val UNAVAILABLE = CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0)

        /** Before [ConnectedStateRepository.open]: nothing loaded, so every slot is unavailable with no floor. */
        fun initial(origin: Any) = ConnectedSnapshot(
            0, false, ScenarioAllowlist.empty(0), AiConfiguration(), emptyMap(), CredentialSlot.entries.toSet(), origin
        )
    }
}

enum class MutationRefusal {
    /** [ConnectedStateRepository.open] has not run: no metadata is loaded and no coordinator is attached. */
    NOT_OPEN,
    ALREADY_OPEN,

    /** An earlier announcement failed. The repository stays fail-closed until the process restarts. */
    CLOSED,

    /**
     * YJ-111 F4. Either the store could not be read at [ConnectedStateRepository.open], and every write is refused
     * until the process restarts; or a rejection names an unavailable slot, whose generation no request carried.
     */
    STORAGE_UNAVAILABLE,

    /** A write from inside an invalidation callback. */
    BUSY,

    /** A version, generation or revision is at [Long.MAX_VALUE]. Nothing was published. */
    GENERATION_EXHAUSTED,

    /** A rejection for a credential generation that is no longer current. The newer credential stays. */
    STALE_GENERATION,

    /** A scenario bind needs a configured Yandex token. */
    CREDENTIAL_UNUSABLE,

    /** The model ID is not in the reviewed registry (empty in this build). */
    MODEL_UNREVIEWED,

    /** [ScenarioAllowlist.bind] refused; see [MutationReceipt.Refused.bindRefusal]. */
    BIND_REFUSED,

    /**
     * YJ-157 M1. The [AiConsentPrompt] of the tap is not the current AI selection: the provider, the AI generation
     * or the repository changed after the UI showed the text. Consent stays as it was. Show the new text.
     */
    STALE_CONSENT,

    /**
     * YJ-157 M2. The store reported no generation floor for the slot, so no generation is safe to write. A
     * replacement or removal could write below a durable value and let it come back. See
     * [ConnectedStateRepository.recoverCredentialFloor].
     */
    FLOOR_UNKNOWN,

    /**
     * YJ-157 M3. The store holds no staged value under the given [StageId]: it was never staged, it was already
     * committed or discarded, a newer stage replaced it, or the process restarted. Nothing was published.
     */
    STAGE_UNKNOWN
}

enum class MutationFailure {
    /** The fenced state is published and announced; the store did not commit. The slot stays unavailable. */
    STORAGE_COMMIT_FAILED,

    /**
     * Only from [ConnectedStateRepository.open]: the store could not be read. Every slot is published unavailable at
     * generation 0 and announced. Every later write is refused with [MutationRefusal.STORAGE_UNAVAILABLE].
     */
    STORAGE_LOAD_FAILED,

    /** A coordinator invalidation threw. The repository is closed. */
    ANNOUNCE_FAILED,

    /** An unexpected error inside the write. The repository is closed. */
    INTERNAL_ERROR
}

/** The typed result of one write. When a write method returns, every announcement it made has completed. */
sealed interface MutationReceipt {
    /**
     * True when a request admitted under the old state may have passed its send boundary before this change. The
     * change does not undo that request; the owner must be told that one request may have reached the provider.
     */
    val alreadySending: Boolean

    /** Published and announced. [revocation] is the strongest result of the invalidations of this write. */
    class Applied internal constructor(val version: Long, val revocation: Revocation) : MutationReceipt {
        override val alreadySending: Boolean get() = revocation == Revocation.ALREADY_SENDING
        override fun toString() = "Applied(version=$version, $revocation)"
    }

    /** The state already was the requested one. Nothing was published or announced. */
    class Unchanged internal constructor(val version: Long) : MutationReceipt {
        override val alreadySending: Boolean get() = false
        override fun toString() = "Unchanged(version=$version)"
    }

    /** Nothing was published or announced. */
    class Refused internal constructor(val reason: MutationRefusal, val bindRefusal: BindRefusal? = null) : MutationReceipt {
        override val alreadySending: Boolean get() = false
        override fun toString() = "Refused($reason, $bindRefusal)"
    }

    /**
     * A fail-closed state is published at [version]. [revocation] null: the invalidation result is unknown, so
     * [alreadySending] is true.
     */
    class Failed internal constructor(
        val version: Long,
        val reason: MutationFailure,
        val revocation: Revocation?
    ) : MutationReceipt {
        override val alreadySending: Boolean get() = revocation == null || revocation == Revocation.ALREADY_SENDING
        override fun toString() = "Failed(version=$version, $reason, $revocation)"
    }
}
