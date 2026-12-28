package local.yajarvis.panel

import local.yajarvis.settings.ChoiceKey
import local.yajarvis.settings.FlagKey
import local.yajarvis.settings.RejectReason
import local.yajarvis.settings.Rejection
import local.yajarvis.settings.SettingValue
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsSnapshot
import local.yajarvis.settings.UpdateResult
import local.yajarvis.settings.Writer

/**
 * One request to the panel. [headers] keeps each header as the platform gives it, so the API can reject
 * duplicate names. The body is copied in and out.
 */
class PanelRequest(
    val method: String,
    val path: String,
    val headers: List<Pair<String, String>> = emptyList(),
    body: ByteArray? = null
) {
    private val data: ByteArray? = body?.copyOf()
    fun body(): ByteArray? = data?.copyOf()
}

class PanelResponse internal constructor(
    val status: Int,
    val contentType: String,
    /** Header names in canonical case. The map never holds a CORS header. */
    val headers: Map<String, String>,
    body: ByteArray
) {
    private val data: ByteArray = body.copyOf()
    fun body(): ByteArray = data.copyOf()
    fun bodyText(): String = String(data, Charsets.UTF_8)
    /** Non-empty reason phrase; the platform response object needs one. */
    val reason: String get() = PanelApi.reasonPhrase(status)
}

/** Result of one write. [json] is the response body: the new state, or a fixed error object. */
class WriteOutcome internal constructor(val status: Int, val json: String)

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
 * - PUT needs `X-YaJarvis: 1` (403), `Content-Type: application/json` exactly (415), a body (400) of at most
 *   [FlatJson.MAX_BYTES] bytes (413).
 * Write results: 200 new state; 400 bad JSON or bad revision; 409 stale revision with the current state; 422
 * rejected patch with fixed reasons; 500 store failure with the current state. Each response has the same
 * security header set and no CORS header. Error bodies hold fixed codes only; an unknown key is never echoed.
 */
class PanelApi(private val repository: SettingsRepository) {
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

        private const val JSON_CONTENT = "application/json; charset=utf-8"
        private val HEADER_NAME = Regex("^[a-z0-9-]{1,64}$")

        private enum class Route(val path: String, val method: String, val asset: PanelAsset?) {
            INDEX("/index.html", "GET", PanelAssets.INDEX),
            STYLE("/panel.css", "GET", PanelAssets.STYLE),
            SCRIPT("/panel.js", "GET", PanelAssets.SCRIPT),
            STATE(STATE_PATH, "GET", null),
            SETTINGS(SETTINGS_PATH, "PUT", null)
        }

        /** The exact paths that the panel answers. */
        val PATHS: List<String> get() = Route.entries.map { it.path }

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

