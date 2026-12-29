package local.yajarvis.remote.ai

import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.CredentialNamespace
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.CredentialStatusSource
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteAdmission
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.SendGate
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.exchange

/**
 * The one-shot external AI text ask of YJ-057: typed draft, exact preview, separate approval, one send.
 *
 * Wiring: the default build creates it with [RemoteBinding.UnavailableInBuild] and [ModelRegistry.REVIEWED]
 * (three fixed profiles since YJ-191). Then a preview shows the exact text with [AiBlock.UNAVAILABLE_IN_BUILD], an
 * approval is refused and nothing is sent. The app calls [enterForeground] when the AI screen is resumed and focused, [invalidate] at each
 * edit of the draft or change of provider, model or key, and [leave] at pause, focus loss, closing and
 * recreation. [send] blocks: call it on a worker, never on the main thread.
 *
 * The coordinator never receives a transcript, a history, a tool, a scenario, the panel state or a credential.
 * Immediately before the send it checks again the configuration, the key status and generation, the foreground
 * state and the epoch. The request carries the approved key generation; the transport must compare it atomically
 * when it reads the key (see [local.yajarvis.remote.RemoteTransport]). After the send, a cancellation only stops
 * the wait: the provider may already have the text. A result after a stop, an edit or leaving the screen is
 * [AiOutcome.Cancelled], never [AiOutcome.Text].
 *
 * Send admission (YJ-085): [send] reads the version of its [SendGate] before it reads the configuration, the key
 * state and the lifecycle state, and arms the one request with it. [invalidate], [leave] and [stopWaiting]
 * invalidate the gate. If that happens before the transport consumes the permit at the send boundary, the text is
 * not written and the outcome is `Cancelled(mayHaveReachedProvider = false)`. The guarantee for a key replacement
 * holds only when the key store or the screen calls [invalidate] after the new key state is visible.
 */
