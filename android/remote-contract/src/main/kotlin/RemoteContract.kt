package local.yajarvis.remote

import java.util.concurrent.atomic.AtomicBoolean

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

    /** Every header except the credential header. No cookies, no compression. */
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

/**
 * The transport port. This module has no production implementation. A future connected implementation must:
 * use https to [WireRequest.host] on port 443 with the platform hostname and trust checks; send the method, path
 * and [WireRequest.fixedHeaders] as given; add the credential of [WireRequest.credential] only, under
 * [AuthScheme.headerName], as the last step; send at most once (no retry of any kind, no redirect, no cookie, no
 * cache, no proxy override); keep the connect time under [RemoteBudget.connectMillis] and the full attempt under
 * [remainingMillis]; read the body as a stream and stop above [RemoteBudget.maxResponseBytes]; refuse a compressed
 * body; abort when [cancel] turns true; and report [TransportResult.Failure.mayHaveBeenSent] truthfully.
 *
 * Credential binding (required, atomic): the coordinator checks the approval, the allowlist and the credential
 * generation immediately before the call, but the credential can change between that check and the send. So the
 * transport must read the credential value of [WireRequest.credential] through one atomic store operation that
 * also compares the stored generation with [WireRequest.credentialGeneration], for example
 * `valueIfGeneration(slot, expected)`. If the slot is empty, the generation differs or the store is unavailable,
 * the transport must send nothing and return `Failure(CREDENTIAL_CHANGED, mayHaveBeenSent = false)`. It must
 * never read the slot first and compare later, and never fall back to the current value.
 */
fun interface RemoteTransport {
    fun execute(request: WireRequest, cancel: CancelSignal, remainingMillis: Long): TransportResult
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
    CREDENTIAL_CHANGED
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
 * One call of [transport] with the checks that do not trust it: cancellation and deadline before the call, an
 * exception as an unknown send, and the deadline, size and encoding after the call. Never retries.
 */
internal fun exchange(
    transport: RemoteTransport,
    request: WireRequest,
    cancel: CancelSignal,
    clock: MonotonicClock,
    deadlineAt: Long
): TransportResult {
    if (cancel.cancelled) return TransportResult.Failure(TransportError.CANCELLED, false)
    val remaining = deadlineAt - clock.nowMillis()
    if (remaining <= 0) return TransportResult.Failure(TransportError.TIMEOUT, false)
    val result = try {
        transport.execute(request, cancel, minOf(remaining, request.budget.totalMillis))
    } catch (_: Exception) {
        return TransportResult.Failure(TransportError.CONNECTION_LOST, true)
    }
    // A late answer is dropped: the attempt budget includes DNS, TLS, write, read and parsing.
    if (clock.nowMillis() > deadlineAt) return TransportResult.Failure(TransportError.TIMEOUT, true)
    if (result is TransportResult.Response) {
        if (result.size > request.budget.maxResponseBytes) return TransportResult.Failure(TransportError.BODY_TOO_LARGE, true)
        if (!result.identityEncoding) return TransportResult.Failure(TransportError.COMPRESSED_REFUSED, true)
    }
    return result
}
