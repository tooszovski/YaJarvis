package local.yajarvis.connected.state

import java.util.Collections
import java.util.EnumMap
import java.util.EnumSet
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
 * - YJ-172 (F6): the durable part has two separate records for each slot, the floor ([floors]) and the value
 *   ([durable] status and committed canaries). Both survive [restart]; the staged part does not.
 * - [reserveFloor] writes the floor first. A commit writes only at exactly the reserved floor. A failed or thrown
 *   commit leaves the value record as it was: the floor alone makes the old value unusable, in this process and
 *   after a restart, as in the real vault.
 * - [restart] reports each slot as the real vault does: the value record when its generation equals the floor,
 *   otherwise STORAGE_UNAVAILABLE at the floor.
 * - An uncertain reservation blocks every lease and write of the slot in this process. [uncertainFenceLands] tells
 *   whether that floor reached the durable part.
 */
internal class FakeCredentialStore(private val loaded: Map<CredentialSlot, CredentialState> = emptyMap()) : CredentialStore {
    private val lock = Any()
    private val staged = EnumMap<CredentialSlot, Pair<StageId, String>>(CredentialSlot::class.java)
    private val committed = EnumMap<CredentialSlot, Pair<Long, String>>(CredentialSlot::class.java)
    private val durable = EnumMap<CredentialSlot, CredentialState>(CredentialSlot::class.java)

    /** Slots with a durable floor record. A slot loaded with an unknown floor has none until a reservation lands. */
    private val fenced = EnumSet.noneOf(CredentialSlot::class.java)

    /** Slots that an uncertain reservation hit in this process. */
    private val poisoned = EnumSet.noneOf(CredentialSlot::class.java)
    private var serial = 0L

    /** Every commit attempt (staged or status), in order, also a refused or failed one. */
    val commits: MutableList<Pair<CredentialSlot, CredentialState>> = Collections.synchronizedList(ArrayList())

    /** Every floor reservation attempt (slot, generation), in order, also a refused or failed one. */
    val fences: MutableList<Pair<CredentialSlot, Long>> = Collections.synchronizedList(ArrayList())

    /** Every stage ID that the repository discarded, in order. */
    val discards: MutableList<StageId> = Collections.synchronizedList(ArrayList())

    /** Every slot for which the repository asked [provenFloor], in order. */
    val proofRequests: MutableList<CredentialSlot> = Collections.synchronizedList(ArrayList())

    /**
     * The durable floor record of each slot. It starts with each loaded generation of 0 or more. A test sets it for
     * a slot that [loadStatus] reports with an unknown floor (the hidden real floor).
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

    /** The commit throws, as an I/O failure of a real store would. The value record stays as it was. */
    @Volatile
    var commitThrows = false

    @Volatile
    var provenFloorThrows = false

    /** A forced reservation result. Null: the normal path ([FloorReservation.DURABLE] above the floor). */
    @Volatile
    var fenceResult: FloorReservation? = null

    /** The reservation throws. It counts as uncertain. */
    @Volatile
    var fenceThrows = false

    /** For an uncertain or thrown reservation: true when the new floor still reached the durable part. */
    @Volatile
    var uncertainFenceLands = true

    /** Runs at the start of each reservation, on the writer thread, before the store lock. */
    @Volatile
    var onFence: ((CredentialSlot, Long) -> Unit)? = null

    /** Runs at the start of each commit, on the writer thread, before the store lock. A barrier for race tests. */
    @Volatile
    var onCommit: ((CredentialSlot, CredentialState) -> Unit)? = null

