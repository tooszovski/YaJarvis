package local.yajarvis.connected.state

import java.util.Collections
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RemoteTransport
import local.yajarvis.remote.SendPermit
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.WireRequest

/*
 * Test doubles. Every value is synthetic: a "canary" string stands for a staged secret. No real token, key, host,
 * socket or file is used. The doubles exist only in the test sources.
 */

/** A status-only store with a scoped lease of a synthetic canary. */
internal class FakeCredentialStore(private val loaded: Map<CredentialSlot, CredentialState> = emptyMap()) : CredentialStore {
    private val lock = Any()
    private val staged = EnumMap<CredentialSlot, String>(CredentialSlot::class.java)
    private val committed = EnumMap<CredentialSlot, Pair<Long, String>>(CredentialSlot::class.java)
    val commits: MutableList<Pair<CredentialSlot, CredentialState>> = Collections.synchronizedList(ArrayList())

    @Volatile
    var loadFails = false

    @Volatile
    var commitFails = false

    /** The commit throws after a partial write, as an I/O failure of a real store would. */
    @Volatile
    var commitThrows = false

    /** Runs at the start of each commit, on the writer thread, before the store lock. A barrier for race tests. */
    @Volatile
    var onCommit: ((CredentialSlot, CredentialState) -> Unit)? = null

    /** Stands for provisioning: the value waits in the store until the repository commits a generation for it. */
    fun stage(slot: CredentialSlot, canary: String) {
        synchronized(lock) { staged[slot] = canary }
    }

    override fun loadStatus(): Map<CredentialSlot, CredentialState> {
        if (loadFails) throw IllegalStateException("synthetic load failure")
        return loaded
    }

    override fun commit(slot: CredentialSlot, state: CredentialState): Boolean {
        onCommit?.invoke(slot, state)
        return commitLocked(slot, state)
    }

    private fun commitLocked(slot: CredentialSlot, state: CredentialState): Boolean = synchronized(lock) {
        commits += slot to state
        if (commitThrows) {
            committed.remove(slot)
            staged.remove(slot)
            throw IllegalStateException("synthetic commit failure")
        }
        if (commitFails) {
            // A partial write: the old value is unusable and is never offered again.
            committed.remove(slot)
            staged.remove(slot)
            return false
        }
        if (state.status == CredentialStatus.CONFIGURED_UNVERIFIED) {
            val canary = staged.remove(slot) ?: return false
            committed[slot] = state.generation to canary
        } else {
            committed.remove(slot)
        }
        true
    }

    /** The atomic value-if-generation read of the transport contract: one store operation compares and leases. */
    fun leaseIfGeneration(slot: CredentialSlot, generation: Long): FakeLease? = synchronized(lock) {
        val held = committed[slot]
        if (held == null || held.first != generation) null else FakeLease(held.second.toCharArray())
    }
}

/** A scoped lease. [close] overwrites its own copy. [toString] never shows the value. */
internal class FakeLease(private val chars: CharArray) : AutoCloseable {
    fun reveal(): String = String(chars)
    override fun close() = chars.fill('\u0000')
    override fun toString() = "FakeLease"
}

internal enum class Point { BEFORE_LEASE, BEFORE_CONSUME, AFTER_CONSUME }

/** One request that passed its send boundary in the fake transport. [canary] shows which value would have gone. */
internal class Sent(val method: HttpMethod, val path: String, val generation: Long, val canary: String)

/**
 * The Yandex side of the [RemoteTransport] order: (1) atomic lease for the approved generation, (2) "connect and TLS"
 * (nothing happens here), (3) one consume immediately before the first request byte, (4) "write" (recorded in [sent])
 * and a synthetic answer. A hook runs once at a [Point] for a method, on the thread of the transport.
 */
internal class FakeYandexTransport(private val store: FakeCredentialStore) : RemoteTransport {
    val sent: MutableList<Sent> = Collections.synchronizedList(ArrayList())
    private val hooks = ConcurrentHashMap<Pair<Point, HttpMethod>, () -> Unit>()
    private val statuses = ConcurrentHashMap<HttpMethod, Int>()

    fun at(point: Point, method: HttpMethod, action: () -> Unit) {
        hooks[point to method] = action
    }

    /** From now on, each request of [method] that passes its send boundary gets [status]. Not 200: an empty body. */
    fun answer(method: HttpMethod, status: Int) {
        statuses[method] = status
    }

    fun sentMethods(): List<HttpMethod> = synchronized(sent) { sent.map { it.method } }

    override fun execute(request: WireRequest, permit: SendPermit, cancel: CancelSignal, remainingMillis: Long): TransportResult {
        fire(Point.BEFORE_LEASE, request.method)
        val lease = store.leaseIfGeneration(request.credential, request.credentialGeneration)
            ?: return TransportResult.Failure(TransportError.CREDENTIAL_CHANGED, mayHaveBeenSent = false)
        return lease.use {
            fire(Point.BEFORE_CONSUME, request.method)
            if (!permit.consume()) return TransportResult.Failure(TransportError.ADMISSION_REVOKED, mayHaveBeenSent = false)
            sent += Sent(request.method, request.path, request.credentialGeneration, it.reveal())
            fire(Point.AFTER_CONSUME, request.method)
            val status = statuses[request.method] ?: 200
            val body = when {
                status != 200 -> "{}"
                request.method == HttpMethod.GET -> CATALOG
                else -> LAUNCH
            }
            TransportResult.Response(status, body.toByteArray(Charsets.UTF_8))
        }
    }

    private fun fire(point: Point, method: HttpMethod) {
        hooks.remove(point to method)?.invoke()
    }

    companion object {
        const val CATALOG = """{"status":"ok","scenarios":[""" +
            """{"id":"scn-light","name":"Light","is_active":true},""" +
            """{"id":"scn-fan","name":"Fan","is_active":true}]}"""
        const val LAUNCH = """{"status":"ok","request_id":"req-1"}"""
    }
}
