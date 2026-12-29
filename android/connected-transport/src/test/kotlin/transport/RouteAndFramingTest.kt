package local.yajarvis.connected.transport

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RemoteBudget
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.WireRequest
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.scenario.ScenarioCodec
import local.yajarvis.remote.scenario.ScenarioId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TR: the closed route table and the exact request bytes (YJ-111 F8, D1 steps 1, 2, 7 and 9). */
class RouteAndFramingTest {
    private val id = requireNotNull(ScenarioId.parse("aaaaaaaa-0000-4000-8000-000000000001"))

    /** The five reviewed routes, built by the real codecs. */
    private fun routes(): List<WireRequest> =
        listOf(ScenarioCodec.catalogRequest(7), ScenarioCodec.launchRequest(id, 7)) +
            AiProvider.entries.map { ContractAccess.aiRequest(it, "Привет, $USER_CANARY", 7) }

    private fun expectedBytes(request: WireRequest): ByteArray {
        val head = "${request.method} ${request.path} HTTP/1.1\r\n" +
            (request.framingHeaders + request.fixedHeaders).joinToString("") { (name, value) -> "$name: $value\r\n" }
        val credential = "${request.auth.headerName}: ${request.auth.valuePrefix}$SECRET_CANARY\r\n\r\n"
        return (head + credential).toByteArray(Charsets.US_ASCII) + (request.body() ?: ByteArray(0))
    }

    @Test
    fun eachRouteWritesTheGoldenBytesOnceAfterTheBoundary() {
        for (request in routes()) {
            val rig = Rig(request)
            val result = response(rig.run())
            assertEquals(200, result.status)
            assertEquals("{}", result.body().toString(Charsets.UTF_8))
            assertTrue("$request", rig.consumed())
            assertArrayEquals("$request", expectedBytes(request), rig.channel.written.toByteArray())
            assertEquals(1, rig.channel.writes)
            assertEquals(0, rig.channel.writesBeforeConsume)
            // Exact slot and generation, one lease, one copy, closed.
            assertEquals(listOf(request.credential to 7L), rig.leases.requested)
            assertEquals(1, rig.leases.opened)
            assertEquals(1, rig.leases.copies)
            assertEquals(1, rig.leases.closes)
            // One connection to the fixed host of the route, closed once at the end.
            assertEquals(listOf(request.host), rig.channels.hosts)
            assertEquals(1, rig.channel.closes)
            assertEquals(1, rig.watchdog.started)
            assertEquals(1, rig.watchdog.stopped)
            assertEquals(0, rig.watchdog.aborts)
            // The secret leaves the lease only after the TLS checks, and the lease closes before the write.
            assertEquals(
                listOf("lease", "open", "RESOLVE", "CONNECT", "HANDSHAKE", "copy", "lease-close", "WRITE", "READ", "close"),
                rig.log
            )
            // Each buffer that held the secret is erased.
            assertTrue(rig.channel.writeArrays.all(::allZero))
            assertTrue(rig.leases.targets.all(::allZero))
            assertFalse(result.toString().contains(SECRET_CANARY))
        }
    }

    @Test
    fun goldenScenarioRequestsLiterally() {
        val catalog = Rig(ScenarioCodec.catalogRequest(7))
        response(catalog.run())
        assertEquals(
            "GET /v1.0/user/info HTTP/1.1\r\n" +
                "Host: api.iot.yandex.net\r\n" +
                "Connection: close\r\n" +
                "Accept: application/json\r\n" +
                "Accept-Encoding: identity\r\n" +
                "Authorization: Bearer $SECRET_CANARY\r\n" +
                "\r\n",
            catalog.writtenText()
        )
        // The launch POST has Content-Length 0, no Content-Type and no body.
        val launch = Rig(ScenarioCodec.launchRequest(id, 7))
        response(launch.run())
        assertEquals(
            "POST /v1.0/scenarios/aaaaaaaa-0000-4000-8000-000000000001/actions HTTP/1.1\r\n" +
                "Host: api.iot.yandex.net\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n" +
                "Accept: application/json\r\n" +
                "Accept-Encoding: identity\r\n" +
                "Authorization: Bearer $SECRET_CANARY\r\n" +
                "\r\n",
            launch.writtenText()
        )
    }

