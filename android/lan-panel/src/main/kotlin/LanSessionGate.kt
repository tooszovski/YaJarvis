package local.yajarvis.lan

import local.yajarvis.command.MonotonicClock
import local.yajarvis.panel.PanelSettingsContract
import local.yajarvis.panel.SettingsOpen

/**
 * Entropy port. [fill] writes unpredictable bytes into each position of `target`. The app passes a
 * cryptographically strong source of the platform. The gate refuses all-zero output, output that repeats a live
 * secret, and each exception (fail closed). Tests pass a deterministic fixture.
 */
fun interface LanEntropy {
    fun fill(target: ByteArray)
}

/**
 * The one local address and port that the listener binds. Only a private IPv4 address (10/8, 172.16/12,
 * 192.168/16) in strict dotted decimal form, and a port from 1024 to 65535. No wildcard, loopback, link-local,
 * public or IPv6 address and no host name: IPv6 is out of the 0.6 scope, so it is never exposed.
 */
class LanEndpoint private constructor(val address: String, val port: Int) {
    /** The exact `Host` value of each valid request. */
    val authority: String get() = "$address:$port"

    /** The exact `Origin` value of each valid mutation. */
    val origin: String get() = "https://$authority"

    override fun equals(other: Any?): Boolean = other is LanEndpoint && other.address == address && other.port == port

    override fun hashCode(): Int = address.hashCode() * 31 + port

    override fun toString(): String = "LanEndpoint($authority)"

    companion object {
        fun of(address: String, port: Int): LanEndpoint? {
            if (port !in 1024..65535) return null
            val parts = address.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for ((index, part) in parts.withIndex()) {
                if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
                if (part.length > 1 && part[0] == '0') return null
                val value = part.toInt()
                if (value > 255) return null
                octets[index] = value
            }
            val isPrivate = octets[0] == 10 ||
                (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 192 && octets[1] == 168)
            return if (isPrivate) LanEndpoint(address, port) else null
        }
    }
}

enum class LanEnableResult { ENABLED, ALREADY_ENABLED, INVALID_CERTIFICATE }

/** Why the gate stopped. Each stop revokes all sessions; no stop reopens by itself. */
enum class LanStopReason { LOCAL_DISABLE, LEFT_FOREGROUND, INTERFACE_CHANGED, CERTIFICATE_CHANGED, PROCESS_STOP }

/** Why the gate refused to open a pairing window. */
enum class LanRefusal { DISABLED, SESSION_LIMIT, ENTROPY_FAILED }

/** The one-use pairing code. Only the native screen shows [display]. The text form never holds the digits. */
class PairingCode internal constructor(private val digits: String) {
    fun display(): String = digits

    override fun toString(): String = "PairingCode(redacted)"
}

/** Result of [LanSessionGate.armPairing]. */
sealed interface PairingArm {
    class Armed internal constructor(val code: PairingCode, val expiresAtMillis: Long) : PairingArm {
        override fun toString(): String = "Armed(expiresAtMillis=$expiresAtMillis)"
    }

    data class Refused(val reason: LanRefusal) : PairingArm
}

/**
 * The opaque handle of one pending browser request, for the local [LanSessionGate.approvePairing] and
 * [LanSessionGate.denyPairing] actions. It is bound to the exact gate generation, the exact pairing window and the
 * exact pending request that [LanSessionGate.pendingPairing] showed. The gate refuses it after the window expiry,
 * a re-arm, a disable (also after a new enable), a deny and the session issue. Each new pending request gets a
 * new handle, so an approval that the owner gave for one browser never approves another browser. It holds no
 * secret and has no public value.
 */
class PairingHandle internal constructor(
    internal val generation: Long,
    internal val window: Long,
    internal val pending: Long,
    internal val expiresAt: Long
) {
    override fun toString(): String = "PairingHandle"
}

/**
 * The browser request that waits for local approval. [match] is a short check text that the browser page and the
 * native screen both show, so the owner approves the right browser. It is not a secret and not the code. The
 * native screen passes [handle] (not a new read of the gate) to approve or deny exactly this request.
 */
class PendingPairing internal constructor(
    val match: String,
    val approved: Boolean,
    val expiresAtMillis: Long,
    val handle: PairingHandle
) {
    override fun toString(): String = "PendingPairing(match=$match, approved=$approved, expiresAtMillis=$expiresAtMillis)"
}

