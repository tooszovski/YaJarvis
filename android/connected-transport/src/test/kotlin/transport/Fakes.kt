package local.yajarvis.connected.transport

import java.io.ByteArrayOutputStream
import java.io.IOException
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.SendPermit
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.WireRequest

/*
 * Synthetic test doubles. No connection, no DNS, no file, no sleep, no thread. The clock moves only by hand, and the
 * watchdog runs only when a fake step "blocks" and polls it.
 */

/** A synthetic credential: visible ASCII only. It must never appear in a text, a result or a toString. */
const val SECRET_CANARY = "syn-canary-7f3a_KEY.0000"

const val USER_CANARY = "КАНАРЕЙКА-7f3a"

class FakeClock(var now: Long = 50_000L) : MonotonicClock {
    override fun nowMillis(): Long = now
}

/** One poll of the real watchdog loop, run by hand. */
class ManualWatchdog : Watchdog {
    var guard: WatchGuard? = null
        private set
    var started = 0
    var stopped = 0
    var aborts = 0

    override fun start(guard: WatchGuard): AutoCloseable {
        started++
        this.guard = guard
        return AutoCloseable {
            stopped++
            this.guard = null
        }
    }

    /** True when the guard asked to stop and the channel was closed. */
    fun poll(): Boolean {
        val current = guard ?: return false
        if (!current.shouldAbort()) return false
        aborts++
        current.abort()
        return true
    }
}

enum class Step { RESOLVE, CONNECT, HANDSHAKE, WRITE, READ }

/**
 * A scripted channel. [hook] runs at each step, before the step result. A step in [blocking] stands for a call that
 * waits: it polls the watchdog once and fails only when the watchdog closed the channel.
 */
class FakeChannel(private val watchdog: ManualWatchdog, private val log: MutableList<String>) : SecureChannel {
    var hook: (Step) -> Unit = {}
    var blocking: Set<Step> = emptySet()
    var failAt: Step? = null
    var timeoutAt: Step? = null
    var facts = TlsFacts("TLSv1.3", "http/1.1", 2, true)

    /** The answer bytes, read in pieces of at most [readPiece] bytes, after [zeroReads] reads that return 0. */
    var response: ByteArray = ByteArray(0)
    var readPiece = Int.MAX_VALUE
    var zeroReads = 0

    /** The permit of the attempt, to see at each write whether the send boundary was passed. */
    var permit: SendPermit? = null

    val written = ByteArrayOutputStream()
    var writes = 0
    var writesBeforeConsume = 0

    /** The arrays that the transport gave to [write], kept by reference to check the erase. */
    val writeArrays = mutableListOf<ByteArray>()
    val timeouts = mutableMapOf<Step, Long>()
    val readTimeouts = mutableListOf<Long>()
    var served = 0
        private set
    var closes = 0
        private set
    val closed: Boolean get() = closes > 0

    private fun step(step: Step, timeout: Long?) {
        if (log.lastOrNull() != step.name) log += step.name
        timeout?.let { timeouts[step] = it }
        if (closed) throw IOException()
        hook(step)
        if (step in blocking) watchdog.poll()
        if (closed) throw IOException()
        if (timeoutAt == step) throw PhaseTimeoutException()
        if (failAt == step) throw IOException()
    }

    override fun resolve(timeoutMillis: Long) = step(Step.RESOLVE, timeoutMillis)

    override fun connect(timeoutMillis: Long) = step(Step.CONNECT, timeoutMillis)

    override fun handshake(timeoutMillis: Long): TlsFacts {
        step(Step.HANDSHAKE, timeoutMillis)
        return facts
    }

    override fun setReadTimeout(timeoutMillis: Long) {
        readTimeouts += timeoutMillis
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        writes++
        // A permit that is still armed was not consumed: a byte now would be a byte before the send boundary.
        if (permit?.revoked == false) writesBeforeConsume++
        writeArrays += bytes
        step(Step.WRITE, null)
        written.write(bytes, offset, length)
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        step(Step.READ, null)
        if (zeroReads > 0) {
            zeroReads--
            return 0
        }
        if (served >= response.size) return -1
        val n = minOf(length, readPiece, response.size - served)
        System.arraycopy(response, served, target, offset, n)
        served += n
        return n
    }

