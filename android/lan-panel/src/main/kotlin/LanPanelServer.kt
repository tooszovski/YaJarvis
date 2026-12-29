package local.yajarvis.lan

import local.yajarvis.panel.FlatJson
import local.yajarvis.panel.FlatJsonResult
import local.yajarvis.panel.PanelApi

/** One static file of the LAN page. [contentType] is a MIME type without parameters; the server checks it. */
class LanAsset(val contentType: String, bytes: ByteArray) {
    private val data: ByteArray = bytes.copyOf()

    val size: Int get() = data.size

    fun bytes(): ByteArray = data.copyOf()

    override fun toString(): String = "LanAsset($contentType, $size bytes)"
}

/**
 * Source of the bundled LAN page files. The server calls it only for the three asset routes, with the exact route
 * path. A null result, an exception, a bad type or a size outside 1..[LanLimits.MAX_RESPONSE_BYTES] gives 500
 * `asset_unavailable`. The production source serves bundled files only; it never reads a path from a request.
 */
fun interface LanAssetSource {
    fun load(path: String): LanAsset?
}

/**
 * One request as the transport adapter read it from one TLS connection. [headers] keeps each header line in
 * order, so the policy can refuse duplicates. A body of at most [LanLimits.MAX_SETTINGS_BODY_BYTES] bytes is
 * copied in and out; a larger body is not kept, only its size. The three times are monotonic clock values that
 * the adapter measured: the first byte, the end of the headers and the end of the body. The text form holds no
 * header value and no body.
 */
class LanRequest(
    val method: String,
    val target: String,
    val version: String,
    headers: List<Pair<String, String>>,
    body: ByteArray?,
    val firstByteAtMillis: Long,
    val headersCompleteAtMillis: Long,
    val bodyCompleteAtMillis: Long
) {
    val headers: List<Pair<String, String>> = headers.toList()

    /** Byte count of the given body; 0 when no body was given. */
    val bodySize: Int = body?.size ?: 0

    private val data: ByteArray? = if (body == null || body.size > LanLimits.MAX_SETTINGS_BODY_BYTES) null else body.copyOf()

    /** A copy of the body, or null when no body was given or the body is larger than any route limit. */
    fun body(): ByteArray? = data?.copyOf()

    override fun toString(): String = "LanRequest(method=$method, headers=${headers.size}, bodyBytes=$bodySize)"
}

/**
 * One answer. [headers] holds the security headers of the WebView panel, one `Content-Type`, `Connection: close`
 * and route headers (`Allow`, `Set-Cookie`). The adapter writes them in order, adds the exact `Content-Length` of
 * [body], and closes the connection after the body ([closeConnection] is always true). The text form holds no
 * header value and no body, so it never holds a cookie.
 */
class LanResponse internal constructor(val status: Int, headers: List<Pair<String, String>>, body: ByteArray) {
    val headers: List<Pair<String, String>> = headers.toList()
    private val data: ByteArray = body.copyOf()

    fun body(): ByteArray = data.copyOf()

    fun bodyText(): String = String(data, Charsets.UTF_8)

    val closeConnection: Boolean get() = true

    val reason: String get() = LanPanelServer.reasonPhrase(status)

    override fun toString(): String = "LanResponse(status=$status)"
}

