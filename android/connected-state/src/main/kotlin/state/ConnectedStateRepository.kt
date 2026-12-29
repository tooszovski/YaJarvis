package local.yajarvis.connected.state

import local.yajarvis.remote.CredentialNamespace
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.CredentialStatusSource
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.ai.AiConfiguration
import local.yajarvis.remote.ai.AiConfigurationSource
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.ModelRegistry
import local.yajarvis.remote.scenario.AllowlistSource
import local.yajarvis.remote.scenario.BindResult
import local.yajarvis.remote.scenario.CatalogEntry
import local.yajarvis.remote.scenario.ScenarioAllowlist
import local.yajarvis.remote.scenario.ScenarioCatalog
import local.yajarvis.remote.scenario.ScenarioSlot

/**
 * The single writer of the connected state in one process: the scenario allowlist, the AI selection and the
 * published credential statuses. It closes "The exact bound" of `:remote-contract` on the writer side: every change
 * is published first and then announced synchronously to the affected coordinator.
 *
 * Order of one write, under one writer lock:
 * 1. Publish a new immutable [ConnectedSnapshot]. The read-only sources ([allowlistSource], [aiConfigurationSource],
 *    [credentialStatusSource]) return it from now on.
 * 2. Call the [InvalidationTarget] of each affected coordinator, synchronously.
 * 3. Return a [MutationReceipt]. The change is complete for the owner only now.
 *
 * Rules:
 * - No network under the writer lock. The lock covers the publication, the invalidation calls and the local
 *   [CredentialStore.commit]. A request in flight holds no lock of this class, so a write never waits for it.
 * - A credential change has two publications: first the slot is unavailable under the new generation (the old value
 *   is unusable for every reader), then the store commits, then the new status is published. A failed commit leaves
 *   the slot unavailable. There is no fallback to the old value.
 * - A Yandex token change (replace, remove, reject) clears every scenario binding. An AI key change and each AI
 *   selection change raise the AI configuration generation, and the AI invalidation drops the one-shot approval.
 * - A rejection applies only to the generation that was sent. A late rejection of an older generation is refused and
 *   never overwrites a newer credential.
 * - The allowlist and the AI selection are RAM-only. [open] restores neither. Model profiles stay those of
 *   [ModelRegistry.REVIEWED], which is empty in this build.
 * - A failed invalidation closes the repository: a fail-closed snapshot is published, every target is called once
 *   more (best effort) and every later write is refused.
 * - A failed [CredentialStore.loadStatus] (YJ-111 F4) publishes every slot unavailable and refuses every later write
 *   with [MutationRefusal.STORAGE_UNAVAILABLE] until the process restarts. The slots stay at generation 0 and never
 *   advance, so this process never proposes a generation that the store may already hold.
 * - One corrupt slot (see [CredentialStore.loadStatus]) is unavailable. It accepts only a replacement or a removal;
 *   a rejection of it is refused. The other slots keep their normal policy.
 * - A slot never takes a generation value again in one process: each change uses the current generation plus one,
 *   also after a failed commit, an erase or a rejection. The coordinators keep a rejected value
 *   (`rejectedGeneration`), so a reused value would block a new credential.
 * - A provider change turns AI consent off (YJ-111 F5). The owner enables it again for the new provider.
 * - A rejection is idempotent: it publishes and announces only when it changes the slot. A repeated report of the
 *   same generation is [MutationRefusal.STALE_GENERATION], because the rejection itself raised the generation.
 */
