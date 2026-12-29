package local.yajarvis.lan

import java.util.Locale
import local.yajarvis.panel.PanelSettingsContract

/**
 * The limits of the LAN panel (YJ-112 design table). These are proposed acceptance limits, not measured device
 * capabilities. Each limit refuses the excess at once; no limit queues a request.
 */
object LanLimits {
    /** The settings update body: the limit of the settings contract (2,048 bytes, 16 members, 64 characters). */
    const val MAX_SETTINGS_BODY_BYTES = PanelSettingsContract.MAX_BODY_BYTES

    /** The pairing code body: exactly `{"code":"DDDDDDDD"}` (19 bytes) fits with margin. */
    const val MAX_PAIR_BODY_BYTES = 64

    /** The body of pairing completion and logout: an empty object. */
    const val MAX_CONTROL_BODY_BYTES = 16

    const val MAX_HEADERS = 32
    const val MAX_HEADER_VALUE_CHARS = 1024

    /** Aggregate header size: the sum of name, value and 4 framing characters of each header. */
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_TARGET_CHARS = 256

    /** Each asset or state response. */
    const val MAX_RESPONSE_BYTES = 64 * 1024

    /** Open connections of one gate, across all clients. */
    const val MAX_CONNECTIONS = 4

    const val HEADER_DEADLINE_MILLIS = 5_000L
    const val BODY_DEADLINE_MILLIS = 5_000L
    const val TOTAL_DEADLINE_MILLIS = 10_000L

    const val PAIRING_WINDOW_MILLIS = 120_000L

    /** Failed code attempts per pairing window, for all clients together. Then only a local re-arm helps. */
    const val PAIRING_MAX_FAILURES = 5

    const val MAX_SESSIONS = 2
    const val SESSION_IDLE_MILLIS = 600_000L
    const val SESSION_LIFETIME_MILLIS = 1_800_000L

    /** Admitted requests per [RATE_WINDOW_MILLIS], for all connections and sessions together. */
    const val MAX_REQUESTS_PER_SECOND = 10

    /** Admitted mutations of one session per [RATE_WINDOW_MILLIS]. */
    const val MAX_MUTATIONS_PER_SECOND = 2
    const val RATE_WINDOW_MILLIS = 1_000L
}

/**
 * The exact routes of the LAN panel. Path match is exact: no query, no fragment, no decode, no case fold and no
 * absolute form. [maxBodyBytes] is 0 for a route without a body.
 *
 * | Method | Path               | Needs                                        |
 * |--------|--------------------|----------------------------------------------|
 * | GET    | /index.html        | asset                                         |
 * | GET    | /panel.css         | asset                                         |
 * | GET    | /panel.js          | asset                                         |
 * | GET    | /api/session       | session cookie; returns the CSRF token        |
 * | GET    | /api/state         | session cookie; returns the read model        |
 * | PUT    | /api/settings      | session cookie, CSRF token, mutation slot      |
 * | POST   | /api/pair          | open pairing window; body with the code       |
 * | POST   | /api/pair/complete | pending token cookie and local approval        |
 * | POST   | /api/logout        | session cookie, CSRF token                    |
 */
enum class LanRoute(val path: String, val method: String, val maxBodyBytes: Int, val asset: Boolean) {
    INDEX("/index.html", "GET", 0, true),
    STYLE("/panel.css", "GET", 0, true),
    SCRIPT("/panel.js", "GET", 0, true),
    SESSION("/api/session", "GET", 0, false),
    STATE("/api/state", "GET", 0, false),
    SETTINGS("/api/settings", "PUT", LanLimits.MAX_SETTINGS_BODY_BYTES, false),
    PAIR("/api/pair", "POST", LanLimits.MAX_PAIR_BODY_BYTES, false),
    PAIR_COMPLETE("/api/pair/complete", "POST", LanLimits.MAX_CONTROL_BODY_BYTES, false),
    LOGOUT("/api/logout", "POST", LanLimits.MAX_CONTROL_BODY_BYTES, false)
}

