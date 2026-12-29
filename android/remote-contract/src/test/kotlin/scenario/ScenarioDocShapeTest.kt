package local.yajarvis.remote.scenario

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RemoteHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * YJ-191 / G5: the Yandex smart home routes and answer shapes of the saved official documentation
 * (PROVIDER-EVIDENCE.md: platform-protocol, platform-user-info, platform-scenario). Every value is invented.
 */
class ScenarioDocShapeTest {
    @Test
    fun routesMatchTheDocumentedMethodsPathsAndHeader() {
        // platform-protocol: GET v1.0/user/info (iot:view), POST v1.0/scenarios/{scenario_id}/actions (iot:control).
        val catalog = ScenarioCodec.catalogRequest(1)
        val launch = ScenarioCodec.launchRequest(ScenarioId.parse(ID)!!, 1)
        for (request in listOf(catalog, launch)) {
            assertSame(RemoteHost.YANDEX_IOT, request.host)
            assertEquals("api.iot.yandex.net", request.host.authority)
            assertSame(AuthScheme.BEARER, request.auth)
        }
        assertEquals(HttpMethod.GET to "/v1.0/user/info", catalog.method to catalog.path)
        assertEquals(HttpMethod.POST to "/v1.0/scenarios/$ID/actions", launch.method to launch.path)
        // platform-scenario documents no request body.
        assertEquals(0, launch.bodySize)
    }

    @Test
    fun documentedLaunchAnswersDecode() {
        val ok = """{"request_id":"$REQUEST_ID","status":"ok"}"""
        assertEquals(REQUEST_ID, (ScenarioCodec.decodeLaunch(200, ok.toByteArray()) as LaunchDecision.Accepted).requestId)
        val notFound = """{"request_id":"$REQUEST_ID","status":"error","message":"Сценарий не найден"}"""
        val rejected = ScenarioCodec.decodeLaunch(404, notFound.toByteArray()) as LaunchDecision.Rejected
        assertEquals(ScenarioFailure.NOT_FOUND, rejected.failure)
    }

    @Test
    fun documentedCatalogShapeKeepsOnlyScenarioIdNameAndActiveFlag() {
        val body = """{"status":"ok","request_id":"$REQUEST_ID","rooms":[],"groups":[],"devices":[],""" +
            """"scenarios":[{"id":"$ID","name":"Тестовый сценарий","is_active":true},""" +
            """{"id":"$ID2","name":"Второй","is_active":false}],"households":[]}"""
        val catalog = (ScenarioCodec.decodeCatalog(200, body.toByteArray(), 3) as CatalogResult.Loaded).catalog
        assertEquals(listOf(ID to true, ID2 to false), catalog.entries.map { it.id.value to it.active })
        assertEquals(0, catalog.skipped)
    }

    private companion object {
        const val ID = "bbbbbbbb-0000-4000-8000-000000000001"
        const val ID2 = "bbbbbbbb-0000-4000-8000-000000000002"
        const val REQUEST_ID = "00000000-0000-4000-8000-0000000000aa"
    }
}