    init {
        for ((slot, state) in loaded) {
            durable[slot] = state
            if (state.generation >= 0) {
                floors[slot] = state.generation
                fenced += slot
            }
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
     * A process death now: a new store over the same durable state. Every staged value is gone, as in a new process,
     * and the uncertain marks of the dead process are gone too. The new store reports each slot as the real vault
     * does (see the class comment). A slot with an unknown floor and no durable floor record keeps its old report.
     */
    fun restart(): FakeCredentialStore = synchronized(lock) {
        val report = LinkedHashMap<CredentialSlot, CredentialState>()
        for (slot in CredentialSlot.entries) {
            if (slot in fenced) {
                val floor = floors.getValue(slot)
                val value = durable[slot]
                report[slot] = if (value != null && value.generation == floor) value
                else CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, floor)
            } else {
                loaded[slot]?.let { report[slot] = it }
            }
        }
        FakeCredentialStore(report).also { next ->
            // A stage ID of the dead process never matches a stage of the new one.
            next.serial = serial
            next.committed.putAll(committed)
            next.floors.putAll(floors)
            next.provenFloors.putAll(provenFloors)
        }
    }

    override fun loadStatus(): Map<CredentialSlot, CredentialState> {
        if (loadFails) throw IllegalStateException("synthetic load failure")
        return loaded
    }

    override fun reserveFloor(slot: CredentialSlot, generation: Long): FloorReservation {
        onFence?.invoke(slot, generation)
        return synchronized(lock) {
            fences += slot to generation
            val floor = floors[slot]
            when {
                slot in poisoned -> throw AssertionError("a write to an uncertain slot")
                floor != null && generation <= floor -> FloorReservation.NOT_WRITTEN
                fenceThrows -> {
                    uncertain(slot, generation)
                    throw IllegalStateException("synthetic fence failure")
                }
                fenceResult == FloorReservation.NOT_WRITTEN -> FloorReservation.NOT_WRITTEN
                fenceResult == FloorReservation.UNCERTAIN -> {
                    uncertain(slot, generation)
                    FloorReservation.UNCERTAIN
                }
                else -> {
                    floors[slot] = generation
                    fenced += slot
                    FloorReservation.DURABLE
                }
            }
        }
    }

    override fun holdsStage(stage: StageId): Boolean = synchronized(lock) { staged[stage.slot]?.first == stage }

    override fun commitStaged(stage: StageId, generation: Long): Boolean {
        val slot = stage.slot
        onCommit?.invoke(slot, CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, generation))
        return synchronized(lock) {
            commits += slot to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, generation)
            // After this call no staged value of the slot remains, whatever the result.
            val held = staged.remove(slot)
            if (commitThrows) throw IllegalStateException("synthetic commit failure")
            // Only the value of exactly this stage may be committed; another stage of the slot is not.
            val canary = held?.takeIf { it.first == stage }?.second
            if (commitFails || !reserved(slot, generation) || canary == null) return@synchronized false
            committed[slot] = generation to canary
            durable[slot] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, generation)
            true
        }
    }

    override fun commit(slot: CredentialSlot, state: CredentialState): Boolean {
        onCommit?.invoke(slot, state)
        return synchronized(lock) {
            commits += slot to state
            when {
                commitThrows -> throw IllegalStateException("synthetic commit failure")
                state.status == CredentialStatus.CONFIGURED_UNVERIFIED -> throw AssertionError("a value commit needs a stage")
                commitFails || !reserved(slot, state.generation) -> false
                else -> {
                    committed.remove(slot)
                    durable[slot] = state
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
        proofRequests += slot
        if (provenFloorThrows) throw IllegalStateException("synthetic proof failure")
        return synchronized(lock) { if (slot in poisoned) null else provenFloors[slot] }
    }

    /** Under [lock]. A commit is valid only at exactly the durable floor of a slot that is not uncertain. */
    private fun reserved(slot: CredentialSlot, generation: Long): Boolean =
        slot !in poisoned && slot in fenced && floors[slot] == generation

    /** Under [lock]. The result of the floor write is unknown in this process. */
    private fun uncertain(slot: CredentialSlot, generation: Long) {
        poisoned += slot
        if (uncertainFenceLands) {
            floors[slot] = generation
            fenced += slot
        }
    }

    /**
     * The atomic value-if-generation read of the transport contract: one store operation compares and leases. Only
     * the value record at exactly the durable floor, never for an uncertain slot.
     */
    fun leaseIfGeneration(slot: CredentialSlot, generation: Long): FakeLease? = synchronized(lock) {
        val held = committed[slot]
        when {
            held == null || held.first != generation -> null
            slot in poisoned || slot !in fenced || floors[slot] != generation -> null
            else -> FakeLease(held.second.toCharArray())
        }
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
