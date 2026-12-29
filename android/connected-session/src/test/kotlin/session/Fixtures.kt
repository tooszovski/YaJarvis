package local.yajarvis.connected.session

import java.util.zip.CRC32
import local.yajarvis.connected.state.ConnectedStateRepository
import local.yajarvis.connected.state.CredentialStore
import local.yajarvis.connected.state.FloorReservation
import local.yajarvis.connected.state.StageId
import local.yajarvis.connected.transport.CredentialLeases
import local.yajarvis.credential.vault.CredentialVault
import local.yajarvis.credential.vault.DurableFiles
import local.yajarvis.credential.vault.KeyCleanup
import local.yajarvis.credential.vault.ReadResult
import local.yajarvis.credential.vault.SealedBox
import local.yajarvis.credential.vault.SlotCipher
import local.yajarvis.credential.vault.WriteOutcome
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.RemoteTransport
import local.yajarvis.remote.SendPermit
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.WireRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/*
 * Test doubles of :connected-session. Every value is synthetic. No socket, DNS, file, sleep or real credential: the
 * real vault runs over RAM records and a toy cipher, the real repository over the vault, and the workers run only
 * when a test asks them to.
 */

/** Synthetic credentials: visible ASCII in the alphabet of the embedded keyboard. Never in a text or a toString. */
const val TOKEN_CANARY = "y0_synTokenCanary7f3a"
const val NEW_TOKEN_CANARY = "y0_synTokenReplacement9b2c"
const val KEY_CANARY = "sk-synKeyCanary_7f3a.0001"

/** Owner content (not a secret): it must reach exactly the request body and the preview, nothing else. */
const val PROMPT = "Сколько будет два плюс два"
const val ANSWER = "Четыре"

val YANDEX = CredentialSlot.YANDEX_SCENARIO_TOKEN
val OPENAI_KEY = CredentialSlot.OPENAI_OWNER_KEY

val OPEN_GATES = SessionGates(transport = true, vault = true, yandex = true, ai = true)

const val CATALOG_JSON = """{"status":"ok","scenarios":[""" +
    """{"id":"scn-light","name":"Свет","is_active":true},""" +
    """{"id":"scn-fan","name":"Вентилятор","is_active":true},""" +
    """{"id":"scn-tv","name":"Телевизор","is_active":true},""" +
    """{"id":"scn-heat","name":"Обогрев","is_active":true},""" +
    """{"id":"scn-off","name":"Выключено","is_active":false}]}"""

/** The same catalog where scn-light is switched off: the check GET before a launch must stop the POST. */
const val CATALOG_LIGHT_OFF_JSON = """{"status":"ok","scenarios":[""" +
    """{"id":"scn-light","name":"Свет","is_active":false}]}"""

const val LAUNCH_JSON = """{"status":"ok","request_id":"req-1"}"""

val AI_ANSWER_JSON = """{"status":"completed","output":[{"type":"message","role":"assistant",""" +
    """"content":[{"type":"output_text","text":"$ANSWER"}]}]}"""

class FakeClock(start: Long = 100_000L) : MonotonicClock {
    /** Volatile: a race test moves the time on another thread. */
    @Volatile
    var now: Long = start

    override fun nowMillis(): Long = now
}

/**
 * A serial worker that runs only when the test asks. Never runs a task on [submit]. The queue is thread-safe, so a
 * race test can run one task on its own thread while the main thread queues more; it never runs two tasks at once.
 */
class ManualRunner : SerialRunner {
    private val queue = ArrayDeque<Runnable>()

    @Volatile
    var accepting = true
    val pending: Int get() = synchronized(queue) { queue.size }

    override fun submit(task: Runnable): Boolean {
        synchronized(queue) {
            if (!accepting) return false
            queue.addLast(task)
            return true
        }
    }

    fun runNext(): Boolean {
        val task = synchronized(queue) { queue.removeFirstOrNull() } ?: return false
        task.run()
        return true
    }

