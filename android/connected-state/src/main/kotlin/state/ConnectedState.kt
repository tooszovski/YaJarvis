package local.yajarvis.connected.state

import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.ai.AiConfiguration
import local.yajarvis.remote.scenario.BindRefusal
import local.yajarvis.remote.scenario.ScenarioAllowlist

/*
 * Types of the connected state writer (YJ-101). No credential value, no request, no network. The value of a
 * credential stays behind [CredentialStore]; this module sees only its status and generation.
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
 * The storage side of a credential change. Status and generation only: the value never passes through this module.
 * A future store holds the value that provisioning staged for a slot and the atomic value-if-generation lease that
 * the transport needs. The repository calls it under its writer lock, so it does bounded local work only, never
 * network work.
 */
interface CredentialStore {
    /**
     * Status and generation of the slots, read once by [ConnectedStateRepository.open]. Never a value.
     *
     * - Throw when the store as a whole cannot be read. The repository then refuses every write until restart.
     * - Leave a slot out when it never held a credential: it opens as MISSING at generation 0.
     * - Report one corrupt slot as [CredentialStatus.STORAGE_UNAVAILABLE] with the highest generation that the store
     *   knows for it, so that the next change continues above it. A negative generation means "floor unknown"; the
     *   slot then opens unavailable at 0, and only [commit] can protect against a lower generation.
     */
    fun loadStatus(): Map<CredentialSlot, CredentialState>

    /**
     * Durably moves [slot] to [state]. [CredentialStatus.CONFIGURED_UNVERIFIED] commits the staged value under
     * `state.generation`; [CredentialStatus.MISSING] deletes the value; [CredentialStatus.REJECTED] keeps the slot
     * blocked. True only after the commit. After false or an exception the store must not lease an older value again.
     * The store must refuse (false) a generation that is not higher than the highest one it holds durably for the
     * slot, so that a value of an older generation never comes back.
     */
    fun commit(slot: CredentialSlot, state: CredentialState): Boolean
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
    states: Map<CredentialSlot, CredentialState>
) {
    private val credentials: Map<CredentialSlot, CredentialState> =
        CredentialSlot.entries.associateWith { states[it] ?: UNAVAILABLE }

    fun credential(slot: CredentialSlot): CredentialState = credentials.getValue(slot)

    internal fun next(
        allowlist: ScenarioAllowlist = this.allowlist,
        ai: AiConfiguration = this.ai,
        change: Pair<CredentialSlot, CredentialState>? = null
    ): ConnectedSnapshot =
        ConnectedSnapshot(version + 1, open, allowlist, ai, if (change == null) credentials else credentials + change)

    /** The fail-closed state after a failed announcement: every slot unavailable, AI disabled, not open. */
    internal fun closed(): ConnectedSnapshot = ConnectedSnapshot(
        version + 1, false, allowlist, ai.copy(enabled = false),
        credentials.mapValues { CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, it.value.generation) }
    )

    override fun toString() = "ConnectedSnapshot(version=$version, open=$open, $allowlist, $ai, ${credentials.values})"

    internal companion object {
        val UNAVAILABLE = CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0)

        /** Before [ConnectedStateRepository.open]: nothing loaded, so every slot is unavailable. */
        fun initial() = ConnectedSnapshot(0, false, ScenarioAllowlist.empty(0), AiConfiguration(), emptyMap())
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
    BIND_REFUSED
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
