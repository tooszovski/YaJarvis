package local.yajarvis.remote

/** A test clock. Tests move [now] by hand. */
class FakeClock(var now: Long = 10_000L) : MonotonicClock {
    override fun nowMillis() = now
}

/**
 * A test-only transport. It records each request and answers with [reply]. It opens no connection and reads no
 * credential. It exists only in test sources.
 */
class RecordingTransport(var reply: (WireRequest, CancelSignal) -> TransportResult) : RemoteTransport {
    val requests = mutableListOf<WireRequest>()
    val remaining = mutableListOf<Long>()

    override fun execute(request: WireRequest, cancel: CancelSignal, remainingMillis: Long): TransportResult {
        requests += request
        remaining += remainingMillis
        return reply(request, cancel)
    }
}

fun response(status: Int, json: String) = TransportResult.Response(status, json.toByteArray(Charsets.UTF_8))

fun bodyText(request: WireRequest): String? = request.body()?.toString(Charsets.UTF_8)

/** Synthetic canaries. A test fails if one of them appears in a toString, a message or a status text. */
const val USER_CANARY = "КАНАРЕЙКА-ТЕКСТ-7f3a"
const val CREDENTIAL_CANARY = "sk-synthetic-canary-0000"