/** Result of [LanRequestPolicy.check]. */
internal sealed interface PolicyResult {
    /** The request passed all transport rules. [headers] maps lowercase names to values; [body] is never null. */
    class Passed(val route: LanRoute, val headers: Map<String, String>, val body: ByteArray) : PolicyResult

    class Refused(val status: Int, val code: String, val extra: List<Pair<String, String>> = emptyList()) : PolicyResult
}

/**
 * The request rules of the LAN panel, before any session or pairing rule. Pure: no state, no I/O.
 *
 * [check] applies the rules in this order. The first failed rule gives the answer:
 * 1. The version is exactly `HTTP/1.1` (400 `bad_version`). The target has at most [LanLimits.MAX_TARGET_CHARS]
 *    characters (414).
 * 2. Headers: at most [LanLimits.MAX_HEADERS] (431); each value at most [LanLimits.MAX_HEADER_VALUE_CHARS]
 *    characters (431); each name ASCII letters, digits and `-` only, each value printable ASCII without a leading
 *    or trailing space (400 `bad_headers`); the aggregate size at most [LanLimits.MAX_HEADER_BYTES] (431); no
 *    name twice in any case (400 `duplicate_header`).
 * 3. No proxy, forwarding, method override, authorization, transfer coding, expectation or upgrade header
 *    (400 `forbidden_header`). So no forwarded host can replace `Host`, and the body framing has one form only.
 * 4. `Host` is exactly the authority of the bound endpoint (400 `bad_host`).
 * 5. The route: an unknown target gives 404; a known target with another method gives 405 with `Allow`.
 * 6. Framing: a GET has no `Content-Length` and no body (400 `unexpected_body`). Each other route needs one
 *    decimal `Content-Length` without sign or leading zero (400 `bad_length`), at most the route limit (413,
 *    checked on the declared value before the body), equal to the body size (400 `bad_length`), and
 *    `Content-Type: application/json` exactly (415).
 * 7. Fetch metadata: `Sec-Fetch-Site`, when present, is `same-origin`; an asset also accepts `none` (a typed
 *    address). Each other value gives 403 `cross_site`. Absence is accepted for browsers without fetch metadata;
 *    the rules 8 and 9 and the CSRF token still apply.
 * 8. `Origin`, when present, is exactly the origin of the bound endpoint; each POST and PUT needs it (403
 *    `bad_origin`). The synthetic WebView origin is never valid here.
 * 9. Each API route needs `X-YaJarvis: 1` (403 `missing_marker`). A cross-origin page cannot send this header
 *    without a preflight, and `OPTIONS` gets 405, so the preflight fails.
 *
 * The transport adapter must enforce the same limits while it reads: it stops at the header limits, reads at
 * most [maxBodyBytes] body bytes for the route of the request line, and applies the deadlines with its own timers.
 * The time values in [LanRequest] are its report of what it measured; [withinDeadlines] checks them again.
 */
object LanRequestPolicy {
    const val VERSION = "HTTP/1.1"
    const val JSON_TYPE = "application/json"
    const val MARKER_HEADER = "X-YaJarvis"
    const val MARKER_VALUE = "1"

    private val EMPTY = ByteArray(0)
    private val HEADER_NAME = Regex("^[A-Za-z0-9-]{1,64}$")
    private val LENGTH = Regex("^(0|[1-9][0-9]{0,9})$")

    private val FORBIDDEN = setOf(
        "forwarded", "via", "x-real-ip", "x-original-url", "x-rewrite-url", "x-original-host", "x-host",
        "x-http-method-override", "x-http-method", "x-method-override", "proxy-connection", "proxy-authorization",
        "authorization", "transfer-encoding", "content-encoding", "expect", "upgrade", "te", "trailer",
        "http2-settings"
    )

    /** The body limit of the route with exactly [method] and [path], or null when no such route exists. */
    fun maxBodyBytes(method: String, path: String): Int? =
        LanRoute.entries.firstOrNull { it.path == path && it.method == method }?.maxBodyBytes

