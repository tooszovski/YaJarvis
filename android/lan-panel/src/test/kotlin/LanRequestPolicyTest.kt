package local.yajarvis.lan

import local.yajarvis.panel.PanelApi
import org.junit.Assert.*
import org.junit.Test

/** Exact Host and Origin, method and route, CSRF, framing, header limits and deadlines (YJ-122). */
class LanRequestPolicyTest {
    private companion object {
        /** "Key" with U+212A KELVIN SIGN, which lowercases to an ASCII "k". The raw name must be ASCII. */
        val KELVIN_NAME: String = String(Character.toChars(0x212A)) + "ey"

        /** A non-ASCII header value (U+00E9). */
        val E_ACUTE: String = String(Character.toChars(0xE9))
    }

    private fun replaced(headers: List<Pair<String, String>>, name: String, value: String?): List<Pair<String, String>> {
        val out = headers.filterNot { it.first.equals(name, ignoreCase = true) }.toMutableList()
        if (value != null) out += name to value
        return out
    }

    private fun assertError(status: Int, code: String, response: LanResponse) {
        assertEquals(response.bodyText(), status, response.status)
        assertEquals("{\"error\":\"$code\"}", response.bodyText())
    }

    @Test
    fun hostMustBeExactlyTheBoundAuthority() {
        val fixture = LanFixture()
        val client = fixture.pair()
        val good = fixture.apiHeaders(client.cookie)
        val hosts = listOf(
            null, "192.168.0.10", "192.168.0.10:443", "192.168.0.10:8444", "192.168.0.10.:8443", "192.168.0.11:8443",
            "localhost:8443", "attacker.example:8443", "panel.yajarvis.invalid", " 192.168.0.10:8443", "[::1]:8443",
            "192.168.0.10:08443", "user@192.168.0.10:8443", ""
        )
        for (host in hosts) {
            fixture.clock.advance(150)
            val response = fixture.send(fixture.request("GET", "/api/state", replaced(good, "Host", host)))
            assertError(400, if (host == " 192.168.0.10:8443") "bad_headers" else "bad_host", response)
        }
        fixture.clock.advance(1_000)
        val duplicate = good + ("host" to fixture.endpoint.authority)
        assertError(400, "duplicate_header", fixture.send(fixture.request("GET", "/api/state", duplicate)))
    }

    @Test
    fun forwardedHostSubstitutionIsRefused() {
        val fixture = LanFixture()
        val names = listOf(
            "Forwarded", "X-Forwarded-Host", "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Port", "X-Forwarded-Prefix",
            "X-Real-IP", "X-Original-URL", "X-Rewrite-URL", "X-Original-Host", "X-Host", "X-HTTP-Method-Override",
            "X-HTTP-Method", "X-Method-Override", "Via", "Proxy-Connection", "Authorization"
        )
        for (name in names) {
            fixture.clock.advance(150)
            val headers = fixture.apiHeaders() + (name to fixture.endpoint.authority)
            assertError(400, "forbidden_header", fixture.send(fixture.request("GET", "/index.html", headers)))
        }
    }

