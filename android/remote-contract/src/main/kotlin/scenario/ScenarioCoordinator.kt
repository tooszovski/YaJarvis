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
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.SendGate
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
     * the approval was found stale, cancelled or out of foreground; or the transport found another credential
     * generation in the slot, or its send permit revoked, before the send boundary.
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
 *
 * Send admission (YJ-085): the coordinator reads the version of its [SendGate] before it reads the credential,
 * the allowlist and the lifecycle state, and both requests of one attempt are armed with that version. [leave]
 * and [allowlistOrCredentialChanged] invalidate the gate. A request whose permit is revoked before the transport
 * consumes it at the send boundary writes nothing and ends as [ScenarioOutcome.Refused]. The guarantee for the
 * allowlist and the credential holds only when each writer calls [allowlistOrCredentialChanged] after the new state
 * is visible; this module cannot force a writer to do it.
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
    private val gate = SendGate()
    private var foreground = false
    private var epoch = 0L
    private var pending: ScenarioApproval? = null
    private var inFlight: CancelSignal? = null
    private var rejected: Long? = null

    fun enterForeground() {
        synchronized(lock) { foreground = true }
    }

    /**
     * The scenario token generation that Yandex refused with 401 or 403, or null (YJ-111 F3). A number only, never a
     * token. It lives in RAM only, and it stays until a later rejection replaces it.
     *
     * It is set only by a 401 or 403 of the catalog GET, the check GET or the launch POST that [exchange] passes on as
     * a usable answer, with the generation that the request carried. It is also set when that answer arrives after
     * [leave] or after an announced replacement. It is not set when:
     * - the transport answered without a successful permit consume (`ADMISSION_NOT_CONSUMED`);
     * - the request stopped before its send boundary (`CREDENTIAL_CHANGED`, `ADMISSION_REVOKED`, a cancel);
     * - the 401 or 403 arrived after the deadline, above the size limit or compressed: [exchange] turns it into
     *   `TIMEOUT`, `BODY_TOO_LARGE` or `COMPRESSED_REFUSED` first.
     *
     * Rules for the caller (the session controller):
     * 1. Read it after each return of [launch] or [loadCatalog], whatever the outcome, also
     *    [ScenarioOutcome.Unknown], [ScenarioOutcome.Refused] and `VerificationFailed(CANCELLED)`. Read it on the same
     *    worker.
     * 2. Give the value to the credential writer, for example
     *    `rejectCredential(CredentialSlot.YANDEX_SCENARIO_TOKEN, generation)`. The writer marks the slot REJECTED only
     *    while the slot still holds this generation, then calls [allowlistOrCredentialChanged]. A newer token is never
     *    marked.
     * 3. Complete this report before the next operation is admitted.
     * 4. Do not report from inside [launch], [loadCatalog] or the transport.
     * 5. The writer never uses a generation value of the slot again in one process. This value stays, so a new token
     *    with a used value is blocked as rejected.
     *
     * It holds the coordinator lock only for the read, and no lock is held across the transport call, so it never
     * waits for a request in flight.
     */
    fun rejectedGeneration(): Long? = synchronized(lock) { rejected }

    /**
     * Pause, focus loss, leaving the screen, recreation. Drops the approval, revokes a send permit that the
     * transport has not consumed (that request writes nothing) and cancels the wait of a request in flight.
     */
    fun leave() {
        val signal = synchronized(lock) {
            foreground = false
            epoch++
            pending = null
            inFlight
        }
        gate.invalidate()
        signal?.cancel()
    }

    /**
     * Call after each published change of the allowlist (bind, unbind, restore, clear) and after each replacement or
     * removal of the scenario credential, once [AllowlistSource.current] and [CredentialStatusSource.state] return
     * the new state. Never call it before the new state is visible: then an attempt can read the old state after
     * the invalidation and send under it.
     *
     * When this call returns, no request admitted under the old state can pass its send boundary.
     * [Revocation.REVOKED_BEFORE_SEND]: one request was stopped and sent nothing. [Revocation.ALREADY_SENDING]: one
     * request had passed its send boundary before the change; it may have been sent and the change does not undo it.
     * Lock-free; it never waits for a transport.
     */
    fun allowlistOrCredentialChanged(): Revocation = gate.invalidate()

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
        // Read before every admission input: a change announced after this read revokes the GET.
        val version = gate.version()
        val state = credentials.state(SLOT)
        val signal = CancelSignal()
        val (start, startEpoch) = synchronized(lock) {
            refusal(state)?.let { return CatalogResult.Refused(it) }
            if (!foreground) return CatalogResult.Refused(ScenarioRefusal.NOT_FOREGROUND)
            if (!admission.enter()) return CatalogResult.Refused(ScenarioRefusal.BUSY)
            inFlight = signal
            clock.nowMillis() to epoch
        }
        try {
            val deadline = start + ATTEMPT_MILLIS
            val request = ScenarioCodec.catalogRequest(state.generation)
            val loaded = when (val result = exchange(connected.transport, gate, version, request, signal, clock, deadline)) {
                is TransportResult.Failure -> when (stopped(result, startEpoch, signal)) {
                    null -> CatalogResult.Failed(transportFailure(result))
                    ScenarioRefusal.CANCELLED -> CatalogResult.Failed(ScenarioFailure.CANCELLED)
                    else -> CatalogResult.Refused(ScenarioRefusal.STALE)
                }
                is TransportResult.Response -> {
                    val decoded = ScenarioCodec.decodeCatalog(result.status, result.body(), state.generation)
                    if ((decoded as? CatalogResult.Failed)?.failure == ScenarioFailure.ACCESS_REJECTED) markRejected(state.generation)
                    decoded
                }
            }
            // The final check, after the decode. The attempt budget covers the decode, and a catalog never reaches a
            // screen that the owner left during the request or the decode. Clock first, lifecycle last.
            val late = clock.nowMillis() > deadline
            if (abandoned(startEpoch, signal)) return CatalogResult.Failed(ScenarioFailure.CANCELLED)
            if (late && loaded is CatalogResult.Loaded) return CatalogResult.Failed(ScenarioFailure.TRANSPORT)
            return loaded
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
        // Read before every admission input. The GET and the POST are armed with this version, so a change announced
        // at any point after this read stops each request that has not passed its send boundary.
        val version = gate.version()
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
            return perform(connected.transport, approval, version, signal, start + ATTEMPT_MILLIS)
        } finally {
            release(signal)
        }
    }

    private fun perform(
        transport: RemoteTransport,
        approval: ScenarioApproval,
        version: Long,
        signal: CancelSignal,
        deadline: Long
    ): ScenarioOutcome {
        val target = approval.binding
        // launch() checked that the current generation equals the approved one.
        val generation = approval.credentialGeneration
        if (verifyBeforeLaunch) {
            when (val check = verify(transport, target, version, approval.epoch, signal, deadline, generation)) {
                Check.Passed -> Unit
                is Check.Stopped -> return ScenarioOutcome.Refused(check.reason)
                is Check.Failed -> {
                    if (check.failure == ScenarioFailure.ACCESS_REJECTED) markRejected(generation)
                    val unbind = if (check.failure == ScenarioFailure.SCENARIO_MISSING) target.slot else null
                    return ScenarioOutcome.VerificationFailed(check.failure, unbind)
                }
            }
            // The GET took time. An unbind, a new allowlist, a new credential or leaving the screen during it
            // invalidates the approval, so the old approval never admits the POST. This recheck gives the refusal
            // reason; the gate version decides, also for a change announced after this recheck.
            readmit(approval, signal)?.let { return ScenarioOutcome.Refused(it) }
        }
        val request = ScenarioCodec.launchRequest(target.id, generation)
        val outcome = when (val result = exchange(transport, gate, version, request, signal, clock, deadline)) {
            is TransportResult.Failure -> {
                val stop = stopped(result, approval.epoch, signal)
                when {
                    result.mayHaveBeenSent -> ScenarioOutcome.Unknown
                    stop != null -> ScenarioOutcome.Refused(stop)
                    else -> ScenarioOutcome.NotSent(transportFailure(result))
                }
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
        if (outcome !is ScenarioOutcome.Refused && outcome !is ScenarioOutcome.NotSent && abandoned(approval.epoch, signal)) {
            return ScenarioOutcome.Unknown
        }
        return outcome
    }

    private sealed interface Check {
        data object Passed : Check
        /** The GET was stopped before its send boundary: another credential generation or a revoked permit. */
        class Stopped(val reason: ScenarioRefusal) : Check
        class Failed(val failure: ScenarioFailure) : Check
    }

    /** The single GET before the POST. [Check.Passed] when the ID exists once and is active. */
    private fun verify(
        transport: RemoteTransport,
        target: ScenarioBinding,
        version: Long,
        approvalEpoch: Long,
        signal: CancelSignal,
        deadline: Long,
        generation: Long
    ): Check {
        val result = exchange(transport, gate, version, ScenarioCodec.catalogRequest(generation), signal, clock, deadline)
        if (signal.cancelled) {
            // The answer is not used, but a 401/403 is evidence about the token: record it for the writer.
            if (result is TransportResult.Response && accessRejected(result.status)) markRejected(generation)
            return Check.Failed(ScenarioFailure.CANCELLED)
        }
        val catalog = when (result) {
            is TransportResult.Failure ->
                return stopped(result, approvalEpoch, signal)?.let { Check.Stopped(it) } ?: Check.Failed(transportFailure(result))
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
     * The recheck between the GET and the POST: credential status and generation, allowlist revision and binding,
     * foreground and epoch. Null when the approval still holds. It reads snapshots, so it alone cannot order a change
     * against the send; the [SendGate] version does that, and the transport repeats the generation check atomically
     * when it reads the credential value.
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

    /** True when the owner left the screen (or the attempt was cancelled) after [startEpoch]. */
    private fun abandoned(startEpoch: Long, signal: CancelSignal): Boolean =
        signal.cancelled || synchronized(lock) { epoch != startEpoch || !foreground }

    /**
     * The refusal for a request that certainly did not leave the device because of an admission input, or null.
     * Another credential generation is STALE. A revoked permit is CANCELLED after [leave], else STALE.
     */
    private fun stopped(result: TransportResult.Failure, startEpoch: Long, signal: CancelSignal): ScenarioRefusal? = when {
        result.mayHaveBeenSent -> null
        result.error == TransportError.CREDENTIAL_CHANGED -> ScenarioRefusal.STALE
        result.error == TransportError.ADMISSION_REVOKED ->
            if (abandoned(startEpoch, signal)) ScenarioRefusal.CANCELLED else ScenarioRefusal.STALE
        else -> null
    }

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
            if (synchronized(lock) { rejected == state.generation }) ScenarioRefusal.ACCESS_REJECTED else null
    }

    /**
     * A failure without a usable answer. An answer that started but is not valid HTTP (PROTOCOL after a possible send)
     * is the same failure as an undecodable body. ROUTE_REFUSED and every other error are TRANSPORT.
     */
    private fun transportFailure(result: TransportResult.Failure): ScenarioFailure = when {
        result.error == TransportError.CANCELLED -> ScenarioFailure.CANCELLED
        result.error == TransportError.PROTOCOL && result.mayHaveBeenSent -> ScenarioFailure.MALFORMED_RESPONSE
        else -> ScenarioFailure.TRANSPORT
    }

    /** The statuses that [ScenarioCodec] maps to [ScenarioFailure.ACCESS_REJECTED] for both routes. */
    private fun accessRejected(status: Int): Boolean = status == 401 || status == 403

    /** 401/403 block new launches of this credential generation until the owner replaces the access. */
    private fun markRejected(generation: Long) {
        synchronized(lock) { rejected = generation }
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