    /**
     * True when the reported times are in order, none is after [nowMillis], the headers took at most
     * [LanLimits.HEADER_DEADLINE_MILLIS], the body at most [LanLimits.BODY_DEADLINE_MILLIS], and the whole
     * request is at most [LanLimits.TOTAL_DEADLINE_MILLIS] old at [nowMillis].
     */
    fun withinDeadlines(request: LanRequest, nowMillis: Long): Boolean {
        val first = request.firstByteAtMillis
        val head = request.headersCompleteAtMillis
        val end = request.bodyCompleteAtMillis
        if (first > head || head > end || end > nowMillis) return false
        if (first < nowMillis - LanLimits.TOTAL_DEADLINE_MILLIS) return false
        return head - first <= LanLimits.HEADER_DEADLINE_MILLIS && end - head <= LanLimits.BODY_DEADLINE_MILLIS
    }

    internal fun check(request: LanRequest, endpoint: LanEndpoint): PolicyResult {
        if (request.version != VERSION) return refuse(400, "bad_version")
        if (request.target.length > LanLimits.MAX_TARGET_CHARS) return refuse(414, "target_too_long")

        val raw = request.headers
        if (raw.size > LanLimits.MAX_HEADERS) return refuse(431, "headers_too_large")
        val headers = HashMap<String, String>(raw.size * 2)
        var total = 0
        for ((name, value) in raw) {
            if (value.length > LanLimits.MAX_HEADER_VALUE_CHARS) return refuse(431, "headers_too_large")
            if (!HEADER_NAME.matches(name) || !validValue(value)) return refuse(400, "bad_headers")
            total += name.length + value.length + 4
            if (total > LanLimits.MAX_HEADER_BYTES) return refuse(431, "headers_too_large")
            if (headers.put(name.lowercase(Locale.ROOT), value) != null) return refuse(400, "duplicate_header")
        }
        for (name in headers.keys) {
            if (name in FORBIDDEN || name.startsWith("x-forwarded-")) return refuse(400, "forbidden_header")
        }
        if (headers["host"] != endpoint.authority) return refuse(400, "bad_host")

        val route = LanRoute.entries.firstOrNull { it.path == request.target } ?: return refuse(404, "not_found")
        if (request.method != route.method) return refuse(405, "method_not_allowed", listOf("Allow" to route.method))

        val length = headers["content-length"]
        val body: ByteArray
        if (route.method == "GET") {
            if (length != null || request.bodySize > 0) return refuse(400, "unexpected_body")
            body = EMPTY
        } else {
            if (length == null || !LENGTH.matches(length)) return refuse(400, "bad_length")
            if (length.toLong() > route.maxBodyBytes) return refuse(413, "too_large")
            if (request.bodySize.toLong() != length.toLong()) return refuse(400, "bad_length")
            body = request.body() ?: EMPTY
            if (headers["content-type"] != JSON_TYPE) return refuse(415, "unsupported_type")
        }

        val site = headers["sec-fetch-site"]
        if (site != null && site != "same-origin" && !(route.asset && site == "none")) return refuse(403, "cross_site")
        val origin = headers["origin"]
        if (origin != null && origin != endpoint.origin) return refuse(403, "bad_origin")
        if (route.method != "GET" && origin == null) return refuse(403, "bad_origin")
        if (!route.asset && headers["x-yajarvis"] != MARKER_VALUE) return refuse(403, "missing_marker")
        return PolicyResult.Passed(route, headers, body)
    }

    /** Printable ASCII only, and no space at either end. An empty value is valid here; the rules decide on it. */
    private fun validValue(value: String): Boolean {
        if (value.isEmpty()) return true
        if (value.first() == ' ' || value.last() == ' ') return false
        return value.all { it.code in 0x20..0x7E }
    }

    private fun refuse(status: Int, code: String, extra: List<Pair<String, String>> = emptyList()) =
        PolicyResult.Refused(status, code, extra)
}