        internal fun errorJson(code: String): String = StringBuilder("{\"error\":").appendJsonString(code).append('}').toString()
    }

    fun handle(request: PanelRequest): PanelResponse {
        val route = Route.entries.firstOrNull { it.path == request.path } ?: return error(404, "not_found")
        if (request.method != route.method) return error(405, "method_not_allowed", mapOf("Allow" to route.method))
        val headers = normalize(request.headers) ?: return error(400, "bad_headers")
        headers["host"]?.let { if (it != HOST) return error(400, "bad_host") }
        headers["origin"]?.let { if (it != ORIGIN) return error(403, "bad_origin") }
        headers["sec-fetch-site"]?.let { if (it != "same-origin" && it != "none") return error(403, "cross_site") }
        val body = request.body()
        if (route.method == "GET") {
            if (body != null && body.isNotEmpty()) return error(400, "unexpected_body")
            route.asset?.let { return respond(200, it.contentType, it.bytes()) }
            return json(200, stateJson())
        }
        if (headers["x-yajarvis"] != MARKER_VALUE) return error(403, "missing_marker")
        if (headers["content-type"] != JSON_TYPE) return error(415, "unsupported_type")
        if (body == null) return error(400, "missing_body")
        val outcome = writeBody(body)
        return json(outcome.status, outcome.json)
    }

    /** The read model of the current settings as JSON. */
    fun stateJson(): String = PanelReadModel.json(repository.current())

    /** Applies one flat JSON write body: `{"revision":N, "<key>": <value>, ...}`. */
    fun writeBody(body: ByteArray): WriteOutcome {
        if (body.size > FlatJson.MAX_BYTES) return WriteOutcome(413, errorJson("too_large"))
        return when (val parsed = FlatJson.parse(body)) {
            is FlatJsonResult.Err ->
                if (parsed.error == JsonError.TOO_LARGE) WriteOutcome(413, errorJson("too_large"))
                else WriteOutcome(400, badJson(parsed.error))
            is FlatJsonResult.Ok -> writeMembers(parsed.members)
        }
    }

    /** Applies already parsed members. The bridge calls this after it removes its envelope members. */
    internal fun writeMembers(members: Map<String, JsonValue>): WriteOutcome {
        val revision = members["revision"] as? JsonValue.Num ?: return WriteOutcome(400, errorJson("bad_revision"))
        val patch = LinkedHashMap<String, SettingValue>()
        val rejections = ArrayList<Rejection>()
        for ((name, value) in members) {
            if (name == "revision") continue
            if (SettingsRegistry.byId(name) == null) {
                rejections += Rejection(name, RejectReason.UNKNOWN_KEY)
                continue
            }
            when (value) {
                is JsonValue.Bool -> patch[name] = SettingValue.Flag(value.value)
                is JsonValue.Str -> patch[name] = SettingValue.Choice(value.value)
                is JsonValue.Num -> rejections += Rejection(name, RejectReason.WRONG_TYPE)
            }
        }
        if (rejections.isNotEmpty()) return WriteOutcome(422, PanelReadModel.rejectedJson(rejections))
        return when (val result = repository.update(revision.value, patch, Writer.WEB)) {
            is UpdateResult.Applied -> WriteOutcome(200, PanelReadModel.json(result.snapshot))
            is UpdateResult.Stale -> WriteOutcome(409, PanelReadModel.errorWithState("stale", result.current))
            is UpdateResult.Rejected -> WriteOutcome(422, PanelReadModel.rejectedJson(result.rejections))
            is UpdateResult.StoreFailed -> WriteOutcome(500, PanelReadModel.errorWithState("store_failed", result.current))
        }
    }

    private fun badJson(error: JsonError): String =
        StringBuilder("{\"error\":\"bad_json\",\"detail\":").appendJsonString(error.id).append('}').toString()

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

    private fun json(status: Int, text: String) = respond(status, JSON_CONTENT, text.toByteArray(Charsets.UTF_8))

    private fun error(status: Int, code: String, extra: Map<String, String> = emptyMap()) =
        respond(status, JSON_CONTENT, errorJson(code).toByteArray(Charsets.UTF_8), extra)

    private fun respond(status: Int, type: String, body: ByteArray, extra: Map<String, String> = emptyMap()): PanelResponse =
        PanelResponse(status, type, LinkedHashMap(SECURITY_HEADERS).apply { putAll(extra) }, body)
}

/**
 * The safe read model. It holds only the revision and, for each registry key in registry order, fixed strings
 * from the registry and the current value. Shape:
 * `{"revision":N,"settings":[{"key","group","groupLabel","label","web","kind","value"[,"options":[{"id","label"}]]}]}`
 * `web` is `read_write` or `restrict_only`; `kind` is `flag` or `choice`.
 */
internal object PanelReadModel {
    fun json(snapshot: SettingsSnapshot): String = StringBuilder().appendState(snapshot).toString()

    fun errorWithState(code: String, snapshot: SettingsSnapshot): String =
        StringBuilder("{\"error\":").appendJsonString(code).append(",\"state\":").appendState(snapshot).append('}').toString()

    /** Unknown keys are not echoed: such an entry has only the reason. */
    fun rejectedJson(rejections: List<Rejection>): String = buildString {
        append("{\"error\":\"rejected\",\"rejected\":[")
        rejections.forEachIndexed { index, rejection ->
            if (index > 0) append(',')
            append('{')
            val known = rejection.key?.let { SettingsRegistry.byId(it) }
            if (known != null) append("\"key\":").appendJsonString(known.id).append(',')
            append("\"reason\":").appendJsonString(rejection.reason.id)
            append('}')
        }
        append("]}")
    }

    private fun StringBuilder.appendState(snapshot: SettingsSnapshot): StringBuilder {
        append("{\"revision\":").append(snapshot.revision).append(",\"settings\":[")
        SettingsRegistry.all.forEachIndexed { index, key ->
            if (index > 0) append(',')
            append("{\"key\":").appendJsonString(key.id)
            append(",\"group\":").appendJsonString(key.group.id)
            append(",\"groupLabel\":").appendJsonString(key.group.label)
            append(",\"label\":").appendJsonString(key.label)
            append(",\"web\":").appendJsonString(key.webAccess.id)
            when (key) {
                is FlagKey -> append(",\"kind\":\"flag\",\"value\":").append(snapshot.flag(key))
                is ChoiceKey -> {
                    append(",\"kind\":\"choice\",\"value\":").appendJsonString(snapshot.choice(key))
                    append(",\"options\":[")
                    key.options.forEachIndexed { i, option ->
                        if (i > 0) append(',')
                        append("{\"id\":").appendJsonString(option.id).append(",\"label\":").appendJsonString(option.label).append('}')
                    }
                    append(']')
                }
            }
            append('}')
        }
        return append("]}")
    }
}
