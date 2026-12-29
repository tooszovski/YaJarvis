package local.yajarvis.panel

import local.yajarvis.settings.ChoiceKey
import local.yajarvis.settings.FlagKey
import local.yajarvis.settings.RejectReason
import local.yajarvis.settings.Rejection
import local.yajarvis.settings.SettingValue
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsSnapshot
import local.yajarvis.settings.UpdateResult
import local.yajarvis.settings.Writer

/**
 * Result of one settings contract call (a read or a write). [status] is one of [PanelSettingsContract.STATUSES];
 * [json] is the body object for that status: the state, or a fixed error object.
 */
class WriteOutcome internal constructor(val status: Int, val json: String)

/**
 * The transport-independent settings contract of the panel (YJ-114, P0 of the YJ-112 design): the safe read
 * model and the revision-based, all-or-nothing update. One instance is one settings session.
 *
 * Transport rules stay outside. This class has no route, no request metadata, no client identity, no
 * authentication and no lifecycle of a page. Each transport applies its own rules before it calls this class:
 * - the in-app WebView session owns a private instance and keeps its exact request rules and its origin check;
 * - a future authenticated LAN transport gets its own instance from `PanelGate.openSettings`, only after its own
 *   pairing, session, request and limit checks pass. It must use its own origin, never the synthetic WebView one.
 * A session grants nothing that the native code does not have already: it writes only as [Writer.WEB], so a
 * restrict-only flag can go to false only, and it covers only the keys of [available].
 *
 * Calls and results:
 *
 * | Call             | Status | Body                                                                  |
 * |------------------|--------|-----------------------------------------------------------------------|
 * | [read]           | 200    | read model: revision and the available settings                       |
 * | [update]         | 200    | new read model (a no-op keeps the revision)                            |
 * |                  | 400    | `bad_json` with a fixed detail, or `bad_revision`                     |
 * |                  | 409    | `stale` with the current read model                                   |
 * |                  | 413    | `too_large`: more than [MAX_BODY_BYTES] bytes                         |
 * |                  | 422    | `rejected` with fixed reasons; an unknown or unavailable key is absent |
 * |                  | 500    | `store_failed` with the current read model; nothing changed            |
 * | each, after close | 410   | `closed`                                                               |
 *
 * The update body is one strict flat JSON object (see [FlatJson]): `{"revision":N,"<key>":<value>,...}`. A
 * duplicate key, a nested value, a non-ASCII byte, more than [FlatJson.MAX_MEMBERS] members or a string above
 * [FlatJson.MAX_STRING] characters is a 400 before any change. No result echoes a value of the request, an
 * unknown key or an unavailable key. A rejected request changes nothing and writes nothing.
 *
 * Revision rules: the patch is validated first (422), then the revision is compared (409). Only the repository
 * compares and commits, under its own lock, so two sessions on one repository never both commit the same
 * revision. A transport must never retry a write by itself. After a lost result it reads, then the user decides.
 *
 * Close: after [close] returns, each call of this session gives 410 before any parse, and no commit of this
 * session can start. [read], [update], [updateMembers] and [close] share one lock, so a call of this session
 * that runs when [close] is called ends first. Close does not reverse a completed commit. Close of one session
 * has no effect on another session. This is the only close guarantee: the time that [close] waits has no fixed
 * limit when other sessions write (see below).
 *
 * Bounded work (YJ-080 N6): one call of this session at a time holds the session lock. A call does at most one
 * parse of at most [MAX_BODY_BYTES] bytes and at most one short atomic local store write (see `SettingsStore`).
 * The transport must refuse a larger body before it reads it in full. Lock order: transport, then this contract,
 * then the repository, then the store. No code path takes these locks in the reverse order, and the store never
 * calls back.
 *
 * Limit of that bound: all sessions of one repository share the repository lock. A call of this session can
 * wait for that lock while it holds the session lock, while other sessions commit. JVM monitors do not refuse
 * excess waiters and are not fair, so the session lock gives no "one mutation, no queue" limit across sessions.
 * Before a transport opens more than one session on a repository, it must add one shared admission control for
 * all sessions of that repository: at most one admitted mutation, and a fixed refusal (not a wait) for each other
 * mutation. See `PanelGate.openSettings`.
 *
 * Pure: no platform API, no network, no file, no storage of its own and no listener.
 */
