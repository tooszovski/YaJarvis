package local.yajarvis.remote

import local.yajarvis.remote.ai.AiCodecs
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.ModelProfile
import local.yajarvis.remote.scenario.ScenarioCodec
import local.yajarvis.remote.scenario.ScenarioId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F8 (YJ-111): the exact HTTP/1.1 head that a transport writes before the credential header. */
class WireFramingTest {
    private val id = requireNotNull(ScenarioId.parse("aaaaaaaa-0000-4000-8000-000000000001"))

    private fun model(provider: AiProvider) =
        ModelProfile(provider, "synthetic-${provider.name.lowercase()}", "synthetic-model", "Синтетическая")

    /** The five closed routes: catalog GET, launch POST and one POST per AI provider. */
    private fun routes(text: String = "Привет"): List<WireRequest> =
        listOf(ScenarioCodec.catalogRequest(1), ScenarioCodec.launchRequest(id, 1)) +
            AiProvider.entries.map { AiCodecs.of(it).request(model(it), text, 1) }

    /** The head without the credential header and without the final empty line, as the KDoc defines it. */
    private fun head(request: WireRequest): List<String> =
        listOf("${request.method} ${request.path} HTTP/1.1") +
            (request.framingHeaders + request.fixedHeaders).map { (name, value) -> "$name: $value" }

    @Test
    fun eachRouteHasExactlyTheFramingHeadersInOrder() {
        val routes = routes()
        assertEquals(5, routes.size)
        for (request in routes) {
            val expected = buildList {
                add("Host" to request.host.authority)
                if (request.method == HttpMethod.POST) add("Content-Length" to request.bodySize.toString())
                add("Connection" to "close")
            }
            assertEquals(request.toString(), expected, request.framingHeaders)
        }
    }

    @Test
    fun goldenHeadsOfTheScenarioRoutes() {
        assertEquals(
            listOf(
                "GET /v1.0/user/info HTTP/1.1",
                "Host: api.iot.yandex.net",
                "Connection: close",
                "Accept: application/json",
                "Accept-Encoding: identity"
            ),
            head(ScenarioCodec.catalogRequest(1))
        )
        // The launch POST has an empty body: Content-Length 0 and no Content-Type.
        assertEquals(
            listOf(
                "POST /v1.0/scenarios/aaaaaaaa-0000-4000-8000-000000000001/actions HTTP/1.1",
                "Host: api.iot.yandex.net",
                "Content-Length: 0",
                "Connection: close",
                "Accept: application/json",
                "Accept-Encoding: identity"
            ),
            head(ScenarioCodec.launchRequest(id, 1))
        )
    }

    @Test
    fun goldenHeadsOfTheAiRoutes() {
        for (provider in AiProvider.entries) {
            val request = AiCodecs.of(provider).request(model(provider), "Привет", 1)
            val length = requireNotNull(request.body()).size
            assertEquals(
                provider.name,
                listOf(
                    "POST ${request.path} HTTP/1.1",
                    "Host: ${provider.host.authority}",
                    "Content-Length: $length",
                    "Connection: close",
                    "Accept: application/json",
                    "Accept-Encoding: identity",
                    "Content-Type: application/json"
                ),
                head(request)
            )
        }
    }

    @Test
    fun theContentLengthCountsUtf8BytesNotCharacters() {
        val request = AiCodecs.of(AiProvider.OPENAI).request(model(AiProvider.OPENAI), "Привет", 1)
        val bytes = requireNotNull(request.body())
        assertTrue(bytes.size > bytes.toString(Charsets.UTF_8).length)
        assertEquals(bytes.size.toString(), request.framingHeaders.single { it.first == "Content-Length" }.second)
        assertEquals(request.bodySize, bytes.size)
    }

    @Test
    fun noRouteCarriesAForbiddenOrRepeatedHeader() {
        val forbidden = setOf(
            "user-agent", "cookie", "authorization", "x-goog-api-key", "transfer-encoding", "expect", "keep-alive",
            "te", "upgrade", "trailer", "origin", "referer"
        )
        for (request in routes()) {
            val headers = request.framingHeaders + request.fixedHeaders
            val names = headers.map { it.first.lowercase() }
            assertEquals(request.toString(), names.size, names.toSet().size)
            for (name in names) {
                assertFalse("$request: $name", name in forbidden || name.startsWith("proxy-"))
            }
            // Printable ASCII only: a name or a value can never end a line or start a new header.
            for ((name, value) in headers) {
                assertTrue(name, name.isNotEmpty() && name.all { it in 'A'..'Z' || it in 'a'..'z' || it == '-' })
                assertTrue(value, value.isNotEmpty() && value.all { it.code in 0x20..0x7E })
            }
            assertEquals("close", headers.single { it.first == "Connection" }.second)
        }
    }

    @Test
    fun theTwoAddedTransportErrorsExist() {
        val names = TransportError.entries.map { it.name }
        assertTrue(names.containsAll(listOf("ROUTE_REFUSED", "PROTOCOL")))
        // The order of the older values does not change.
        assertEquals(
            listOf(
                "CONNECT", "TLS", "TIMEOUT", "CONNECTION_LOST", "BODY_TOO_LARGE", "REDIRECT_REFUSED",
                "COMPRESSED_REFUSED", "CANCELLED", "CREDENTIAL_CHANGED", "ADMISSION_REVOKED", "ADMISSION_NOT_CONSUMED"
            ),
            names.filter { it != "ROUTE_REFUSED" && it != "PROTOCOL" }
        )
    }
}
