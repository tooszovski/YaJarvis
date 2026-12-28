package local.yajarvis.remote.scenario

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RemoteHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic fixtures. No real account, scenario or device data. */
internal object ScenarioFixtures {
    const val ID1 = "aaaaaaaa-0000-4000-8000-000000000001"
    const val ID2 = "aaaaaaaa-0000-4000-8000-000000000002"
    const val ID3 = "aaaaaaaa-0000-4000-8000-000000000003"

    fun catalog(firstActive: Boolean = true, includeFirst: Boolean = true): String {
        val first = if (includeFirst) """{"id":"$ID1","name":"Свет в комнате","is_active":$firstActive},""" else ""
        return """{"status":"ok","request_id":"synthetic-req-1",""" +
            """"rooms":[{"id":"room-1","name":"Комната","devices":["dev-1"]}],"groups":[],""" +
            """"devices":[{"id":"dev-1","name":"Лампа","type":"devices.types.light",""" +
            """"capabilities":[{"type":"devices.capabilities.on_off","state":{"instance":"on","value":false}}]}],""" +
            """"scenarios":[$first{"id":"$ID2","name":"Ночь","is_active":true},""" +
            """{"id":"$ID3","name":"Выключено","is_active":false},""" +
            """{"id":"../bad","name":"Плохой","is_active":true},""" +
            """{"id":"bad-name","name":"Имя""" + "\\t" + """с табуляцией","is_active":true}],""" +
            """"households":[]}"""
    }

    const val ACCEPTED = """{"status":"ok","request_id":"synthetic-req-2"}"""

    fun loaded(json: String = catalog(), generation: Long = 7): ScenarioCatalog =
        (ScenarioCodec.decodeCatalog(200, json.toByteArray(), generation) as CatalogResult.Loaded).catalog

    fun bind(list: ScenarioAllowlist, slot: ScenarioSlot, id: String, catalog: ScenarioCatalog): ScenarioAllowlist =
        (list.bind(slot, catalog.entries.single { it.id.value == id }, catalog) as BindResult.Bound).allowlist
}

class ScenarioCodecTest {
    @Test
    fun catalogRequestIsTheDocumentedGet() {
        val request = ScenarioCodec.catalogRequest(7)
        assertEquals(7, request.credentialGeneration)
        assertSame(RemoteHost.YANDEX_IOT, request.host)
        assertEquals("api.iot.yandex.net", request.host.authority)
        assertEquals(443, request.host.port)
        assertEquals(HttpMethod.GET, request.method)
        assertEquals("/v1.0/user/info", request.path)
        assertSame(AuthScheme.BEARER, request.auth)
        assertEquals("Authorization", request.auth.headerName)
        assertEquals("Bearer ", request.auth.valuePrefix)
        assertSame(CredentialSlot.YANDEX_SCENARIO_TOKEN, request.credential)
        assertNull(request.body())
        assertNull(request.contentType)
        assertEquals(listOf("Accept" to "application/json", "Accept-Encoding" to "identity"), request.fixedHeaders)
    }

    @Test
    fun launchRequestIsOneSegmentWithEmptyBody() {
        val request = ScenarioCodec.launchRequest(ScenarioId.parse(ScenarioFixtures.ID1)!!, 7)
        assertEquals(7, request.credentialGeneration)
        assertEquals(HttpMethod.POST, request.method)
        assertEquals("/v1.0/scenarios/${ScenarioFixtures.ID1}/actions", request.path)
        assertEquals(0, request.body()!!.size)
        assertNull(request.contentType)
        assertTrue(request.fixedHeaders.none { it.first.equals("Authorization", ignoreCase = true) })
    }

    @Test
    fun scenarioIdAcceptsOnlySafeBoundedSegments() {
        assertNotNull(ScenarioId.parse(ScenarioFixtures.ID1))
        assertNotNull(ScenarioId.parse("a".repeat(64)))
        for (bad in listOf("", "a".repeat(65), "../x", "a/b", "a%2Fb", "a b", "a?b", "a#b", "сценарий", "a.b", "a\\b")) {
            assertNull(bad, ScenarioId.parse(bad))
        }
    }

