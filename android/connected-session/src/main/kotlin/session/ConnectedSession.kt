package local.yajarvis.connected.session

import java.util.EnumMap
import java.util.EnumSet
import local.yajarvis.connected.state.AiConsentPrompt
import local.yajarvis.connected.state.ConnectedSnapshot
import local.yajarvis.connected.state.ConnectedStateRepository
import local.yajarvis.connected.state.InvalidationTarget
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.credential.vault.KeyCleanup
import local.yajarvis.remote.CredentialNamespace
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteAdmission
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.ai.AiOutcome
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.AiText
import local.yajarvis.remote.ai.ApprovalResult
import local.yajarvis.remote.ai.ApprovedTextAsk
import local.yajarvis.remote.ai.ExternalAiCoordinator
import local.yajarvis.remote.ai.ModelRegistry
import local.yajarvis.remote.ai.RequestPreview
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioApproval
import local.yajarvis.remote.scenario.ScenarioCatalog
import local.yajarvis.remote.scenario.ScenarioConfirmResult
import local.yajarvis.remote.scenario.ScenarioCoordinator
import local.yajarvis.remote.scenario.ScenarioId
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioPreview
import local.yajarvis.remote.scenario.ScenarioPreviewResult
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioStatus
import local.yajarvis.remote.scenario.ScenarioText

/**
 * The runtime session of the connected build (YJ-184, plan YJ-111 C5). It owns the two coordinators of
 * `:remote-contract`, drives the real [ConnectedStateRepository] over the real vault, and gives the native UI (C8) one
 * immutable [SessionProjection] and one typed action facade. The platform composition (C7) gives it the runtime gates,
 * the transport binding, the clock and two [SerialRunner] workers.
 *
 * Threads:
 * - The main thread calls the facade. It never writes to the repository or the vault and never waits for a worker:
 *   each write is queued to the [writer] (`state-writer`, YJ-111 F7), each remote operation to the [remote] worker.
 * - Every repository write and every vault call runs on the writer. Every coordinator send runs on the remote worker.
 *   [SessionThreads] checks the role, so a mutation on another thread fails at once.
 * - A 401/403 rejection is read on the remote worker after the coordinator returned, whatever the outcome, and
 *   reported to the writer with exactly the generation that the request carried (YJ-111 F3). The operation stays
 *   active until that report is complete, so the next operation is admitted only after it.
 *
 * Admission:
 * - At most one remote operation; another one is refused ([ActionRefusal.BUSY]), never queued. The writer queue is
 *   bounded ([MAX_PENDING_WRITES] pending tasks for owner actions).
 * - A remote operation needs: [start] done and the store readable, its runtime gate, its screen in front, no audio
 *   operation ([AudioActivity]) and no hung cleanup. Nothing starts without an explicit owner action: no automatic
 *   launch, retry, background or history.
 * - [leave] (pause, focus loss, Back, recreation, closing) erases the credential buffer, discards every staged value,
 *   drops each notice, card, preview, catalog and result, and leaves both coordinators (an unsent request is revoked,
 *   a wait is cancelled). A cleanup that is not confirmed in [CLEANUP_MILLIS] closes remote operations until the
 *   process ends.
 * - A result is shown only when the session epoch, the operation, the screen and the foreground state all match. A
 *   result that is not shown but may have reached a provider leaves a content-free [SessionProjection.warning].
 *
 * Gates: the defaults are [SessionGates.CLOSED] and [RemoteBinding.UnavailableInBuild]. A coordinator gets the
 * binding only when its gate is open; credential entry needs TRANSPORT and VAULT (YJ-111 D6).
 */
