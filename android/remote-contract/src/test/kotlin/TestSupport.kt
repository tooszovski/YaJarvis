package local.yajarvis.remote

/** A test clock. Tests move [now] by hand. [onRead] runs at each read, so a test can act at a known read. */
class FakeClock(var now: Long = 10_000L) : MonotonicClock {
    var onRead: () -> Unit = {}

    override fun nowMillis(): Long {
        onRead()
        return now
    }
}

/**
 * A test-only transport. It opens no connection and reads no credential. It exists only in test sources. It follows
 * the send order of [RemoteTransport]: [beforeSend] stands for the atomic credential read, connect and TLS; then
 * the permit is consumed at the send boundary; only then [reply] runs, as the answer of a request that left.
 */
class RecordingTransport(var reply: (WireRequest, CancelSignal) -> TransportResult) : RemoteTransport {
    /** Every request that reached the transport, sent or not. */
    val requests = mutableListOf<WireRequest>()
    val remaining = mutableListOf<Long>()

    /** Requests whose permit was consumed: from the send boundary on, they may have left the device. */
    val sent = mutableListOf<WireRequest>()

    /**
     * Runs before the consume. A non-null result ends the attempt there and must have `mayHaveBeenSent = false`.
     * A test also uses it as a barrier: it changes state after the last coordinator check and before the boundary.
     */
    var beforeSend: (WireRequest, CancelSignal) -> TransportResult? = { _, _ -> null }

    override fun execute(request: WireRequest, permit: SendPermit, cancel: CancelSignal, remainingMillis: Long): TransportResult {
        requests += request
        remaining += remainingMillis
        beforeSend(request, cancel)?.let { return it }
        if (!permit.consume()) return TransportResult.Failure(TransportError.ADMISSION_REVOKED, mayHaveBeenSent = false)
        sent += request
        return reply(request, cancel)
    }
}

fun response(status: Int, json: String) = TransportResult.Response(status, json.toByteArray(Charsets.UTF_8))

fun bodyText(request: WireRequest): String? = request.body()?.toString(Charsets.UTF_8)

/** Synthetic canaries. A test fails if one of them appears in a toString, a message or a status text. */
const val USER_CANARY = "КАНАРЕЙКА-ТЕКСТ-7f3a"
const val CREDENTIAL_CANARY = "sk-synthetic-canary-0000"
