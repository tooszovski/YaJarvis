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

/**
 * A status-only store with a scoped lease of a synthetic canary. It follows the rules of [CredentialStore]:
 * - Staged values are RAM-only, one for each slot, each under its own [StageId]. A new stage destroys the older one.
 * - The durable part ([durable] status, committed canaries and [floors]) survives [restart]; the staged part does not.
 * - A commit refuses a generation that is not above the durable floor of its slot. A failed commit first writes a
 *   durable tombstone (STORAGE_UNAVAILABLE at the higher of the floor and the new generation), then fails, so the
 *   old value never leases again and never comes back after a restart.
 */
internal class FakeCredentialStore(private val loaded: Map<CredentialSlot, CredentialState> = emptyMap()) : CredentialStore {
    private val lock = Any()
    private val staged = EnumMap<CredentialSlot, Pair<StageId, String>>(CredentialSlot::class.java)
    private val committed = EnumMap<CredentialSlot, Pair<Long, String>>(CredentialSlot::class.java)
    private val durable = EnumMap<CredentialSlot, CredentialState>(CredentialSlot::class.java)
    private var serial = 0L

    /** Every commit attempt (staged or status), in order, also a refused or failed one. */
    val commits: MutableList<Pair<CredentialSlot, CredentialState>> = Collections.synchronizedList(ArrayList())

    /** Every stage ID that the repository discarded, in order. */
    val discards: MutableList<StageId> = Collections.synchronizedList(ArrayList())

    /**
     * The highest generation that the store holds durably for each slot. It starts with each loaded generation of 0
     * or more. A test sets it for a slot that [loadStatus] reports with an unknown floor (the hidden real floor).
     */
    val floors: MutableMap<CredentialSlot, Long> =
        Collections.synchronizedMap(EnumMap<CredentialSlot, Long>(CredentialSlot::class.java))

    /** What [provenFloor] returns for each slot. Empty: the store has no proof. */
    val provenFloors: MutableMap<CredentialSlot, Long> =
        Collections.synchronizedMap(EnumMap<CredentialSlot, Long>(CredentialSlot::class.java))

    @Volatile
    var loadFails = false

    @Volatile
    var commitFails = false

    /** The commit throws after a partial write, as an I/O failure of a real store would. */
    @Volatile
    var commitThrows = false

    @Volatile
    var provenFloorThrows = false

    /** Runs at the start of each commit, on the writer thread, before the store lock. A barrier for race tests. */
    @Volatile
    var onCommit: ((CredentialSlot, CredentialState) -> Unit)? = null

    init {
        for ((slot, state) in loaded) {
            durable[slot] = state
            if (state.generation >= 0) floors[slot] = state.generation
        }
    }

    /**
     * Stands for provisioning: the value waits in the store under a new [StageId] until the repository commits
     * exactly that stage. An older stage of the slot is destroyed.
     */
    fun stage(slot: CredentialSlot, canary: String): StageId = synchronized(lock) {
        val id = StageId(slot, ++serial)
        staged[slot] = id to canary
        id
    }

    /** The stage ID that the slot holds now, or null. */
    fun stagedId(slot: CredentialSlot): StageId? = synchronized(lock) { staged[slot]?.first }

    /**
     * A process death now: a new store over the same durable state. Every staged value is gone, as in a new process.
     * The new store reports its durable status, with the corrupt entries of the old report that no commit replaced.
     */
    fun restart(): FakeCredentialStore = synchronized(lock) {
        val report = LinkedHashMap<CredentialSlot, CredentialState>(loaded)
        report.putAll(durable)
        FakeCredentialStore(report).also { next ->
            // A stage ID of the dead process never matches a stage of the new one.
            next.serial = serial
            next.committed.putAll(committed)
            next.floors.clear()
            next.floors.putAll(floors)
            next.provenFloors.putAll(provenFloors)
        }
    }

    override fun loadStatus(): Map<CredentialSlot, CredentialState> {
        if (loadFails) throw IllegalStateException("synthetic load failure")
        return loaded
    }

    override fun holdsStage(stage: StageId): Boolean = synchronized(lock) { staged[stage.slot]?.first == stage }

    override fun commitStaged(stage: StageId, generation: Long): Boolean {
        val slot = stage.slot
        onCommit?.invoke(slot, CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, generation))
        return synchronized(lock) {
            commits += slot to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, generation)
            // After this call no staged value of the slot remains, whatever the result.
            val held = staged.remove(slot)
            if (commitThrows) {
                tombstone(slot, generation)
                throw IllegalStateException("synthetic commit failure")
            }
            // Only the value of exactly this stage may be committed; another stage of the slot is not.
            val canary = held?.takeIf { it.first == stage }?.second
            if (commitFails || belowFloor(slot, generation) || canary == null) {
                tombstone(slot, generation)
                return@synchronized false
            }
            committed[slot] = generation to canary
            durable[slot] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, generation)
            floors[slot] = generation
            true
        }
    }

    override fun commit(slot: CredentialSlot, state: CredentialState): Boolean {
        onCommit?.invoke(slot, state)
        return synchronized(lock) {
            commits += slot to state
            when {
                commitThrows -> {
                    tombstone(slot, state.generation)
                    throw IllegalStateException("synthetic commit failure")
                }
                state.status == CredentialStatus.CONFIGURED_UNVERIFIED -> throw AssertionError("a value commit needs a stage")
                commitFails || belowFloor(slot, state.generation) -> {
                    tombstone(slot, state.generation)
                    false
                }
                else -> {
                    committed.remove(slot)
                    durable[slot] = state
                    floors[slot] = state.generation
                    true
                }
            }
        }
    }

    override fun discardStaged(stage: StageId) {
        synchronized(lock) {
            discards += stage
            if (staged[stage.slot]?.first == stage) staged.remove(stage.slot)
        }
    }

    override fun provenFloor(slot: CredentialSlot): Long? {
        if (provenFloorThrows) throw IllegalStateException("synthetic proof failure")
        return provenFloors[slot]
    }

    /** Under [lock]. */
    private fun belowFloor(slot: CredentialSlot, generation: Long): Boolean {
        val floor = floors[slot] ?: return false
        return generation <= floor
    }

    /** Under [lock]. A partial write: the old value is unusable, is never offered again and never comes back. */
    private fun tombstone(slot: CredentialSlot, generation: Long) {
        committed.remove(slot)
        val floor = maxOf(floors[slot] ?: 0L, generation)
        floors[slot] = floor
        durable[slot] = CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, floor)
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