/** A live session as the native screen shows it. [handle] is a local number, not a secret. */
data class LanSessionInfo(val handle: Long, val createdAtMillis: Long, val lastUsedAtMillis: Long)

/**
 * TLS boundary port. The TLS adapter (not in this module) creates one value after a completed handshake on an
 * accepted connection: the local endpoint that accepted it, the negotiated protocol name and the id (lowercase
 * hex SHA-256 fingerprint) of the server certificate that it presented. This module cannot check these facts. It
 * only compares them with the enabled configuration. A value never proves that real TLS ran.
 */
class TlsFacts(val endpoint: LanEndpoint, val protocol: String, val certificateId: String) {
    override fun toString(): String = "TlsFacts($endpoint, $protocol)"
}

enum class LanConnectionRefusal { DISABLED, WRONG_ENDPOINT, TLS_PROTOCOL, WRONG_CERTIFICATE, CONNECTION_LIMIT }

sealed interface LanConnectionOpen {
    class Opened internal constructor(val connection: LanConnection) : LanConnectionOpen

    data class Refused(val reason: LanConnectionRefusal) : LanConnectionOpen
}

/**
 * One admitted connection of one gate generation. It serves one request only (each response closes it). The
 * transport calls [close] when the connection ends, also after an error. [close] is idempotent.
 */
class LanConnection internal constructor(
    internal val gate: LanSessionGate,
    internal val generation: Long,
    val endpoint: LanEndpoint,
    val id: Long
) {
    /** Changed only under the gate lock. */
    @Volatile
    internal var used = false

    /** Changed only under the gate lock. */
    @Volatile
    internal var closed = false

    val isClosed: Boolean get() = closed

    fun close() = gate.release(this)

    override fun toString(): String = "LanConnection($id)"
}

/** A refusal of the gate, with its fixed answer. */
internal enum class LanDenial(val status: Int, val code: String) {
    LAN_CLOSED(503, "lan_closed"),
    CONNECTION_USED(400, "connection_used"),
    RATE_LIMITED(429, "rate_limited"),
    UNAUTHORIZED(401, "unauthorized"),
    BAD_CSRF(403, "bad_csrf"),
    MUTATION_RATE(429, "mutation_rate"),
    MUTATION_BUSY(429, "mutation_busy"),
    SESSION_BUSY(429, "session_busy"),
    REVOKED(410, "revoked"),
    PAIRING_CLOSED(403, "pairing_closed"),
    PAIRING_FAILED(403, "pairing_failed"),
    PAIRING_LOCKED(403, "pairing_locked"),
    PAIRING_BUSY(409, "pairing_busy"),
    SESSION_LIMIT(409, "session_limit"),
    ENTROPY_FAILED(503, "entropy_failed"),
    SETTINGS_UNAVAILABLE(503, "settings_unavailable")
}

/**
 * One admitted request. It records the gate generation and the pairing window (serial, 0 for none) at the time of
 * admission. Each gate operation of the request compares them with the current state under the gate lock, before
 * it reads or changes a window or a session.
 */
internal class RequestTicket(val connection: LanConnection, val generation: Long, val windowSerial: Long)

internal sealed interface RequestAdmission {
    class Admitted(val ticket: RequestTicket) : RequestAdmission
    class Denied(val denial: LanDenial) : RequestAdmission
}

internal sealed interface PairSubmit {
    class Accepted(val token: String, val match: String) : PairSubmit
    class Denied(val denial: LanDenial) : PairSubmit
}

internal sealed interface PairComplete {
    object Pending : PairComplete
    class Issued(val sessionId: String) : PairComplete
    class Denied(val denial: LanDenial) : PairComplete
}

internal sealed interface Admission {
    /** [ticket] is the contract reservation; null for the CSRF read and for logout, which do not call the contract. */
    class Granted(val session: LiveSession, val ticket: ContractTicket?) : Admission
    class Denied(val denial: LanDenial) : Admission
}

/**
 * A reservation of the settings contract of [session]: a read, or a write ([write]) that also holds the one
 * settings mutation slot of the gate. Only the holder releases it, with [LanSessionGate.endContract], in `finally`.
 */
