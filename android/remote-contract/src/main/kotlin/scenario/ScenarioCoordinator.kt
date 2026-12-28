package local.yajarvis.remote.scenario

import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.CredentialStatusSource
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteAdmission
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.RemoteTransport
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.exchange

/** Why nothing was sent. */
enum class ScenarioRefusal {
    UNAVAILABLE_IN_BUILD,
    NOT_CONFIGURED,
    ACCESS_REJECTED,
    STORAGE_UNAVAILABLE,
    NOT_FOREGROUND,
    NOT_BOUND,
    STALE,
    EXPIRED,
    ALREADY_USED,
    BUSY,
    CANCELLED
}

/** UI-facing state of the scenario feature. It never carries a token, a request or a catalog of devices. */
sealed interface ScenarioStatus {
    data object UnavailableInBuild : ScenarioStatus
    class Blocked(val reason: ScenarioRefusal) : ScenarioStatus
    /** [bindings] can be empty: the owner has not chosen a scenario yet. */
    class Ready(val bindings: List<ScenarioBinding>) : ScenarioStatus
}

/** What the protected screen shows before the separate launch button. Not an approval. */
class ScenarioPreview internal constructor(
    val binding: ScenarioBinding,
    internal val allowlistRevision: Long,
    internal val credentialGeneration: Long,
    internal val epoch: Long
) {
    override fun toString() = "ScenarioPreview(${binding.slot})"
}

/** A one-shot approval of one ID, one allowlist revision and one credential generation, for [APPROVAL_MILLIS]. */
class ScenarioApproval internal constructor(
    val binding: ScenarioBinding,
    internal val allowlistRevision: Long,
    internal val credentialGeneration: Long,
    internal val epoch: Long,
    val expiresAtMillis: Long
) {
    override fun toString() = "ScenarioApproval(${binding.slot})"
}

sealed interface ScenarioPreviewResult {
    class Ready(val preview: ScenarioPreview) : ScenarioPreviewResult
    class Refused(val reason: ScenarioRefusal) : ScenarioPreviewResult
}

sealed interface ScenarioConfirmResult {
    class Approved(val approval: ScenarioApproval) : ScenarioConfirmResult
    class Refused(val reason: ScenarioRefusal) : ScenarioConfirmResult
}

sealed interface ScenarioOutcome {
    /**
     * The launch request was not sent. Before the attempt nothing was sent; after the check GET (no side effect)
     * the approval was found stale, cancelled or out of foreground, or the transport found another credential
     * generation in the slot before the send.
     */
    class Refused(val reason: ScenarioRefusal) : ScenarioOutcome
    /** The check before the launch failed. The launch request was not sent. [unbind] names a slot to clear. */
    class VerificationFailed(val failure: ScenarioFailure, val unbind: ScenarioSlot?) : ScenarioOutcome
    /** The transport reports that the launch request did not leave the device. */
    class NotSent(val failure: ScenarioFailure) : ScenarioOutcome
    /** Yandex accepted the launch request. The result on the devices is not checked. */
    class Accepted(val requestId: String) : ScenarioOutcome
    /** Yandex refused the request. [unbind] names a slot to clear after 404. */
    class Rejected(val failure: ScenarioFailure, val unbind: ScenarioSlot?) : ScenarioOutcome
    /** The result is unknown; the scenario may have run. Never retried. */
    data object Unknown : ScenarioOutcome
}

/**
 * The scenario launch flow of YJ-052: preview, separate confirmation, one-shot launch.
 *
 * Wiring: the default build creates it with [RemoteBinding.UnavailableInBuild]; then every call answers
 * UNAVAILABLE_IN_BUILD, no transport exists and no credential is read for a send. The app calls [enterForeground]
 * when the command screen is resumed and focused, and [leave] at pause, focus loss, leaving the screen and
 * Activity recreation. [loadCatalog] and [launch] block: call them on a worker, never on the main thread.
 *
 * Launch order: the approval is consumed first, so a double tap never sends twice. Then the coordinator checks
 * foreground, expiry, credential generation and allowlist revision. With [verifyBeforeLaunch], one GET checks that
 * the ID still exists and is active; any failure of that check blocks the POST. After the GET the coordinator
 * checks again the allowlist revision, the credential status and generation, the foreground state and the epoch:
 * any change during the GET makes the approval stale and blocks the POST. Then exactly one POST. Each request
 * carries the approved credential generation; the transport must compare it atomically when it reads the value
 * (see [RemoteTransport]). No retry, no queue. A cancellation after the send does not cancel the scenario: a
 * result that arrives after [leave] is [ScenarioOutcome.Unknown], never [ScenarioOutcome.Accepted].
 */