class PanelSettingsContract internal constructor(
    private val repository: SettingsRepository,
    private val available: SettingsAvailability
) {
    companion object {
        /** The largest update body in bytes. */
        const val MAX_BODY_BYTES = FlatJson.MAX_BYTES

        /** Each status that a call of this contract can return. */
        val STATUSES: Set<Int> = setOf(200, 400, 409, 410, 413, 422, 500)

        private const val REVISION = "revision"

        internal fun errorJson(code: String): String = StringBuilder("{\"error\":").appendJsonString(code).append('}').toString()
    }

    private val lock = Any()

    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    /** Ends this session. Idempotent. After it returns, no call is served and no commit can start. */
    fun close() {
        synchronized(lock) { closed = true }
    }

    /** The read model of the available keys (200), or 410 after [close]. */
    fun read(): WriteOutcome = synchronized(lock) {
        if (closed) closedOutcome() else WriteOutcome(200, stateJson())
    }

    /**
     * Applies one flat JSON update body. The body is copied before the parse, so a later change of the caller's
     * array has no effect. See the class table for the results.
     */
    fun update(body: ByteArray): WriteOutcome = synchronized(lock) {
        if (closed) return closedOutcome()
        if (body.size > MAX_BODY_BYTES) return WriteOutcome(413, errorJson("too_large"))
        when (val parsed = FlatJson.parse(body.copyOf())) {
            is FlatJsonResult.Err ->
                if (parsed.error == JsonError.TOO_LARGE) WriteOutcome(413, errorJson("too_large"))
                else WriteOutcome(400, badJson(parsed.error))
            is FlatJsonResult.Ok -> commit(parsed.members)
        }
    }

    /** Applies members that the strict reader already parsed. Internal: the in-app message port uses it. */
    internal fun updateMembers(members: Map<String, JsonValue>): WriteOutcome = synchronized(lock) {
        if (closed) closedOutcome() else commit(members)
    }

    /** The read model under the lock: null after [close]. */
    internal fun stateJsonOrNull(): String? = synchronized(lock) { if (closed) null else stateJson() }

    /** The caller holds the lock. */
    private fun stateJson(): String = PanelReadModel.json(repository.current(), available)

    private fun closedOutcome() = WriteOutcome(410, errorJson("closed"))

    /** The caller holds the lock and checked [closed]. */
    private fun commit(members: Map<String, JsonValue>): WriteOutcome {
        val revision = members[REVISION] as? JsonValue.Num ?: return WriteOutcome(400, errorJson("bad_revision"))
        val patch = LinkedHashMap<String, SettingValue>()
        val rejections = ArrayList<Rejection>()
        for ((name, value) in members) {
            if (name == REVISION) continue
            if (SettingsRegistry.byId(name) == null || !available.isAvailable(name)) {
                rejections += Rejection(name, RejectReason.UNKNOWN_KEY)
                continue
            }
            when (value) {
                is JsonValue.Bool -> patch[name] = SettingValue.Flag(value.value)
                is JsonValue.Str -> patch[name] = SettingValue.Choice(value.value)
                is JsonValue.Num -> rejections += Rejection(name, RejectReason.WRONG_TYPE)
            }
        }
        if (rejections.isNotEmpty()) return WriteOutcome(422, PanelReadModel.rejectedJson(rejections, available))
        return when (val result = repository.update(revision.value, patch, Writer.WEB)) {
            is UpdateResult.Applied -> WriteOutcome(200, PanelReadModel.json(result.snapshot, available))
            is UpdateResult.Stale -> WriteOutcome(409, PanelReadModel.errorWithState("stale", result.current, available))
            is UpdateResult.Rejected -> WriteOutcome(422, PanelReadModel.rejectedJson(result.rejections, available))
            is UpdateResult.StoreFailed -> WriteOutcome(500, PanelReadModel.errorWithState("store_failed", result.current, available))
        }
    }

    private fun badJson(error: JsonError): String =
        StringBuilder("{\"error\":\"bad_json\",\"detail\":").appendJsonString(error.id).append('}').toString()
}

/**
 * The safe read model. It holds only the revision and, for each available key in registry order, fixed strings
 * from the registry and the current value. A key outside the availability is absent. Shape:
 * `{"revision":N,"settings":[{"key","group","groupLabel","label","web","kind","value"[,"options":[{"id","label"}]]}]}`
 * `web` is `read_write` or `restrict_only`; `kind` is `flag` or `choice`.
 */
internal object PanelReadModel {
    fun json(snapshot: SettingsSnapshot, available: SettingsAvailability): String =
        StringBuilder().appendState(snapshot, available).toString()

    fun errorWithState(code: String, snapshot: SettingsSnapshot, available: SettingsAvailability): String =
        StringBuilder("{\"error\":").appendJsonString(code).append(",\"state\":").appendState(snapshot, available).append('}').toString()

    /** Unknown and unavailable keys are not echoed: such an entry has only the reason. */
    fun rejectedJson(rejections: List<Rejection>, available: SettingsAvailability): String = buildString {
        append("{\"error\":\"rejected\",\"rejected\":[")
        rejections.forEachIndexed { index, rejection ->
            if (index > 0) append(',')
            append('{')
            val known = rejection.key?.let { SettingsRegistry.byId(it) }?.takeIf { available.isAvailable(it) }
            if (known != null) append("\"key\":").appendJsonString(known.id).append(',')
            append("\"reason\":").appendJsonString(rejection.reason.id)
            append('}')
        }
        append("]}")
    }

    private fun StringBuilder.appendState(snapshot: SettingsSnapshot, available: SettingsAvailability): StringBuilder {
        append("{\"revision\":").append(snapshot.revision).append(",\"settings\":[")
        available.keys.forEachIndexed { index, key ->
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
