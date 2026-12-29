package local.yajarvis.remote

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/*
 * Shared contracts of the remote features of YaJarvis 0.5: Yandex scenarios (YJ-052) and the external AI text
 * ask (YJ-057). This module is pure JVM. It opens no connection, reads no secret and holds no transport
 * implementation. The default build binds [RemoteBinding.UnavailableInBuild]: nothing is sent, nothing is
 * executed and no secret is asked for.
 */

/** Monotonic milliseconds, for example SystemClock.elapsedRealtime. Never the wall clock. */
fun interface MonotonicClock {
    fun nowMillis(): Long
}

/** The cancellation flag of one remote attempt. A transport polls it. [cancel] never blocks. */
class CancelSignal {
    private val flag = AtomicBoolean(false)
    val cancelled: Boolean get() = flag.get()
    fun cancel() = flag.set(true)
    override fun toString() = "CancelSignal(cancelled=$cancelled)"
}

/** How a coordinator reaches the network. */
sealed interface RemoteBinding {
    /** The default 0.5 build: no INTERNET permission, no transport, no credential input. */
    data object UnavailableInBuild : RemoteBinding

    /**
     * A future connected build, after the YJ-052/YJ-057 gates. The main sources of this module never create it;
     * only a connected app variant and the tests do.
     */
    class Connected(val transport: RemoteTransport) : RemoteBinding {
        override fun toString() = "Connected"
    }
}

/**
 * At most one remote operation at a time. Give one instance per process to every coordinator. A second request is
 * refused, not queued. The app-level admission against panel sessions and diagnostics stays a separate gate.
 */
class RemoteAdmission {
    private val busy = AtomicBoolean(false)
    val active: Boolean get() = busy.get()
    internal fun enter(): Boolean = busy.compareAndSet(false, true)
    internal fun exit() = busy.set(false)
}

/** Credential namespaces. An adapter of one namespace never receives a credential of the other. */
enum class CredentialNamespace { SCENARIOS, EXTERNAL_AI }

/** Credential slots. The value of a slot never enters this module; only its status and generation do. */
enum class CredentialSlot(val namespace: CredentialNamespace) {
    YANDEX_SCENARIO_TOKEN(CredentialNamespace.SCENARIOS),
    OPENAI_OWNER_KEY(CredentialNamespace.EXTERNAL_AI),
    GEMINI_OWNER_KEY(CredentialNamespace.EXTERNAL_AI),
    GROK_OWNER_KEY(CredentialNamespace.EXTERNAL_AI)
}

/**
 * Local credential status. [CONFIGURED_UNVERIFIED] means only that local storage holds a value; no remote check
 * was made. [REJECTED] means the provider refused it (401/403) and new requests stay blocked until a replacement.
 */
enum class CredentialStatus { MISSING, CONFIGURED_UNVERIFIED, REJECTED, STORAGE_UNAVAILABLE }

/** Status and generation of one slot. The generation changes at each replacement or removal. No secret value. */
data class CredentialState(val status: CredentialStatus, val generation: Long)

/** Reads the status of a slot. A future credential store implements it; it never returns the value. */
fun interface CredentialStatusSource {
    fun state(slot: CredentialSlot): CredentialState

    companion object {
        /** The default build: no credential store. */
        val NONE: CredentialStatusSource = CredentialStatusSource { CredentialState(CredentialStatus.MISSING, 0) }
    }
}

/** Design limits of one operation (YJ-052, YJ-057). They are app limits, not provider promises. */
class RemoteBudget private constructor(
    val connectMillis: Long,
    val totalMillis: Long,
    val maxRequestBytes: Int,
    val maxResponseBytes: Int,
    val json: JsonLimits
) {
    override fun toString() =
        "RemoteBudget(connect=$connectMillis, total=$totalMillis, request=$maxRequestBytes, response=$maxResponseBytes)"

    companion object {
        /** GET of the Yandex smart home catalog: up to 1 MiB. */
        val YANDEX_CATALOG = RemoteBudget(5_000, 15_000, 0, 1 shl 20, JsonLimits(16, 200_000))

        /** POST of one scenario launch: empty body, answer up to 64 KiB. */
        val YANDEX_LAUNCH = RemoteBudget(5_000, 15_000, 0, 64 * 1024, JsonLimits(16, 4_096))

        /** One external AI text ask: body up to 4 KiB, answer up to 64 KiB, 30 seconds in total. */
        val EXTERNAL_AI = RemoteBudget(5_000, 30_000, 4 * 1024, 64 * 1024, JsonLimits(16, 8_192))
    }
}