class ScenarioCoordinator(
    private val clock: MonotonicClock,
    private val allowlist: AllowlistSource,
    private val credentials: CredentialStatusSource = CredentialStatusSource.NONE,
    private val binding: RemoteBinding = RemoteBinding.UnavailableInBuild,
    private val admission: RemoteAdmission = RemoteAdmission(),
    private val verifyBeforeLaunch: Boolean = true
) {
    private val lock = Any()
    private var foreground = false
    private var epoch = 0L
    private var pending: ScenarioApproval? = null
    private var inFlight: CancelSignal? = null
    private var rejectedGeneration: Long? = null

    fun enterForeground() {
        synchronized(lock) { foreground = true }
    }

    /** Pause, focus loss, leaving the screen, recreation. Drops the approval and cancels a request in flight. */
    fun leave() {
        val signal = synchronized(lock) {
            foreground = false
            epoch++
            pending = null
            inFlight
        }
        signal?.cancel()
    }

    fun status(): ScenarioStatus {
        if (binding !is RemoteBinding.Connected) return ScenarioStatus.UnavailableInBuild
        val state = credentials.state(SLOT)
        refusal(state)?.let { return ScenarioStatus.Blocked(it) }
        val list = allowlist.current()
        if (list.credentialGeneration != state.generation) return ScenarioStatus.Blocked(ScenarioRefusal.STALE)
        return ScenarioStatus.Ready(list.bindings)
    }

    /** One catalog GET after an explicit owner action ("Загрузить сценарии"). Never launches anything. */
    fun loadCatalog(): CatalogResult {
        val connected = binding as? RemoteBinding.Connected
            ?: return CatalogResult.Refused(ScenarioRefusal.UNAVAILABLE_IN_BUILD)
        val state = credentials.state(SLOT)
        val signal = CancelSignal()
        val start = synchronized(lock) {
            refusal(state)?.let { return CatalogResult.Refused(it) }
            if (!foreground) return CatalogResult.Refused(ScenarioRefusal.NOT_FOREGROUND)
            if (!admission.enter()) return CatalogResult.Refused(ScenarioRefusal.BUSY)
            inFlight = signal
            clock.nowMillis()
        }
        try {
            val request = ScenarioCodec.catalogRequest(state.generation)
            val result = exchange(connected.transport, request, signal, clock, start + ATTEMPT_MILLIS)
            if (signal.cancelled) return CatalogResult.Failed(ScenarioFailure.CANCELLED)
            return when (result) {
                is TransportResult.Failure ->
                    if (credentialChanged(result)) CatalogResult.Refused(ScenarioRefusal.STALE)
                    else CatalogResult.Failed(transportFailure(result))
                is TransportResult.Response -> {
                    val decoded = ScenarioCodec.decodeCatalog(result.status, result.body(), state.generation)
                    if ((decoded as? CatalogResult.Failed)?.failure == ScenarioFailure.ACCESS_REJECTED) markRejected(state.generation)
                    decoded
                }
            }
        } finally {
            release(signal)
        }
    }

    fun preview(slot: ScenarioSlot): ScenarioPreviewResult {
        if (binding !is RemoteBinding.Connected) return ScenarioPreviewResult.Refused(ScenarioRefusal.UNAVAILABLE_IN_BUILD)
        val state = credentials.state(SLOT)
        refusal(state)?.let { return ScenarioPreviewResult.Refused(it) }
        val list = allowlist.current()
        synchronized(lock) {
            if (!foreground) return ScenarioPreviewResult.Refused(ScenarioRefusal.NOT_FOREGROUND)
            if (list.credentialGeneration != state.generation) return ScenarioPreviewResult.Refused(ScenarioRefusal.STALE)
            val bound = list.binding(slot) ?: return ScenarioPreviewResult.Refused(ScenarioRefusal.NOT_BOUND)
            return ScenarioPreviewResult.Ready(ScenarioPreview(bound, list.revision, state.generation, epoch))
        }
    }

    /** The separate "Запустить сценарий" button. A new approval replaces an older one. */
    fun confirm(preview: ScenarioPreview): ScenarioConfirmResult {
        if (binding !is RemoteBinding.Connected) return ScenarioConfirmResult.Refused(ScenarioRefusal.UNAVAILABLE_IN_BUILD)
        val state = credentials.state(SLOT)
        refusal(state)?.let { return ScenarioConfirmResult.Refused(it) }
        val list = allowlist.current()
        synchronized(lock) {
            if (!foreground) return ScenarioConfirmResult.Refused(ScenarioRefusal.NOT_FOREGROUND)
            if (preview.epoch != epoch || !current(list, state, preview.binding, preview.allowlistRevision, preview.credentialGeneration)) {
                return ScenarioConfirmResult.Refused(ScenarioRefusal.STALE)
            }
            if (inFlight != null) return ScenarioConfirmResult.Refused(ScenarioRefusal.BUSY)
            val approval = ScenarioApproval(
                preview.binding, list.revision, state.generation, epoch, clock.nowMillis() + APPROVAL_MILLIS
            )
            pending = approval
            return ScenarioConfirmResult.Approved(approval)
        }
    }

    fun launch(approval: ScenarioApproval): ScenarioOutcome {
        val connected = binding as? RemoteBinding.Connected
            ?: return ScenarioOutcome.Refused(ScenarioRefusal.UNAVAILABLE_IN_BUILD)
        val state = credentials.state(SLOT)
        val list = allowlist.current()
        val signal = CancelSignal()
        val start = synchronized(lock) {
            val held = pending
            if (held !== approval) {
                val used = held == null && approval.epoch == epoch
                return ScenarioOutcome.Refused(if (used) ScenarioRefusal.ALREADY_USED else ScenarioRefusal.STALE)
            }
            // One approval, one decision: it is consumed before any other check.
            pending = null
            refusal(state)?.let { return ScenarioOutcome.Refused(it) }
            if (!foreground) return ScenarioOutcome.Refused(ScenarioRefusal.NOT_FOREGROUND)
            val now = clock.nowMillis()
            if (now >= approval.expiresAtMillis) return ScenarioOutcome.Refused(ScenarioRefusal.EXPIRED)
            if (!current(list, state, approval.binding, approval.allowlistRevision, approval.credentialGeneration)) {
                return ScenarioOutcome.Refused(ScenarioRefusal.STALE)
            }
            if (!admission.enter()) return ScenarioOutcome.Refused(ScenarioRefusal.BUSY)
            inFlight = signal
            now
        }
        try {
            return perform(connected.transport, approval, signal, start + ATTEMPT_MILLIS)
        } finally {
            release(signal)
        }
    }

    private fun perform(
        transport: RemoteTransport,
        approval: ScenarioApproval,
        signal: CancelSignal,
        deadline: Long
    ): ScenarioOutcome {
        val target = approval.binding
        // launch() checked that the current generation equals the approved one.
        val generation = approval.credentialGeneration
        if (verifyBeforeLaunch) {
            when (val check = verify(transport, target, signal, deadline, generation)) {
                Check.Passed -> Unit
                Check.CredentialChanged -> return ScenarioOutcome.Refused(ScenarioRefusal.STALE)
                is Check.Failed -> {
                    if (check.failure == ScenarioFailure.ACCESS_REJECTED) markRejected(generation)
                    val unbind = if (check.failure == ScenarioFailure.SCENARIO_MISSING) target.slot else null
                    return ScenarioOutcome.VerificationFailed(check.failure, unbind)
                }
            }
            // The GET took time. An unbind, a new allowlist, a new credential or leaving the screen during it
            // invalidates the approval, so the old approval never admits the POST.
            readmit(approval, signal)?.let { return ScenarioOutcome.Refused(it) }
        }
        val request = ScenarioCodec.launchRequest(target.id, generation)
        val outcome = when (val result = exchange(transport, request, signal, clock, deadline)) {
            is TransportResult.Failure -> when {
                result.mayHaveBeenSent -> ScenarioOutcome.Unknown
                credentialChanged(result) -> ScenarioOutcome.Refused(ScenarioRefusal.STALE)
                else -> ScenarioOutcome.NotSent(transportFailure(result))
            }
            is TransportResult.Response -> when (val decision = ScenarioCodec.decodeLaunch(result.status, result.body())) {
                is LaunchDecision.Accepted -> ScenarioOutcome.Accepted(decision.requestId)
                is LaunchDecision.Rejected -> {
                    if (decision.failure == ScenarioFailure.ACCESS_REJECTED) markRejected(generation)
                    ScenarioOutcome.Rejected(decision.failure, if (decision.failure == ScenarioFailure.NOT_FOUND) target.slot else null)
                }
                LaunchDecision.Unknown -> ScenarioOutcome.Unknown
            }
        }
        // A result after leave() belongs to an abandoned attempt. The request may have reached Yandex, so the
        // scenario may have run: the only true answer is Unknown, never Accepted or Rejected.
        if (outcome !is ScenarioOutcome.Refused && outcome !is ScenarioOutcome.NotSent && abandoned(approval, signal)) {
            return ScenarioOutcome.Unknown
        }
        return outcome
    }

    private sealed interface Check {
        data object Passed : Check
        /** The transport found another credential generation and sent nothing. */
        data object CredentialChanged : Check
        class Failed(val failure: ScenarioFailure) : Check
    }

    /** The single GET before the POST. [Check.Passed] when the ID exists once and is active. */
    private fun verify(
        transport: RemoteTransport,
        target: ScenarioBinding,
        signal: CancelSignal,
        deadline: Long,
        generation: Long
    ): Check {
        val result = exchange(transport, ScenarioCodec.catalogRequest(generation), signal, clock, deadline)
        if (signal.cancelled) return Check.Failed(ScenarioFailure.CANCELLED)
        val catalog = when (result) {
            is TransportResult.Failure ->
                return if (credentialChanged(result)) Check.CredentialChanged else Check.Failed(transportFailure(result))
            is TransportResult.Response -> when (val decoded = ScenarioCodec.decodeCatalog(result.status, result.body(), generation)) {
                is CatalogResult.Loaded -> decoded.catalog
                is CatalogResult.Failed -> return Check.Failed(decoded.failure)
                is CatalogResult.Refused -> return Check.Failed(ScenarioFailure.MALFORMED_RESPONSE)
            }
        }
        val entry = catalog.entries.firstOrNull { it.id == target.id }
            ?: return Check.Failed(ScenarioFailure.SCENARIO_MISSING)
        return if (entry.active) Check.Passed else Check.Failed(ScenarioFailure.SCENARIO_INACTIVE)
    }

    /**
     * The admission check between the GET and the POST: credential status and generation, allowlist revision and
     * binding, foreground and epoch. Null when the approval still holds. The transport repeats the generation
     * check atomically when it reads the credential value.
     */
    private fun readmit(approval: ScenarioApproval, signal: CancelSignal): ScenarioRefusal? {
        val state = credentials.state(SLOT)
        refusal(state)?.let { return it }
        val list = allowlist.current()
        synchronized(lock) {
            if (signal.cancelled || epoch != approval.epoch) return ScenarioRefusal.CANCELLED
            if (!foreground) return ScenarioRefusal.NOT_FOREGROUND
            if (!current(list, state, approval.binding, approval.allowlistRevision, approval.credentialGeneration)) {
                return ScenarioRefusal.STALE
            }
        }
        return null
    }

    /** True when the owner left the screen (or the attempt was cancelled) after the approval. */
    private fun abandoned(approval: ScenarioApproval, signal: CancelSignal): Boolean =
        signal.cancelled || synchronized(lock) { epoch != approval.epoch || !foreground }

    private fun credentialChanged(result: TransportResult.Failure): Boolean =
        result.error == TransportError.CREDENTIAL_CHANGED && !result.mayHaveBeenSent

    private fun current(
        list: ScenarioAllowlist,
        state: CredentialState,
        target: ScenarioBinding,
        revision: Long,
        generation: Long
    ): Boolean = state.generation == generation && list.credentialGeneration == generation &&
        list.revision == revision && list.contains(target)

    private fun refusal(state: CredentialState): ScenarioRefusal? = when (state.status) {
        CredentialStatus.MISSING -> ScenarioRefusal.NOT_CONFIGURED
        CredentialStatus.STORAGE_UNAVAILABLE -> ScenarioRefusal.STORAGE_UNAVAILABLE
        CredentialStatus.REJECTED -> ScenarioRefusal.ACCESS_REJECTED
        CredentialStatus.CONFIGURED_UNVERIFIED ->
            if (synchronized(lock) { rejectedGeneration == state.generation }) ScenarioRefusal.ACCESS_REJECTED else null
    }

    private fun transportFailure(result: TransportResult.Failure): ScenarioFailure =
        if (result.error == TransportError.CANCELLED) ScenarioFailure.CANCELLED else ScenarioFailure.TRANSPORT

    /** 401/403 block new launches of this credential generation until the owner replaces the access. */
    private fun markRejected(generation: Long) {
        synchronized(lock) { rejectedGeneration = generation }
    }

    private fun release(signal: CancelSignal) {
        synchronized(lock) { if (inFlight === signal) inFlight = null }
        admission.exit()
    }

    companion object {
        const val APPROVAL_MILLIS = 30_000L

        /** The budget of one attempt, the check GET and the POST together. */
        const val ATTEMPT_MILLIS = 15_000L

        private val SLOT = CredentialSlot.YANDEX_SCENARIO_TOKEN
    }
}
