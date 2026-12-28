package local.yajarvis.panel

/**
 * The message protocol of the WebMessagePort between the page and the app. The page writes only through this
 * port; no object is injected into the page.
 *
 * Handshake (app to page): the app posts the text [HANDSHAKE] with exactly one port to [PanelApi.ORIGIN].
 * The page accepts the first such port only and ignores each later one.
 *
 * Request (page to app), one flat JSON object, at most [FlatJson.MAX_BYTES] bytes of ASCII:
 * - `{"type":"state","id":N}` reads the state;
 * - `{"type":"write","id":N,"revision":R,"<key>":<value>,...}` writes a patch with the same rules as
 *   `PUT /api/settings`.
 * `id` is an integer from 1 to [MAX_ID]. The page uses it to match the reply.
 *
 * Reply (app to page): `{"type":"result","id":N,"status":S,"body":<object>}`. `body` is the same object that
 * the HTTP route returns for that status. A message without a valid `id` gets `id` 0 and status 400 with
 * `bad_envelope`. After [close] each valid request gets status 410 with `closed`.
 * [onMessage] never throws.
 */
class PanelBridge(private val api: PanelApi) {
    companion object {
        const val HANDSHAKE = "yajarvis-panel-port-v1"
        const val MAX_ID = 1_000_000_000L
    }

    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    /** Ends the bridge. The app calls it when the panel closes, before it closes the port. */
    fun close() {
        closed = true
    }

    fun onMessage(message: String?): String {
        if (message == null || message.isEmpty()) return reply(0, 400, PanelApi.errorJson("bad_envelope"))
        if (message.length > FlatJson.MAX_BYTES) return reply(0, 413, PanelApi.errorJson("too_large"))
        val members = when (val parsed = FlatJson.parse(message.toByteArray(Charsets.UTF_8))) {
            is FlatJsonResult.Err ->
                return if (parsed.error == JsonError.TOO_LARGE) reply(0, 413, PanelApi.errorJson("too_large"))
                else reply(0, 400, PanelApi.errorJson("bad_envelope"))
            is FlatJsonResult.Ok -> parsed.members
        }
        val id = (members["id"] as? JsonValue.Num)?.value
        if (id == null || id < 1 || id > MAX_ID) return reply(0, 400, PanelApi.errorJson("bad_envelope"))
        val type = (members["type"] as? JsonValue.Str)?.value
        if (closed) return reply(id, 410, PanelApi.errorJson("closed"))
        return when (type) {
            "state" ->
                if (members.size == 2) reply(id, 200, api.stateJson())
                else reply(id, 400, PanelApi.errorJson("bad_envelope"))
            "write" -> {
                val rest = LinkedHashMap(members).apply { remove("type"); remove("id") }
                val outcome = api.writeMembers(rest)
                reply(id, outcome.status, outcome.json)
            }
            else -> reply(id, 400, PanelApi.errorJson("bad_envelope"))
        }
    }

    private fun reply(id: Long, status: Int, body: String): String =
        "{\"type\":\"result\",\"id\":$id,\"status\":$status,\"body\":$body}"
}