/** The closed set of hosts. Scheme https, port 443. There is no configurable base address. */
enum class RemoteHost(val authority: String) {
    YANDEX_IOT("api.iot.yandex.net"),
    OPENAI("api.openai.com"),
    GEMINI("generativelanguage.googleapis.com"),
    GROK("api.grok.com");

    val scheme: String get() = "https"
    val port: Int get() = 443
}

enum class HttpMethod { GET, POST }

/** Header name and value prefix of a credential. The transport appends the value last, inside the adapter. */
enum class AuthScheme(val headerName: String, val valuePrefix: String) {
    BEARER("Authorization", "Bearer "),
    GOOGLE_API_KEY("x-goog-api-key", "")
}

/**
 * One closed operation. Only the codecs of this module create it (internal constructor), so a caller cannot pass
 * an arbitrary host, path or header. It holds the credential slot and the credential generation that the owner
 * approved, never the credential value. The transport must refuse it when the slot holds another generation.
 */
class WireRequest internal constructor(
    val host: RemoteHost,
    val method: HttpMethod,
    val path: String,
    val auth: AuthScheme,
    val credential: CredentialSlot,
    val credentialGeneration: Long,
    body: ByteArray?,
    val budget: RemoteBudget
) {
    private val bytes: ByteArray? = body?.copyOf()

    init {
        require(safePath(path))
        require(if (method == HttpMethod.GET) body == null else body != null)
        require((body?.size ?: 0) <= budget.maxRequestBytes)
    }

    val bodySize: Int get() = bytes?.size ?: 0

    /** A copy of the body. Null for GET; empty for the scenario launch POST. */
    fun body(): ByteArray? = bytes?.copyOf()

    val contentType: String? get() = if (bodySize > 0) "application/json" else null

    /**
     * The HTTP/1.1 framing headers (YJ-111 F8), exactly these, in this order:
     * - `Host`: [RemoteHost.authority], without a port (443 is the https default);
     * - `Content-Length`: [bodySize] in decimal, for each POST only (`0` for the scenario launch), never for GET;
     * - `Connection: close`: one request per connection, no keep-alive, no reuse.
     *
     * There is no `User-Agent`, `Transfer-Encoding`, `Expect`, `TE`, `Upgrade`, `Keep-Alive`, `Cookie` or `Proxy-*`
     * header. See [RemoteTransport] for the order of the full head.
     */
    val framingHeaders: List<Pair<String, String>>
        get() = buildList {
            add("Host" to host.authority)
            if (method == HttpMethod.POST) add("Content-Length" to bodySize.toString())
            add("Connection" to "close")
        }

    /**
     * The content headers. Not the framing headers ([framingHeaders]) and not the credential header. No cookies, no
     * compression.
     */
    val fixedHeaders: List<Pair<String, String>>
        get() = buildList {
            add("Accept" to "application/json")
            add("Accept-Encoding" to "identity")
            contentType?.let { add("Content-Type" to it) }
        }

    /**
     * No body content: the body of an AI ask is user text. Square brackets on purpose: the redacted form must not
     * look like a constructor call, because the source policy test refuses constructor calls outside the codecs.
     */
    override fun toString() =
        "WireRequest[$method ${host.authority}$path, auth=${auth.headerName}, slot=$credential, " +
            "generation=$credentialGeneration, body=$bodySize bytes]"

    private companion object {
        fun safePath(path: String): Boolean {
            if (!path.startsWith('/') || path.length > 256) return false
            return path.substring(1).split('/').all { segment ->
                segment.isNotEmpty() && segment != "." && segment != ".." && segment.all { c ->
                    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == ':'
                }
            }
        }
    }
}

/** What one invalidation of a [SendGate] found. */
enum class Revocation {
    /** No request held a permit. */
    NONE,

    /** A permit was revoked before its consume. That request writes nothing and ends as a refusal. */
    REVOKED_BEFORE_SEND,

    /**
     * The permit was already consumed before the invalidation: that request may have been sent. The change does not
     * undo it; the owner must be told that one request under the old state may have reached the provider.
     */
    ALREADY_SENDING
}

