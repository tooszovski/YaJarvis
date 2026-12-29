package local.yajarvis.panel

import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRepository

/**
 * One request to the panel. [headers] keeps each header as the platform gives it, so the API can reject
 * duplicate names. A body of at most [FlatJson.MAX_BYTES] bytes is copied in and out. A larger body is
 * neither copied nor kept: only its size stays, and [PanelApi.handle] answers 413 for it.
 * Internal (YJ-080 N4): the adapter has no generic request entry. It uses [PanelApi.intercept] (GET only) and
 * the message port ([PanelBridge]).
 */
internal class PanelRequest(
    val method: String,
    val path: String,
    val headers: List<Pair<String, String>> = emptyList(),
    body: ByteArray? = null
) {
    /** Byte count of the given body; 0 when no body was given. */
    val bodySize: Int = body?.size ?: 0

    /** True when the given body has more than [FlatJson.MAX_BYTES] bytes. */
    val isOversized: Boolean = bodySize > FlatJson.MAX_BYTES

    private val data: ByteArray? = if (body == null || isOversized) null else body.copyOf()

    /** A copy of the body, or null when no body was given or the body is oversized. */
    fun body(): ByteArray? = data?.copyOf()
}

/**
 * One answer of the panel. The type is two validated values (gate A8): [mimeType] without parameters and
 * [charset], always [PanelApi.CHARSET]. The adapter passes the two values separately to the platform response
 * and never parses [contentType], which is only the joined header text.
 */
class PanelResponse internal constructor(
    val status: Int,
    val mimeType: String,
    /** Header names in canonical case. The map never holds a CORS header or a `Content-Type` header. */
    val headers: Map<String, String>,
    body: ByteArray
) {
    init {
        PanelApi.requireMimeType(mimeType)
    }

    val charset: String get() = PanelApi.CHARSET

    val contentType: String get() = PanelApi.contentType(mimeType)

    private val data: ByteArray = body.copyOf()
    fun body(): ByteArray = data.copyOf()
    fun bodyText(): String = String(data, Charsets.UTF_8)
    /** Non-empty reason phrase; the platform response object needs one. */
    val reason: String get() = PanelApi.reasonPhrase(status)
}

