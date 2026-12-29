package local.yajarvis.lan

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.command.MonotonicClock
import local.yajarvis.panel.PanelGate
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** The upper limit of each wait in the concurrency tests. */
const val BOUND_MS = 10_000L

/** A test clock. Only the test moves it. */
class FakeClock(@Volatile var now: Long = 1_000_000L) : MonotonicClock {
    override fun millis(): Long = now
    fun advance(millis: Long) { now += millis }
}

/**
 * Deterministic synthetic entropy: each call gives other bytes than each earlier call (for fewer than 256 calls)
 * and never all zero. Not random; for tests only.
 */
class CounterEntropy : LanEntropy {
    @Volatile
    var calls = 0
    override fun fill(target: ByteArray) {
        val call = ++calls
        for (i in target.indices) target[i] = ((call * 131 + i * 7 + 1) and 0xFF).toByte()
    }
}

/** In-memory [SettingsStore]. [onWrite] runs inside [write] before the write applies, to hold a write open. */
class LanMemoryStore(var text: String? = null) : SettingsStore {
    @Volatile
    var writes = 0
    @Volatile
    var onWrite: (() -> Unit)? = null

    override fun read(): String? = text

    override fun write(text: String): Boolean {
        writes++
        onWrite?.invoke()
        this.text = text
        return true
    }
}

val ALL_KEYS: SettingsAvailability = SettingsAvailability.of(SettingsRegistry.all)

/** A fixed synthetic certificate id (64 hex characters). It is not the fingerprint of a real certificate. */
val CERT_ID: String = "ab".repeat(32)

/** A store whose writes count down [entered] and then wait for [release], at most [BOUND_MS]. */
fun heldStore(entered: CountDownLatch, release: CountDownLatch) = LanMemoryStore().apply {
    onWrite = {
        entered.countDown()
        check(release.await(BOUND_MS, TimeUnit.MILLISECONDS)) { "release timeout" }
    }
}

/** The client side of one paired browser: its cookie and CSRF token as the page holds them. */
class PairedClient(val cookie: String, val csrf: String)

/**
 * One LAN panel on synthetic data: an enabled gate on the synthetic endpoint 192.168.0.10:8443, a request core,
 * a synthetic asset source and request builders with the exact valid headers.
 */
