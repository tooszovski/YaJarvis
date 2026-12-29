package local.yajarvis.connected.transport

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RemoteBudget
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.WireRequest
import local.yajarvis.remote.scenario.ScenarioId

/**
 * The closed route table of the transport (YJ-111 D1 step 1). It does not trust the codecs: it repeats host, method,
 * path form, auth scheme, slot, budget and body form for each of the five reviewed routes. A request that matches no
 * row is refused before the credential lease and before any network step.
 *
 * Grok stays in the table because the contract has it; YJ-111 F12 keeps its runtime slice NO-GO until the host is
 * confirmed. The runtime gates of the app decide whether any row is ever used.
 */
internal object RouteTable {
    enum class Route(
        val host: RemoteHost,
        val method: HttpMethod,
        val auth: AuthScheme,
        val slot: CredentialSlot,
        val budget: RemoteBudget
    ) {
        YANDEX_CATALOG(RemoteHost.YANDEX_IOT, HttpMethod.GET, AuthScheme.BEARER, CredentialSlot.YANDEX_SCENARIO_TOKEN, RemoteBudget.YANDEX_CATALOG),
        YANDEX_LAUNCH(RemoteHost.YANDEX_IOT, HttpMethod.POST, AuthScheme.BEARER, CredentialSlot.YANDEX_SCENARIO_TOKEN, RemoteBudget.YANDEX_LAUNCH),
        OPENAI_RESPONSES(RemoteHost.OPENAI, HttpMethod.POST, AuthScheme.BEARER, CredentialSlot.OPENAI_OWNER_KEY, RemoteBudget.EXTERNAL_AI),
        GEMINI_GENERATE(RemoteHost.GEMINI, HttpMethod.POST, AuthScheme.GOOGLE_API_KEY, CredentialSlot.GEMINI_OWNER_KEY, RemoteBudget.EXTERNAL_AI),
        GROK_CHAT(RemoteHost.GROK, HttpMethod.POST, AuthScheme.BEARER, CredentialSlot.GROK_OWNER_KEY, RemoteBudget.EXTERNAL_AI)
    }

    private const val YANDEX_CATALOG_PATH = "/v1.0/user/info"
    private const val YANDEX_LAUNCH_PREFIX = "/v1.0/scenarios/"
    private const val YANDEX_LAUNCH_SUFFIX = "/actions"
    private const val OPENAI_PATH = "/v1/responses"
    private const val GEMINI_PREFIX = "/v1beta/models/"
    private const val GEMINI_SUFFIX = ":generateContent"
    private const val GROK_PATH = "/v1/chat/completions"
    private val GEMINI_MODEL = Regex("[a-z0-9][a-z0-9._-]{0,63}")

    /** The matching route, or null. Null means: send nothing, read no credential, open nothing. */
    fun match(request: WireRequest): Route? {
        val route = Route.entries.firstOrNull {
            it.host == request.host && it.method == request.method && pathMatches(it, request.path)
        } ?: return null
        if (request.auth != route.auth || request.credential != route.slot) return null
        if (request.credential.namespace != route.slot.namespace) return null
        if (request.budget !== route.budget) return null
        return if (bodyMatches(route, request)) route else null
    }

    private fun pathMatches(route: Route, path: String): Boolean = when (route) {
        Route.YANDEX_CATALOG -> path == YANDEX_CATALOG_PATH
        Route.YANDEX_LAUNCH -> between(path, YANDEX_LAUNCH_PREFIX, YANDEX_LAUNCH_SUFFIX)?.let { ScenarioId.parse(it) } != null
        Route.OPENAI_RESPONSES -> path == OPENAI_PATH
        Route.GEMINI_GENERATE -> between(path, GEMINI_PREFIX, GEMINI_SUFFIX)?.let { GEMINI_MODEL.matches(it) } == true
        Route.GROK_CHAT -> path == GROK_PATH
    }

    /** The middle part of [path] between [prefix] and [suffix], or null. */
    private fun between(path: String, prefix: String, suffix: String): String? {
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) return null
        if (path.length <= prefix.length + suffix.length) return null
        return path.substring(prefix.length, path.length - suffix.length)
    }

    private fun bodyMatches(route: Route, request: WireRequest): Boolean {
        val body = request.body()
        try {
            return when (route) {
                // GET: no body at all.
                Route.YANDEX_CATALOG -> body == null && request.bodySize == 0
                // The launch POST: an empty body, Content-Length 0.
                Route.YANDEX_LAUNCH -> body != null && body.isEmpty()
                // One JSON body of 1 byte to the request budget.
                else -> body != null && body.size in 1..route.budget.maxRequestBytes &&
                    request.contentType == "application/json"
            }
        } finally {
            body?.fill(0)
        }
    }
}

/**
 * The HTTP/1.1 request head of YJ-111 F8, built in RAM without the credential. It checks the exact framing and content
 * headers again, so a changed contract fails closed instead of writing an unexpected header.
 */
internal object RequestHead {
    /** The head limit without the credential header (YJ-111 D1 step 2). */
    const val MAX_HEAD_BYTES = 8 * 1024

    /** Request line, framing headers and content headers, each line ended by CR LF. Null: refuse the route. */
    fun encode(request: WireRequest): ByteArray? {
        if (!request.path.all { pathChar(it) }) return null
        val headers = request.framingHeaders + request.fixedHeaders
        if (headers != expected(request)) return null
        val text = StringBuilder()
        text.append(request.method.name).append(' ').append(request.path).append(" HTTP/1.1\r\n")
        for ((name, value) in headers) {
            if (!token(name) || !value.all { valueChar(it) }) return null
            text.append(name).append(": ").append(value).append("\r\n")
        }
        if (text.length > MAX_HEAD_BYTES) return null
        return text.toString().toByteArray(Charsets.US_ASCII)
    }

    /** `Name: prefix` of the credential header, without the value. Null: refuse the route. */
    fun credentialPrefix(auth: AuthScheme): ByteArray? {
        if (!token(auth.headerName) || !auth.valuePrefix.all { valueChar(it) }) return null
        return "${auth.headerName}: ${auth.valuePrefix}".toByteArray(Charsets.US_ASCII)
    }

    private fun expected(request: WireRequest): List<Pair<String, String>> = buildList {
        add("Host" to request.host.authority)
        if (request.method == HttpMethod.POST) add("Content-Length" to request.bodySize.toString())
        add("Connection" to "close")
        add("Accept" to "application/json")
        add("Accept-Encoding" to "identity")
        if (request.bodySize > 0) add("Content-Type" to "application/json")
    }

    private fun pathChar(c: Char) =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '/' || c == '-' || c == '_' || c == '.' || c == ':'

    private fun valueChar(c: Char) = c.code in 0x20..0x7E

    fun token(name: String) = name.isNotEmpty() && name.all { tchar(it) }

    /** RFC 9110 tchar. */
    fun tchar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "!#\$%&'*+-.^_`|~"
}