/**
 * The permission to send one request. Only [exchange] creates it, through the [SendGate] of the coordinator,
 * immediately before it calls the transport. It holds no request data and no credential.
 */
class SendPermit internal constructor(private val gate: SendGate) {
    /**
     * The send boundary. Call it once, immediately before the first byte of the request. True: the request is
     * committed and may be written; from now on it may have been sent. False: the permit was revoked, released or
     * already used; write nothing.
     */
    fun consume(): Boolean = gate.consume(this)

    /** True when [consume] can no longer succeed. A transport may poll it to stop a connect early. Advisory only. */
    val revoked: Boolean get() = !gate.armed(this)

    override fun toString() = "SendPermit(revoked=$revoked)"
}

/**
 * The send admission of one coordinator. One [AtomicReference] holds the whole state: the admission version, the
 * current permit and its phase. Each operation is one compare-and-set of that reference, so the order of a
 * [consume] and an [invalidate] is the order of their successful compare-and-set. That is the single linearization
 * point between a change of the admission inputs and a send. No lock, no wait, nothing held across a transport call.
 *
 * Rules for the coordinator: read [version] before it reads any admission input (credential state, allowlist,
 * configuration, lifecycle); arm only with that version; call [invalidate] after each change of an input, once the
 * new state is visible to the readers. Then a change and a send are ordered: when [invalidate] returns, no request
 * admitted under the old state can pass its send boundary.
 */
internal class SendGate {
    private enum class Phase { IDLE, ARMED, REVOKED, SENDING }

    /** Immutable: every change is a new instance, compared by identity. */
    private class State(val version: Long, val permit: SendPermit?, val phase: Phase)

    private val state = AtomicReference(State(0, null, Phase.IDLE))

    fun version(): Long = state.get().version

    /** A permit for one request, or null when the version changed after the caller read it, or a permit is open. */
    fun arm(version: Long): SendPermit? {
        val permit = SendPermit(this)
        while (true) {
            val current = state.get()
            if (current.version != version || current.phase != Phase.IDLE) return null
            if (state.compareAndSet(current, State(version, permit, Phase.ARMED))) return permit
        }
    }

    fun consume(permit: SendPermit): Boolean {
        while (true) {
            val current = state.get()
            if (current.permit !== permit || current.phase != Phase.ARMED) return false
            if (state.compareAndSet(current, State(current.version, permit, Phase.SENDING))) return true
        }
    }

    fun armed(permit: SendPermit): Boolean = state.get().let { it.permit === permit && it.phase == Phase.ARMED }

    /** A new version. An armed permit becomes revoked; a consumed one stays committed. */
    fun invalidate(): Revocation {
        while (true) {
            val current = state.get()
            val (phase, found) = when (current.phase) {
                Phase.ARMED -> Phase.REVOKED to Revocation.REVOKED_BEFORE_SEND
                Phase.SENDING -> Phase.SENDING to Revocation.ALREADY_SENDING
                Phase.IDLE, Phase.REVOKED -> current.phase to Revocation.NONE
            }
            if (state.compareAndSet(current, State(current.version + 1, current.permit, phase))) return found
        }
    }

    /**
     * Closes [permit] after the transport returned. True when the permit was consumed, so the request may have been
     * sent. A late [SendPermit.consume] after this call returns false.
     */
    fun release(permit: SendPermit): Boolean {
        while (true) {
            val current = state.get()
            // Not reachable while one coordinator drives its own gate; answer "may have been sent" to stay truthful.
            if (current.permit !== permit) return true
            if (state.compareAndSet(current, State(current.version, null, Phase.IDLE))) return current.phase == Phase.SENDING
        }
    }
}