    @Test
    fun theSecretOccursOnceAsTheLastHeader() {
        for (request in routes()) {
            val rig = Rig(request)
            response(rig.run())
            val text = rig.writtenText()
            assertEquals("$request", 1, occurrences(text, SECRET_CANARY))
            val line = "${request.auth.headerName}: ${request.auth.valuePrefix}$SECRET_CANARY\r\n"
            val headEnd = text.indexOf("\r\n\r\n") + 4
            // The credential line ends the head: directly before the empty line, after every other header.
            assertEquals("$request", headEnd - 2, text.indexOf(line) + line.length)
            assertEquals(request.bodySize, rig.channel.written.size() - headEnd)
            // Gemini uses its key header with no prefix; the others use Bearer.
            val expectedName = if (request.host == RemoteHost.GEMINI) "x-goog-api-key" else "Authorization"
            assertTrue(line.startsWith(expectedName))
            // No header outside the contract.
            for (forbidden in listOf("User-Agent", "Transfer-Encoding", "Expect", "Keep-Alive", "Cookie", "Proxy-", "TE:")) {
                assertFalse("$request: $forbidden", text.contains(forbidden))
            }
        }
    }

    @Test
    fun theRouteTableAcceptsExactlyTheFiveCodecRoutes() {
        val matched = routes().map { assertNotNull(it.toString(), RouteTable.match(it)); RouteTable.match(it) }
        assertEquals(RouteTable.Route.entries.toList(), matched)
    }