class ConnectedStateRepository(
    private val store: CredentialStore,
    private val registry: ModelRegistry = ModelRegistry.REVIEWED
) {
    private enum class Phase { NOT_OPEN, OPEN, STORAGE_FAILED, CLOSED }
    private enum class Affected { SCENARIO, AI }

    /** An invalidation target threw. No cause is kept: a callback exception must not carry state out of here. */
    private class AnnounceFailed : RuntimeException()

    private val writeLock = Any()

    @Volatile
    private var published: ConnectedSnapshot = ConnectedSnapshot.initial()

    // Guarded by writeLock.
    private var phase = Phase.NOT_OPEN
    private var writing = false
    private var scenarioTarget: InvalidationTarget? = null
    private var aiTarget: InvalidationTarget? = null

    /** For `ScenarioCoordinator`. */
    val allowlistSource: AllowlistSource = AllowlistSource { published.allowlist }

    /** For `ExternalAiCoordinator`. */
    val aiConfigurationSource: AiConfigurationSource = AiConfigurationSource { published.ai }

    /** For both coordinators. Status and generation only. */
    val credentialStatusSource: CredentialStatusSource = CredentialStatusSource { slot -> published.credential(slot) }

    /** The current published state. Immutable. */
    fun snapshot(): ConnectedSnapshot = published

    /**
     * Attaches the coordinators and loads the credential metadata, once, before the app opens remote admission.
     * The allowlist starts empty for the loaded Yandex generation; the AI selection starts disabled.
     *
     * An unreadable store (an exception from [CredentialStore.loadStatus]) publishes every slot unavailable at
     * generation 0 with [ConnectedSnapshot.open] false, announces it, and returns
     * `Failed(STORAGE_LOAD_FAILED)`. Every later write is then refused with [MutationRefusal.STORAGE_UNAVAILABLE]
     * until the process restarts.
     */
    fun open(scenario: InvalidationTarget, ai: InvalidationTarget): MutationReceipt = write(opening = true) { current ->
        scenarioTarget = scenario
        aiTarget = ai
        val loaded = try {
            store.loadStatus()
        } catch (_: Exception) {
            null
        }
        val readable = loaded != null
        phase = if (readable) Phase.OPEN else Phase.STORAGE_FAILED
        val states = CredentialSlot.entries.associateWith { loadedState(loaded, it) }
        val yandex = states.getValue(CredentialSlot.YANDEX_SCENARIO_TOKEN).generation
        val next = ConnectedSnapshot(current.version + 1, readable, ScenarioAllowlist.empty(yandex), AiConfiguration(), states)
        val revocation = announce(next, Affected.SCENARIO, Affected.AI)
        if (readable) MutationReceipt.Applied(next.version, revocation)
        else MutationReceipt.Failed(next.version, MutationFailure.STORAGE_LOAD_FAILED, revocation)
    }

    // Scenario allowlist.

    /** Binds [entry] of [catalog] to [slot] after an explicit owner choice. */
    fun bindScenario(slot: ScenarioSlot, entry: CatalogEntry, catalog: ScenarioCatalog): MutationReceipt =
        write { bind(it, slot, entry, catalog) }

    fun unbindScenario(slot: ScenarioSlot): MutationReceipt = write { current ->
        when {
            current.allowlist.binding(slot) == null -> MutationReceipt.Unchanged(current.version)
            bumped(current.allowlist.revision) == null -> exhausted()
            else -> publishAllowlist(current, current.allowlist.unbind(slot))
        }
    }

    fun clearScenarios(): MutationReceipt = write { current ->
        val list = current.allowlist
        when {
            list.bindings.isEmpty() -> MutationReceipt.Unchanged(current.version)
            list.revision > Long.MAX_VALUE - ScenarioSlot.entries.size -> exhausted()
            else -> publishAllowlist(current, ScenarioSlot.entries.fold(list) { acc, slot -> acc.unbind(slot) })
        }
    }

    // AI selection.

    /**
     * [modelProfileId] must be null or a reviewed profile of [provider]. A change of [provider] turns consent off
     * (YJ-111 F5): the consent text names one provider and one host, so it never moves to another one. A change of
     * the model alone keeps consent. Each change raises the AI generation and drops the one-shot approval.
     */
    fun selectAiModel(provider: AiProvider, modelProfileId: String?): MutationReceipt = write { current ->
        val ai = current.ai
        when {
            modelProfileId != null && registry.find(provider, modelProfileId) == null ->
                MutationReceipt.Refused(MutationRefusal.MODEL_UNREVIEWED)
            ai.provider == provider && ai.modelProfileId == modelProfileId -> MutationReceipt.Unchanged(current.version)
            else -> changeAi(
                current,
                ai.copy(provider = provider, modelProfileId = modelProfileId, enabled = ai.enabled && ai.provider == provider)
            )
        }
    }

    fun setAiEnabled(enabled: Boolean): MutationReceipt = write { current ->
        if (current.ai.enabled == enabled) MutationReceipt.Unchanged(current.version)
        else changeAi(current, current.ai.copy(enabled = enabled))
    }

    // Credential status. The value is staged and committed inside the store, never here.

    /** Commits the value that provisioning staged in the store for [slot] under a new generation. */
    fun replaceCredential(slot: CredentialSlot): MutationReceipt =
        write { changeCredential(it, slot, CredentialStatus.CONFIGURED_UNVERIFIED) }

    fun removeCredential(slot: CredentialSlot): MutationReceipt = write { current ->
        if (current.credential(slot).status == CredentialStatus.MISSING) MutationReceipt.Unchanged(current.version)
        else changeCredential(current, slot, CredentialStatus.MISSING)
    }

    /**
     * A 401/403 answer for a request that carried [sentGeneration] (`WireRequest.credentialGeneration`), read from
     * `rejectedGeneration` of a coordinator after the call returned. It applies only while that generation is current
     * and configured; then the slot becomes REJECTED under a new generation and the change is announced before the
     * return. A stale generation is [MutationRefusal.STALE_GENERATION]: a newer credential is never marked. An
     * unavailable slot (corrupt, or fenced by a failed commit) is [MutationRefusal.STORAGE_UNAVAILABLE]: no request
     * carried its generation. Nothing is published or announced unless the slot changes.
     */
    fun rejectCredential(slot: CredentialSlot, sentGeneration: Long): MutationReceipt = write { current ->
        val state = current.credential(slot)
        when {
            state.generation != sentGeneration -> MutationReceipt.Refused(MutationRefusal.STALE_GENERATION)
            state.status == CredentialStatus.STORAGE_UNAVAILABLE -> MutationReceipt.Refused(MutationRefusal.STORAGE_UNAVAILABLE)
            state.status != CredentialStatus.CONFIGURED_UNVERIFIED -> MutationReceipt.Unchanged(current.version)
            else -> changeCredential(current, slot, CredentialStatus.REJECTED)
        }
    }

    // Write steps. Each one runs inside write(), under the writer lock.

    private fun bind(current: ConnectedSnapshot, slot: ScenarioSlot, entry: CatalogEntry, catalog: ScenarioCatalog): MutationReceipt {
        if (current.credential(CredentialSlot.YANDEX_SCENARIO_TOKEN).status != CredentialStatus.CONFIGURED_UNVERIFIED) {
            return MutationReceipt.Refused(MutationRefusal.CREDENTIAL_UNUSABLE)
        }
        if (bumped(current.allowlist.revision) == null) return exhausted()
        val bound = when (val result = current.allowlist.bind(slot, entry, catalog)) {
            is BindResult.Refused -> return MutationReceipt.Refused(MutationRefusal.BIND_REFUSED, result.reason)
            is BindResult.Bound -> result.allowlist
        }
        val old = current.allowlist.binding(slot)
        if (old != null && old.id == entry.id && old.name == entry.name) return MutationReceipt.Unchanged(current.version)
        return publishAllowlist(current, bound)
    }

    private fun publishAllowlist(current: ConnectedSnapshot, list: ScenarioAllowlist): MutationReceipt {
        val next = current.next(allowlist = list)
        return MutationReceipt.Applied(next.version, announce(next, Affected.SCENARIO))
    }

    private fun changeAi(current: ConnectedSnapshot, changed: AiConfiguration): MutationReceipt {
        val generation = bumped(current.ai.generation) ?: return exhausted()
        val next = current.next(ai = changed.copy(generation = generation))
        return MutationReceipt.Applied(next.version, announce(next, Affected.AI))
    }

    private fun changeCredential(current: ConnectedSnapshot, slot: CredentialSlot, status: CredentialStatus): MutationReceipt {
        val generation = bumped(current.credential(slot).generation) ?: return exhausted()
        val scenarioSide = slot.namespace == CredentialNamespace.SCENARIOS
        val allowlist = if (scenarioSide) {
            if (bumped(current.allowlist.revision) == null) return exhausted()
            current.allowlist.forCredential(generation)
        } else current.allowlist
        val ai = if (scenarioSide) current.ai else current.ai.copy(generation = bumped(current.ai.generation) ?: return exhausted())
        val affected = if (scenarioSide) Affected.SCENARIO else Affected.AI
        // Step 1: the slot is unavailable under the new generation before the store changes. An approval or permit of
        // the old generation is revoked now; a send already past its boundary is reported as ALREADY_SENDING.
        val fenced = current.next(allowlist, ai, slot to CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, generation))
        val first = announce(fenced, affected)
        // Step 2: the local storage transaction.
        val target = CredentialState(status, generation)
        val committed = try {
            store.commit(slot, target)
        } catch (_: Exception) {
            false
        }
        if (!committed) return MutationReceipt.Failed(fenced.version, MutationFailure.STORAGE_COMMIT_FAILED, first)
        // Step 3: the new status is visible only after the commit, and it is announced again.
        val done = fenced.next(change = slot to target)
        val second = announce(done, affected)
        return MutationReceipt.Applied(done.version, stronger(first, second))
    }

    /** Publishes [next], then calls each affected target. Throws [AnnounceFailed] when a target fails. */
    private fun announce(next: ConnectedSnapshot, vararg affected: Affected): Revocation {
        published = next
        var found = Revocation.NONE
        for (which in affected) {
            val target = when (which) {
                Affected.SCENARIO -> scenarioTarget
                Affected.AI -> aiTarget
            } ?: throw AnnounceFailed()
            val result = try {
                target.invalidate()
            } catch (_: Exception) {
                throw AnnounceFailed()
            }
            found = stronger(found, result)
        }
        return found
    }

    private fun write(opening: Boolean = false, change: (ConnectedSnapshot) -> MutationReceipt): MutationReceipt =
        synchronized(writeLock) {
            // The monitor is reentrant: a callback that writes again would publish inside an unfinished announcement.
            val refusal = when {
                writing -> MutationRefusal.BUSY
                phase == Phase.CLOSED -> MutationRefusal.CLOSED
                phase == Phase.NOT_OPEN && !opening -> MutationRefusal.NOT_OPEN
                phase != Phase.NOT_OPEN && opening -> MutationRefusal.ALREADY_OPEN
                // YJ-111 F4: the slots are at generation 0, below what the store may hold. Refused until restart.
                phase == Phase.STORAGE_FAILED -> MutationRefusal.STORAGE_UNAVAILABLE
                // A write publishes at most two snapshots, plus one fail-closed snapshot.
                published.version > Long.MAX_VALUE - VERSION_RESERVE -> MutationRefusal.GENERATION_EXHAUSTED
                else -> null
            }
            if (refusal != null) {
                MutationReceipt.Refused(refusal)
            } else {
                writing = true
                try {
                    change(published)
                } catch (_: AnnounceFailed) {
                    failClosed(MutationFailure.ANNOUNCE_FAILED)
                } catch (_: Exception) {
                    failClosed(MutationFailure.INTERNAL_ERROR)
                } finally {
                    writing = false
                }
            }
        }

    /** Under the writer lock. */
    private fun failClosed(reason: MutationFailure): MutationReceipt {
        phase = Phase.CLOSED
        val closed = published.closed()
        published = closed
        for (target in listOfNotNull(scenarioTarget, aiTarget)) {
            try {
                target.invalidate()
            } catch (_: Exception) {
                // Already closed; the coordinators also read the unavailable status before each admission.
            }
        }
        return MutationReceipt.Failed(closed.version, reason, null)
    }

    /**
     * The published state of [slot] after a load. Absent: MISSING at 0. A negative generation (floor unknown) or a
     * null entry: unavailable at 0. STORAGE_UNAVAILABLE with a generation of 0 or more: kept, so the next change
     * continues above that floor.
     */
    private fun loadedState(loaded: Map<CredentialSlot, CredentialState>?, slot: CredentialSlot): CredentialState {
        if (loaded == null) return ConnectedSnapshot.UNAVAILABLE
        if (!loaded.containsKey(slot)) return CredentialState(CredentialStatus.MISSING, 0)
        val state = loaded[slot] ?: return ConnectedSnapshot.UNAVAILABLE
        return if (state.generation < 0) ConnectedSnapshot.UNAVAILABLE else state
    }

    private companion object {
        const val VERSION_RESERVE = 3L

        fun bumped(value: Long): Long? = if (value == Long.MAX_VALUE) null else value + 1

        fun exhausted() = MutationReceipt.Refused(MutationRefusal.GENERATION_EXHAUSTED)

        fun stronger(a: Revocation, b: Revocation): Revocation = when {
            a == Revocation.ALREADY_SENDING || b == Revocation.ALREADY_SENDING -> Revocation.ALREADY_SENDING
            a == Revocation.REVOKED_BEFORE_SEND || b == Revocation.REVOKED_BEFORE_SEND -> Revocation.REVOKED_BEFORE_SEND
            else -> Revocation.NONE
        }
    }
}