class ConnectedSession(
    private val repository: ConnectedStateRepository,
    private val provisioning: CredentialProvisioning,
    private val clock: MonotonicClock,
    private val writer: SerialRunner,
    private val remote: SerialRunner,
    val gates: SessionGates = SessionGates.CLOSED,
    binding: RemoteBinding = RemoteBinding.UnavailableInBuild,
    private val audio: AudioActivity = AudioActivity.NONE,
    private val leaseHealth: LeaseHealth = LeaseHealth()
) {
    init {
        // The session must attach the coordinators itself: a repository that is already open has other targets.
        require(repository.snapshot().version == 0L) { "the repository is not new" }
    }

    /** One admission for both coordinators: one remote request at a time in this process. */
    private val admission = RemoteAdmission()

    internal val scenario = ScenarioCoordinator(
        clock,
        repository.allowlistSource,
        repository.credentialStatusSource,
        if (gates.scenarios) binding else RemoteBinding.UnavailableInBuild,
        admission,
        verifyBeforeLaunch = true
    )

    internal val ai = ExternalAiCoordinator(
        clock,
        repository.aiConfigurationSource,
        repository.credentialStatusSource,
        if (gates.externalAi) binding else RemoteBinding.UnavailableInBuild,
        ModelRegistry.REVIEWED,
        admission
    )

    private class LoadedCatalog(val serial: Long, val catalog: ScenarioCatalog)
    private class LaunchCard(val serial: Long, val preview: ScenarioPreview, val expiresAt: Long)
    private class HeldPreview(val serial: Long, val preview: RequestPreview)

    /** One remote operation. Its fields are guarded by [lock]. */
    private class ActiveOp(val ticket: OperationTicket) {
        var started = false
        var cancelRequested = false
    }

    /** What a remote operation returned, for the writer and the projection. No secret, no request. */
    private class Finished(
        val text: String,
        val mayHaveBeenSent: Boolean,
        val rejected: Pair<CredentialSlot, Long>? = null,
        val unbind: Pair<ScenarioSlot, ScenarioId>? = null,
        val catalog: ScenarioCatalog? = null,
        val answer: Boolean = false
    )

    private val lock = Any()

    @Volatile
    private var listener: SessionListener? = null

    // Guarded by lock.
    private var phase = SessionPhase.NEW
    private var screen: SessionScreen? = null
    private var epoch = 0L
    private var version = 0L
    private var serial = 0L
    private var entry: CredentialEntry? = null
    private var removal: CredentialSlot? = null
    private var notice: String? = null
    private var warning: String? = null
    private val cleanup = EnumMap<CredentialSlot, KeyCleanup>(CredentialSlot::class.java)
    private val revoked: MutableSet<CredentialSlot> = EnumSet.noneOf(CredentialSlot::class.java)
    private var catalogNotice: Long? = null
    private var catalog: LoadedCatalog? = null
    private var card: LaunchCard? = null
    private var scenarioResult: String? = null
    private var aiPreview: HeldPreview? = null
    private var aiResult: AiResultView? = null
    private var active: ActiveOp? = null
    private var cleanupDeadline: Long? = null
    private var remoteClosed = false
    private var pendingWrites = 0

    // Writer worker only.
    private val lastReported = EnumMap<CredentialSlot, Long>(CredentialSlot::class.java)

    // Lifecycle.

    /** The UI change signal. See [SessionListener]. */
    fun setListener(listener: SessionListener?) {
        this.listener = listener
    }

    /**
     * Opens the repository on the writer, once, before any remote admission: it attaches the coordinator
     * invalidations and loads the credential metadata. An unreadable store gives [SessionPhase.STORAGE_UNAVAILABLE]:
     * every write and every remote operation is refused until the app restarts.
     */
    fun start(): ActionAck {
        synchronized(lock) {
            if (phase != SessionPhase.NEW) return ActionAck.Refused(ActionRefusal.STALE)
            phase = SessionPhase.STARTING
        }
        val refusal = submitWrite(user = false) { openOnWriter() }
        if (refusal != null) {
            synchronized(lock) {
                phase = SessionPhase.STORAGE_UNAVAILABLE
                remoteClosed = true
            }
        }
        changed()
        return if (refusal == null) ActionAck.Accepted(null) else ActionAck.Refused(refusal)
    }

    /** Explicit entry of a protected screen (resumed and focused). An earlier screen is left first. */
    fun enter(target: SessionScreen): ActionAck {
        var left = false
        val ack = synchronized(lock) {
            if (phase == SessionPhase.SHUT_DOWN) {
                ActionAck.Refused(ActionRefusal.SHUT_DOWN)
            } else {
                if (screen != null) {
                    leaveLocked()
                    left = true
                }
                screen = target
                epoch += 1
                reenterLocked(target)
                ActionAck.Accepted(null)
            }
        }
        if (left) discardStages()
        changed()
        return ack
    }

    /** Pause, focus loss, Back, recreation, closing the settings. Safe in every state. */
    fun leave() {
        synchronized(lock) { leaveLocked() }
        discardStages()
        changed()
    }

    /** The process stops using the session: leave, discard, and close remote operations. */
    fun shutdown() {
        synchronized(lock) {
            leaveLocked()
            phase = SessionPhase.SHUT_DOWN
            remoteClosed = true
        }
        discardStages()
        changed()
    }

    /**
     * The timer of the composition (for example once a second on the main thread): erases an idle credential buffer
     * after [CredentialEntry.IDLE_MILLIS], drops an expired launch card and closes remote operations after a hung
     * cleanup. Never starts anything.
     */
    fun tick() {
        var dirty = false
        synchronized(lock) {
            val now = clock.nowMillis()
            val held = entry
            if (held != null && held.idle(now)) {
                eraseEntryLocked(SessionText.IDLE_ERASED)
                dirty = true
            }
            val shown = card
            if (shown != null && now >= shown.expiresAt) {
                card = null
                scenarioResult = ScenarioText.refusal(ScenarioRefusal.EXPIRED)
                dirty = true
            }
            if (closeIfHungLocked()) dirty = true
        }
        if (dirty) changed()
    }

    /** Clears the notice and the warning after the owner read them. */
    fun dismissNotices() {
        synchronized(lock) {
            notice = null
            warning = null
        }
        changed()
    }

    /** For the app admission predicates (YJ-111 D4): a remote operation is active. */
    fun isRemoteBusy(): Boolean = synchronized(lock) { active != null }

    /** Remote operations are closed until the process ends. */
    fun isRemoteClosed(): Boolean = synchronized(lock) {
        closeIfHungLocked()
        remoteClosed
    }

    /**
     * Cancels exactly [ticket]. Before the send boundary nothing is written; after it the result is reported truthfully
     * as unknown or "may have reached the provider". A queued operation never starts.
     */
    fun cancelOperation(ticket: OperationTicket): ActionAck = act {
        val op = active
        if (op == null || op.ticket !== ticket) return@act ActionAck.Refused(ActionRefusal.STALE)
        if (!op.cancelRequested) {
            op.cancelRequested = true
            if (cleanupDeadline == null) cleanupDeadline = clock.nowMillis() + CLEANUP_MILLIS
            when (ticket.kind) {
                // The scenario coordinator has no stop of its own. leave() drops the approval, revokes an unsent request
                // and cancels a wait; the coordinator re-enters the foreground when this operation completes.
                OperationKind.CATALOG_LOAD, OperationKind.SCENARIO_LAUNCH -> {
                    scenario.leave()
                    card = null
                }
                // invalidate() also drops the approval, so a send that has not read its gate version yet is refused.
                OperationKind.AI_SEND -> {
                    ai.invalidate()
                    aiPreview = null
                }
            }
        }
        ActionAck.Accepted(ticket)
    }

    // Credentials.

    /** Opens the embedded keyboard for [slot] at its notice step. */
    fun beginCredentialEntry(slot: CredentialSlot): ActionAck = act {
        credentialRefusalLocked(slot)?.let { return@act ActionAck.Refused(it) }
        entry?.erase()
        entry = CredentialEntry(slot, clock.nowMillis())
        removal = null
        notice = null
        ActionAck.Accepted(null)
    }

    /** The owner read the slot notice (for Yandex: the owner pilot text). */
    fun acceptEntryNotice(): ActionAck = act {
        val held = entry
        when {
            held == null || held.step != EntryStep.NOTICE -> ActionAck.Refused(ActionRefusal.STALE)
            screen != SessionScreen.CREDENTIALS -> ActionAck.Refused(ActionRefusal.NOT_ON_SCREEN)
            else -> {
                held.step = EntryStep.TYPING
                held.touch(clock.nowMillis())
                ActionAck.Accepted(null)
            }
        }
    }

    fun typeCredentialChar(c: Char): ActionAck = act {
        val held = entry ?: return@act ActionAck.Refused(ActionRefusal.STALE)
        val now = clock.nowMillis()
        when {
            held.idle(now) -> {
                eraseEntryLocked(SessionText.IDLE_ERASED)
                ActionAck.Refused(ActionRefusal.STALE)
            }
            held.append(c, now) -> ActionAck.Accepted(null)
            else -> ActionAck.Refused(ActionRefusal.INVALID_INPUT)
        }
    }

    fun deleteCredentialChar(): ActionAck = act {
        val held = entry ?: return@act ActionAck.Refused(ActionRefusal.STALE)
        val now = clock.nowMillis()
        when {
            held.idle(now) -> {
                eraseEntryLocked(SessionText.IDLE_ERASED)
                ActionAck.Refused(ActionRefusal.STALE)
            }
            held.deleteLast(now) -> ActionAck.Accepted(null)
            else -> ActionAck.Refused(ActionRefusal.INVALID_INPUT)
        }
    }

    fun cancelCredentialEntry() {
        synchronized(lock) { eraseEntryLocked(null) }
        changed()
    }

    /**
     * "Сохранить". A slot that holds anything (a value, a rejected value, an unavailable record) needs the second
     * confirmation [confirmCredentialReplacement] first. The buffer is erased before this call returns; the writer
     * stages the copy, erases it and commits exactly that stage. No request follows a save.
     */
    fun saveCredentialEntry(): ActionAck = act {
        val held = entry ?: return@act ActionAck.Refused(ActionRefusal.STALE)
        val now = clock.nowMillis()
        if (held.idle(now)) {
            eraseEntryLocked(SessionText.IDLE_ERASED)
            return@act ActionAck.Refused(ActionRefusal.STALE)
        }
        if (held.step != EntryStep.TYPING || held.length == 0) return@act ActionAck.Refused(ActionRefusal.INVALID_INPUT)
        credentialRefusalLocked(held.slot)?.let {
            eraseEntryLocked(null)
            return@act ActionAck.Refused(it)
        }
        if (repository.snapshot().credential(held.slot).status != CredentialStatus.MISSING) {
            held.step = EntryStep.CONFIRM_REPLACE
            held.touch(now)
            return@act ActionAck.Accepted(null)
        }
        submitSaveLocked(held)
    }

    /** The second confirmation of a replacement, after the effect text. */
    fun confirmCredentialReplacement(): ActionAck = act {
        val held = entry ?: return@act ActionAck.Refused(ActionRefusal.STALE)
        if (held.idle(clock.nowMillis())) {
            eraseEntryLocked(SessionText.IDLE_ERASED)
            return@act ActionAck.Refused(ActionRefusal.STALE)
        }
        if (held.step != EntryStep.CONFIRM_REPLACE) return@act ActionAck.Refused(ActionRefusal.STALE)
        credentialRefusalLocked(held.slot)?.let {
            eraseEntryLocked(null)
            return@act ActionAck.Refused(it)
        }
        submitSaveLocked(held)
    }

    /** "Удалить": shows the effect text first. */
    fun requestCredentialRemoval(slot: CredentialSlot): ActionAck = act {
        credentialRefusalLocked(slot)?.let { return@act ActionAck.Refused(it) }
        if (repository.snapshot().credential(slot).status == CredentialStatus.MISSING) {
            return@act ActionAck.Refused(ActionRefusal.INVALID_INPUT)
        }
        eraseEntryLocked(null)
        removal = slot
        notice = null
        ActionAck.Accepted(null)
    }

    fun confirmCredentialRemoval(slot: CredentialSlot): ActionAck = act {
        if (removal != slot) return@act ActionAck.Refused(ActionRefusal.STALE)
        removal = null
        credentialRefusalLocked(slot)?.let { return@act ActionAck.Refused(it) }
        submitWrite(user = true) { removeOnWriter(slot) }?.let { return@act ActionAck.Refused(it) }
        ActionAck.Accepted(null)
    }

    fun cancelCredentialRemoval() {
        synchronized(lock) { removal = null }
        changed()
    }

    /** One explicit, bounded key cleanup attempt (YJ-194). The session never retries on its own. */
    fun retryKeyCleanup(slot: CredentialSlot): ActionAck = act {
        localRefusalLocked(SessionScreen.CREDENTIALS, gates.credentialEntry)?.let { return@act ActionAck.Refused(it) }
        if (cleanup[slot] != KeyCleanup.PENDING) return@act ActionAck.Refused(ActionRefusal.INVALID_INPUT)
        submitWrite(user = true) {
            SessionThreads.require(Role.WRITER)
            val state = try {
                provisioning.retryKeyCleanup(slot)
            } catch (_: Exception) {
                KeyCleanup.PENDING
            }
            synchronized(lock) {
                cleanup[slot] = state
                notice = SessionText.cleanup(state)
            }
        }?.let { return@act ActionAck.Refused(it) }
        ActionAck.Accepted(null)
    }

    // Yandex scenarios.

    /** "Загрузить сценарии": shows the notice of the one GET. Nothing is sent. */
    fun requestCatalogLoad(): ActionAck = act {
        remoteRefusalLocked(SessionScreen.SCENARIOS, gates.scenarios)?.let { return@act ActionAck.Refused(it) }
        catalogNotice = nextSerial()
        scenarioResult = null
        ActionAck.Accepted(null)
    }

    /** The confirmation of the notice [noticeSerial]: exactly one catalog GET. */
    fun confirmCatalogLoad(noticeSerial: Long): ActionAck = act {
        if (catalogNotice != noticeSerial) return@act ActionAck.Refused(ActionRefusal.STALE)
        remoteRefusalLocked(SessionScreen.SCENARIOS, gates.scenarios)?.let { return@act ActionAck.Refused(it) }
        catalogNotice = null
        catalog = null
        startRemoteLocked(OperationKind.CATALOG_LOAD) { loadCatalogOnRemote() }
    }

    /** Binds the active entry [entryIndex] of the catalog [catalogSerial] to [slot]. At most three slots exist. */
    fun bindScenario(slot: ScenarioSlot, catalogSerial: Long, entryIndex: Int): ActionAck = act {
        localRefusalLocked(SessionScreen.SCENARIOS, gates.scenarios)?.let { return@act ActionAck.Refused(it) }
        val loaded = catalog?.takeIf { it.serial == catalogSerial } ?: return@act ActionAck.Refused(ActionRefusal.STALE)
        val chosen = loaded.catalog.entries.getOrNull(entryIndex)
        if (chosen == null || !chosen.active) return@act ActionAck.Refused(ActionRefusal.INVALID_INPUT)
        userWriteLocked(WriteKind.BIND) { repository.bindScenario(slot, chosen, loaded.catalog) }
    }

    fun unbindScenario(slot: ScenarioSlot): ActionAck = act {
        localRefusalLocked(SessionScreen.SCENARIOS, gates.scenarios)?.let { return@act ActionAck.Refused(it) }
        userWriteLocked(WriteKind.UNBIND) { repository.unbindScenario(slot) }
    }

    fun clearScenarios(): ActionAck = act {
        localRefusalLocked(SessionScreen.SCENARIOS, gates.scenarios)?.let { return@act ActionAck.Refused(it) }
        userWriteLocked(WriteKind.CLEAR) { repository.clearScenarios() }
    }

    /** A tap on a bound slot: the 30 s one-shot launch card. Nothing is sent. */
    fun previewScenario(slot: ScenarioSlot): ActionAck = act {
        remoteRefusalLocked(SessionScreen.SCENARIOS, gates.scenarios)?.let { return@act ActionAck.Refused(it) }
        when (val result = scenario.preview(slot)) {
            is ScenarioPreviewResult.Ready -> {
                card = LaunchCard(nextSerial(), result.preview, clock.nowMillis() + CARD_MILLIS)
                scenarioResult = null
                ActionAck.Accepted(null)
            }
            is ScenarioPreviewResult.Refused -> {
                card = null
                scenarioResult = ScenarioText.refusal(result.reason)
                ActionAck.Refused(ActionRefusal.DECLINED)
            }
        }
    }

    /**
     * "Запустить сценарий" on the card [cardSerial]: works once and only within 30 s. The coordinator then sends one
     * check GET and, only if the scenario still exists and is active, at most one POST.
     */
    fun launchScenario(cardSerial: Long): ActionAck = act {
        val held = card?.takeIf { it.serial == cardSerial } ?: return@act ActionAck.Refused(ActionRefusal.STALE)
        // One card, one decision: consumed before any other check.
        card = null
        if (clock.nowMillis() >= held.expiresAt) {
            scenarioResult = ScenarioText.refusal(ScenarioRefusal.EXPIRED)
            return@act ActionAck.Refused(ActionRefusal.EXPIRED)
        }
        remoteRefusalLocked(SessionScreen.SCENARIOS, gates.scenarios)?.let { return@act ActionAck.Refused(it) }
        val approval = when (val confirmed = scenario.confirm(held.preview)) {
            is ScenarioConfirmResult.Approved -> confirmed.approval
            is ScenarioConfirmResult.Refused -> {
                scenarioResult = ScenarioText.refusal(confirmed.reason)
                return@act ActionAck.Refused(ActionRefusal.DECLINED)
            }
        }
        scenarioResult = null
        startRemoteLocked(OperationKind.SCENARIO_LAUNCH) { launchOnRemote(approval) }
    }

    // External AI.

    /** A radio choice among [ModelRegistry.REVIEWED]. A provider change turns consent off (YJ-111 F5). */
    fun selectAiModel(provider: AiProvider, modelProfileId: String?): ActionAck = act {
        localRefusalLocked(SessionScreen.EXTERNAL_AI, gates.externalAi)?.let { return@act ActionAck.Refused(it) }
        userWriteLocked(WriteKind.SELECT_MODEL) { repository.selectAiModel(provider, modelProfileId) }
    }

    /** The owner turned consent on for the text of [prompt] (from [AiConsentView.prompt]). */
    fun grantAiConsent(prompt: AiConsentPrompt): ActionAck = act {
        localRefusalLocked(SessionScreen.EXTERNAL_AI, gates.externalAi)?.let { return@act ActionAck.Refused(it) }
        userWriteLocked(WriteKind.CONSENT_ON) { repository.grantAiConsent(prompt) }
    }

    fun revokeAiConsent(): ActionAck = act {
        localRefusalLocked(SessionScreen.EXTERNAL_AI, gates.externalAi)?.let { return@act ActionAck.Refused(it) }
        userWriteLocked(WriteKind.CONSENT_OFF) { repository.revokeAiConsent() }
    }

    /**
     * "Показать запрос": the exact text, provider, model and host. [draft] comes only from the embedded keyboard of
     * the AI screen (`TypedDraft.fromAiKeyboard` in C8). Nothing is sent.
     */
    fun previewAi(draft: TypedDraft): ActionAck = act {
        localRefusalLocked(SessionScreen.EXTERNAL_AI, gates.externalAi)?.let { return@act ActionAck.Refused(it) }
        aiPreview = HeldPreview(nextSerial(), ai.preview(draft))
        aiResult = null
        ActionAck.Accepted(null)
    }

    /** Each edit of the draft: drops the preview and the approval. */
    fun aiDraftChanged() {
        synchronized(lock) {
            if (screen == SessionScreen.EXTERNAL_AI) {
                ai.invalidate()
                aiPreview = null
            }
        }
        changed()
    }

    /** "Отправить этот текст в …" for the preview [previewSerial]: the separate confirmation, then one send. */
    fun sendAi(previewSerial: Long): ActionAck = act {
        val held = aiPreview?.takeIf { it.serial == previewSerial } ?: return@act ActionAck.Refused(ActionRefusal.STALE)
        remoteRefusalLocked(SessionScreen.EXTERNAL_AI, gates.externalAi)?.let { return@act ActionAck.Refused(it) }
        aiPreview = null
        val ask = when (val approval = ai.approve(held.preview)) {
            is ApprovalResult.Approved -> approval.ask
            is ApprovalResult.Refused -> {
                aiResult = AiResultView(AiText.block(approval.reason), isAnswer = false)
                return@act ActionAck.Refused(ActionRefusal.DECLINED)
            }
        }
        aiResult = null
        startRemoteLocked(OperationKind.AI_SEND) { sendOnRemote(ask) }
    }

    // Projection.

    /** The current immutable projection. Thread-safe; cheap; never blocks on a worker. */
    fun projection(): SessionProjection = synchronized(lock) {
        closeIfHungLocked()
        val snapshot = repository.snapshot()
        val now = clock.nowMillis()
        val warnings = listOfNotNull(warning, if (remoteClosed && phase != SessionPhase.SHUT_DOWN) SessionText.REMOTE_CLOSED else null)
        SessionProjection(
            version = version,
            phase = phase,
            screen = screen,
            gates = gates,
            remoteBusy = active != null,
            remoteClosed = remoteClosed,
            operation = active?.let { op ->
                val stop = if (op.ticket.kind == OperationKind.AI_SEND) AiText.STOP_BUTTON else SessionText.STOP_BUTTON
                OperationView(op.ticket, SessionText.WORKING, stop, op.cancelRequested)
            },
            notice = notice,
            warning = if (warnings.isEmpty()) null else warnings.joinToString(" "),
            credentials = CredentialSlot.entries.map { slotView(it, snapshot) },
            entry = entry?.let {
                CredentialEntryView(
                    it.slot, it.step, SessionText.entryNotice(it.slot), it.length, CredentialEntry.MAX_LENGTH,
                    if (it.step == EntryStep.CONFIRM_REPLACE) SessionText.replacementEffect(it.slot) else null
                )
            },
            removal = removal?.let { RemovalView(it, SessionText.removalEffect(it)) },
            scenarios = scenarioView(snapshot, now),
            ai = aiView(snapshot)
        )
    }

    /** The credential buffer itself, for erasure checks in tests only. */
    internal fun entryBufferForErasureCheck(): CharArray? = synchronized(lock) { entry?.bufferForErasureCheck() }

    // Writer steps. Each one runs on the writer worker, never under the session lock.

    private fun openOnWriter() {
        SessionThreads.require(Role.WRITER)
        val receipt = repository.open(
            InvalidationTarget { scenario.allowlistOrCredentialChanged() },
            InvalidationTarget { ai.invalidate() }
        )
        val ready = receipt is MutationReceipt.Applied && repository.snapshot().open
        val states = CredentialSlot.entries.associateWith { cleanupOf(it) }
        synchronized(lock) {
            cleanup.putAll(states)
            if (phase == SessionPhase.STARTING) phase = if (ready) SessionPhase.READY else SessionPhase.STORAGE_UNAVAILABLE
        }
    }

    private fun saveOnWriter(slot: CredentialSlot, copy: CharArray) {
        SessionThreads.require(Role.WRITER)
        val stage = try {
            provisioning.stage(slot, copy)
        } catch (_: Exception) {
            null
        } finally {
            copy.fill('\u0000')
        }
        if (stage == null) {
            // C3 refusal (not loaded, unknown floor, uncertain slot): nothing changed. Fail closed and clear stages.
            discardQuietly()
            synchronized(lock) { notice = SessionText.STAGE_REFUSED }
            return
        }
        val hadValue = repository.snapshot().credential(slot).status != CredentialStatus.MISSING
        val receipt = repository.replaceCredential(stage)
        // The repository already discarded this stage for each receipt other than Applied; clear every stage anyway.
        if (receipt !is MutationReceipt.Applied) discardQuietly()
        afterCredentialWrite(slot, WriteKind.SAVE, receipt, hadValue)
    }

    private fun removeOnWriter(slot: CredentialSlot) {
        SessionThreads.require(Role.WRITER)
        val receipt = repository.removeCredential(slot)
        afterCredentialWrite(slot, WriteKind.REMOVE, receipt, hadValue = true)
    }

    private fun afterCredentialWrite(slot: CredentialSlot, kind: WriteKind, receipt: MutationReceipt, hadValue: Boolean) {
        val moved = receipt is MutationReceipt.Applied || receipt is MutationReceipt.Failed
        val state = cleanupOf(slot)
        synchronized(lock) {
            cleanup[slot] = state
            if (moved && hadValue) revoked += slot
            notice = SessionText.receipt(kind, receipt)
            if (moved) dropStaleLocked(slot.namespace)
        }
    }

    /**
     * The report of a 401/403 (YJ-111 F3), after the operation returned: exactly the generation that the request
     * carried. The repository marks the slot only while it still holds that generation; a newer credential stays.
     */
    private fun reportRejected(slot: CredentialSlot, generation: Long) {
        SessionThreads.require(Role.WRITER)
        if (lastReported[slot] == generation) return
        lastReported[slot] = generation
        val receipt = repository.rejectCredential(slot, generation)
        if (receipt is MutationReceipt.Applied || receipt is MutationReceipt.Failed) {
            val state = cleanupOf(slot)
            synchronized(lock) {
                cleanup[slot] = state
                revoked += slot
                dropStaleLocked(slot.namespace)
            }
        }
    }

    /** A 404 or a missing scenario unbinds its slot, only while the slot still holds the same ID. */
    private fun unbindIfSame(slot: ScenarioSlot, id: ScenarioId) {
        SessionThreads.require(Role.WRITER)
        if (repository.snapshot().allowlist.binding(slot)?.id == id) repository.unbindScenario(slot)
    }

    private fun complete(op: ActiveOp, finished: Finished) {
        SessionThreads.require(Role.WRITER)
        try {
            finished.rejected?.let { (slot, generation) -> reportRejected(slot, generation) }
            finished.unbind?.let { (slot, id) -> unbindIfSame(slot, id) }
        } finally {
            synchronized(lock) {
                if (active === op) {
                    active = null
                    cleanupDeadline = null
                }
                val ticket = op.ticket
                val visible = phase == SessionPhase.READY && screen == ticket.screen && epoch == ticket.epoch
                if (visible) {
                    showLocked(ticket.kind, finished)
                    if (op.cancelRequested) reenterLocked(ticket.screen)
                } else if (finished.mayHaveBeenSent) {
                    warning = SessionText.HIDDEN_RESULT
                }
            }
        }
    }

    private fun cleanupOf(slot: CredentialSlot): KeyCleanup = try {
        provisioning.keyCleanup(slot)
    } catch (_: Exception) {
        KeyCleanup.PENDING
    }

    private fun discardQuietly() {
        try {
            provisioning.discardAllStages()
        } catch (_: Exception) {
            // The vault also drops every stage at its lifetime and at the next restart.
        }
    }

    // Remote steps. Each one runs on the remote worker.

    private fun runRemote(op: ActiveOp, work: () -> Finished) {
        SessionThreads.require(Role.REMOTE)
        val go = synchronized(lock) {
            if (op.cancelRequested || active !== op) {
                false
            } else {
                op.started = true
                true
            }
        }
        val finished = if (!go) {
            Finished(SessionText.NOT_STARTED, mayHaveBeenSent = false)
        } else {
            try {
                work()
            } catch (_: Exception) {
                unexpected(op.ticket.kind)
            }
        }
        // The report and the result go through the writer. The operation stays active until that task completes.
        if (submitWrite(user = false) { complete(op, finished) } != null) {
            synchronized(lock) {
                remoteClosed = true
                if (active === op) active = null
            }
            changed()
        }
    }

    private fun loadCatalogOnRemote(): Finished {
        SessionThreads.require(Role.REMOTE)
        val result = scenario.loadCatalog()
        val rejected = scenario.rejectedGeneration()
        return Finished(
            ScenarioText.catalog(result),
            // A GET has no side effect.
            mayHaveBeenSent = false,
            rejected = rejected?.let { YANDEX to it },
            catalog = (result as? CatalogResult.Loaded)?.catalog
        )
    }

    private fun launchOnRemote(approval: ScenarioApproval): Finished {
        SessionThreads.require(Role.REMOTE)
        val outcome = scenario.launch(approval)
        val rejected = scenario.rejectedGeneration()
        val unbind = when (outcome) {
            is ScenarioOutcome.VerificationFailed -> outcome.unbind
            is ScenarioOutcome.Rejected -> outcome.unbind
            else -> null
        }
        val mayHaveBeenSent = when (outcome) {
            is ScenarioOutcome.Accepted, is ScenarioOutcome.Rejected, ScenarioOutcome.Unknown -> true
            is ScenarioOutcome.Refused, is ScenarioOutcome.VerificationFailed, is ScenarioOutcome.NotSent -> false
        }
        return Finished(
            ScenarioText.outcome(outcome),
            mayHaveBeenSent,
            rejected = rejected?.let { YANDEX to it },
            unbind = unbind?.let { it to approval.binding.id }
        )
    }

    private fun sendOnRemote(ask: ApprovedTextAsk): Finished {
        SessionThreads.require(Role.REMOTE)
        val outcome = ai.send(ask)
        val rejected = ai.rejectedGeneration(ask.provider)
        val mayHaveBeenSent = when (outcome) {
            is AiOutcome.Text, AiOutcome.Refused, AiOutcome.Incomplete, AiOutcome.AuthenticationRejected,
            AiOutcome.RateLimited, AiOutcome.ProtocolFailure -> true
            is AiOutcome.TransportFailure -> outcome.mayHaveReachedProvider
            is AiOutcome.Cancelled -> outcome.mayHaveReachedProvider
            is AiOutcome.Blocked -> false
        }
        return Finished(
            AiText.outcome(outcome),
            mayHaveBeenSent,
            rejected = rejected?.let { ask.provider.credential to it },
            answer = outcome is AiOutcome.Text
        )
    }

    private fun unexpected(kind: OperationKind): Finished = when (kind) {
        OperationKind.CATALOG_LOAD -> Finished(SessionText.CATALOG_FAILURE, mayHaveBeenSent = false)
        OperationKind.SCENARIO_LAUNCH -> Finished(SessionText.SCENARIO_FAILURE, mayHaveBeenSent = true)
        OperationKind.AI_SEND -> Finished(SessionText.AI_FAILURE, mayHaveBeenSent = true)
    }

    // Steps under the session lock. None of them writes to the repository or calls the vault.

    private inline fun act(block: () -> ActionAck): ActionAck {
        val ack = synchronized(lock) { block() }
        changed()
        return ack
    }

    private fun nextSerial(): Long {
        serial += 1
        return serial
    }

    private fun leaveLocked() {
        screen = null
        epoch += 1
        eraseEntryLocked(null)
        removal = null
        catalogNotice = null
        catalog = null
        card = null
        scenarioResult = null
        aiPreview = null
        aiResult = null
        notice = null
        scenario.leave()
        ai.leave()
        val op = active
        if (op != null) {
            op.cancelRequested = true
            if (cleanupDeadline == null) cleanupDeadline = clock.nowMillis() + CLEANUP_MILLIS
        }
    }

    private fun reenterLocked(target: SessionScreen) {
        when (target) {
            SessionScreen.SCENARIOS -> scenario.enterForeground()
            SessionScreen.EXTERNAL_AI -> ai.enterForeground()
            SessionScreen.CREDENTIALS -> Unit
        }
    }

    private fun eraseEntryLocked(text: String?) {
        entry?.erase()
        entry = null
        if (text != null) notice = text
    }

    /** The cleanup of the active operation was asked and not confirmed in time: close remote until the process ends. */
    private fun closeIfHungLocked(): Boolean {
        val deadline = cleanupDeadline ?: return false
        if (active == null || remoteClosed || clock.nowMillis() < deadline) return false
        remoteClosed = true
        return true
    }

    private fun localRefusalLocked(required: SessionScreen, open: Boolean): ActionRefusal? = when {
        phase == SessionPhase.SHUT_DOWN -> ActionRefusal.SHUT_DOWN
        phase == SessionPhase.STORAGE_UNAVAILABLE -> ActionRefusal.STORAGE_UNAVAILABLE
        phase != SessionPhase.READY -> ActionRefusal.NOT_STARTED
        !open -> ActionRefusal.GATE_CLOSED
        screen != required -> ActionRefusal.NOT_ON_SCREEN
        else -> null
    }

    private fun remoteRefusalLocked(required: SessionScreen, open: Boolean): ActionRefusal? {
        localRefusalLocked(required, open)?.let { return it }
        closeIfHungLocked()
        return when {
            remoteClosed -> ActionRefusal.REMOTE_CLOSED
            active != null -> ActionRefusal.BUSY
            audioActive() -> ActionRefusal.AUDIO_ACTIVE
            else -> null
        }
    }

    private fun credentialRefusalLocked(slot: CredentialSlot): ActionRefusal? {
        localRefusalLocked(SessionScreen.CREDENTIALS, gates.credentialEntry)?.let { return it }
        val snapshot = repository.snapshot()
        if (!snapshot.open) return ActionRefusal.STORAGE_UNAVAILABLE
        if (snapshot.floorUnknown(slot)) return ActionRefusal.SLOT_BLOCKED
        return null
    }

    /** A failing audio port counts as active: fail closed. */
    private fun audioActive(): Boolean = try {
        audio.active()
    } catch (_: Exception) {
        true
    }

    private fun submitSaveLocked(held: CredentialEntry): ActionAck {
        val slot = held.slot
        val copy = held.takeCopy()
        entry = null
        notice = null
        val refusal = submitWrite(user = true) { saveOnWriter(slot, copy) }
        if (refusal != null) {
            copy.fill('\u0000')
            return ActionAck.Refused(refusal)
        }
        return ActionAck.Accepted(null)
    }

    private fun userWriteLocked(kind: WriteKind, write: () -> MutationReceipt): ActionAck {
        val refusal = submitWrite(user = true) {
            SessionThreads.require(Role.WRITER)
            val receipt = write()
            synchronized(lock) {
                notice = SessionText.receipt(kind, receipt)
                when (kind) {
                    WriteKind.BIND, WriteKind.UNBIND, WriteKind.CLEAR -> card = null
                    WriteKind.SELECT_MODEL, WriteKind.CONSENT_ON, WriteKind.CONSENT_OFF -> aiPreview = null
                    WriteKind.SAVE, WriteKind.REMOVE -> Unit
                }
            }
        }
        return if (refusal == null) ActionAck.Accepted(null) else ActionAck.Refused(refusal)
    }

    private fun startRemoteLocked(kind: OperationKind, work: () -> Finished): ActionAck {
        val current = screen ?: return ActionAck.Refused(ActionRefusal.NOT_ON_SCREEN)
        val ticket = OperationTicket(nextSerial(), kind, epoch, current)
        val op = ActiveOp(ticket)
        active = op
        val task = Runnable { SessionThreads.runAs(Role.REMOTE) { runRemote(op, work) } }
        val queued = try {
            remote.submit(task)
        } catch (_: Exception) {
            false
        }
        if (!queued) {
            active = null
            remoteClosed = true
            return ActionAck.Refused(ActionRefusal.WORKER_UNAVAILABLE)
        }
        return ActionAck.Accepted(ticket)
    }

    private fun dropStaleLocked(namespace: CredentialNamespace) {
        when (namespace) {
            CredentialNamespace.SCENARIOS -> {
                card = null
                catalog = null
            }
            CredentialNamespace.EXTERNAL_AI -> aiPreview = null
        }
    }

    private fun showLocked(kind: OperationKind, finished: Finished) {
        when (kind) {
            OperationKind.CATALOG_LOAD -> {
                scenarioResult = finished.text
                finished.catalog?.let { catalog = LoadedCatalog(nextSerial(), it) }
            }
            OperationKind.SCENARIO_LAUNCH -> scenarioResult = finished.text
            OperationKind.AI_SEND -> aiResult = AiResultView(finished.text, finished.answer)
        }
    }

    private fun slotView(slot: CredentialSlot, snapshot: ConnectedSnapshot): CredentialSlotView {
        val state = snapshot.credential(slot)
        val floorUnknown = snapshot.floorUnknown(slot)
        val unreadable = state.status == CredentialStatus.CONFIGURED_UNVERIFIED &&
            leaseHealth.unreadableGeneration(slot) == state.generation
        val keyCleanup = cleanup[slot]
        val entryAllowed = phase == SessionPhase.READY && gates.credentialEntry && snapshot.open && !floorUnknown &&
            screen == SessionScreen.CREDENTIALS
        return CredentialSlotView(
            slot = slot,
            providerLabel = SessionText.providerLabel(slot),
            host = SessionText.host(slot),
            status = state.status,
            statusText = if (unreadable) SessionText.UNREADABLE else SessionText.status(state.status, floorUnknown),
            floorUnknown = floorUnknown,
            unreadable = unreadable,
            keyCleanup = keyCleanup,
            revocationText = revocationText(slot, keyCleanup),
            canEnter = entryAllowed,
            canRemove = entryAllowed && state.status != CredentialStatus.MISSING,
            canRetryCleanup = phase == SessionPhase.READY && gates.credentialEntry &&
                screen == SessionScreen.CREDENTIALS && keyCleanup == KeyCleanup.PENDING
        )
    }

    /** Logical revocation and key cleanup are stated separately (YJ-194). */
    private fun revocationText(slot: CredentialSlot, keyCleanup: KeyCleanup?): String? {
        val wasRevoked = slot in revoked
        if (!wasRevoked && (keyCleanup == null || keyCleanup == KeyCleanup.CLEAN)) return null
        val parts = ArrayList<String>()
        if (wasRevoked) parts += SessionText.LOGICAL_REVOCATION
        if (keyCleanup != null) parts += SessionText.cleanup(keyCleanup)
        return parts.joinToString(" ")
    }

    private fun scenarioView(snapshot: ConnectedSnapshot, now: Long): ScenarioView {
        val status = scenario.status()
        return ScenarioView(
            available = gates.scenarios && status is ScenarioStatus.Ready,
            statusText = if (gates.scenarios) ScenarioText.status(status) else SessionText.refusal(ActionRefusal.GATE_CLOSED),
            allowlistNote = ScenarioText.ALLOWLIST_NOTE,
            warning = ScenarioText.WARNING,
            bindings = snapshot.allowlist.bindings.map { BindingView(it.slot, it.slot.label, it.name, it.id.value) },
            catalogNotice = catalogNotice?.let { CatalogNoticeView(it, SessionText.CATALOG_NOTICE, ScenarioText.LOAD_BUTTON) },
            catalog = catalog?.let { loaded ->
                CatalogView(
                    loaded.serial,
                    loaded.catalog.entries.mapIndexed { index, item -> CatalogEntryView(index, item.id.value, item.name, item.active) },
                    loaded.catalog.skipped
                )
            },
            card = card?.takeIf { now < it.expiresAt }?.let { shown ->
                val bound = shown.preview.binding
                LaunchCardView(
                    shown.serial, bound.slot, bound.slot.label, bound.name, bound.id.value, SessionText.CHECK_TEXT,
                    SessionText.CARD_VALIDITY, ScenarioText.CONFIRM_BUTTON, shown.expiresAt - now
                )
            },
            result = scenarioResult
        )
    }

    private fun aiView(snapshot: ConnectedSnapshot): AiView {
        val config = snapshot.ai
        val prompt = snapshot.aiConsentPrompt()
        return AiView(
            available = gates.externalAi,
            title = AiText.TITLE,
            inputNote = AiText.INPUT_NOTE,
            providers = AiProvider.entries.map { provider ->
                AiProviderView(
                    provider, provider.label, provider.host.authority, config.provider == provider,
                    ModelRegistry.REVIEWED.forProvider(provider).map { profile ->
                        AiProfileView(profile.id, profile.label, config.provider == provider && config.modelProfileId == profile.id)
                    }
                )
            },
            consent = if (gates.externalAi) AiConsentView(prompt, SessionText.aiConsent(prompt.provider), config.enabled) else null,
            preview = aiPreview?.let { held ->
                val preview = held.preview
                AiPreviewView(
                    held.serial, preview.provider.label, preview.model?.label, preview.provider.host.authority, preview.text,
                    AiText.warning(preview), preview.blocked?.let { AiText.block(it) }, AiText.sendButton(preview.provider),
                    preview.sendable
                )
            },
            result = aiResult
        )
    }

    // Workers.

    /**
     * Queues [body] on the writer. [user]: an owner action, refused when [MAX_PENDING_WRITES] tasks wait. An exception
     * in [body] fails closed: every stage is discarded and the notice says "result unknown".
     */
    private fun submitWrite(user: Boolean, body: () -> Unit): ActionRefusal? {
        synchronized(lock) {
            if (user && pendingWrites >= MAX_PENDING_WRITES) return ActionRefusal.QUEUE_FULL
            pendingWrites += 1
        }
        val task = Runnable {
            SessionThreads.runAs(Role.WRITER) {
                try {
                    body()
                } catch (_: Exception) {
                    discardQuietly()
                    synchronized(lock) { notice = SessionText.INTERNAL_FAILURE }
                } finally {
                    synchronized(lock) { pendingWrites -= 1 }
                }
            }
            changed()
        }
        val queued = try {
            writer.submit(task)
        } catch (_: Exception) {
            false
        }
        if (!queued) {
            synchronized(lock) { pendingWrites -= 1 }
            return ActionRefusal.WORKER_UNAVAILABLE
        }
        return null
    }

    private fun discardStages() {
        submitWrite(user = false) {
            SessionThreads.require(Role.WRITER)
            provisioning.discardAllStages()
        }
    }

    private fun changed() {
        synchronized(lock) { version += 1 }
        try {
            listener?.changed()
        } catch (_: Exception) {
            // A failing listener must not break a worker; the UI reads the projection on its next frame.
        }
    }

    override fun toString() = synchronized(lock) { "ConnectedSession($phase, screen=$screen, busy=${active != null})" }

    companion object {
        /** The validity of a launch card (YJ-111 section 5). */
        const val CARD_MILLIS = 30_000L

        /** The time a cancelled or abandoned operation has to return (YJ-111 D4). */
        const val CLEANUP_MILLIS = 2_000L

        /** The bound of the writer queue for owner actions. */
        const val MAX_PENDING_WRITES = 4

        private val YANDEX = CredentialSlot.YANDEX_SCENARIO_TOKEN
    }
}