    fun runAll() {
        var count = 0
        while (runNext()) {
            count += 1
            check(count < 1_000) { "runaway queue" }
        }
    }
}

/** Atomic RAM records with injectable outcomes for the fence and value records. */
class MemoryFiles : DurableFiles {
    private val records = HashMap<String, ByteArray>()

    @Volatile
    var fenceOutcome: WriteOutcome? = null

    @Volatile
    var valueOutcome: WriteOutcome? = null
    val unreadable: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    override fun read(name: String, maxBytes: Int): ReadResult = synchronized(this) {
        if (name in unreadable) return ReadResult.Unreadable
        val bytes = records[name] ?: return ReadResult.Absent
        if (bytes.size > maxBytes) ReadResult.TooLarge else ReadResult.Bytes(bytes.copyOf())
    }

    override fun replace(name: String, bytes: ByteArray): WriteOutcome = synchronized(this) {
        val forced = when {
            name.endsWith(".fence") -> fenceOutcome
            name.endsWith(".value") -> valueOutcome
            else -> null
        }
        when (forced) {
            WriteOutcome.NOT_APPLIED -> WriteOutcome.NOT_APPLIED
            WriteOutcome.UNCERTAIN -> {
                records[name] = bytes.copyOf()
                WriteOutcome.UNCERTAIN
            }
            else -> {
                records[name] = bytes.copyOf()
                WriteOutcome.DURABLE
            }
        }
    }

    fun allBytes(): List<ByteArray> = synchronized(this) { records.values.map { it.copyOf() } }
}

/**
 * A deterministic toy cipher, NOT cryptography: XOR and a CRC tag. One key for each (slot, generation), no reuse,
 * and key deletion below a bound. It counts [open] calls, so a test can see when the vault decrypts.
 */
class ToyCipher : SlotCipher {
    private val keys = HashMap<Pair<CredentialSlot, Long>, Int>()
    private var made = 0

    @Volatile
    var opens = 0
    var destroyThrows = false
    var destroyCalls = 0

    override fun seal(slot: CredentialSlot, generation: Long, aad: ByteArray, plaintext: ByteArray): SealedBox =
        synchronized(this) {
            check((slot to generation) !in keys) { "synthetic key exists" }
            made += 1
            val key = made
            keys[slot to generation] = key
            val iv = ByteArray(IV) { (key + it).toByte() }
            val body = ByteArray(plaintext.size + TAG)
            for (i in plaintext.indices) body[i] = (plaintext[i].toInt() xor mask(key, i)).toByte()
            tag(key, aad, iv, plaintext).copyInto(body, plaintext.size)
            SealedBox(iv, body)
        }

    override fun open(slot: CredentialSlot, generation: Long, aad: ByteArray, iv: ByteArray, body: ByteArray): ByteArray? =
        synchronized(this) {
            opens += 1
            val key = keys[slot to generation] ?: return null
            if (body.size < TAG) return null
            val size = body.size - TAG
            val plain = ByteArray(size) { (body[it].toInt() xor mask(key, it)).toByte() }
            val expected = tag(key, aad, iv, plain)
            for (i in 0 until TAG) {
                if (expected[i] != body[size + i]) {
                    plain.fill(0)
                    return null
                }
            }
            plain
        }

    override fun destroyKeysBelow(slot: CredentialSlot, bound: Long) = synchronized(this) {
        destroyCalls += 1
        if (destroyThrows) throw IllegalStateException("synthetic delete failure")
        keys.keys.removeIf { it.first == slot && it.second < bound }
        Unit
    }

    /** Stands for a key that the platform lost: the next open finds nothing. */
    fun loseKeys(slot: CredentialSlot) = synchronized(this) {
        keys.keys.removeIf { it.first == slot }
        Unit
    }

    private fun mask(key: Int, i: Int): Int = (0x5A + 13 * key + 7 * i) and 0xFF