    @Test
    fun anOffTableRequestIsRefusedBeforeAnyPort() {
        val json = "{}".toByteArray()
        val bad = listOf(
            // Another host for the catalog path.
            ContractAccess.wireRequest(RemoteHost.OPENAI, HttpMethod.GET, "/v1.0/user/info", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, null, RemoteBudget.YANDEX_CATALOG),
            // Another method.
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.POST, "/v1.0/user/info", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, ByteArray(0), RemoteBudget.YANDEX_LAUNCH),
            // Another auth scheme.
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.GET, "/v1.0/user/info", AuthScheme.GOOGLE_API_KEY,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, null, RemoteBudget.YANDEX_CATALOG),
            // A slot of the other namespace.
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.GET, "/v1.0/user/info", AuthScheme.BEARER,
                CredentialSlot.OPENAI_OWNER_KEY, 7, null, RemoteBudget.YANDEX_CATALOG),
            // Another budget.
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.GET, "/v1.0/user/info", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, null, RemoteBudget.EXTERNAL_AI),
            // Launch paths with an invalid scenario ID, an extra segment, no ID.
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.POST, "/v1.0/scenarios/a.b/actions", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, ByteArray(0), RemoteBudget.YANDEX_LAUNCH),
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.POST, "/v1.0/scenarios/abc/def/actions", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, ByteArray(0), RemoteBudget.YANDEX_LAUNCH),
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.POST, "/v1.0/scenarios/actions", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, ByteArray(0), RemoteBudget.YANDEX_LAUNCH),
            // A launch with a body.
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.POST, "/v1.0/scenarios/abc/actions", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, json, RemoteBudget.EXTERNAL_AI),
            // The AI path with GET, another auth, another slot, an empty body.
            ContractAccess.wireRequest(RemoteHost.OPENAI, HttpMethod.GET, "/v1/responses", AuthScheme.BEARER,
                CredentialSlot.OPENAI_OWNER_KEY, 7, null, RemoteBudget.EXTERNAL_AI),
            ContractAccess.wireRequest(RemoteHost.OPENAI, HttpMethod.POST, "/v1/responses", AuthScheme.GOOGLE_API_KEY,
                CredentialSlot.OPENAI_OWNER_KEY, 7, json, RemoteBudget.EXTERNAL_AI),
            ContractAccess.wireRequest(RemoteHost.OPENAI, HttpMethod.POST, "/v1/responses", AuthScheme.BEARER,
                CredentialSlot.GROK_OWNER_KEY, 7, json, RemoteBudget.EXTERNAL_AI),
            ContractAccess.wireRequest(RemoteHost.OPENAI, HttpMethod.POST, "/v1/responses", AuthScheme.BEARER,
                CredentialSlot.OPENAI_OWNER_KEY, 7, ByteArray(0), RemoteBudget.EXTERNAL_AI),
            // The path of one provider on the host of another.
            ContractAccess.wireRequest(RemoteHost.GROK, HttpMethod.POST, "/v1/responses", AuthScheme.BEARER,
                CredentialSlot.GROK_OWNER_KEY, 7, json, RemoteBudget.EXTERNAL_AI),
            ContractAccess.wireRequest(RemoteHost.YANDEX_IOT, HttpMethod.POST, "/v1/responses", AuthScheme.BEARER,
                CredentialSlot.YANDEX_SCENARIO_TOKEN, 7, json, RemoteBudget.EXTERNAL_AI),
            // Gemini with Bearer, an unreviewed model form, another method of the API.
            ContractAccess.wireRequest(RemoteHost.GEMINI, HttpMethod.POST, "/v1beta/models/synthetic-model:generateContent",
                AuthScheme.BEARER, CredentialSlot.GEMINI_OWNER_KEY, 7, json, RemoteBudget.EXTERNAL_AI),
            ContractAccess.wireRequest(RemoteHost.GEMINI, HttpMethod.POST, "/v1beta/models/Model:generateContent",
                AuthScheme.GOOGLE_API_KEY, CredentialSlot.GEMINI_OWNER_KEY, 7, json, RemoteBudget.EXTERNAL_AI),
            ContractAccess.wireRequest(RemoteHost.GEMINI, HttpMethod.POST, "/v1beta/models/synthetic-model:streamGenerateContent",
                AuthScheme.GOOGLE_API_KEY, CredentialSlot.GEMINI_OWNER_KEY, 7, json, RemoteBudget.EXTERNAL_AI)
        )
        for (request in bad) {
            val rig = Rig(request)
            val result = failure(rig.run())
            assertEquals("$request", TransportError.ROUTE_REFUSED, result.error)
            assertFalse(result.mayHaveBeenSent)
            // No credential read, no connection, no watchdog, no consume, no byte.
            assertTrue(rig.leases.requested.isEmpty())
            assertTrue(rig.channels.hosts.isEmpty())
            assertEquals(0, rig.watchdog.started)
            assertFalse(rig.consumed())
            assertEquals(0, rig.channel.writes)
            assertTrue(rig.log.isEmpty())
        }
    }

    @Test
    fun theBudgetIsTheSmallerOfTheCallAndTheRoute() {
        val catalog = Rig(ScenarioCodec.catalogRequest(7))
        response(catalog.run(remaining = 40_000))
        // Connect budget 5 s for resolve, connect and handshake together; the whole attempt within 15 s.
        assertEquals(5_000L, catalog.channel.timeouts[Step.RESOLVE])
        assertEquals(5_000L, catalog.channel.timeouts[Step.HANDSHAKE])
        assertEquals(15_000L, catalog.channel.readTimeouts.first())
        val short = Rig(ContractAccess.aiRequest(AiProvider.OPENAI, "x", 7))
        response(short.run(remaining = 3_000))
        assertEquals(3_000L, short.channel.timeouts[Step.CONNECT])
        assertEquals(3_000L, short.channel.readTimeouts.first())
    }

    @Test
    fun theConnectStepsShareOneBudget() {
        val rig = Rig(ScenarioCodec.catalogRequest(7))
        rig.channel.hook = { step -> if (step == Step.RESOLVE) rig.clock.now += 1_200 }
        response(rig.run())
        assertEquals(5_000L, rig.channel.timeouts[Step.RESOLVE])
        assertEquals(3_800L, rig.channel.timeouts[Step.CONNECT])
        assertEquals(3_800L, rig.channel.timeouts[Step.HANDSHAKE])
        assertEquals(13_800L, rig.channel.readTimeouts.first())
    }

    @Test
    fun noTimeLeftOrACancelBeforeTheCallTouchesNoPort() {
        val late = Rig(ScenarioCodec.catalogRequest(7))
        val timeout = failure(late.run(remaining = 0))
        assertEquals(TransportError.TIMEOUT, timeout.error)
        assertFalse(timeout.mayHaveBeenSent)
        assertTrue(late.log.isEmpty())
        val cancelled = Rig(ScenarioCodec.catalogRequest(7))
        cancelled.cancel.cancel()
        val stop = failure(cancelled.run())
        assertEquals(TransportError.CANCELLED, stop.error)
        assertFalse(stop.mayHaveBeenSent)
        assertTrue(cancelled.log.isEmpty())
        assertFalse(cancelled.consumed())
    }
}