    @Test
    fun originMustBeExactForEachMutationAndForEachRequestThatSendsIt() {
        val fixture = LanFixture()
        val client = fixture.pair()
        val body = "{\"revision\":0,\"display.digits_row\":false}"
        val good = fixture.mutationHeaders(body, client.cookie, client.csrf)
        val origins = listOf(
            null, "null", "http://192.168.0.10:8443", "https://192.168.0.10", "https://192.168.0.10:8443/",
            "https://192.168.0.11:8443", "https://attacker.example", PanelApi.ORIGIN, "HTTPS://192.168.0.10:8443"
        )
        for (origin in origins) {
            fixture.clock.advance(600)
            val response = fixture.send(fixture.request("PUT", "/api/settings", replaced(good, "Origin", origin), body))
            assertError(403, "bad_origin", response)
            fixture.clock.advance(600)
            val readHeaders = replaced(fixture.apiHeaders(client.cookie), "Origin", origin ?: "null")
            assertError(403, "bad_origin", fixture.send(fixture.request("GET", "/api/state", readHeaders)))
        }
        assertEquals("no write passed", 0, fixture.store.writes)
        fixture.clock.advance(1_000)
        assertEquals(200, fixture.putSettings(client, body).status)
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun crossSiteFetchMetadataIsRefused() {
        val fixture = LanFixture()
        val client = fixture.pair()
        for (site in listOf("cross-site", "same-site", "", "Same-Origin")) {
            fixture.clock.advance(1_000)
            val read = fixture.send(fixture.request("GET", "/api/state", replaced(fixture.apiHeaders(client.cookie), "Sec-Fetch-Site", site)))
            assertError(403, "cross_site", read)
        }
        val body = "{\"revision\":0,\"display.digits_row\":false}"
        fixture.clock.advance(1_000)
        val navigationWrite = replaced(fixture.mutationHeaders(body, client.cookie, client.csrf), "Sec-Fetch-Site", "none")
        assertError(403, "cross_site", fixture.send(fixture.request("PUT", "/api/settings", navigationWrite, body)))
        fixture.clock.advance(1_000)
        val page = replaced(fixture.baseHeaders(), "Sec-Fetch-Site", "none")
        assertEquals("a typed address loads the page", 200, fixture.send(fixture.request("GET", "/index.html", page)).status)
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun csrfTokenIsRequiredAndBoundToTheSession() {
        val fixture = LanFixture()
        val a = fixture.pair()
        fixture.clock.advance(1_000)
        val b = fixture.pair()
        val body = "{\"revision\":0,\"display.digits_row\":false}"
        val tokens = listOf(null, "", b.csrf, a.csrf.uppercase(), a.csrf.dropLast(1), a.csrf + "0", a.cookie.substringAfter('='))
        for (token in tokens) {
            fixture.clock.advance(600)
            assertError(403, "bad_csrf", fixture.mutate("PUT", "/api/settings", body, a.cookie, token))
        }
        fixture.clock.advance(600)
        assertError(403, "bad_csrf", fixture.mutate("POST", "/api/logout", "{}", a.cookie, b.csrf))
        assertEquals(0, fixture.store.writes)
        assertEquals(2, fixture.gate.sessions().size)
        fixture.clock.advance(1_000)
        assertEquals(200, fixture.putSettings(a, body).status)
    }

    @Test
    fun markerHeaderIsRequiredOnEachApiRoute() {
        val fixture = LanFixture()
        val client = fixture.pair()
        val withoutMarker = replaced(fixture.apiHeaders(client.cookie), "X-YaJarvis", null)
        assertError(403, "missing_marker", fixture.send(fixture.request("GET", "/api/state", withoutMarker)))
        assertError(403, "missing_marker", fixture.send(fixture.request("GET", "/api/session", withoutMarker)))
        fixture.clock.advance(1_000)
        val body = "{\"code\":\"00000000\"}"
        val pair = replaced(fixture.mutationHeaders(body), "X-YaJarvis", "true")
        assertError(403, "missing_marker", fixture.send(fixture.request("POST", "/api/pair", pair, body)))
        assertEquals("assets need no marker", 200, fixture.send(fixture.request("GET", "/panel.js", fixture.baseHeaders())).status)
    }

    @Test
    fun routesAreExactAndOtherMethodsGet405() {
        val fixture = LanFixture()
        val targets = listOf(
            "/", "/index.html?x=1", "/index.html#a", "/INDEX.html", "/index.html/", "//index.html", "/./index.html",
            "/api/../index.html", "/%69ndex.html", "/api/state/", "https://192.168.0.10:8443/index.html", "*", "index.html",
            "/api/pair/complete?code=1", "/api/settings;x"
        )
        for (target in targets) {
            fixture.clock.advance(150)
            assertError(404, "not_found", fixture.send(fixture.request("GET", target, fixture.apiHeaders())))
        }
        val wrong = listOf(
            "POST" to "/api/state", "DELETE" to "/api/settings", "GET" to "/api/settings", "GET" to "/api/pair",
            "PUT" to "/index.html", "HEAD" to "/index.html", "OPTIONS" to "/api/settings", "get" to "/index.html",
            "CONNECT" to "/api/pair", "TRACE" to "/api/state"
        )
        for ((method, path) in wrong) {
            fixture.clock.advance(150)
            val response = fixture.send(fixture.request(method, path, fixture.apiHeaders()))
            assertEquals("$method $path", 405, response.status)
            val allow = LanRoute.entries.single { it.path == path }.method
            assertEquals(allow, response.headers.single { it.first == "Allow" }.second)
        }
        assertEquals(LanRoute.entries.size, LanRoute.entries.map { it.path }.toSet().size)
    }

    @Test
    fun framingIsUnambiguous() {
        val fixture = LanFixture()
        val client = fixture.pair()
        val body = "{\"revision\":0,\"display.digits_row\":false}"
        val good = fixture.mutationHeaders(body, client.cookie, client.csrf)
        val cases = listOf(
            replaced(good, "Content-Length", null) to "bad_length",
            replaced(good, "Content-Length", (body.length + 1).toString()) to "bad_length",
            replaced(good, "Content-Length", (body.length - 1).toString()) to "bad_length",
            replaced(good, "Content-Length", "+${body.length}") to "bad_length",
            replaced(good, "Content-Length", "0${body.length}") to "bad_length",
            replaced(good, "Content-Length", "${body.length}, ${body.length}") to "bad_length",
            (good + ("Content-Length" to body.length.toString())) to "duplicate_header",
            (good + ("Transfer-Encoding" to "chunked")) to "forbidden_header",
            (good + ("Transfer-Encoding" to "identity")) to "forbidden_header",
            (good + ("Content-Encoding" to "gzip")) to "forbidden_header",
            (good + ("Expect" to "100-continue")) to "forbidden_header",
            (good + ("Upgrade" to "h2c")) to "forbidden_header",
            (good + ("TE" to "trailers")) to "forbidden_header",
            (good + ("Trailer" to "X-YaJarvis")) to "forbidden_header"
        )
        for ((headers, code) in cases) {
            fixture.clock.advance(600)
            assertError(400, code, fixture.send(fixture.request("PUT", "/api/settings", headers, body)))
        }
        fixture.clock.advance(600)
        val getWithBody = fixture.request("GET", "/api/state", fixture.apiHeaders(client.cookie) + ("Content-Length" to "2"), "{}")
        assertError(400, "unexpected_body", fixture.send(getWithBody))
        fixture.clock.advance(600)
        val getWithLength = fixture.request("GET", "/api/state", fixture.apiHeaders(client.cookie) + ("Content-Length" to "0"))
        assertError(400, "unexpected_body", fixture.send(getWithLength))
        fixture.clock.advance(600)
        val getBodyOnly = fixture.request("GET", "/api/state", fixture.apiHeaders(client.cookie), "{}")
        assertError(400, "unexpected_body", fixture.send(getBodyOnly))
        for (version in listOf("HTTP/1.0", "HTTP/2", "http/1.1", "")) {
            fixture.clock.advance(600)
            assertError(400, "bad_version", fixture.send(fixture.request("GET", "/index.html", fixture.baseHeaders(), version = version)))
        }
        fixture.clock.advance(600)
        val wrongType = replaced(good, "Content-Type", "application/json; charset=utf-8")
        assertError(415, "unsupported_type", fixture.send(fixture.request("PUT", "/api/settings", wrongType, body)))
        fixture.clock.advance(600)
        assertError(415, "unsupported_type", fixture.send(fixture.request("PUT", "/api/settings", replaced(good, "Content-Type", "text/plain"), body)))
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun bodyLimitsAreCheckedFromTheDeclaredLength() {
        val fixture = LanFixture()
        val client = fixture.pair()
        assertEquals(2048, LanRequestPolicy.maxBodyBytes("PUT", "/api/settings"))
        assertEquals(LanLimits.MAX_PAIR_BODY_BYTES, LanRequestPolicy.maxBodyBytes("POST", "/api/pair"))
        assertEquals(0, LanRequestPolicy.maxBodyBytes("GET", "/api/state"))
        assertNull(LanRequestPolicy.maxBodyBytes("GET", "/api/settings"))
        assertNull(LanRequestPolicy.maxBodyBytes("PUT", "/unknown"))

        val base = "{\"revision\":0,\"display.digits_row\":false}"
        val atLimit = base + " ".repeat(2048 - base.length)
        fixture.clock.advance(1_000)
        assertEquals(200, fixture.putSettings(client, atLimit).status)
        fixture.clock.advance(1_000)
        assertError(413, "too_large", fixture.putSettings(client, "$atLimit "))
        fixture.clock.advance(1_000)
        val declaredOnly = replaced(fixture.mutationHeaders(base, client.cookie, client.csrf), "Content-Length", "99999")
        assertError(413, "too_large", fixture.send(fixture.request("PUT", "/api/settings", declaredOnly, base)))
        fixture.clock.advance(1_000)
        val pairBody = "{\"code\":\"" + "1".repeat(LanLimits.MAX_PAIR_BODY_BYTES) + "\"}"
        assertError(413, "too_large", fixture.mutate("POST", "/api/pair", pairBody))
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun headerLimits() {
        val fixture = LanFixture()
        val base = fixture.baseHeaders()
        val tooMany = base + (1..LanLimits.MAX_HEADERS).map { "X-Fixture-$it" to "1" }
        assertError(431, "headers_too_large", fixture.send(fixture.request("GET", "/index.html", tooMany)))
        fixture.clock.advance(1_000)
        val atCount = base + (1 until LanLimits.MAX_HEADERS).map { "X-Fixture-$it" to "1" }
        assertEquals(LanLimits.MAX_HEADERS, atCount.size)
        assertEquals(200, fixture.send(fixture.request("GET", "/index.html", atCount)).status)
        fixture.clock.advance(1_000)
        val longValue = base + ("X-Fixture" to "a".repeat(LanLimits.MAX_HEADER_VALUE_CHARS + 1))
        assertError(431, "headers_too_large", fixture.send(fixture.request("GET", "/index.html", longValue)))
        fixture.clock.advance(1_000)
        val atValue = base + ("X-Fixture" to "a".repeat(LanLimits.MAX_HEADER_VALUE_CHARS))
        assertEquals(200, fixture.send(fixture.request("GET", "/index.html", atValue)).status)
        fixture.clock.advance(1_000)
        val aggregate = base + (1..17).map { "X-Fixture-$it" to "a".repeat(1000) }
        assertError(431, "headers_too_large", fixture.send(fixture.request("GET", "/index.html", aggregate)))
        val bad = listOf(
            "X Fixture" to "1", "X-Fixture:" to "1", "" to "1", "X-Fixture" to "a\r\nX-Injected: 1", "X-Fixture" to "tab\there",
            "X-Fixture" to E_ACUTE, "X-Fixture" to " padded", "X-Fixture" to "padded ", KELVIN_NAME to "1"
        )
        for (header in bad) {
            fixture.clock.advance(150)
            assertError(400, "bad_headers", fixture.send(fixture.request("GET", "/index.html", base + header)))
        }
    }

    @Test
    fun slowRequestsAreRefusedAtTheDeadlines() {
        val fixture = LanFixture()
        val headers = fixture.baseHeaders()
        val now = fixture.clock.now
        fun timed(first: Long, headersDone: Long, bodyDone: Long) =
            LanRequest("GET", "/index.html", "HTTP/1.1", headers, null, first, headersDone, bodyDone)
        val slow = listOf(
            timed(now - LanLimits.HEADER_DEADLINE_MILLIS - 1, now, now),
            timed(now - 6_000, now - 6_000, now),
            timed(now - LanLimits.TOTAL_DEADLINE_MILLIS - 1, now - LanLimits.TOTAL_DEADLINE_MILLIS - 1, now - 6_000),
            timed(now + 1_000_000, now + 1_000_000, now + 1_000_000),
            timed(now, now - 1, now),
            timed(now, now, now - 1)
        )
        for (request in slow) {
            fixture.clock.advance(150)
            assertError(408, "timeout", fixture.send(request))
        }
        fixture.clock.advance(1_000)
        val t = fixture.clock.now
        val atDeadlines = LanRequest("GET", "/index.html", "HTTP/1.1", headers, null, t - 10_000, t - 5_000, t)
        assertEquals(200, fixture.send(atDeadlines).status)
    }

    @Test
    fun everyResponseHasTheSecurityHeadersAndClosesTheConnection() {
        val fixture = LanFixture()
        val responses = listOf(
            fixture.send(fixture.request("GET", "/index.html", fixture.baseHeaders())),
            fixture.get("/api/state"),
            fixture.get("/nope"),
            fixture.submitCode("00000000")
        )
        for (response in responses) {
            for ((name, value) in PanelApi.SECURITY_HEADERS) assertEquals(name, value, response.headers.single { it.first == name }.second)
            assertEquals("close", response.headers.single { it.first == "Connection" }.second)
            assertTrue(response.closeConnection)
            assertFalse(response.headers.any { it.first.startsWith("Access-Control", ignoreCase = true) })
            assertEquals(1, response.headers.count { it.first == "Content-Type" })
            assertTrue(response.body().size <= LanLimits.MAX_RESPONSE_BYTES)
        }
        assertTrue(PanelApi.CONTENT_SECURITY_POLICY.contains("media-src 'none'"))
        assertTrue(PanelApi.CONTENT_SECURITY_POLICY.contains("frame-src 'none'"))
    }

    @Test
    fun oversizedOrBadAssetFailsClosed() {
        val fixture = LanFixture()
        val big = LanPanelServer(fixture.gate, LanAssetSource { LanAsset("text/html", ByteArray(LanLimits.MAX_RESPONSE_BYTES + 1)) })
        val connection = (big.openConnection(fixture.tls) as LanConnectionOpen.Opened).connection
        assertError(500, "asset_unavailable", big.handle(connection, fixture.request("GET", "/index.html", fixture.baseHeaders())))
        val bad = LanPanelServer(fixture.gate, LanAssetSource { LanAsset("text/html; charset=x", ByteArray(1)) })
        fixture.clock.advance(1_000)
        val second = (bad.openConnection(fixture.tls) as LanConnectionOpen.Opened).connection
        assertError(500, "asset_unavailable", bad.handle(second, fixture.request("GET", "/index.html", fixture.baseHeaders())))
        val throwing = LanPanelServer(fixture.gate, LanAssetSource { throw IllegalStateException("asset fixture") })
        fixture.clock.advance(1_000)
        val third = (throwing.openConnection(fixture.tls) as LanConnectionOpen.Opened).connection
        val response = throwing.handle(third, fixture.request("GET", "/index.html", fixture.baseHeaders()))
        assertError(500, "asset_unavailable", response)
        assertFalse(response.bodyText().contains("fixture"))
    }
}