/**
 * The pure request core of the local panel. Exactly five routes exist:
 *
 * | Method | Path            | Result                                         |
 * |--------|-----------------|------------------------------------------------|
 * | GET    | /index.html     | static page                                    |
 * | GET    | /panel.css      | static style                                   |
 * | GET    | /panel.js       | static script                                  |
 * | GET    | /api/state      | read model: revision and nine settings         |
 * | PUT    | /api/settings   | flat patch with "revision"; all or nothing     |
 *
 * Path match is exact (no query, no fragment, no decode, no case fold): each other path gives 404. Each other
 * method on a known path gives 405 with `Allow`. Header policy:
 * - names are case-insensitive; a repeated name, a bad name, a control character in a value, more than
 *   [MAX_HEADERS] headers or a value above [MAX_HEADER_CHARS] characters gives 400;
 * - `Host`, when present, must be exactly [HOST] (400); `Origin`, when present, must be exactly [ORIGIN] (403);
 *   `Sec-Fetch-Site`, when present, must be `same-origin` or `none` (403);
 * - GET must have no body (400);
 * - PUT needs `Origin` exactly [ORIGIN] (403, also when absent), `X-YaJarvis: 1` (403),
 *   `Content-Type: application/json` exactly (415), a body (400) of at most [FlatJson.MAX_BYTES] bytes (413).
 * Write results: 200 new state; 400 bad JSON or bad revision; 409 stale revision with the current state; 422
 * rejected patch with fixed reasons; 500 store failure (or a load status that forbids writes) with the current
 * state. Each response has the same security header set and no CORS header. Error bodies hold fixed codes
 * only; an unknown key is never echoed.
 *
 * Availability: the read model and the writes cover only the keys of [available]. Each other key is unknown to
 * the page (422 `unknown_key`, not echoed). Pass the same value that the native screen uses.
 *
 * Settings semantics (YJ-114): the read model and the write rules after the transport checks are in
 * [PanelSettingsContract]. This class owns one private instance of it and adds only the WebView transport rules:
 * the exact routes, the header policy, the origin check and the lifecycle. No caller outside this class reaches
 * that instance, so the contract adds no write path to the WebView session.
 *
 * Close: after [close] returns, [handle] and [intercept] give 404 for each request, the bridge read gives 410,
 * and no write of this session can start. [handle], the bridge read, the write path and [close] share one lock,
 * so a write of this session that runs when [close] is called ends first. [close] also closes the private
 * contract under that lock. It has no effect on another settings session of the same repository. This is the
 * only close guarantee. [close] has no wait limit: it waits for the session lock, and the call that holds that
 * lock can itself wait for other callers of this session or for commits of other sessions (see below).
 *
 * Bounded work (YJ-080 N6). One request of this session at a time holds the session lock. A request does
 * bounded work: at most [MAX_HEADERS] headers, a body of at most [FlatJson.MAX_BYTES] bytes, at most one patch
 * of registry keys, and at most one short atomic local store write (see `SettingsStore`). The lock order is
 * bridge, then API, then contract, then repository, then store. No code path takes these locks in the reverse
 * order, and the store never calls back.
 *
 * Limit of that bound. The session lock is a JVM monitor, not an admission control. It does not refuse excess
 * callers and is not fair: each concurrent caller of this session waits on it without a limit, also when this
 * is the only session of the repository. The repository lock is shared by all settings sessions of one
 * repository, so a write of this session can also wait for commits of other sessions while it holds the session
 * lock, and [close] and each GET then wait too. So this class does not promise "one admitted write, never a
 * queue". That needs a separate control that refuses each excess mutation at once and limits the callers. The
 * adapter calls this core from one handler only, so it creates no concurrent callers of this session.
 * The LAN transport (module lan-panel, `LanSessionGate`, YJ-122) has such a shared admission control for its own
 * sessions only. It does not cover this WebView session, so the app must not keep this session open while the
 * LAN panel is enabled. See `PanelGate.openSettings`.
 *
 * The adapter serves this core only through request interception ([intercept]) and the message port. It never
 * binds the core to a network listener (gate A4). The generic [handle] and [PanelRequest] are internal; the
 * `PUT` route stays only as the reference of the write rules for the tests. `Origin` and the marker header are
 * browser request rules, not authentication of a client.
 *
 * The adapter gets an instance only from `PanelGate.open`, which runs the open gate and the asset preflight.
 */