    override fun close() {
        closes++
        log += "close"
    }
}

class FakeChannels(private val channel: FakeChannel, private val log: MutableList<String>) : SecureChannelFactory {
    val hosts = mutableListOf<RemoteHost>()

    override fun open(host: RemoteHost): SecureChannel {
        hosts += host
        log += "open"
        return channel
    }
}

/** A lease store with one generation per slot. It keeps the target arrays by reference to check the erase. */
class FakeLeases(private val log: MutableList<String>) : CredentialLeases {
    var generation = 7L
    var secret: ByteArray = SECRET_CANARY.toByteArray(Charsets.US_ASCII)
    var onLease: () -> Unit = {}
    var onCopy: () -> Unit = {}
    var throwOnLease = false
    var throwAfterCopy = false
    var errorAfterCopy = false
    val requested = mutableListOf<Pair<CredentialSlot, Long>>()
    var opened = 0
    var closes = 0
    var copies = 0
    val targets = mutableListOf<ByteArray>()

    override fun leaseIfGeneration(slot: CredentialSlot, generation: Long): CredentialLease? {
        requested += slot to generation
        log += "lease"
        onLease()
        if (throwOnLease) throw IllegalStateException()
        if (generation != this.generation) return null
        opened++
        return object : CredentialLease {
            private var done = false

            override fun copyInto(target: ByteArray, offset: Int, maxLength: Int): Int {
                copies++
                log += "copy"
                onCopy()
                targets += target
                if (done || secret.size > maxLength) return -1
                System.arraycopy(secret, 0, target, offset, secret.size)
                if (errorAfterCopy) throw AssertionError("synthetic copy failure")
                if (throwAfterCopy) throw IllegalStateException()
                return secret.size
            }

            override fun close() {
                if (!done) closes++
                done = true
                log += "lease-close"
            }

            override fun toString() = "FakeLease"
        }
    }
}

/** One transport with fakes for one request. */
class Rig(val request: WireRequest) {
    val clock = FakeClock()
    val log = mutableListOf<String>()
    val watchdog = ManualWatchdog()
    val channel = FakeChannel(watchdog, log)
    val channels = FakeChannels(channel, log)
    val leases = FakeLeases(log)
    val gate = ContractAccess.Gate()
    val permit: SendPermit = requireNotNull(gate.arm())
    val cancel = CancelSignal()
    val transport = BoundedTlsTransport(clock, leases, channels, watchdog)

    init {
        leases.generation = request.credentialGeneration
        channel.permit = permit
        channel.response = http("HTTP/1.1 200 OK", listOf("Content-Length: 2"), "{}")
    }

    fun run(remaining: Long = request.budget.totalMillis): TransportResult =
        transport.execute(request, permit, cancel, remaining)

    /** Call once, after [run]: true when the transport consumed the permit. */
    fun consumed(): Boolean = gate.release(permit)

    fun writtenText(): String = channel.written.toByteArray().toString(Charsets.ISO_8859_1)
}

/** An HTTP answer from a status line, header lines and a body, with CR LF line ends. */
fun http(status: String, headers: List<String>, body: String = ""): ByteArray =
    (status + "\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n" + body).toByteArray(Charsets.ISO_8859_1)

fun failure(result: TransportResult): TransportResult.Failure =
    result as? TransportResult.Failure ?: throw AssertionError("expected a failure: $result")

fun response(result: TransportResult): TransportResult.Response =
    result as? TransportResult.Response ?: throw AssertionError("expected a response: $result")

fun allZero(bytes: ByteArray): Boolean = bytes.all { it.toInt() == 0 }

fun occurrences(text: String, part: String): Int {
    var count = 0
    var from = text.indexOf(part)
    while (from >= 0) {
        count++
        from = text.indexOf(part, from + part.length)
    }
    return count
}
