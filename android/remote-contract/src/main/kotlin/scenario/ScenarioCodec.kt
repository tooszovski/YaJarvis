package local.yajarvis.remote.scenario

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.PlainText
import local.yajarvis.remote.RemoteBudget
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.WireRequest
import local.yajarvis.remote.arr
import local.yajarvis.remote.bool
import local.yajarvis.remote.obj
import local.yajarvis.remote.parseOrNull
import local.yajarvis.remote.str

enum class ScenarioFailure {
    BAD_REQUEST,
    ACCESS_REJECTED,
    NOT_FOUND,
    RATE_LIMITED,
    SERVER_ERROR,
    PROVIDER_REPORTED_ERROR,
    MALFORMED_RESPONSE,
    TRANSPORT,
    CANCELLED,
    SCENARIO_MISSING,
    SCENARIO_INACTIVE
}

sealed interface CatalogResult {
    class Loaded(val catalog: ScenarioCatalog) : CatalogResult
    class Failed(val failure: ScenarioFailure) : CatalogResult
    /** Nothing was sent. */
    class Refused(val reason: ScenarioRefusal) : CatalogResult
}

/** The decision for one launch answer. Only [Accepted] is a success, and it means only "Yandex accepted". */
sealed interface LaunchDecision {
    class Accepted(val requestId: String) : LaunchDecision
    /** Yandex refused the request: 400, 401, 403, 404, 429, or 200 with status "error". */
    class Rejected(val failure: ScenarioFailure) : LaunchDecision
    /** A server error, an unexpected status or a malformed answer after the send: the scenario may have run. */
    data object Unknown : LaunchDecision
}

/**
 * The two documented routes of the Yandex smart home platform for user applications:
 * GET /v1.0/user/info (scope iot:view) and POST /v1.0/scenarios/{scenario_id}/actions (scope iot:control),
 * both with "Authorization: Bearer". The launch POST has no documented body; this codec sends an empty body.
 * The launch answer documents status "ok" and request_id. Error codes documented: 400, 401, 403, 404, 500.
 */
object ScenarioCodec {
    const val CATALOG_PATH = "/v1.0/user/info"
    const val MAX_SCENARIOS = 200
    const val MAX_NAME_UNITS = 128
    const val MAX_REQUEST_ID_UNITS = 128

    fun launchPath(id: ScenarioId): String = "/v1.0/scenarios/${id.value}/actions"

    /** [credentialGeneration]: the token generation that the transport must find in the slot, or send nothing. */
    fun catalogRequest(credentialGeneration: Long): WireRequest = WireRequest(
        RemoteHost.YANDEX_IOT, HttpMethod.GET, CATALOG_PATH, AuthScheme.BEARER,
        CredentialSlot.YANDEX_SCENARIO_TOKEN, credentialGeneration, null, RemoteBudget.YANDEX_CATALOG
    )

    /** [credentialGeneration]: the approved token generation. The transport refuses another one before the send. */
    fun launchRequest(id: ScenarioId, credentialGeneration: Long): WireRequest = WireRequest(
        RemoteHost.YANDEX_IOT, HttpMethod.POST, launchPath(id), AuthScheme.BEARER,
        CredentialSlot.YANDEX_SCENARIO_TOKEN, credentialGeneration, ByteArray(0), RemoteBudget.YANDEX_LAUNCH
    )

    /**
     * Extracts only scenarios[].id/name/is_active. A duplicate ID makes the whole catalog malformed. Each
     * syntactically valid ID counts before the name and is_active checks, so an entry with a bad name or flag
     * cannot hide a second entry of the same ID: the catalog is then ambiguous and refused.
     */
    fun decodeCatalog(status: Int, body: ByteArray, credentialGeneration: Long): CatalogResult {
        httpFailure(status)?.let { return CatalogResult.Failed(it) }
        val root = parseOrNull(body, RemoteBudget.YANDEX_CATALOG.json).obj()
            ?: return CatalogResult.Failed(ScenarioFailure.MALFORMED_RESPONSE)
        when (root["status"].str()) {
            "ok" -> Unit
            "error" -> return CatalogResult.Failed(ScenarioFailure.PROVIDER_REPORTED_ERROR)
            else -> return CatalogResult.Failed(ScenarioFailure.MALFORMED_RESPONSE)
        }
        val list = root["scenarios"].arr() ?: return CatalogResult.Failed(ScenarioFailure.MALFORMED_RESPONSE)
        if (list.size > MAX_SCENARIOS) return CatalogResult.Failed(ScenarioFailure.MALFORMED_RESPONSE)
        val entries = ArrayList<CatalogEntry>()
        val seen = HashSet<ScenarioId>()
        var skipped = 0
        for (item in list) {
            val fields = item.obj()
            val id = fields?.get("id").str()?.let { ScenarioId.parse(it) }
            // Counted before any other field check: a duplicate of a valid ID is refused in every order.
            if (id != null && !seen.add(id)) return CatalogResult.Failed(ScenarioFailure.MALFORMED_RESPONSE)
            val name = fields?.get("name").str()
            val active = fields?.get("is_active").bool()
            if (id == null || name == null || active == null || PlainText.problem(name, MAX_NAME_UNITS) != null) {
                skipped++
                continue
            }
            entries += CatalogEntry(id, name, active)
        }
        return CatalogResult.Loaded(ScenarioCatalog(entries, skipped, credentialGeneration))
    }

    /** HTTP 200 alone is not a success: the body must say status "ok" and carry a safe request_id. */
    fun decodeLaunch(status: Int, body: ByteArray): LaunchDecision {
        when (status) {
            200 -> Unit
            400 -> return LaunchDecision.Rejected(ScenarioFailure.BAD_REQUEST)
            401, 403 -> return LaunchDecision.Rejected(ScenarioFailure.ACCESS_REJECTED)
            404 -> return LaunchDecision.Rejected(ScenarioFailure.NOT_FOUND)
            429 -> return LaunchDecision.Rejected(ScenarioFailure.RATE_LIMITED)
            else -> return LaunchDecision.Unknown
        }
        val root = parseOrNull(body, RemoteBudget.YANDEX_LAUNCH.json).obj() ?: return LaunchDecision.Unknown
        return when (root["status"].str()) {
            "ok" -> {
                val requestId = root["request_id"].str()
                if (requestId != null && PlainText.problem(requestId, MAX_REQUEST_ID_UNITS) == null) {
                    LaunchDecision.Accepted(requestId)
                } else LaunchDecision.Unknown
            }
            "error" -> LaunchDecision.Rejected(ScenarioFailure.PROVIDER_REPORTED_ERROR)
            else -> LaunchDecision.Unknown
        }
    }

    /** Status mapping of the side-effect-free catalog GET. */
    private fun httpFailure(status: Int): ScenarioFailure? = when (status) {
        200 -> null
        400 -> ScenarioFailure.BAD_REQUEST
        401, 403 -> ScenarioFailure.ACCESS_REJECTED
        404 -> ScenarioFailure.NOT_FOUND
        429 -> ScenarioFailure.RATE_LIMITED
        in 500..599 -> ScenarioFailure.SERVER_ERROR
        else -> ScenarioFailure.MALFORMED_RESPONSE
    }
}
