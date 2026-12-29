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
 *   [CredentialStore] calls. A request in flight holds no lock of this class, so a write never waits for it.
 * - YJ-172 (F6): a credential change starts with the durable floor ([CredentialStore.reserveFloor]). Nothing is
 *   published or announced before the store answers. [FloorReservation.NOT_WRITTEN] is
 *   [MutationRefusal.FENCE_NOT_WRITTEN] with no publication. [FloorReservation.UNCERTAIN] (or an exception) is
 *   [MutationFailure.FENCE_UNCERTAIN]: the slot is published unavailable at the new generation with an unknown floor,
 *   and this process never writes to it again, not even through [recoverCredentialFloor].
 * - After [FloorReservation.DURABLE], a credential change has two publications: first the slot is unavailable under
 *   the new generation (the old value is unusable for every reader), then the store commits, then the new status is
 *   published. A failed commit leaves the slot unavailable. There is no fallback to the old value, also not after a
 *   process death, because the durable floor is above the old value.
 * - A replacement commits exactly one [StageId] (YJ-157 M3). The store must hold that stage before the fence, so a
 *   missing or replaced stage never fences a good credential. Each replacement that does not end as
 *   [MutationReceipt.Applied] discards its stage before the call returns.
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
 * - One corrupt slot with a known floor (see [CredentialStore.loadStatus]) is unavailable. It accepts only a
 *   replacement or a removal above the floor; a rejection of it is refused. The other slots keep their normal policy.
 * - A slot with an unknown floor (YJ-157 M2) refuses every replacement and removal with
 *   [MutationRefusal.FLOOR_UNKNOWN]. It never advances from 0, so no store commit is attempted below a durable value.
 *   [recoverCredentialFloor] opens it only with a floor that the store proves.
 * - A slot never takes a generation value again in one process: each change uses the current generation plus one,
 *   also after a failed commit, an erase or a rejection. The coordinators keep a rejected value
 *   (`rejectedGeneration`), so a reused value would block a new credential. Only a [FloorReservation.NOT_WRITTEN]
 *   result leaves the generation unused: nothing was published and nothing became durable.
 * - Consent is bound to the [AiConsentPrompt] that the UI showed (YJ-157 M1). A provider change turns consent off
 *   (YJ-111 F5), and a grant with a prompt of an older AI selection is [MutationRefusal.STALE_CONSENT].
 * - A rejection is idempotent: it publishes and announces only when it changes the slot. A repeated report of the
 *   same generation is [MutationRefusal.STALE_GENERATION], because the rejection itself raised the generation.
 */