/**
 * The transport port. This module has no production implementation. A future connected implementation must:
 * use https to [WireRequest.host] on port 443 with the platform hostname and trust checks; speak HTTP/1.1 only;
 * write exactly the head below; add the credential of [WireRequest.credential] only, under
 * [AuthScheme.headerName], as the last step; send at most once (no retry of any kind, no redirect, no cookie, no
 * cache, no proxy override); keep the connect time under [RemoteBudget.connectMillis] and the full attempt under
 * [remainingMillis]; read the body as a stream and stop above [RemoteBudget.maxResponseBytes]; refuse a compressed
 * body; abort when [cancel] turns true; and report [TransportResult.Failure.mayHaveBeenSent] truthfully.
 *
 * The request head (YJ-111 F8), each line ended by CR LF, in this order and nothing else:
 * 1. the request line `<method> <path> HTTP/1.1` with [WireRequest.method] and [WireRequest.path];
 * 2. each pair of [WireRequest.framingHeaders] as `Name: value`, in the given order: `Host`, `Content-Length`
 *    (POST only), `Connection: close`;
 * 3. each pair of [WireRequest.fixedHeaders] as `Name: value`, in the given order;
 * 4. the credential header, last: [AuthScheme.headerName], `: `, [AuthScheme.valuePrefix], then the value;
 * 5. one empty line, then exactly [WireRequest.bodySize] bytes of [WireRequest.body] (none for GET).
 *
 * The transport adds no other header: no `User-Agent`, no `Transfer-Encoding`, no `Expect`, no `Keep-Alive`, no
 * `Cookie`. The credential value occurs once in the head.
 *
 * Before step 1 of the send order, the transport compares the request with its closed route table (host, method,
 * path, auth scheme, slot and body form). On a mismatch it sends nothing and returns
 * `Failure(ROUTE_REFUSED, mayHaveBeenSent = false)`. An answer that is not valid HTTP/1.1 for the framing rules
 * of the transport is `Failure(PROTOCOL, mayHaveBeenSent = true)`; the coordinators keep the may-have-sent warning
 * for it (see [TransportError.PROTOCOL]).
 *
 * Send order (required), for each request:
 * 1. Credential binding, atomic: read the value of [WireRequest.credential] through one store operation that also
 *    compares the stored generation with [WireRequest.credentialGeneration], for example
 *    `valueIfGeneration(slot, expected)`. If the slot is empty, the generation differs or the store is unavailable,
 *    send nothing and return `Failure(CREDENTIAL_CHANGED, mayHaveBeenSent = false)`. Never read the slot first and
 *    compare later; never fall back to the current value.
 * 2. Resolve, connect and complete TLS. No byte of the request yet; a failure here is `mayHaveBeenSent = false`.
 *    The transport may poll [SendPermit.revoked] to stop early.
 * 3. Call [SendPermit.consume] once, immediately before the first byte of the request (request line or first
 *    header frame). If it returns false, write nothing, close the connection and return
 *    `Failure(ADMISSION_REVOKED, mayHaveBeenSent = false)`.
 * 4. Only after true, write the request. From here each failure is `mayHaveBeenSent = true`; [cancel] only stops
 *    the wait. Do not call [SendPermit.consume] after [execute] returned.
 *
 * Steps 1 and 3 are separate atomic operations. A credential replacement between them is stopped at step 3 only
 * when the credential store announces it to the coordinator (see the coordinators); otherwise step 1 alone binds
 * the value to the approved generation at the moment of the read.
 *
 * [exchange] does not trust this order: a [TransportResult.Response] without a successful consume becomes
 * `Failure(ADMISSION_NOT_CONSUMED, mayHaveBeenSent = true)`, and each failure after a successful consume becomes
 * `mayHaveBeenSent = true`.
 */
fun interface RemoteTransport {
    fun execute(request: WireRequest, permit: SendPermit, cancel: CancelSignal, remainingMillis: Long): TransportResult
}

enum class TransportError {
    CONNECT,
    TLS,
    TIMEOUT,
    CONNECTION_LOST,
    BODY_TOO_LARGE,
    REDIRECT_REFUSED,
    COMPRESSED_REFUSED,
    CANCELLED,

    /** The slot no longer holds [WireRequest.credentialGeneration]. Valid only with `mayHaveBeenSent = false`. */
    CREDENTIAL_CHANGED,

    /**
     * The coordinator found its admission version changed before the call, or [SendPermit.consume] returned false.
     * Nothing of the request was written. Valid only with `mayHaveBeenSent = false`.
     */
    ADMISSION_REVOKED,

    /**
     * Set by [exchange], never by a transport: the transport returned an answer without a successful
     * [SendPermit.consume]. It broke the send order, so the request may have been sent and its answer is not used.
     */
    ADMISSION_NOT_CONSUMED,