    private fun tag(key: Int, aad: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val out = ByteArray(TAG)
        for (part in 0 until 4) {
            val crc = CRC32()
            crc.update(part)
            crc.update(key)
            crc.update(aad)
            crc.update(iv)
            crc.update(plain)
            val value = crc.value
            for (b in 0 until 4) out[part * 4 + b] = (value ushr (24 - 8 * b)).toByte()
        }
        return out
    }

    private companion object {
        const val IV = 12
        const val TAG = 16
    }
}

/** The real vault as the repository store, with the worker role of each call. */
internal class RoleRecordingStore(private val inner: CredentialStore) : CredentialStore {
    val calls: MutableList<Pair<String, Role?>> = java.util.Collections.synchronizedList(ArrayList())

    /** A race test pauses here: the first store mutation after the commit admission. */
    @Volatile
    var beforeFence: (() -> Unit)? = null

    /** The number of recorded calls named [what]. */
    fun count(what: String): Int = synchronized(calls) { calls.count { it.first == what } }

    /** Every call of the repository after the load (a read of a stage, a fence, a commit or a discard). */
    fun repositoryCalls(): Int = synchronized(calls) { calls.count { it.first != "load" } }

    override fun loadStatus(): Map<CredentialSlot, CredentialState> = record("load") { inner.loadStatus() }

    override fun reserveFloor(slot: CredentialSlot, generation: Long): FloorReservation =
        record("fence") {
            beforeFence?.invoke()
            inner.reserveFloor(slot, generation)
        }

    override fun holdsStage(stage: StageId): Boolean = record("holds") { inner.holdsStage(stage) }

    override fun commitStaged(stage: StageId, generation: Long): Boolean =
        record("commitStaged") { inner.commitStaged(stage, generation) }

    override fun commit(slot: CredentialSlot, state: CredentialState): Boolean = record("commit") { inner.commit(slot, state) }

    override fun discardStaged(stage: StageId) = record("discard") { inner.discardStaged(stage) }

    override fun provenFloor(slot: CredentialSlot): Long? = record("proof") { inner.provenFloor(slot) }

    private fun <T> record(what: String, block: () -> T): T {
        calls += what to SessionThreads.current()
        return block()
    }
}

/** The real provisioning, with the worker role of each call and the arrays given to [stage] (by reference). */
internal class RecordingProvisioning(private val inner: CredentialProvisioning) : CredentialProvisioning {
    val roles: MutableList<Role?> = java.util.Collections.synchronizedList(ArrayList())
    val secrets: MutableList<CharArray> = java.util.Collections.synchronizedList(ArrayList())
    val stages: MutableList<StageId> = java.util.Collections.synchronizedList(ArrayList())
    var refuseStage = false

    @Volatile
    var discards = 0
    var retries = 0

    /** A synthetic vault failure: each discard call throws after it is counted. */
    @Volatile
    var discardThrows = false

    /** A race test pauses here: the vault holds the stage, and the stage call has not returned yet. */
    @Volatile
    var afterStage: (() -> Unit)? = null

    override fun stage(slot: CredentialSlot, secret: CharArray): StageId? {
        roles += SessionThreads.current()
        secrets += secret
        if (refuseStage) return null
        val stage = inner.stage(slot, secret)?.also { stages += it }
        afterStage?.invoke()
        return stage
    }

    override fun discardAllStages() {
        roles += SessionThreads.current()
        discards += 1
        if (discardThrows) throw IllegalStateException("synthetic discard failure")
        inner.discardAllStages()
    }

    override fun keyCleanup(slot: CredentialSlot): KeyCleanup {
        roles += SessionThreads.current()
        return inner.keyCleanup(slot)
    }

    override fun retryKeyCleanup(slot: CredentialSlot): KeyCleanup {
        roles += SessionThreads.current()
        retries += 1
        return inner.retryKeyCleanup(slot)
    }
}

/** One request that passed its send boundary in [ScriptedTransport]. */
class Sent(val method: HttpMethod, val path: String, val generation: Long, val secret: String, val body: String)