internal class ContractTicket(val session: LiveSession, val write: Boolean)

/** A live session. All fields change only under the gate lock. The text form holds no secret. */
internal class LiveSession(
    val handle: Long,
    val id: String,
    val csrf: String,
    val contract: PanelSettingsContract,
    val generation: Long,
    val createdAt: Long
) {
    var lastUsedAt: Long = createdAt
    var live: Boolean = true

    /** The one contract reservation of this session, or null. */
    var busy: ContractTicket? = null
    private val mutations = ArrayDeque<Long>(LanLimits.MAX_MUTATIONS_PER_SECOND)

    fun recentMutations(now: Long): Int {
        while (mutations.isNotEmpty() && mutations.first() <= now - LanLimits.RATE_WINDOW_MILLIS) mutations.removeFirst()
        return mutations.size
    }

    fun recordMutation(now: Long) {
        mutations.addLast(now)
    }

    override fun toString(): String = "LanSession(handle=$handle)"
}

/**
 * The state of the LAN panel: enable and disable, the gate generation, the local pairing window, the sessions and
 * the shared admission of all connections and sessions (YJ-122, YJ-132). Pure: no listener, no network, no
 * platform API. Time comes only from [clock], secrets only from [entropy].
 *
 * Lifecycle:
 * - A new gate is disabled. Only the native code calls [enable]; no request path can enable the gate, arm a
 *   window or approve a browser. Each [enable] and each [disable] starts a new generation.
 * - [disable] revokes each session, drops the pairing window, clears the request rate and makes each open
 *   connection stale (503 `lan_closed`). The native code calls it on local disable, when the app leaves the LAN
 *   screen, on an interface or address change, on a certificate change and before process stop. Nothing reopens
 *   by itself: the next [enable] is a new local action, and old cookies and tokens are invalid in it.
 * - All state is memory only, so a process restart gives a disabled gate without sessions.
 *
 * Pairing:
 * 1. [armPairing] opens one window of [LanLimits.PAIRING_WINDOW_MILLIS] with a new 8-digit one-use code, which
 *    only the native screen shows. A new arm replaces the old window and its code.
 * 2. The browser posts the code. A match creates the one pending request: a pending token in a cookie and a
 *    [PendingPairing.match] text. The code is then used; each later code gets 409 while the request is pending.
 *    Each wrong code counts; after [LanLimits.PAIRING_MAX_FAILURES] failures the window refuses all codes until a
 *    local re-arm.
 * 3. The owner compares the match text and calls [approvePairing] with the [PendingPairing.handle] of the shown
 *    request, or [denyPairing] with it to drop the window. A handle of an older window, generation or request
 *    changes nothing. [closePairing] drops the window without a handle; it grants nothing.
 * 4. The browser completes with its pending token. Only after the approval the gate issues a session: a new
 *    session id (cookie) and a separate CSRF token, and one new settings contract from the opener. The window
 *    then closes. A refused opener or a failed secret draw issues nothing and closes the window.
 *
 * Sessions: at most [LanLimits.MAX_SESSIONS]; each ends after [LanLimits.SESSION_IDLE_MILLIS] without a request
 * or [LanLimits.SESSION_LIFETIME_MILLIS] after its issue. The gate closes the contract of each ended session.
 *
 * Request admission: [beginRequest] gives a [RequestTicket] with the generation and the window of that time. Each
 * later gate operation of the request first compares the ticket under the gate lock. A ticket of an older
 * generation, of a closed connection or (for a pairing code) of another window gets its refusal before the
 * operation reads or changes a window, a failure count, a session or the mutation slot. So a request that paused
 * after admission cannot act in a later generation or a later window.
 *
 * Shared admission (for all connections and sessions of this gate):
 * - at most [LanLimits.MAX_CONNECTIONS] open connections, one request per connection;
 * - at most [LanLimits.MAX_REQUESTS_PER_SECOND] admitted requests per second; the excess gets 429 at once;
 * - at most [LanLimits.MAX_MUTATIONS_PER_SECOND] admitted mutations per second per session;
 * - one settings mutation slot for all sessions. A mutation while the slot is taken gets 429 `mutation_busy` at
 *   once: there is no queue.
 * - one contract reservation per session. A settings read or write reserves the contract of its session at
 *   admission, before the contract call, and releases it in `finally`. Each other contract call of that session
 *   gets 429 at once (`mutation_busy` while the session writes, `session_busy` while it reads). So no request of
 *   this gate waits for the contract lock of its session, and no request waits for a store write. A request of
 *   another session does not wait.
 * The gate lock is never held during a contract call. So a held store write blocks no other request.
 *
 * Revocation and in-flight completion ([revokeSession], [disable], expiry and logout):
 * - The session ends at once: each later request with its cookie gets 401.
 * - A settings mutation that was admitted before runs to its end. Revocation does not wait for it, does not
 *   cancel it and does not reverse a completed commit. Its reply becomes 410 `revoked` without settings data.
 *   The commit can have completed; the native screen shows the current values.
 * - The mutation slot stays taken until that commit ends, also across a new generation, so at most one mutation
 *   reaches the repository at any time.
 * - A read that already passed admission completes; its reply becomes 410 when the session ended meanwhile.
 * - The contract of an ended session closes when its reservation ends, so a close never waits for a call.
 * - Nothing retries a mutation and nothing reopens a session. After a lost reply the page reads again.
 *
 * Scope of the admission: it covers the LAN sessions of this gate only. The in-app WebView panel keeps its own
 * session; the app must not keep a WebView panel session open while the LAN panel is enabled (integration gate).
 *
 * Lock order: gate, then nothing. The opener runs under the gate lock: it must be fast and must not call back
 * into the gate. Contract calls run outside the gate lock; contracts are closed after the gate lock is released.
 */