    /**
     * The request does not match the closed route table of the transport (host, method, path, auth scheme, slot or
     * body form). Nothing was written and no credential was read. Valid only with `mayHaveBeenSent = false`. A
     * transport that breaks this rule is believed where it is worse: after a successful [SendPermit.consume], or
     * with `mayHaveBeenSent = true` without a consume, [exchange] reports `mayHaveBeenSent = true`, and the
     * coordinators treat it as a possible send (scenario `Unknown`, AI `TransportFailure(true)`).
     */
    ROUTE_REFUSED,

    /**
     * The answer is not valid HTTP/1.1 for the framing rules of the transport, for example a bad status line, an
     * interim 1xx answer, conflicting or absent length fields, or a head above its limit. An answer started, so the
     * request may have been sent: normally `mayHaveBeenSent = true`. It is never a success and never retried:
     * - scenario launch POST: `Unknown` (the scenario may have run);
     * - scenario check GET or catalog GET: `MALFORMED_RESPONSE` (a GET has no side effect);
     * - AI ask: `TransportFailure(mayHaveReachedProvider = true)`, which keeps the warning that the provider may have
     *   the text and may charge. Not `ProtocolFailure`: that outcome has no reach flag.
     *
     * With `mayHaveBeenSent = false` and no successful consume (a failure before the send boundary) it is a plain
     * "not sent" failure: scenario `NotSent(TRANSPORT)` or `TRANSPORT`, AI `TransportFailure(false)`.
     */
    PROTOCOL
}

sealed interface TransportResult {
    /** One HTTP answer. [identityEncoding] is false when the server sent a compressed body. */
    class Response(val status: Int, body: ByteArray, val identityEncoding: Boolean = true) : TransportResult {
        private val bytes = body.copyOf()
        val size: Int get() = bytes.size
        fun body(): ByteArray = bytes.copyOf()
        override fun toString() = "Response(status=$status, body=$size bytes)"
    }

    /** No answer. [mayHaveBeenSent] is false only when the request certainly did not leave the device. */
    class Failure(val error: TransportError, val mayHaveBeenSent: Boolean) : TransportResult {
        override fun toString() = "Failure($error, mayHaveBeenSent=$mayHaveBeenSent)"
    }
}

/**
 * One call of [transport] with the checks that do not trust it: cancellation and deadline before the call, one
 * permit armed with [admissionVersion] (the version that the coordinator read before its admission inputs), an
 * exception as an unknown send, the permit as the authority on "may have been sent", and the deadline, size and
 * encoding after the call. Never retries.
 */
internal fun exchange(
    transport: RemoteTransport,
    gate: SendGate,
    admissionVersion: Long,
    request: WireRequest,
    cancel: CancelSignal,
    clock: MonotonicClock,
    deadlineAt: Long
): TransportResult {
    if (cancel.cancelled) return TransportResult.Failure(TransportError.CANCELLED, false)
    val remaining = deadlineAt - clock.nowMillis()
    if (remaining <= 0) return TransportResult.Failure(TransportError.TIMEOUT, false)
    // Null: an input changed after the coordinator read the version. The transport is not called.
    val permit = gate.arm(admissionVersion) ?: return TransportResult.Failure(TransportError.ADMISSION_REVOKED, false)
    var committed = true
    val result = try {
        transport.execute(request, permit, cancel, minOf(remaining, request.budget.totalMillis))
    } catch (_: Exception) {
        TransportResult.Failure(TransportError.CONNECTION_LOST, true)
    } finally {
        committed = gate.release(permit)
    }
    // Never downgrade a "may have been sent"; upgrade it after a consume. An answer without a consume is not used.
    val checked = when (result) {
        is TransportResult.Response ->
            if (committed) result else TransportResult.Failure(TransportError.ADMISSION_NOT_CONSUMED, true)
        is TransportResult.Failure ->
            if (committed && !result.mayHaveBeenSent) TransportResult.Failure(result.error, true) else result
    }
    // Certainly not sent: lateness changes nothing.
    if (checked is TransportResult.Failure && !checked.mayHaveBeenSent) return checked
    // A late answer is dropped: the attempt budget includes DNS, TLS, write, read and parsing.
    if (clock.nowMillis() > deadlineAt) return TransportResult.Failure(TransportError.TIMEOUT, true)
    if (checked is TransportResult.Response) {
        if (checked.size > request.budget.maxResponseBytes) return TransportResult.Failure(TransportError.BODY_TOO_LARGE, true)
        if (!checked.identityEncoding) return TransportResult.Failure(TransportError.COMPRESSED_REFUSED, true)
    }
    return checked
}