/**
 * The [RemoteTransport] order with the real lease adapter: (1) lease of the exact slot and generation, (2) copy after
 * "TLS" (nothing happens here), (3) one consume immediately before the first byte, (4) "write" (recorded in [sent]) and
 * a scripted answer. Hooks run on the thread of the transport.
 */
internal class ScriptedTransport(private val leases: CredentialLeases) : RemoteTransport {
    val calls: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
    val sent: MutableList<Sent> = java.util.Collections.synchronizedList(ArrayList())
    val roles: MutableList<Role?> = java.util.Collections.synchronizedList(ArrayList())
    var catalog: String = CATALOG_JSON
    var answer: String = AI_ANSWER_JSON
    var status: (WireRequest) -> Int = { 200 }
    var beforeLease: ((WireRequest) -> Unit)? = null
    var beforeConsume: ((WireRequest) -> Unit)? = null
    var afterConsume: ((WireRequest) -> Unit)? = null

    override fun execute(request: WireRequest, permit: SendPermit, cancel: CancelSignal, remainingMillis: Long): TransportResult {
        roles += SessionThreads.current()
        calls += "${request.method} ${request.path}"
        beforeLease?.invoke(request)
        val lease = leases.leaseIfGeneration(request.credential, request.credentialGeneration)
            ?: return TransportResult.Failure(TransportError.CREDENTIAL_CHANGED, mayHaveBeenSent = false)
        val buffer = ByteArray(4096)
        val count = try {
            lease.copyInto(buffer, 0, buffer.size)
        } finally {
            lease.close()
        }
        if (count < 1) return TransportResult.Failure(TransportError.CREDENTIAL_CHANGED, mayHaveBeenSent = false)
        val secret = String(buffer, 0, count, Charsets.US_ASCII)
        buffer.fill(0)
        beforeConsume?.invoke(request)
        if (cancel.cancelled) return TransportResult.Failure(TransportError.CANCELLED, mayHaveBeenSent = false)
        if (!permit.consume()) return TransportResult.Failure(TransportError.ADMISSION_REVOKED, mayHaveBeenSent = false)
        val body = request.body()?.toString(Charsets.UTF_8) ?: ""
        sent += Sent(request.method, request.path, request.credentialGeneration, secret, body)
        afterConsume?.invoke(request)
        if (cancel.cancelled) return TransportResult.Failure(TransportError.CANCELLED, mayHaveBeenSent = true)
        val code = status(request)
        val text = when {
            code != 200 -> "{}"
            request.method == HttpMethod.GET -> catalog
            request.path.startsWith("/v1.0/scenarios/") -> LAUNCH_JSON
            else -> answer
        }
        return TransportResult.Response(code, text.toByteArray(Charsets.UTF_8))
    }

    fun sentPaths(): List<String> = synchronized(sent) { sent.map { "${it.method} ${it.path}" } }
}

/**
 * One process: the real vault, the real repository, the real lease adapter, manual workers and the session. [wire]
 * replaces the scripted transport (for example with the real bounded transport over a canned channel).
 */