class ExternalAiCoordinator(
    private val clock: MonotonicClock,
    private val configuration: AiConfigurationSource,
    private val credentials: CredentialStatusSource = CredentialStatusSource.NONE,
    private val binding: RemoteBinding = RemoteBinding.UnavailableInBuild,
    private val registry: ModelRegistry = ModelRegistry.REVIEWED,
    private val admission: RemoteAdmission = RemoteAdmission()
) {
    private val lock = Any()
    private val gate = SendGate()
    private var foreground = false
    private var epoch = 0L
    private var pending: ApprovedTextAsk? = null
    private var inFlight: CancelSignal? = null
    private val rejected = HashMap<CredentialSlot, Long>()

    fun enterForeground() {
        synchronized(lock) { foreground = true }
    }

    /** Pause, focus loss, closing, recreation: drops the approval, stops a wait, drops its late result. */
    fun leave() {
        drop(leaving = true)
    }

    /**
     * An edit of the draft or a change of provider, model or key: drops the approval and stops a wait. Call it after
     * the new state is visible to [AiConfigurationSource.current] and [CredentialStatusSource.state].
     * [Revocation.ALREADY_SENDING]: the text had passed its send boundary; the provider may have it.
     */
    fun invalidate(): Revocation = drop(leaving = false)

    /**
     * The key generation of [provider] that the provider refused with 401 or 403, or null (YJ-111 F3). A number only,
     * never a key. It lives in RAM only, and it stays until a later rejection of the same slot replaces it.
     *
     * It is set only by a 401 or 403 that [local.yajarvis.remote.exchange] passes on as a usable answer, with the
     * generation of the approved ask (the slot of `ask.provider`, also when the configuration moved to another
     * provider during the request). It is also set when that answer arrives after [stopWaiting], [invalidate] or
     * [leave]. It is not set when:
     * - the transport answered without a successful permit consume (`ADMISSION_NOT_CONSUMED`);
     * - the request stopped before its send boundary (`CREDENTIAL_CHANGED`, `ADMISSION_REVOKED`, a cancel);
     * - the 401 or 403 arrived after the deadline, above the size limit or compressed: [exchange] turns it into
     *   `TIMEOUT`, `BODY_TOO_LARGE` or `COMPRESSED_REFUSED` first.
     *
     * Rules for the caller (the session controller):
     * 1. Read it after each return of [send], whatever the outcome, also [AiOutcome.Cancelled] and
     *    [AiOutcome.TransportFailure]. Read it on the same worker.
     * 2. Give the value to the credential writer, for example `rejectCredential(provider.credential, generation)`.
     *    The writer marks the slot REJECTED only while the slot still holds this generation, then calls [invalidate].
     *    A newer key is never marked.
     * 3. Complete this report before the next operation is admitted. The [invalidate] of the writer increments the
     *    epoch and cancels a request in flight, also a send to another provider.
     * 4. Do not report from inside [send] or the transport: the [invalidate] of the writer then turns
     *    [AiOutcome.AuthenticationRejected] into [AiOutcome.Cancelled].
     * 5. The writer never uses a generation value of a slot again in one process. This value stays, so a new key
     *    with a used value is blocked as rejected.
     *
     * It holds the coordinator lock only for the read, and no lock is held across the transport call, so it never
     * waits for a request in flight. Any thread may call it.
     */
    fun rejectedGeneration(provider: AiProvider): Long? = synchronized(lock) { rejected[provider.credential] }

    /** "Остановить ожидание". Before the send boundary nothing is written; after it the provider may have the text. */
    fun stopWaiting() {
        val signal = synchronized(lock) { inFlight }
        gate.invalidate()
        signal?.cancel()
    }

    fun preview(draft: TypedDraft): RequestPreview {
        val config = configuration.current()
        val state = credentials.state(config.provider.credential)
        val model = registry.find(config.provider, config.modelProfileId)
        val base = block(config, state)
        return synchronized(lock) {
            val blocked = base ?: when {
                !foreground -> AiBlock.NOT_FOREGROUND
                inFlight != null -> AiBlock.BUSY
                else -> null
            }
            RequestPreview(config.provider, model, draft.text, blocked, config.generation, state.generation, epoch)
        }
    }

    /** The separate "Отправить этот текст в …" button. A new approval replaces an older one. */
    fun approve(preview: RequestPreview): ApprovalResult {
        val config = configuration.current()
        val state = credentials.state(config.provider.credential)
        block(config, state)?.let { return ApprovalResult.Refused(it) }
        val model = registry.find(config.provider, config.modelProfileId)
            ?: return ApprovalResult.Refused(AiBlock.MODEL_UNREVIEWED)
        synchronized(lock) {
            if (!foreground) return ApprovalResult.Refused(AiBlock.NOT_FOREGROUND)
            if (inFlight != null) return ApprovalResult.Refused(AiBlock.BUSY)
            val current = preview.sendable && preview.epoch == epoch &&
                preview.configurationGeneration == config.generation &&
                preview.credentialGeneration == state.generation &&
                preview.provider == config.provider && preview.model?.id == model.id
            if (!current) return ApprovalResult.Refused(AiBlock.STALE)
            val ask = ApprovedTextAsk(
                config.provider, model, preview.text, config.generation, state.generation, epoch,
                clock.nowMillis() + APPROVAL_MILLIS
            )
            pending = ask
            return ApprovalResult.Approved(ask)
        }
    }

    fun send(ask: ApprovedTextAsk): AiOutcome {
        val connected = binding as? RemoteBinding.Connected
            ?: return AiOutcome.Blocked(AiBlock.UNAVAILABLE_IN_BUILD)
        // Read before every admission input: an invalidation after this read stops the send before its boundary.
        val version = gate.version()
        val config = configuration.current()
        val state = credentials.state(ask.provider.credential)
        val base = block(config, state)
        val signal = CancelSignal()
        val start = synchronized(lock) {
            val held = pending
            if (held !== ask) {
                val used = held == null && ask.epoch == epoch
                return AiOutcome.Blocked(if (used) AiBlock.ALREADY_USED else AiBlock.STALE)
            }
            // One approval, one decision: it is consumed before any other check.
            pending = null
            if (base != null) return AiOutcome.Blocked(base)
            if (!foreground) return AiOutcome.Blocked(AiBlock.NOT_FOREGROUND)
            val now = clock.nowMillis()
            if (now >= ask.expiresAtMillis) return AiOutcome.Blocked(AiBlock.EXPIRED)
            if (!matches(ask, config, state)) return AiOutcome.Blocked(AiBlock.STALE)
            if (!admission.enter()) return AiOutcome.Blocked(AiBlock.BUSY)
            inFlight = signal
            now
        }
        try {
            val request = AiCodecs.of(ask.provider).request(ask.model, ask.text, ask.credentialGeneration)
            // The scope check does not trust the codec table: provider host, own namespace, approved generation.
            // Nothing was sent, so it is a "not sent" failure (YJ-173 M3). ProtocolFailure means "an answer came".
            if (request.host != ask.provider.host || request.credential != ask.provider.credential ||
                request.credential.namespace != CredentialNamespace.EXTERNAL_AI ||
                request.credentialGeneration != ask.credentialGeneration
            ) return AiOutcome.TransportFailure(mayHaveReachedProvider = false)
            // The last check before the send; it gives the refusal reason. The gate version decides, also for an
            // invalidation after this check, and the transport repeats the key generation check atomically.
            readmit(ask, signal)?.let { return it }
            val result = exchange(
                connected.transport, gate, version, request, signal, clock, start + request.budget.totalMillis
            )
            val reached = when (result) {
                is TransportResult.Response -> true
                is TransportResult.Failure -> result.mayHaveBeenSent
            }
            val outcome = when (result) {
                is TransportResult.Failure -> when {
                    result.error == TransportError.CREDENTIAL_CHANGED && !result.mayHaveBeenSent ->
                        AiOutcome.Blocked(AiBlock.STALE)
                    result.error == TransportError.ADMISSION_REVOKED && !result.mayHaveBeenSent ->
                        if (abandoned(ask, signal)) AiOutcome.Cancelled(mayHaveReachedProvider = false)
                        else AiOutcome.Blocked(AiBlock.STALE)
                    result.error == TransportError.CANCELLED -> AiOutcome.Cancelled(reached)
                    // PROTOCOL, ROUTE_REFUSED and the rest (YJ-123 M1). Before the boundary nothing left the device;
                    // after it the text may have, and the provider may charge. ProtocolFailure has no reach flag
                    // and is kept for a decoded answer, so a transport failure must not map to it.
                    else -> AiOutcome.TransportFailure(reached)
                }
                is TransportResult.Response -> {
                    val decoded = AiCodecs.decode(ask.provider, result.status, result.body())
                    // A rejection blocks this key generation even when the result comes late.
                    if (decoded == AiOutcome.AuthenticationRejected) {
                        synchronized(lock) { rejected[ask.provider.credential] = ask.credentialGeneration }
                    }
                    decoded
                }
            }
            // The final lifecycle check, after the decode: a result after a stop, an edit or leaving the screen
            // is never shown. The provider may have the text and may charge for it.
            if (outcome !is AiOutcome.Blocked && abandoned(ask, signal)) return AiOutcome.Cancelled(reached)
            return outcome
        } finally {
            synchronized(lock) { if (inFlight === signal) inFlight = null }
            admission.exit()
        }
    }

    /** Call under [lock]. The approval still matches the configuration, the key generation and the epoch. */
    private fun matches(ask: ApprovedTextAsk, config: AiConfiguration, state: CredentialState): Boolean =
        ask.epoch == epoch && ask.configurationGeneration == config.generation &&
            ask.credentialGeneration == state.generation && ask.provider == config.provider &&
            registry.find(config.provider, config.modelProfileId)?.id == ask.model.id

    /** The admission check immediately before the send. Null when the approval still holds; nothing was sent. */
    private fun readmit(ask: ApprovedTextAsk, signal: CancelSignal): AiOutcome? {
        val state = credentials.state(ask.provider.credential)
        val config = configuration.current()
        block(config, state)?.let { return AiOutcome.Blocked(it) }
        synchronized(lock) {
            if (signal.cancelled) return AiOutcome.Cancelled(mayHaveReachedProvider = false)
            if (!foreground) return AiOutcome.Blocked(AiBlock.NOT_FOREGROUND)
            if (!matches(ask, config, state)) return AiOutcome.Blocked(AiBlock.STALE)
        }
        return null
    }

    /** True after [stopWaiting], [invalidate] or [leave] for this approval. */
    private fun abandoned(ask: ApprovedTextAsk, signal: CancelSignal): Boolean =
        signal.cancelled || synchronized(lock) { epoch != ask.epoch || !foreground }

    private fun drop(leaving: Boolean): Revocation {
        val signal = synchronized(lock) {
            if (leaving) foreground = false
            epoch++
            pending = null
            inFlight
        }
        val found = gate.invalidate()
        signal?.cancel()
        return found
    }

    /** The configuration-level block, or null. Foreground and busy are checked under the lock by the caller. */
    private fun block(config: AiConfiguration, state: CredentialState): AiBlock? {
        if (binding !is RemoteBinding.Connected) return AiBlock.UNAVAILABLE_IN_BUILD
        if (!config.enabled) return AiBlock.DISABLED
        if (registry.find(config.provider, config.modelProfileId) == null) return AiBlock.MODEL_UNREVIEWED
        return when (state.status) {
            CredentialStatus.MISSING -> AiBlock.CREDENTIAL_MISSING
            CredentialStatus.REJECTED -> AiBlock.CREDENTIAL_REJECTED
            CredentialStatus.STORAGE_UNAVAILABLE -> AiBlock.STORAGE_UNAVAILABLE
            CredentialStatus.CONFIGURED_UNVERIFIED ->
                if (synchronized(lock) { rejected[config.provider.credential] == state.generation }) AiBlock.CREDENTIAL_REJECTED
                else null
        }
    }

    companion object {
        const val APPROVAL_MILLIS = 30_000L
    }
}