/**
 * The pure request core of the LAN settings panel (YJ-122, P0 of the YJ-112 design). It has no listener and no
 * TLS. A future platform adapter accepts connections on the one enabled endpoint, completes TLS with an
 * established implementation, reports [TlsFacts] to [openConnection], reads one bounded request and passes it to
 * [handle]. This module trusts those reports and cannot check them (see RELEASE-GATES.md).
 *
 * [handle] does, in order:
 * 1. Gate admission of the connection: live, this generation, first request, global rate (503, 400, 429). The
 *    admission ticket goes to each later gate operation of the request; a ticket of an older generation or of a
 *    closed connection gets 503 `lan_closed`, and a pairing code of another window gets 403 `pairing_closed`,
 *    before the operation changes a window, a failure count, a session or the mutation slot.
 * 2. The reported deadlines (408 `timeout`).
 * 3. [LanRequestPolicy.check]: version, header limits and syntax, forbidden headers, exact `Host`, exact route
 *    and method, unambiguous framing, fetch metadata, exact `Origin`, marker header.
 * 4. The route rules:
 *    - assets: the bundled file;
 *    - `POST /api/pair`: the body is exactly `{"code":"DDDDDDDD"}` with ASCII digits (else 400 without an
 *      attempt); the code is never echoed; 202 sets the pending token cookie and shows the match text;
 *    - `POST /api/pair/complete`: body `{}` and the pending token cookie; 202 while the owner did not approve;
 *      200 sets the session cookie and clears the pending token cookie;
 *    - `GET /api/session`: the CSRF token of the session, `{"csrf":"..."}`;
 *    - `GET /api/state`: the read model of the settings contract; the session must have no contract call in
 *      flight (else 429 at once);
 *    - `PUT /api/settings`: session, CSRF token in [CSRF_HEADER], mutation rate, no contract call of the session
 *      in flight and the one mutation slot; then one update of the settings contract;
 *    - `POST /api/logout`: body `{}`, session and CSRF token; ends the session and clears its cookie.
 *
 * Cookies are `__Host-` cookies with `Path=/; Secure; HttpOnly; SameSite=Strict`, no `Domain`, no expiry (memory
 * of the browser only). Session material appears only in `Set-Cookie` and in the reply of `/api/session`, never
 * in a URL, an error body or a text form. Error bodies hold fixed codes only.
 *
 * After a lost reply the page reads `/api/state`; it never sends a mutation again by itself. A resubmitted
 * update with the old revision gets 409 `stale`.
 */