internal class Rig(
    val gates: SessionGates = OPEN_GATES,
    start: Boolean = true,
    val files: MemoryFiles = MemoryFiles(),
    wire: ((VaultCredentialLeases, FakeClock) -> RemoteTransport)? = null
) {
    val clock = FakeClock()
    val cipher = ToyCipher()
    val vault = CredentialVault(files, cipher, clock, 7_000L)
    val store = RoleRecordingStore(vault)
    val repository = ConnectedStateRepository(store)
    val provisioning = RecordingProvisioning(VaultProvisioning(vault))
    val health = LeaseHealth()
    val leases = VaultCredentialLeases(vault, repository.credentialStatusSource, health)
    val transport = ScriptedTransport(leases)
    private val bound: RemoteTransport = wire?.invoke(leases, clock) ?: transport
    val writer = ManualRunner()
    val remote = ManualRunner()
    var audioActive = false
    val session = ConnectedSession(
        repository, provisioning, clock, writer, remote, gates, RemoteBinding.Connected(bound),
        AudioActivity { audioActive }, health
    )

    init {
        if (start) {
            session.start()
            writer.runAll()
        }
    }

    fun projection(): SessionProjection = session.projection()

    fun slot(slot: CredentialSlot): CredentialSlotView = projection().credentials.single { it.slot == slot }

    fun state(slot: CredentialSlot): CredentialState = repository.snapshot().credential(slot)

    /** The owner enters [value] for [slot] on the credential screen and saves it (with the replacement step). */
    fun saveCredential(slot: CredentialSlot, value: String) {
        session.enter(SessionScreen.CREDENTIALS)
        accepted(session.beginCredentialEntry(slot))
        accepted(session.acceptEntryNotice())
        for (c in value) accepted(session.typeCredentialChar(c))
        accepted(session.saveCredentialEntry())
        if (projection().entry?.step == EntryStep.CONFIRM_REPLACE) accepted(session.confirmCredentialReplacement())
        writer.runAll()
    }

    /** The owner loads the catalog on the scenario screen: notice, confirmation, one GET. */
    fun loadCatalog(): CatalogView {
        session.enter(SessionScreen.SCENARIOS)
        writer.runAll()
        accepted(session.requestCatalogLoad())
        val notice = checkNotNull(projection().scenarios.catalogNotice)
        accepted(session.confirmCatalogLoad(notice.serial))
        remote.runAll()
        writer.runAll()
        return checkNotNull(projection().scenarios.catalog) { "no catalog: ${projection().scenarios.result}" }
    }

    /** Token, catalog and one binding of the first catalog entry to slot ONE. */
    fun boundScenario() {
        saveCredential(YANDEX, TOKEN_CANARY)
        val catalog = loadCatalog()
        accepted(session.bindScenario(local.yajarvis.remote.scenario.ScenarioSlot.ONE, catalog.serial, 0))
        writer.runAll()
    }

    /** OpenAI key, the reviewed model and consent, on the AI screen. */
    fun readyAi() {
        saveCredential(OPENAI_KEY, KEY_CANARY)
        session.enter(SessionScreen.EXTERNAL_AI)
        writer.runAll()
        val provider = local.yajarvis.remote.ai.AiProvider.OPENAI
        val profile = projection().ai.providers.single { it.provider == provider }.profiles.single()
        accepted(session.selectAiModel(provider, profile.id))
        writer.runAll()
        accepted(session.grantAiConsent(checkNotNull(projection().ai.consent).prompt))
        writer.runAll()
    }
}

fun accepted(ack: ActionAck): OperationTicket? {
    assertTrue("expected Accepted, got $ack", ack is ActionAck.Accepted)
    return (ack as ActionAck.Accepted).ticket
}

fun assertRefused(reason: ActionRefusal, ack: ActionAck) {
    assertTrue("expected Refused($reason), got $ack", ack is ActionAck.Refused)
    assertEquals(reason, (ack as ActionAck.Refused).reason)
}

fun allZero(chars: CharArray): Boolean = chars.all { it == '\u0000' }

/** Every text that the projection can show, plus every toString, for canary scans. */
fun texts(p: SessionProjection): List<String> {
    val out = ArrayList<String>()
    out += p.toString()
    out += listOfNotNull(p.notice, p.warning, p.operation?.toString(), p.operation?.text)
    for (slot in p.credentials) out += listOfNotNull(slot.toString(), slot.statusText, slot.revocationText, slot.host)
    p.entry?.let { out += listOfNotNull(it.toString(), it.noticeText, it.effectText) }
    p.removal?.let { out += listOf(it.toString(), it.effectText) }
    val s = p.scenarios
    out += listOfNotNull(s.toString(), s.statusText, s.result, s.catalogNotice?.text)
    s.card?.let { out += listOf(it.toString(), it.checkText, it.validityText) }
    val a = p.ai
    out += listOfNotNull(a.toString(), a.consent?.text, a.preview?.warning, a.preview?.exactText, a.result?.text)
    return out
}