    @Test
    fun catalogKeepsOnlyScenarioFieldsAndSkipsUnsafeEntries() {
        val catalog = ScenarioFixtures.loaded()
        assertEquals(listOf(ScenarioFixtures.ID1, ScenarioFixtures.ID2, ScenarioFixtures.ID3), catalog.entries.map { it.id.value })
        assertEquals(listOf(true, true, false), catalog.entries.map { it.active })
        assertEquals(2, catalog.skipped)
        assertEquals(7, catalog.credentialGeneration)
        assertFalse(catalog.toString().contains("Лампа"))
        assertFalse(catalog.entries.toString().contains("Свет"))
    }

    @Test
    fun catalogIsStrict() {
        fun failure(status: Int, json: String) =
            (ScenarioCodec.decodeCatalog(status, json.toByteArray(), 1) as CatalogResult.Failed).failure
        assertEquals(ScenarioFailure.PROVIDER_REPORTED_ERROR, failure(200, """{"status":"error","request_id":"r","message":"x"}"""))
        assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failure(200, """{"request_id":"r","scenarios":[]}"""))
        assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failure(200, """{"status":"ok","status":"ok","scenarios":[]}"""))
        assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failure(200, """{"status":"ok","scenarios":[]} x"""))
        assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failure(200, """{"status":"ok"}"""))
        val duplicate = """{"status":"ok","scenarios":[{"id":"a1","name":"A","is_active":true},{"id":"a1","name":"B","is_active":true}]}"""
        assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failure(200, duplicate))
        val many = (1..201).joinToString(",") { """{"id":"s$it","name":"N","is_active":true}""" }
        assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failure(200, """{"status":"ok","scenarios":[$many]}"""))
        assertEquals(ScenarioFailure.ACCESS_REJECTED, failure(401, "{}"))
        assertEquals(ScenarioFailure.ACCESS_REJECTED, failure(403, "{}"))
        assertEquals(ScenarioFailure.SERVER_ERROR, failure(500, "{}"))
        assertEquals(ScenarioFailure.RATE_LIMITED, failure(429, "{}"))
        assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failure(302, "{}"))
    }

    @Test
    fun aDuplicateValidIdIsRefusedEvenWhenOneEntryIsMalformed() {
        fun decode(vararg items: String) =
            ScenarioCodec.decodeCatalog(200, """{"status":"ok","scenarios":[${items.joinToString(",")}]}""".toByteArray(), 1)
        val good = """{"id":"a1","name":"A","is_active":true}"""
        // The same ID with a bad name (a tab), an inactive flag, a missing name or a non-boolean flag.
        val shadows = listOf(
            """{"id":"a1","name":"B""" + "\\t" + """C","is_active":false}""",
            """{"id":"a1","is_active":false}""",
            """{"id":"a1","name":"B","is_active":"no"}""",
            """{"id":"a1","name":"B"}"""
        )
        for (shadow in shadows) {
            for (order in listOf(arrayOf(good, shadow), arrayOf(shadow, good))) {
                val result = decode(*order)
                assertEquals(order.joinToString(), ScenarioFailure.MALFORMED_RESPONSE, (result as CatalogResult.Failed).failure)
            }
        }
        // Two malformed entries of one valid ID are ambiguous too.
        assertTrue(decode(shadows[0], shadows[1]) is CatalogResult.Failed)
        // An invalid ID is skipped, not counted: two such entries are not a duplicate.
        val bad = """{"id":"../x","name":"B","is_active":true}"""
        val loaded = decode(good, bad, bad) as CatalogResult.Loaded
        assertEquals(listOf("a1"), loaded.catalog.entries.map { it.id.value })
        assertEquals(2, loaded.catalog.skipped)
    }

    @Test
    fun launchSuccessNeedsStatusOkAndRequestId() {
        fun decide(status: Int, json: String) = ScenarioCodec.decodeLaunch(status, json.toByteArray())
        assertEquals("synthetic-req-2", (decide(200, ScenarioFixtures.ACCEPTED) as LaunchDecision.Accepted).requestId)
        // HTTP 200 alone is never a success.
        assertSame(LaunchDecision.Unknown, decide(200, """{"status":"ok"}"""))
        assertSame(LaunchDecision.Unknown, decide(200, """{"status":"ok","request_id":""}"""))
        assertSame(LaunchDecision.Unknown, decide(200, """{"status":"OK","request_id":"r"}"""))
        assertSame(LaunchDecision.Unknown, decide(200, "not json"))
        assertSame(LaunchDecision.Unknown, decide(200, ""))
        assertSame(LaunchDecision.Unknown, decide(200, """{"status":"ok","request_id":"r","status":"ok"}"""))
        assertEquals(ScenarioFailure.PROVIDER_REPORTED_ERROR, (decide(200, """{"status":"error","request_id":"r"}""") as LaunchDecision.Rejected).failure)
        assertEquals(ScenarioFailure.BAD_REQUEST, (decide(400, "{}") as LaunchDecision.Rejected).failure)
        assertEquals(ScenarioFailure.ACCESS_REJECTED, (decide(401, "{}") as LaunchDecision.Rejected).failure)
        assertEquals(ScenarioFailure.NOT_FOUND, (decide(404, "{}") as LaunchDecision.Rejected).failure)
        assertEquals(ScenarioFailure.RATE_LIMITED, (decide(429, "{}") as LaunchDecision.Rejected).failure)
        // After a send, a server error or an unexpected status leaves the result unknown.
        assertSame(LaunchDecision.Unknown, decide(500, ScenarioFixtures.ACCEPTED))
        assertSame(LaunchDecision.Unknown, decide(502, "{}"))
        assertSame(LaunchDecision.Unknown, decide(202, ScenarioFixtures.ACCEPTED))
        assertSame(LaunchDecision.Unknown, decide(301, "{}"))
    }

    @Test
    fun allowlistBindsAtMostOneIdPerSlotForOneGeneration() {
        val catalog = ScenarioFixtures.loaded()
        val empty = ScenarioAllowlist.empty(7)
        val one = ScenarioFixtures.bind(empty, ScenarioSlot.ONE, ScenarioFixtures.ID1, catalog)
        assertEquals(1, one.revision)
        val inactive = catalog.entries.single { it.id.value == ScenarioFixtures.ID3 }
        assertEquals(BindRefusal.INACTIVE, (one.bind(ScenarioSlot.TWO, inactive, catalog) as BindResult.Refused).reason)
        val first = catalog.entries.single { it.id.value == ScenarioFixtures.ID1 }
        assertEquals(BindRefusal.DUPLICATE, (one.bind(ScenarioSlot.TWO, first, catalog) as BindResult.Refused).reason)
        val foreign = ScenarioFixtures.loaded().entries.first()
        assertEquals(BindRefusal.NOT_IN_CATALOG, (one.bind(ScenarioSlot.TWO, foreign, catalog) as BindResult.Refused).reason)
        val oldCatalog = ScenarioFixtures.loaded(generation = 6)
        val oldEntry = oldCatalog.entries.single { it.id.value == ScenarioFixtures.ID2 }
        assertEquals(BindRefusal.STALE_CATALOG, (one.bind(ScenarioSlot.TWO, oldEntry, oldCatalog) as BindResult.Refused).reason)
        // A new credential generation clears every binding.
        val replaced = one.forCredential(8)
        assertTrue(replaced.bindings.isEmpty())
        assertSame(one, one.forCredential(7))
        assertEquals(ScenarioSlot.entries.size, 3)
    }
}