class PanelApi internal constructor(repository: SettingsRepository, available: SettingsAvailability) {
    companion object {
        /** Synthetic origin. The `.invalid` name never resolves, so a missed interception cannot reach a network. */
        const val HOST = "panel.yajarvis.invalid"
        const val ORIGIN = "https://$HOST"
        const val ENTRY_URL = "$ORIGIN/index.html"
        const val STATE_PATH = "/api/state"
        const val SETTINGS_PATH = "/api/settings"
        const val MARKER_HEADER = "X-YaJarvis"
        const val MARKER_VALUE = "1"
        const val JSON_TYPE = "application/json"

        /** The charset of each panel answer. JSON answers are ASCII, which is a subset of UTF-8. */
        const val CHARSET = "utf-8"
        const val MAX_HEADERS = 32
        const val MAX_HEADER_CHARS = 1024

        const val CONTENT_SECURITY_POLICY =
            "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'none'; " +
                "font-src 'none'; media-src 'none'; object-src 'none'; frame-src 'none'; worker-src 'none'; " +
                "manifest-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

        val SECURITY_HEADERS: Map<String, String> = linkedMapOf(
            "Content-Security-Policy" to CONTENT_SECURITY_POLICY,
            "X-Content-Type-Options" to "nosniff",
            "X-Frame-Options" to "DENY",
            "Referrer-Policy" to "no-referrer",
            "Cache-Control" to "no-store",
            "Cross-Origin-Opener-Policy" to "same-origin",
            "Cross-Origin-Resource-Policy" to "same-origin",
            "Cross-Origin-Embedder-Policy" to "require-corp",
            "Permissions-Policy" to
                "camera=(), microphone=(), geolocation=(), usb=(), serial=(), bluetooth=(), payment=(), " +
                "clipboard-read=(), clipboard-write=(), display-capture=(), fullscreen=()"
        )

        private val HEADER_NAME = Regex("^[a-z0-9-]{1,64}$")

        /** A MIME type without parameters: lowercase `type/subtype`, no space, no `;`. */
        private val MIME_TYPE = Regex("^[a-z]+/[a-z0-9.+-]{1,64}$")

        internal fun requireMimeType(mimeType: String) {
            require(MIME_TYPE.matches(mimeType)) { "Bad MIME type" }
        }

        internal fun contentType(mimeType: String): String = "$mimeType; charset=$CHARSET"

        private enum class Route(val path: String, val method: String, val asset: PanelAsset?) {
            INDEX("/index.html", "GET", PanelAssets.INDEX),
            STYLE("/panel.css", "GET", PanelAssets.STYLE),
            SCRIPT("/panel.js", "GET", PanelAssets.SCRIPT),
            STATE(STATE_PATH, "GET", null),
            SETTINGS(SETTINGS_PATH, "PUT", null)
        }

        /** The exact paths that the panel answers. */
        val PATHS: List<String> get() = Route.entries.map { it.path }

        /** The exact paths of the GET routes: the only paths that request interception may serve. */
        val GET_PATHS: List<String> get() = Route.entries.filter { it.method == "GET" }.map { it.path }

        fun reasonPhrase(status: Int): String = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            410 -> "Gone"
            413 -> "Content Too Large"
            415 -> "Unsupported Media Type"
            422 -> "Unprocessable Content"
            500 -> "Internal Server Error"
            else -> "Error"
        }