class ConnectedStateRepository(
    private val store: CredentialStore,
    private val registry: ModelRegistry = ModelRegistry.REVIEWED
) {
    private enum class Phase { NOT_OPEN, OPEN, STORAGE_FAILED, CLOSED }
    private enum class Affected { SCENARIO, AI }

    /** The parts of a snapshot that a change of one credential slot moves. */
    private class SlotChange(val allowlist: ScenarioAllowlist, val ai: AiConfiguration, val affected: Affected)

    /** An invalidation target threw. No cause is kept: a callback exception must not carry state out of here. */
    private class AnnounceFailed : RuntimeException()

    private val writeLock = Any()

    /** The identity of this repository in each snapshot and consent prompt. A prompt of another instance is stale. */
    private val identity = Any()

    @Volatile
    private var published: ConnectedSnapshot = ConnectedSnapshot.initial(identity)

    // Guarded by writeLock.
    private var phase = Phase.NOT_OPEN
    private var writing = false
    private var scenarioTarget: InvalidationTarget? = null
    private var aiTarget: InvalidationTarget? = null

    /** YJ-172: slots that an uncertain floor reservation hit in this process. No write and no recovery until restart. */
    private val uncertainSlots = mutableSetOf<CredentialSlot>()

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
        val unknown = CredentialSlot.entries.filter { floorUnknownAfterLoad(loaded, it) }.toSet()
        val yandex = states.getValue(CredentialSlot.YANDEX_SCENARIO_TOKEN).generation
        val next = ConnectedSnapshot(
            current.version + 1, readable, ScenarioAllowlist.empty(yandex), AiConfiguration(), states, unknown, identity
        )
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

    /**
     * The owner tapped "enable" on the consent text of [prompt] (YJ-157 M1). Applies only while the current AI
     * selection is the one that [prompt] shows: the same repository, the same provider and the same AI generation.
     * Otherwise [MutationRefusal.STALE_CONSENT], and consent stays as it was. Each AI change (provider, model, AI
     * key, consent) raises the AI generation, so a prompt taken before a queued change can never grant consent
     * after it, also after a provider round trip. A second tap with the same prompt after a grant is stale too.
     */
    fun grantAiConsent(prompt: AiConsentPrompt): MutationReceipt = write { current ->
        val ai = current.ai
        when {
            prompt.origin !== identity || prompt.provider != ai.provider || prompt.aiGeneration != ai.generation ->
                MutationReceipt.Refused(MutationRefusal.STALE_CONSENT)
            ai.enabled -> MutationReceipt.Unchanged(current.version)
            else -> changeAi(current, ai.copy(enabled = true))
        }
    }

    /** Turns AI consent off for whatever provider is current. Never refused for a provider or prompt mismatch. */
    fun revokeAiConsent(): MutationReceipt = write { current ->
        if (!current.ai.enabled) MutationReceipt.Unchanged(current.version)
        else changeAi(current, current.ai.copy(enabled = false))
    }

    // Credential status. The value is staged and committed inside the store, never here.

    /**
     * Commits the value that provisioning staged in the store under exactly [stage], for `stage.slot`, under a new
     * generation (YJ-157 M3).
     *
     * - [MutationRefusal.FLOOR_UNKNOWN]: the slot has no proven floor. Nothing is published.
     * - [MutationRefusal.STAGE_UNKNOWN]: the store does not hold [stage]. Nothing is published, and the current
     *   credential stays usable.
     * - When the store loses the stage between that check and the commit, the commit fails and the slot stays fenced.
     * - [MutationRefusal.FENCE_NOT_WRITTEN] and [MutationFailure.FENCE_UNCERTAIN]: see [FloorReservation].
     *
     * Each result other than [MutationReceipt.Applied] discards [stage] in the store before the return. A stage never
     * survives a process restart (see [CredentialStore]).
     */
    fun replaceCredential(stage: StageId): MutationReceipt = write(discard = stage) { current ->
        val slot = stage.slot
        when {
            current.floorUnknown(slot) -> MutationReceipt.Refused(MutationRefusal.FLOOR_UNKNOWN)
            !holds(stage) -> MutationReceipt.Refused(MutationRefusal.STAGE_UNKNOWN)
            else -> changeCredential(current, slot, CredentialStatus.CONFIGURED_UNVERIFIED, stage)
        }
    }

    /** Deletes the value of [slot] under a new generation. A slot with an unknown floor is refused (YJ-157 M2). */
    fun removeCredential(slot: CredentialSlot): MutationReceipt = write { current ->
        when {
            current.floorUnknown(slot) -> MutationReceipt.Refused(MutationRefusal.FLOOR_UNKNOWN)
            current.credential(slot).status == CredentialStatus.MISSING -> MutationReceipt.Unchanged(current.version)
            else -> changeCredential(current, slot, CredentialStatus.MISSING, null)
        }
    }

    /**
     * A 401/403 answer for a request that carried [sentGeneration] (`WireRequest.credentialGeneration`), read from
     * `rejectedGeneration` of a coordinator after the call returned. It applies only while that generation is current
     * and configured; then the slot becomes REJECTED under a new generation and the change is announced before the
     * return. A stale generation is [MutationRefusal.STALE_GENERATION]: a newer credential is never marked. An
     * unavailable slot (corrupt, fenced by a failed commit, or with an unknown floor) is
     * [MutationRefusal.STORAGE_UNAVAILABLE]: no request carried its generation. Nothing is published or announced
     * unless the slot changes.
     */
    fun rejectCredential(slot: CredentialSlot, sentGeneration: Long): MutationReceipt = write { current ->
        val state = current.credential(slot)
        when {
            state.generation != sentGeneration -> MutationReceipt.Refused(MutationRefusal.STALE_GENERATION)
            state.status == CredentialStatus.STORAGE_UNAVAILABLE -> MutationReceipt.Refused(MutationRefusal.STORAGE_UNAVAILABLE)
            state.status != CredentialStatus.CONFIGURED_UNVERIFIED -> MutationReceipt.Unchanged(current.version)
            else -> changeCredential(current, slot, CredentialStatus.REJECTED, null)
        }
    }

    /**
     * The explicit recovery of a slot that opened with an unknown floor (YJ-157 M2). It asks
     * [CredentialStore.provenFloor] once.
     *
     * - No proof (null, a negative value or an exception): [MutationRefusal.FLOOR_UNKNOWN]. Nothing is published and
     *   the slot stays refused. Ask again only after the store can give a proof.
     * - A proof: the slot is published unavailable at the proven floor with [ConnectedSnapshot.floorUnknown] false,
     *   and the affected coordinator is told. The next replacement or removal continues above that floor.
     * - A slot whose floor is known: [MutationReceipt.Unchanged].
     * - A slot that an uncertain floor reservation hit in this process (YJ-172): [MutationRefusal.FLOOR_UNKNOWN]
     *   without a store call. Only a restart reads its floor again.
     *
     * The published generation never goes down: the slot opens at the higher of the proof and the current value.
     */
    fun recoverCredentialFloor(slot: CredentialSlot): MutationReceipt = write { current ->
        if (!current.floorUnknown(slot)) return@write MutationReceipt.Unchanged(current.version)
        if (slot in uncertainSlots) return@write MutationReceipt.Refused(MutationRefusal.FLOOR_UNKNOWN)
        val floor = try {
            store.provenFloor(slot)
        } catch (_: Exception) {
            null
        }
        if (floor == null || floor < 0) return@write MutationReceipt.Refused(MutationRefusal.FLOOR_UNKNOWN)
        val generation = maxOf(floor, current.credential(slot).generation)
        val moved = slotChange(current, slot, generation) ?: return@write exhausted()
        val next = current.next(
            moved.allowlist, moved.ai, slot to CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, generation),
            current.unknownFloors - slot
        )
        MutationReceipt.Applied(next.version, announce(next, moved.affected))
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

    /** The allowlist or the AI generation that a new [generation] of [slot] moves. Null: a counter is exhausted. */
    private fun slotChange(current: ConnectedSnapshot, slot: CredentialSlot, generation: Long): SlotChange? =
        if (slot.namespace == CredentialNamespace.SCENARIOS) {
            if (bumped(current.allowlist.revision) == null) null
            else SlotChange(current.allowlist.forCredential(generation), current.ai, Affected.SCENARIO)
        } else {
            val ai = bumped(current.ai.generation)
            if (ai == null) null else SlotChange(current.allowlist, current.ai.copy(generation = ai), Affected.AI)
        }

    private fun changeCredential(
        current: ConnectedSnapshot,
        slot: CredentialSlot,
        status: CredentialStatus,
        stage: StageId?
    ): MutationReceipt {
        val generation = bumped(current.credential(slot).generation)?.takeIf { it < Long.MAX_VALUE } ?: return exhausted()
        val moved = slotChange(current, slot, generation) ?: return exhausted()
        val unavailable = slot to CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, generation)
        // Step 0 (YJ-172, F6): the durable floor, before any publication. The store stops leases of the slot now.
        val reservation = try {
            store.reserveFloor(slot, generation)
        } catch (_: Exception) {
            FloorReservation.UNCERTAIN
        }
        when (reservation) {
            FloorReservation.DURABLE -> Unit
            FloorReservation.NOT_WRITTEN -> return MutationReceipt.Refused(MutationRefusal.FENCE_NOT_WRITTEN)
            FloorReservation.UNCERTAIN -> {
                // The floor may be durable. The slot is unusable here and this process never proposes a generation
                // for it again. Announced, so that each approval of the old generation is revoked.
                uncertainSlots += slot
                val poisoned = current.next(moved.allowlist, moved.ai, unavailable, current.unknownFloors + slot)
                val revocation = announce(poisoned, moved.affected)
                return MutationReceipt.Failed(poisoned.version, MutationFailure.FENCE_UNCERTAIN, revocation)
            }
        }
        // Step 1: the slot is unavailable under the new generation before the store changes. An approval or permit of
        // the old generation is revoked now; a send already past its boundary is reported as ALREADY_SENDING.
        val fenced = current.next(moved.allowlist, moved.ai, unavailable)
        val first = announce(fenced, moved.affected)
        // Step 2: the local storage transaction. A replacement commits exactly its stage, never "the staged value".
        val target = CredentialState(status, generation)
        val committed = try {
            if (stage != null) store.commitStaged(stage, generation) else store.commit(slot, target)
        } catch (_: Exception) {
            false
        }
        if (!committed) return MutationReceipt.Failed(fenced.version, MutationFailure.STORAGE_COMMIT_FAILED, first)
        // Step 3: the new status is visible only after the commit, and it is announced again.
        val done = fenced.next(change = slot to target)
        val second = announce(done, moved.affected)
        return MutationReceipt.Applied(done.version, stronger(first, second))
    }

    private fun holds(stage: StageId): Boolean = try {
        store.holdsStage(stage)
    } catch (_: Exception) {
        false
    }

    /** Best effort: a store that cannot discard still drops every stage at the next restart. */
    private fun discardQuietly(stage: StageId) {
        try {
            store.discardStaged(stage)
        } catch (_: Exception) {
            // Nothing more is possible here; the receipt already says that the stage was not applied.
        }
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

    /**
     * Runs [change] under the writer lock. When [discard] is set, each receipt other than [MutationReceipt.Applied]
     * (also a refusal before [change] runs) discards that stage in the store before the lock is released. The
     * discard is in a finally block (YJ-172, C2 review L1), so it also runs when a JVM error leaves the write.
     */
    private fun write(
        opening: Boolean = false,
        discard: StageId? = null,
        change: (ConnectedSnapshot) -> MutationReceipt
    ): MutationReceipt = synchronized(writeLock) {
        var applied = false
        try {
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
            val receipt = if (refusal != null) {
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
            applied = receipt is MutationReceipt.Applied
            receipt
        } finally {
            if (discard != null && !applied) discardQuietly(discard)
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

    /** An unreadable store, a null entry or a negative generation: the store gave no floor for [slot]. */
    private fun floorUnknownAfterLoad(loaded: Map<CredentialSlot, CredentialState>?, slot: CredentialSlot): Boolean {
        if (loaded == null) return true
        if (!loaded.containsKey(slot)) return false
        val state = loaded[slot] ?: return true
        return state.generation < 0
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