class LanSessionGate(
    private val clock: MonotonicClock,
    private val entropy: LanEntropy,
    private val openSettings: () -> SettingsOpen
) {
    companion object {
        const val TLS_PROTOCOL = "TLSv1.3"
        private const val SECRET_BYTES = 32
        private const val CODE_BYTES = 8
        private const val MATCH_CHARS = 6

        /** Letters only, without look-alikes, so the match text can never hold the digits of a code. */
        private const val MATCH_ALPHABET = "ACDEFGHJKLMNPQRTUVWXY"
        private val CERTIFICATE_ID = Regex("^[0-9a-f]{64}$")
    }

    private class Pending(val serial: Long, val token: String, val match: String) {
        var approved = false
    }

    private class Window(val serial: Long, val code: String, val expiresAt: Long) {
        var failures = 0
        var exhausted = false
        var pending: Pending? = null
    }

    private val lock = Any()
    private var enabled = false
    private var boundEndpoint: LanEndpoint? = null
    private var boundCertificate: String? = null
    private var currentGeneration = 0L
    private var lastStop: LanStopReason? = null
    private var window: Window? = null

    /** Serials of windows and pending requests. Never reset, so no serial repeats in the life of the gate. */
    private var nextSerial = 1L
    private val live = ArrayList<LiveSession>(LanLimits.MAX_SESSIONS)
    private var nextHandle = 1L
    private var nextConnection = 1L
    private val connections = HashSet<LanConnection>()
    private val requestTimes = ArrayDeque<Long>(LanLimits.MAX_REQUESTS_PER_SECOND)
    private var inFlight: ContractTicket? = null

    val isEnabled: Boolean get() = synchronized(lock) { enabled }

    /** Changes on each [enable] and [disable]. Connections and sessions of an older generation are invalid. */
    val generation: Long get() = synchronized(lock) { currentGeneration }

    fun endpoint(): LanEndpoint? = synchronized(lock) { boundEndpoint }

    fun lastStopReason(): LanStopReason? = synchronized(lock) { lastStop }

    /** True while an admitted settings mutation runs. The native screen can show that a commit still ends. */
    fun mutationInFlight(): Boolean = synchronized(lock) { inFlight != null }

    /**
     * Starts a new generation on [endpoint] with the server certificate [certificateId] (64 lowercase hex
     * characters). Local native action only. When the gate is already enabled, nothing changes: the caller must
     * [disable] first, for example on an address change.
     */
    fun enable(endpoint: LanEndpoint, certificateId: String): LanEnableResult = locked { _, _ ->
        when {
            !CERTIFICATE_ID.matches(certificateId) -> LanEnableResult.INVALID_CERTIFICATE
            enabled -> LanEnableResult.ALREADY_ENABLED
            else -> {
                enabled = true
                boundEndpoint = endpoint
                boundCertificate = certificateId
                currentGeneration++
                LanEnableResult.ENABLED
            }
        }
    }

    /** Stops the gate and revokes everything (see the class text). Idempotent; a disabled gate keeps its reason. */
    fun disable(reason: LanStopReason) {
        locked<Unit> { _, retired ->
            if (!enabled) return@locked
            enabled = false
            boundEndpoint = null
            boundCertificate = null
            currentGeneration++
            lastStop = reason
            for (session in live) retire(session, retired)
            live.clear()
            window = null
            requestTimes.clear()
            for (connection in connections) connection.closed = true
            connections.clear()
        }
    }

    /** Opens a new pairing window (local native action). */
    fun armPairing(): PairingArm = locked { now, _ ->
        if (!enabled) return@locked PairingArm.Refused(LanRefusal.DISABLED)
        if (live.size >= LanLimits.MAX_SESSIONS) return@locked PairingArm.Refused(LanRefusal.SESSION_LIMIT)
        val previous = window?.code
        window = null
        var code = drawCode()
        if (code != null && code == previous) code = drawCode()
        if (code == null || code == previous) return@locked PairingArm.Refused(LanRefusal.ENTROPY_FAILED)
        val opened = Window(nextSerial++, code, now + LanLimits.PAIRING_WINDOW_MILLIS)
        window = opened
        PairingArm.Armed(PairingCode(code), opened.expiresAt)
    }

    /**
     * Approves exactly the pending request of [handle] (local native action). False, and no change, when the
     * handle is stale: another generation, another or expired window, or another pending request.
     */
    fun approvePairing(handle: PairingHandle): Boolean = locked { _, _ ->
        val pending = currentPending(handle)
        if (pending == null) false else {
            pending.approved = true
            true
        }
    }

    /**
     * Drops the window of the pending request of [handle], its code and the request (local native action). False,
     * and no change, when the handle is stale (see [approvePairing]).
     */
    fun denyPairing(handle: PairingHandle): Boolean = locked { _, _ ->
        if (currentPending(handle) == null) false else {
            window = null
            true
        }
    }

    /** Drops the current window in each state, with its code and its pending request (local native action). */
    fun closePairing() {
        locked<Unit> { _, _ ->
            window = null
        }
    }

    fun pendingPairing(): PendingPairing? = locked { _, _ ->
        val open = window ?: return@locked null
        val pending = open.pending ?: return@locked null
        val handle = PairingHandle(currentGeneration, open.serial, pending.serial, open.expiresAt)
        PendingPairing(pending.match, pending.approved, open.expiresAt, handle)
    }

    fun sessions(): List<LanSessionInfo> = locked { _, _ ->
        live.map { LanSessionInfo(it.handle, it.createdAt, it.lastUsedAt) }
    }

    /** Revokes one session (local native action). It does not wait for an admitted contract call of that session. */
    fun revokeSession(handle: Long): Boolean = locked { _, retired ->
        val session = live.firstOrNull { it.handle == handle } ?: return@locked false
        live.remove(session)
        retire(session, retired)
        true
    }

    override fun toString(): String = synchronized(lock) { "LanSessionGate(enabled=$enabled, sessions=${live.size})" }

    // Transport side. Only LanPanelServer calls these.

    internal fun now(): Long = clock.millis()

    internal fun openConnection(tls: TlsFacts): LanConnectionOpen = locked { _, _ ->
        val endpoint = boundEndpoint
        val certificate = boundCertificate
        if (!enabled || endpoint == null || certificate == null) {
            return@locked LanConnectionOpen.Refused(LanConnectionRefusal.DISABLED)
        }
        val refusal = when {
            tls.endpoint != endpoint -> LanConnectionRefusal.WRONG_ENDPOINT
            tls.protocol != TLS_PROTOCOL -> LanConnectionRefusal.TLS_PROTOCOL
            !constantTimeEquals(tls.certificateId, certificate) -> LanConnectionRefusal.WRONG_CERTIFICATE
            connections.size >= LanLimits.MAX_CONNECTIONS -> LanConnectionRefusal.CONNECTION_LIMIT
            else -> null
        }
        if (refusal != null) return@locked LanConnectionOpen.Refused(refusal)
        val connection = LanConnection(this, currentGeneration, endpoint, nextConnection++)
        connections += connection
        LanConnectionOpen.Opened(connection)
    }

    internal fun release(connection: LanConnection) {
        synchronized(lock) {
            connection.closed = true
            connections.remove(connection)
        }
    }

    /**
     * Admits one request on [connection]: a live connection of this generation, its first request, the rate. The
     * ticket records the generation and the current window for the later operations of the request.
     */
    internal fun beginRequest(connection: LanConnection): RequestAdmission = locked { now, _ ->
        when {
            connection.gate !== this || connection.closed || !enabled ||
                connection.generation != currentGeneration || connection !in connections ->
                RequestAdmission.Denied(LanDenial.LAN_CLOSED)
            connection.used -> RequestAdmission.Denied(LanDenial.CONNECTION_USED)
            else -> {
                connection.used = true
                while (requestTimes.isNotEmpty() && requestTimes.first() <= now - LanLimits.RATE_WINDOW_MILLIS) requestTimes.removeFirst()
                if (requestTimes.size >= LanLimits.MAX_REQUESTS_PER_SECOND) RequestAdmission.Denied(LanDenial.RATE_LIMITED) else {
                    requestTimes.addLast(now)
                    RequestAdmission.Admitted(RequestTicket(connection, currentGeneration, window?.serial ?: 0L))
                }
            }
        }
    }

    /** A wrong code counts only for the window of [request]; a ticket of another window or generation changes nothing. */
    internal fun submitPairingCode(request: RequestTicket, code: String): PairSubmit = locked { _, _ ->
        if (!isCurrent(request)) return@locked PairSubmit.Denied(LanDenial.LAN_CLOSED)
        val open = window ?: return@locked PairSubmit.Denied(LanDenial.PAIRING_CLOSED)
        if (open.serial != request.windowSerial) return@locked PairSubmit.Denied(LanDenial.PAIRING_CLOSED)
        when {
            open.exhausted -> PairSubmit.Denied(LanDenial.PAIRING_LOCKED)
            open.pending != null -> PairSubmit.Denied(LanDenial.PAIRING_BUSY)
            !constantTimeEquals(code, open.code) -> {
                open.failures++
                if (open.failures >= LanLimits.PAIRING_MAX_FAILURES) open.exhausted = true
                PairSubmit.Denied(LanDenial.PAIRING_FAILED)
            }
            else -> {
                val token = drawSecret(liveSecrets())
                val match = drawMatch()
                if (token == null || match == null) {
                    window = null
                    PairSubmit.Denied(LanDenial.ENTROPY_FAILED)
                } else {
                    open.pending = Pending(nextSerial++, token, match)
                    PairSubmit.Accepted(token, match)
                }
            }
        }
    }

    internal fun completePairing(request: RequestTicket, token: String?): PairComplete = locked { now, _ ->
        if (!isCurrent(request)) return@locked PairComplete.Denied(LanDenial.LAN_CLOSED)
        val open = window
        val pending = open?.pending
        if (open == null || open.serial != request.windowSerial || pending == null || token == null ||
            !constantTimeEquals(token, pending.token)
        ) {
            return@locked PairComplete.Denied(LanDenial.PAIRING_CLOSED)
        }
        if (!pending.approved) return@locked PairComplete.Pending
        window = null
        if (live.size >= LanLimits.MAX_SESSIONS) return@locked PairComplete.Denied(LanDenial.SESSION_LIMIT)
        val avoid = liveSecrets()
        avoid += pending.token
        val id = drawSecret(avoid) ?: return@locked PairComplete.Denied(LanDenial.ENTROPY_FAILED)
        avoid += id
        val csrf = drawSecret(avoid) ?: return@locked PairComplete.Denied(LanDenial.ENTROPY_FAILED)
        val opened = try {
            openSettings()
        } catch (_: Exception) {
            null
        }
        val contract = (opened as? SettingsOpen.Opened)?.settings
            ?: return@locked PairComplete.Denied(LanDenial.SETTINGS_UNAVAILABLE)
        live += LiveSession(nextHandle++, id, csrf, contract, currentGeneration, now)
        PairComplete.Issued(id)
    }

    /**
     * Admits a read of the session with [sessionId]. With [reserve] (a settings read) it reserves the contract of
     * the session, or refuses at once while that session has a reservation. Without [reserve] (the CSRF read) the
     * contract is not used.
     */
    internal fun admitRead(request: RequestTicket, sessionId: String?, reserve: Boolean): Admission = locked { now, _ ->
        if (!isCurrent(request)) return@locked Admission.Denied(LanDenial.LAN_CLOSED)
        val session = findSession(sessionId, request.generation) ?: return@locked Admission.Denied(LanDenial.UNAUTHORIZED)
        val busy = if (reserve) busyDenial(session) else null
        if (busy != null) return@locked Admission.Denied(busy)
        session.lastUsedAt = now
        val ticket = if (reserve) ContractTicket(session, write = false).also { session.busy = it } else null
        Admission.Granted(session, ticket)
    }

    /**
     * Admits a mutation: a current request, a live session, its exact CSRF token, its mutation rate and, for a
     * settings write ([takeSlot]), a free contract of the session and the free global slot. Each refusal is
     * immediate. Only an admitted mutation counts for the rate.
     */
    internal fun admitMutation(request: RequestTicket, sessionId: String?, csrf: String?, takeSlot: Boolean): Admission =
        locked { now, _ ->
            if (!isCurrent(request)) return@locked Admission.Denied(LanDenial.LAN_CLOSED)
            val session = findSession(sessionId, request.generation) ?: return@locked Admission.Denied(LanDenial.UNAUTHORIZED)
            if (csrf == null || !constantTimeEquals(csrf, session.csrf)) return@locked Admission.Denied(LanDenial.BAD_CSRF)
            if (session.recentMutations(now) >= LanLimits.MAX_MUTATIONS_PER_SECOND) {
                return@locked Admission.Denied(LanDenial.MUTATION_RATE)
            }
            if (takeSlot) {
                val busy = busyDenial(session)
                if (busy != null) return@locked Admission.Denied(busy)
                if (inFlight != null) return@locked Admission.Denied(LanDenial.MUTATION_BUSY)
            }
            session.recordMutation(now)
            session.lastUsedAt = now
            val ticket = if (takeSlot) {
                ContractTicket(session, write = true).also {
                    inFlight = it
                    session.busy = it
                }
            } else null
            Admission.Granted(session, ticket)
        }

    /**
     * Releases [ticket] after the contract call returned or threw. True when the session is still live; when it
     * is not, the gate closes its contract now (the call already returned, so close does not wait). It does not
     * check the request generation: a release always happens.
     */
    internal fun endContract(ticket: ContractTicket): Boolean = locked { _, retired ->
        val session = ticket.session
        if (session.busy === ticket) session.busy = null
        if (inFlight === ticket) inFlight = null
        val stillLive = isLive(session)
        if (!stillLive && session.busy == null) retired += session.contract
        stillLive
    }

    /** Logout of [session]. LAN_CLOSED for a stale request; null when the session is gone (also before). */
    internal fun revoke(request: RequestTicket, session: LiveSession): LanDenial? = locked { _, retired ->
        if (!isCurrent(request)) return@locked LanDenial.LAN_CLOSED
        if (live.remove(session)) retire(session, retired)
        null
    }

    /**
     * Runs [block] under the gate lock after the expiry sweep. Contracts that [block] or the sweep retire are
     * closed after the lock is released, so a close never holds the gate lock. [block] cannot return non-locally.
     */
    private fun <T> locked(block: (now: Long, retired: MutableList<PanelSettingsContract>) -> T): T {
        val retired = ArrayList<PanelSettingsContract>(2)
        try {
            return synchronized(lock) {
                val now = clock.millis()
                sweep(now, retired)
                block(now, retired)
            }
        } finally {
            for (contract in retired) contract.close()
        }
    }

    /** The caller holds the lock. Ends the expired window and the expired sessions. */
    private fun sweep(now: Long, retired: MutableList<PanelSettingsContract>) {
        val open = window
        if (open != null && now >= open.expiresAt) window = null
        val iterator = live.iterator()
        while (iterator.hasNext()) {
            val session = iterator.next()
            val idle = now - session.lastUsedAt >= LanLimits.SESSION_IDLE_MILLIS
            val old = now - session.createdAt >= LanLimits.SESSION_LIFETIME_MILLIS
            if (idle || old) {
                iterator.remove()
                retire(session, retired)
            }
        }
    }

    /**
     * The caller holds the lock and removed [session] from [live]. The contract of a session with a reservation
     * stays open until [endContract]; a close now would wait for its call (for a write, for its store write).
     */
    private fun retire(session: LiveSession, retired: MutableList<PanelSettingsContract>) {
        session.live = false
        if (session.busy == null) retired += session.contract
    }

    private fun isLive(session: LiveSession): Boolean =
        session.live && enabled && session.generation == currentGeneration && live.contains(session)

    /** The caller holds the lock. True when [request] belongs to the current generation on an open connection. */
    private fun isCurrent(request: RequestTicket): Boolean {
        val connection = request.connection
        return connection.gate === this && enabled && !connection.closed && connection in connections &&
            request.generation == currentGeneration && connection.generation == currentGeneration
    }

    /** The caller holds the lock. The refusal for a contract call of [session] while it has a reservation. */
    private fun busyDenial(session: LiveSession): LanDenial? {
        val busy = session.busy ?: return null
        return if (busy.write) LanDenial.MUTATION_BUSY else LanDenial.SESSION_BUSY
    }

    /**
     * The caller holds the lock. The pending request of [handle] when the handle is current: this generation, the
     * same unexpired window (the sweep already ran) and the same pending request. Else null.
     */
    private fun currentPending(handle: PairingHandle): Pending? {
        if (!enabled || handle.generation != currentGeneration) return null
        val open = window ?: return null
        if (open.serial != handle.window || open.expiresAt != handle.expiresAt) return null
        val pending = open.pending ?: return null
        return if (pending.serial == handle.pending) pending else null
    }

    /** The caller holds the lock. Compares with each live session of [generation]; the lengths are fixed. */
    private fun findSession(sessionId: String?, generation: Long): LiveSession? {
        if (sessionId == null) return null
        var found: LiveSession? = null
        for (session in live) if (constantTimeEquals(sessionId, session.id)) found = session
        return found?.takeIf { it.generation == generation }
    }

    private fun liveSecrets(): MutableList<String> {
        val out = ArrayList<String>(LanLimits.MAX_SESSIONS * 2 + 2)
        for (session in live) {
            out += session.id
            out += session.csrf
        }
        return out
    }

    /** [size] bytes from [entropy], or null on an exception or all-zero output. */
    private fun draw(size: Int): ByteArray? {
        val bytes = ByteArray(size)
        try {
            entropy.fill(bytes)
        } catch (_: Exception) {
            return null
        }
        return if (bytes.all { it == 0.toByte() }) null else bytes
    }

    private fun drawCode(): String? {
        val bytes = draw(CODE_BYTES) ?: return null
        var value = 0L
        for (b in bytes) value = (value shl 8) or (b.toLong() and 0xFF)
        return ((value ushr 1) % 100_000_000L).toString().padStart(8, '0')
    }

    private fun drawMatch(): String? {
        val bytes = draw(MATCH_CHARS) ?: return null
        return buildString { for (b in bytes) append(MATCH_ALPHABET[(b.toInt() and 0xFF) % MATCH_ALPHABET.length]) }
    }

    /** A new 64-character hex secret that equals none of [avoid], or null. */
    private fun drawSecret(avoid: Collection<String>): String? {
        val hex = toHex(draw(SECRET_BYTES) ?: return null)
        return if (avoid.any { constantTimeEquals(it, hex) }) null else hex
    }
}

private const val HEX_DIGITS = "0123456789abcdef"

internal fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        append(HEX_DIGITS[v ushr 4])
        append(HEX_DIGITS[v and 0xF])
    }
}

/** Equal texts; the time depends on the lengths only. */
internal fun constantTimeEquals(a: String, b: String): Boolean {
    var diff = a.length xor b.length
    for (i in 0 until minOf(a.length, b.length)) diff = diff or (a[i].code xor b[i].code)
    return diff == 0
}