class LanPanelServer(private val gate: LanSessionGate, private val assets: LanAssetSource) {
    companion object {
        const val SESSION_COOKIE = "__Host-yj-session"
        const val PAIR_COOKIE = "__Host-yj-pair"
        const val CSRF_HEADER = "X-YaJarvis-CSRF"

        private const val CSRF_KEY = "x-yajarvis-csrf"
        private const val COOKIE_ATTRIBUTES = "; Path=/; Secure; HttpOnly; SameSite=Strict"
        private val PAIR_BODY = Regex("""^\{"code":"([0-9]{8})"\}$""")
        private val SECRET = Regex("^[0-9a-f]{64}$")

        /** A MIME type without parameters: lowercase `type/subtype`, no space, no `;`. */
        private val MIME_TYPE = Regex("^[a-z]+/[a-z0-9.+-]{1,64}$")

        fun reasonPhrase(status: Int): String = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            408 -> "Request Timeout"
            409 -> "Conflict"
            410 -> "Gone"
            413 -> "Content Too Large"
            414 -> "URI Too Long"
            415 -> "Unsupported Media Type"
            422 -> "Unprocessable Content"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Error"
        }
    }

    /** Admits one connection after the TLS adapter completed the handshake. See [TlsFacts]. */
    fun openConnection(tls: TlsFacts): LanConnectionOpen = gate.openConnection(tls)

    /** Answers one request of [connection]. Never throws. */
    fun handle(connection: LanConnection, request: LanRequest): LanResponse =
        when (val admission = gate.beginRequest(connection)) {
            is RequestAdmission.Denied -> error(admission.denial.status, admission.denial.code)
            is RequestAdmission.Admitted -> serve(admission.ticket, request)
        }

    /**
     * Answers one request after its admission. Each gate operation of the route gets [ticket], so a request that
     * paused here while the gate changed generation or window gets its refusal and changes nothing.
     */
    internal fun serve(ticket: RequestTicket, request: LanRequest): LanResponse {
        if (!LanRequestPolicy.withinDeadlines(request, gate.now())) return error(408, "timeout")
        val passed = when (val checked = LanRequestPolicy.check(request, ticket.connection.endpoint)) {
            is PolicyResult.Refused -> return error(checked.status, checked.code, checked.extra)
            is PolicyResult.Passed -> checked
        }
        return try {
            route(ticket, passed)
        } catch (_: Exception) {
            error(500, "internal")
        }
    }

    private fun route(t: RequestTicket, r: PolicyResult.Passed): LanResponse = when (r.route) {
        LanRoute.INDEX, LanRoute.STYLE, LanRoute.SCRIPT -> asset(r.route.path)
        LanRoute.PAIR -> submit(t, r.body)
        LanRoute.PAIR_COMPLETE -> complete(t, r)
        LanRoute.SESSION -> session(t, r)
        LanRoute.STATE -> state(t, r)
        LanRoute.SETTINGS -> settings(t, r)
        LanRoute.LOGOUT -> logout(t, r)
    }

    private fun asset(path: String): LanResponse {
        val asset = try {
            assets.load(path)
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
        if (asset == null || !MIME_TYPE.matches(asset.contentType) || asset.size !in 1..LanLimits.MAX_RESPONSE_BYTES) {
            return error(500, "asset_unavailable")
        }
        return respond(200, asset.contentType, asset.bytes())
    }

    private fun submit(t: RequestTicket, body: ByteArray): LanResponse {
        val code = pairCode(body) ?: return error(400, "bad_pairing_body")
        return when (val result = gate.submitPairingCode(t, code)) {
            is PairSubmit.Accepted -> json(
                202, "{\"pairing\":\"pending\",\"match\":\"${result.match}\"}", listOf(setCookie(PAIR_COOKIE, result.token))
            )
            is PairSubmit.Denied -> error(result.denial.status, result.denial.code)
        }
    }

    private fun complete(t: RequestTicket, r: PolicyResult.Passed): LanResponse {
        if (!isEmptyObject(r.body)) return error(400, "bad_body")
        return when (val result = gate.completePairing(t, cookie(r.headers, PAIR_COOKIE))) {
            is PairComplete.Pending -> json(202, "{\"pairing\":\"pending\"}")
            is PairComplete.Issued -> json(
                200, "{\"paired\":true}", listOf(setCookie(SESSION_COOKIE, result.sessionId), clearCookie(PAIR_COOKIE))
            )
            is PairComplete.Denied -> error(result.denial.status, result.denial.code, listOf(clearCookie(PAIR_COOKIE)))
        }
    }

    /** The CSRF read. It does not use the settings contract, so it reserves nothing. */
    private fun session(t: RequestTicket, r: PolicyResult.Passed): LanResponse =
        when (val admission = gate.admitRead(t, cookie(r.headers, SESSION_COOKIE), reserve = false)) {
            is Admission.Denied -> sessionDenied(r, admission.denial)
            is Admission.Granted -> json(200, "{\"csrf\":\"${admission.session.csrf}\"}")
        }

    /** The settings read. Admission reserves the contract of the session; `finally` releases it. */
    private fun state(t: RequestTicket, r: PolicyResult.Passed): LanResponse {
        val granted = when (val admission = gate.admitRead(t, cookie(r.headers, SESSION_COOKIE), reserve = true)) {
            is Admission.Denied -> return sessionDenied(r, admission.denial)
            is Admission.Granted -> admission
        }
        val ticket = granted.ticket ?: return error(500, "internal")
        var stillLive = false
        val outcome = try {
            granted.session.contract.read()
        } finally {
            stillLive = gate.endContract(ticket)
        }
        if (outcome.status != 200 || !stillLive) return sessionDenied(r, LanDenial.REVOKED)
        return bounded(200, outcome.json)
    }

    /** The settings write. Admission reserves the contract of the session and the global slot; `finally` releases both. */
    private fun settings(t: RequestTicket, r: PolicyResult.Passed): LanResponse {
        val granted = when (val admission = gate.admitMutation(t, cookie(r.headers, SESSION_COOKIE), r.headers[CSRF_KEY], takeSlot = true)) {
            is Admission.Denied -> return sessionDenied(r, admission.denial)
            is Admission.Granted -> admission
        }
        val ticket = granted.ticket ?: return error(500, "internal")
        var stillLive = false
        val outcome = try {
            granted.session.contract.update(r.body)
        } finally {
            stillLive = gate.endContract(ticket)
        }
        if (!stillLive || outcome.status == 410) return sessionDenied(r, LanDenial.REVOKED)
        return bounded(outcome.status, outcome.json)
    }

    private fun logout(t: RequestTicket, r: PolicyResult.Passed): LanResponse {
        if (!isEmptyObject(r.body)) return error(400, "bad_body")
        val granted = when (val admission = gate.admitMutation(t, cookie(r.headers, SESSION_COOKIE), r.headers[CSRF_KEY], takeSlot = false)) {
            is Admission.Denied -> return sessionDenied(r, admission.denial)
            is Admission.Granted -> admission
        }
        gate.revoke(t, granted.session)?.let { return error(it.status, it.code) }
        return json(200, "{\"paired\":false}", listOf(clearCookie(SESSION_COOKIE)))
    }

    /** A session refusal. A 401 or 410 for a request that sent a session cookie also clears that cookie. */
    private fun sessionDenied(r: PolicyResult.Passed, denial: LanDenial): LanResponse {
        val sent = r.headers["cookie"]?.contains("$SESSION_COOKIE=") == true
        val clear = sent && (denial == LanDenial.UNAUTHORIZED || denial == LanDenial.REVOKED)
        return error(denial.status, denial.code, if (clear) listOf(clearCookie(SESSION_COOKIE)) else emptyList())
    }

    /** The code of an exact `{"code":"DDDDDDDD"}` body with ASCII digits, or null. */
    private fun pairCode(body: ByteArray): String? {
        if (body.any { it < 0 }) return null
        return PAIR_BODY.matchEntire(String(body, Charsets.US_ASCII))?.groupValues?.get(1)
    }

    private fun isEmptyObject(body: ByteArray): Boolean {
        val parsed = FlatJson.parse(body)
        return parsed is FlatJsonResult.Ok && parsed.members.isEmpty()
    }

    /**
     * The value of the one cookie [name] in the `Cookie` header, when it has the secret form. A repeated cookie
     * of that name is ambiguous and gives null.
     */
    private fun cookie(headers: Map<String, String>, name: String): String? {
        val raw = headers["cookie"] ?: return null
        var found: String? = null
        for (part in raw.split(';')) {
            val item = part.trim(' ')
            val eq = item.indexOf('=')
            if (eq <= 0 || item.substring(0, eq) != name) continue
            if (found != null) return null
            found = item.substring(eq + 1)
        }
        return found?.takeIf { SECRET.matches(it) }
    }

    private fun setCookie(name: String, value: String): Pair<String, String> = "Set-Cookie" to "$name=$value$COOKIE_ATTRIBUTES"

    private fun clearCookie(name: String): Pair<String, String> = "Set-Cookie" to "$name=; Max-Age=0$COOKIE_ATTRIBUTES"

    /** A contract body within the response limit, or 500. */
    private fun bounded(status: Int, text: String): LanResponse {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > LanLimits.MAX_RESPONSE_BYTES) return error(500, "response_too_large")
        return respond(status, LanRequestPolicy.JSON_TYPE, bytes)
    }

    private fun json(status: Int, text: String, extra: List<Pair<String, String>> = emptyList()): LanResponse =
        respond(status, LanRequestPolicy.JSON_TYPE, text.toByteArray(Charsets.UTF_8), extra)

    private fun error(status: Int, code: String, extra: List<Pair<String, String>> = emptyList()): LanResponse =
        json(status, "{\"error\":\"$code\"}", extra)

    private fun respond(status: Int, mimeType: String, body: ByteArray, extra: List<Pair<String, String>> = emptyList()): LanResponse {
        val headers = ArrayList<Pair<String, String>>(PanelApi.SECURITY_HEADERS.size + 2 + extra.size)
        for ((name, value) in PanelApi.SECURITY_HEADERS) headers.add(name to value)
        headers.add("Content-Type" to "$mimeType; charset=${PanelApi.CHARSET}")
        headers.add("Connection" to "close")
        headers.addAll(extra)
        return LanResponse(status, headers, body)
    }
}
