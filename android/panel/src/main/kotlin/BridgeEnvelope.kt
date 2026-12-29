package local.yajarvis.panel

/**
 * The message protocol of the WebMessagePort between the page and the app. The page writes only through this
 * port; no object is injected into the page.
 *
 * Handshake (app to page): the app posts the text [HANDSHAKE] with exactly one port, with the target origin
 * exactly [HANDSHAKE_TARGET_ORIGIN]. The adapter never uses a wildcard or an empty target origin, and posts
 * only after the page load of [PanelApi.ENTRY_URL] finished. The platform then delivers the message only to a
 * page of that origin.
 * Security control (YJ-080 N5): this exact target origin of the adapter post is the only origin control of the
 * bridge path. The origin that the bridge passes to the write path is the same constant, so that comparison
 * proves nothing about the page and is not authentication. Gate A7 pins the target origin in the adapter.
 * The page accepts the first such port only and ignores each later one. The page also ignores a handshake
 * from a window source or from another origin; see `panel.js`. If no valid handshake arrives, the page stays
 * read-only and tells the user that changes are possible only in the app settings (safe failure).
 *
 * Request (page to app), one flat JSON object, at most [FlatJson.MAX_BYTES] bytes of ASCII:
 * - `{"type":"state","id":N}` reads the state;
 * - `{"type":"write","id":N,"revision":R,"<key>":<value>,...}` writes a patch with the same rules as
 *   `PUT /api/settings`.
 * `id` is an integer from 1 to [MAX_ID]. The page uses it to match the reply.
 *
 * Reply (app to page): `{"type":"result","id":N,"status":S,"body":<object>}`. `body` is the same object that
 * the HTTP route returns for that status. A message without a valid `id` gets `id` 0 and status 400 with
 * `bad_envelope`. After [close] (of the bridge or of its [PanelApi]) each valid request gets status 410 with
 * `closed`. [onMessage] and [close] share one lock: after [close] returns, no request of this bridge runs or
 * starts. A `state` request reads under the lock of the [PanelApi], so after [PanelApi.close] returns it also
 * gets 410. Writes go to the same write path as `PUT /api/settings`, with [HANDSHAKE_TARGET_ORIGIN] as the
 * origin of the writer.
 * [onMessage] never throws.
 *
 * Bounded work (YJ-080 N6): one message at a time is admitted. A message is at most [FlatJson.MAX_BYTES]
 * characters and does at most one short store write. [close] waits only for the message already admitted.
 * The adapter runs [onMessage] on a background handler, not on the main loop. It may call [close] on the main
 * loop: the wait is bounded by one short atomic local write.
 *
 * The adapter gets an instance only from `PanelGate.open`.
 */
class PanelBridge internal constructor(private val api: PanelApi) {
    companion object {
        const val HANDSHAKE = "yajarvis-panel-port-v1"
        const val MAX_ID = 1_000_000_000L

        /** The exact target origin of the handshake post, and the writer origin of each bridge write. */
        const val HANDSHAKE_TARGET_ORIGIN = PanelApi.ORIGIN
    }

    private val lock = Any()

    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed || api.isClosed

    /**
     * Ends the bridge and its [PanelApi]. Idempotent. The app calls it when the panel closes, before it closes
     * the port. A request that runs when [close] is called ends first.
     */
    fun close() {
        synchronized(lock) { closed = true }
        api.close()
    }

    fun onMessage(message: String?): String = synchronized(lock) { handleMessage(message) }

    private fun handleMessage(message: String?): String {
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
        if (isClosed) return reply(id, 410, PanelApi.errorJson("closed"))
        return when (type) {
            "state" -> {
                if (members.size != 2) return reply(id, 400, PanelApi.errorJson("bad_envelope"))
                val state = api.stateJsonOrNull() ?: return reply(id, 410, PanelApi.errorJson("closed"))
                reply(id, 200, state)
            }
            "write" -> {
                val rest = LinkedHashMap(members).apply { remove("type"); remove("id") }
                val outcome = api.writeMembers(HANDSHAKE_TARGET_ORIGIN, rest)
                reply(id, outcome.status, outcome.json)
            }
            else -> reply(id, 400, PanelApi.errorJson("bad_envelope"))
        }
    }

    private fun reply(id: Long, status: Int, body: String): String =
        "{\"type\":\"result\",\"id\":$id,\"status\":$status,\"body\":$body}"
}