class LanFixture(
    val store: LanMemoryStore = LanMemoryStore(),
    val available: SettingsAvailability = ALL_KEYS,
    val clock: FakeClock = FakeClock(),
    val entropy: LanEntropy = CounterEntropy(),
    enable: Boolean = true
) {
    val repository = SettingsRepository(store)
    val endpoint: LanEndpoint = LanEndpoint.of("192.168.0.10", 8443)!!
    val gate = LanSessionGate(clock, entropy) { PanelGate.openSettings(repository, available) }
    val assets = LanAssetSource { path ->
        when (path) {
            "/index.html" -> LanAsset("text/html", "<!doctype html><title>fixture</title>".toByteArray())
            "/panel.css" -> LanAsset("text/css", "body{}".toByteArray())
            "/panel.js" -> LanAsset("text/javascript", "'use strict';".toByteArray())
            else -> null
        }
    }
    val server = LanPanelServer(gate, assets)

    init {
        if (enable) check(gate.enable(endpoint, CERT_ID) == LanEnableResult.ENABLED)
    }

    val tls: TlsFacts get() = TlsFacts(endpoint, "TLSv1.3", CERT_ID)

    fun connect(): LanConnection = (server.openConnection(tls) as LanConnectionOpen.Opened).connection

    /** One request on a new connection, as the transport gives it with `Connection: close`. */
    fun send(request: LanRequest): LanResponse {
        val connection = connect()
        try {
            return server.handle(connection, request)
        } finally {
            connection.close()
        }
    }

    fun baseHeaders(): MutableList<Pair<String, String>> = mutableListOf("Host" to endpoint.authority)

    fun apiHeaders(cookie: String? = null): MutableList<Pair<String, String>> = baseHeaders().apply {
        add("X-YaJarvis" to "1")
        add("Sec-Fetch-Site" to "same-origin")
        if (cookie != null) add("Cookie" to cookie)
    }

    fun mutationHeaders(body: String, cookie: String? = null, csrf: String? = null): MutableList<Pair<String, String>> =
        apiHeaders(cookie).apply {
            add("Origin" to endpoint.origin)
            add("Content-Type" to "application/json")
            add("Content-Length" to body.toByteArray(Charsets.UTF_8).size.toString())
            if (csrf != null) add(LanPanelServer.CSRF_HEADER to csrf)
        }

    fun request(
        method: String,
        target: String,
        headers: List<Pair<String, String>>,
        body: String? = null,
        version: String = "HTTP/1.1"
    ): LanRequest {
        val now = clock.now
        return LanRequest(method, target, version, headers, body?.toByteArray(Charsets.UTF_8), now, now, now)
    }

    fun get(target: String, cookie: String? = null): LanResponse = send(request("GET", target, apiHeaders(cookie)))

    fun mutate(method: String, target: String, body: String, cookie: String? = null, csrf: String? = null): LanResponse =
        send(request(method, target, mutationHeaders(body, cookie, csrf), body))

    fun putSettings(client: PairedClient, body: String): LanResponse =
        mutate("PUT", "/api/settings", body, client.cookie, client.csrf)

    fun submitCode(code: String): LanResponse = mutate("POST", "/api/pair", "{\"code\":\"$code\"}")

    fun complete(pairCookie: String?): LanResponse = mutate("POST", "/api/pair/complete", "{}", pairCookie)

    fun arm(): PairingCode = (gate.armPairing() as PairingArm.Armed).code

    /** The local approval of the request that the native screen shows now. False when no request waits. */
    fun approve(): Boolean {
        val shown = gate.pendingPairing() ?: return false
        return gate.approvePairing(shown.handle)
    }

    /**
     * Admits one request on a new connection and stops there: the request "pauses" after admission. The test
     * changes the gate and then calls [LanPanelServer.serve] with the ticket. The connection stays open.
     * Internal, because [RequestTicket] is internal: a public function cannot expose it.
     */
    internal fun admit(): RequestTicket = (gate.beginRequest(connect()) as RequestAdmission.Admitted).ticket

    /** The full pairing flow: local arm, code entry, local approval, completion and the CSRF read. */
    fun pair(): PairedClient {
        val code = arm()
        val submitted = submitCode(code.display())
        check(submitted.status == 202) { "submit ${submitted.status} ${submitted.bodyText()}" }
        val pairCookie = cookiePair(submitted, LanPanelServer.PAIR_COOKIE)!!
        check(approve())
        val completed = complete(pairCookie)
        check(completed.status == 200) { "complete ${completed.status} ${completed.bodyText()}" }
        val cookie = cookiePair(completed, LanPanelServer.SESSION_COOKIE)!!
        val session = get("/api/session", cookie)
        check(session.status == 200) { "session ${session.status}" }
        val csrf = session.bodyText().removePrefix("{\"csrf\":\"").removeSuffix("\"}")
        return PairedClient(cookie, csrf)
    }
}

/** The `name=value` pair that a `Set-Cookie` header of [response] sets, or null. A clearing header gives null. */
fun cookiePair(response: LanResponse, name: String): String? =
    response.headers.filter { it.first == "Set-Cookie" && it.second.startsWith("$name=") }
        .map { it.second.substringBefore(';') }
        .firstOrNull { it.length > name.length + 1 }

fun clearsCookie(response: LanResponse, name: String): Boolean =
    response.headers.any { it.first == "Set-Cookie" && it.second.startsWith("$name=;") && it.second.contains("Max-Age=0") }

/** The session id in a `name=value` session cookie pair. */
fun sessionId(client: PairedClient): String = client.cookie.substringAfter('=')

/** A code of the same form that differs from [code]. */
fun wrongCode(code: String): String = code.dropLast(1) + if (code.last() == '0') '1' else '0'

/**
 * One thread of a concurrency test. It keeps its result and each throwable. [start] returns only after the body
 * started. The thread is a daemon, so a blocked thread never holds the test JVM.
 */
class Worker<T>(val name: String, body: () -> T) {
    private val started = CountDownLatch(1)
    private val result = AtomicReference<T?>()
    private val failure = AtomicReference<Throwable?>()
    val thread = Thread({
        started.countDown()
        try {
            result.set(body())
        } catch (t: Throwable) {
            failure.set(t)
        }
    }, name).apply { isDaemon = true }

    fun start() {
        thread.start()
        assertTrue("$name started", started.await(BOUND_MS, TimeUnit.MILLISECONDS))
    }

    fun join() = thread.join(BOUND_MS)

    fun result(): T {
        assertFalse("$name ended", thread.isAlive)
        failure.get()?.let { throw AssertionError("$name failed", it) }
        return result.get() ?: throw AssertionError("$name gave no result")
    }
}