        internal fun errorJson(code: String): String = PanelSettingsContract.errorJson(code)
    }

    private val lock = Any()

    /** The settings session of this WebView session. Private: only the routes below and the bridge reach it. */
    private val settings = PanelSettingsContract(repository, available)

    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    /**
     * Ends this panel session and its settings session. Idempotent. After it returns, no request is served and
     * no write of this session can start. It waits for a write of this session that already runs; that write can
     * itself wait for writes of other sessions on the same repository (see the class text).
     */
    fun close() {
        synchronized(lock) { closed = true; settings.close() }
    }

    /**
     * The single entry point for the adapter's request interception (gate A5). [url] is the full URL text of the
     * request as the platform gives it (not a decoded path). Only `GET` with a URL in [PanelIntercept.URLS] reaches
     * [handle]; each other request gets a fixed 404. The result is never null, so the adapter never passes a
     * request on to the network.
     */
    fun intercept(method: String, url: String, headers: List<Pair<String, String>> = emptyList()): PanelResponse {
        val path = PanelIntercept.match(method, url) ?: return notFound()
        return handle(PanelRequest(method, path, headers))
    }

    /** The fixed 404 answer, with the security header set. */
    fun notFound(): PanelResponse = error(404, "not_found")

    /** The generic request core. Internal (YJ-080 N4): the adapter calls only [intercept] and the bridge. */
    internal fun handle(request: PanelRequest): PanelResponse = synchronized(lock) {
        if (closed) return notFound()
        val route = Route.entries.firstOrNull { it.path == request.path } ?: return notFound()
        if (request.method != route.method) return error(405, "method_not_allowed", mapOf("Allow" to route.method))
        val headers = normalize(request.headers) ?: return error(400, "bad_headers")
        headers["host"]?.let { if (it != HOST) return error(400, "bad_host") }
        headers["origin"]?.let { if (it != ORIGIN) return error(403, "bad_origin") }
        headers["sec-fetch-site"]?.let { if (it != "same-origin" && it != "none") return error(403, "cross_site") }
        if (route.method == "GET") {
            if (request.bodySize > 0) return error(400, "unexpected_body")
            route.asset?.let { return respond(200, it.mimeType, it.bytes()) }
            val state = stateJson() ?: return notFound()
            return json(200, state)
        }
        if (headers["origin"] != ORIGIN) return error(403, "bad_origin")
        if (headers["x-yajarvis"] != MARKER_VALUE) return error(403, "missing_marker")
        if (headers["content-type"] != JSON_TYPE) return error(415, "unsupported_type")
        if (request.isOversized) return error(413, "too_large")
        val body = request.body() ?: return error(400, "missing_body")
        val outcome = writeBody(headers["origin"], body)
        json(outcome.status, outcome.json)
    }

    /**
     * The read model for the bridge, under the lock: null after [close] (YJ-080 N2). The bridge maps null to
     * 410 `closed`, so no state reply leaves after [close] returned.
     */
    internal fun stateJsonOrNull(): String? = synchronized(lock) { if (closed) null else stateJson() }

    /**
     * The read model of the current settings as JSON: only the available keys. The caller holds the lock. Null
     * only when the private contract is closed, which [close] does under the same lock.
     */
    private fun stateJson(): String? = settings.stateJsonOrNull()

    /**
     * Applies one flat JSON write body: `{"revision":N, "<key>": <value>, ...}`. The caller holds the lock. The
     * origin check runs before the contract sees the body.
     */
    private fun writeBody(origin: String?, body: ByteArray): WriteOutcome {
        if (origin != ORIGIN) return WriteOutcome(403, errorJson("bad_origin"))
        return settings.update(body)
    }

    /**
     * Applies already parsed members. Both write paths pass the origin of the writer: the HTTP route passes its
     * `Origin` header (through [writeBody]), the bridge passes [PanelBridge.HANDSHAKE_TARGET_ORIGIN]. Each origin
     * other than [ORIGIN] gives 403. After [close] the result is 410 `closed`. The rest of the result is the
     * result of [PanelSettingsContract].
     *
     * For the bridge, this check compares a constant with itself (YJ-080 N5). It is not a security control and
     * proves nothing about the page. The control is in the adapter: it posts the port only with the exact target
     * origin [PanelBridge.HANDSHAKE_TARGET_ORIGIN], only after the load of [ENTRY_URL] finished (gate A7).
     */
    internal fun writeMembers(origin: String?, members: Map<String, JsonValue>): WriteOutcome = synchronized(lock) {
        if (closed) return WriteOutcome(410, errorJson("closed"))
        if (origin != ORIGIN) return WriteOutcome(403, errorJson("bad_origin"))
        settings.updateMembers(members)
    }

    /** Lowercase name to value, or null when the header set breaks the policy. */
    private fun normalize(headers: List<Pair<String, String>>): Map<String, String>? {
        if (headers.size > MAX_HEADERS) return null
        val out = HashMap<String, String>()
        for ((rawName, value) in headers) {
            val name = rawName.lowercase(java.util.Locale.ROOT)
            if (!HEADER_NAME.matches(name)) return null
            if (value.length > MAX_HEADER_CHARS || value.any { it.code < 0x20 || it.code == 0x7F }) return null
            if (out.put(name, value) != null) return null
        }
        return out
    }

    private fun json(status: Int, text: String) = respond(status, JSON_TYPE, text.toByteArray(Charsets.UTF_8))

    private fun error(status: Int, code: String, extra: Map<String, String> = emptyMap()) =
        respond(status, JSON_TYPE, errorJson(code).toByteArray(Charsets.UTF_8), extra)

    private fun respond(status: Int, mimeType: String, body: ByteArray, extra: Map<String, String> = emptyMap()): PanelResponse =
        PanelResponse(status, mimeType, LinkedHashMap(SECURITY_HEADERS).apply { putAll(extra) }, body)
}
