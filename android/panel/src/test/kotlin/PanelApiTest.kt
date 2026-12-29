package local.yajarvis.panel

import local.yajarvis.settings.SettingsRegistry
import org.junit.Assert.*
import org.junit.Test

class PanelApiTest {
    private fun assertSecurityHeaders(response: PanelResponse) {
        for ((name, value) in PanelApi.SECURITY_HEADERS) assertEquals(name, value, response.headers[name])
        assertTrue(response.headers.keys.none { it.lowercase().startsWith("access-control") })
        assertTrue(response.reason.isNotEmpty())
    }

    private fun assertError(status: Int, code: String, response: PanelResponse) {
        assertEquals(response.bodyText(), status, response.status)
        assertEquals("application/json; charset=utf-8", response.contentType)
        assertEquals("{\"error\":\"$code\"}", response.bodyText())
        assertSecurityHeaders(response)
    }

    @Test
    fun exactlyFiveRoutesExist() {
        assertEquals(listOf("/index.html", "/panel.css", "/panel.js", "/api/state", "/api/settings"), PanelApi.PATHS)
        assertEquals("https://panel.yajarvis.invalid/index.html", PanelApi.ENTRY_URL)
    }

    @Test
    fun staticAssetsAreServedWithTypesAndHeaders() {
        val api = PanelFixture().api
        val expected = mapOf(
            "/index.html" to "text/html; charset=utf-8",
            "/panel.css" to "text/css; charset=utf-8",
            "/panel.js" to "text/javascript; charset=utf-8"
        )
        for ((path, type) in expected) {
            val response = api.handle(getRequest(path))
            assertEquals(200, response.status)
            assertEquals(type, response.contentType)
            assertArrayEquals(PanelAssets.byPath(path)!!.bytes(), response.body())
            assertSecurityHeaders(response)
        }
    }

    @Test
    fun stateIsTheSafeReadModel() {
        val response = PanelFixture().api.handle(getRequest("/api/state"))
        assertEquals(200, response.status)
        assertEquals("application/json; charset=utf-8", response.contentType)
        assertSecurityHeaders(response)
        val body = response.bodyText()
        assertTrue(body.all { it.code in 0x20..0x7E })
        assertFalse(body.contains('<') || body.contains('>') || body.contains('&'))
        assertTrue(body, body.startsWith("{\"revision\":0,\"settings\":[{\"key\":\"display.text_scale\",\"group\":\"display\",\"groupLabel\":\"\\u042d\\u043a\\u0440\\u0430\\u043d\","))
        assertEquals(9, body.occurrences("{\"key\":"))
        for (key in SettingsRegistry.all) assertEquals(key.id, 1, body.occurrences("\"key\":\"${key.id}\""))
        assertEquals(3, body.occurrences("\"web\":\"restrict_only\",\"kind\":\"flag\",\"value\":true"))
        assertEquals(6, body.occurrences("\"web\":\"read_write\""))
        assertEquals(2, body.occurrences("\"kind\":\"choice\""))
        assertTrue(body.contains("\"kind\":\"choice\",\"value\":\"normal\",\"options\":[{\"id\":\"normal\","))
        assertTrue(body.endsWith("}]}"))
    }

    @Test
    fun unknownPathsGive404() {
        val api = PanelFixture().api
        val paths = listOf(
            "", "/", "/index.htm", "/INDEX.HTML", "/index.html?x=1", "/index.html#a", "/index.html/", "//index.html",
            "/./index.html", "/../index.html", "/panel.js%00", "/%2e%2e/settings.json", "/api/state/", "/api/state?x",
            "/api/say", "/api/shell", "/api/logs/report", "/api", "/api/", "/settings.json", "/data/opt/jarvisd/settings.json",
            "index.html", "https://panel.yajarvis.invalid/index.html", "/favicon.ico"
        )
        for (path in paths) {
            for (method in listOf("GET", "PUT", "POST")) assertError(404, "not_found", api.handle(PanelRequest(method, path)))
        }
    }

    @Test
    fun otherMethodsGive405WithAllow() {
        val api = PanelFixture().api
        val cases = listOf(
            "/index.html" to listOf("POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH", "get", "TRACE", "CONNECT"),
            "/panel.js" to listOf("POST", "PUT", "OPTIONS"),
            "/api/state" to listOf("POST", "PUT", "DELETE", "HEAD", "OPTIONS"),
            "/api/settings" to listOf("GET", "POST", "PATCH", "DELETE", "HEAD", "OPTIONS", "put")
        )
        for ((path, methods) in cases) {
            for (method in methods) {
                val response = api.handle(PanelRequest(method, path, WRITE_HEADERS, "{}".toByteArray()))
                assertError(405, "method_not_allowed", response)
                assertEquals(if (path == "/api/settings") "PUT" else "GET", response.headers["Allow"])
            }
        }
    }

    @Test
    fun headerPolicyForReads() {
        val api = PanelFixture().api
        assertEquals(200, api.handle(getRequest("/api/state", listOf("Host" to "panel.yajarvis.invalid", "Origin" to "https://panel.yajarvis.invalid", "Sec-Fetch-Site" to "same-origin"))).status)
        assertEquals(200, api.handle(getRequest("/index.html", listOf("Sec-Fetch-Site" to "none", "Accept" to "text/html"))).status)
        assertError(400, "bad_host", api.handle(getRequest("/api/state", listOf("Host" to "192.168.1.10:8080"))))
        assertError(400, "bad_host", api.handle(getRequest("/api/state", listOf("host" to "PANEL.yajarvis.invalid"))))
        assertError(403, "bad_origin", api.handle(getRequest("/api/state", listOf("Origin" to "null"))))
        assertError(403, "bad_origin", api.handle(getRequest("/api/state", listOf("Origin" to "http://panel.yajarvis.invalid"))))
        assertError(403, "bad_origin", api.handle(getRequest("/api/state", listOf("Origin" to "https://evil.example"))))
        assertError(403, "cross_site", api.handle(getRequest("/api/state", listOf("Sec-Fetch-Site" to "cross-site"))))
        assertError(403, "cross_site", api.handle(getRequest("/index.html", listOf("Sec-Fetch-Site" to "same-site"))))
        assertError(400, "bad_headers", api.handle(getRequest("/api/state", listOf("Origin" to "https://panel.yajarvis.invalid", "origin" to "https://panel.yajarvis.invalid"))))
        assertError(400, "bad_headers", api.handle(getRequest("/api/state", listOf("Bad Name" to "x"))))
        assertError(400, "bad_headers", api.handle(getRequest("/api/state", listOf("" to "x"))))
        assertError(400, "bad_headers", api.handle(getRequest("/api/state", listOf("X-A" to "a\r\nX-B: b"))))
        assertError(400, "bad_headers", api.handle(getRequest("/api/state", listOf("X-A" to "x".repeat(PanelApi.MAX_HEADER_CHARS + 1)))))
        assertEquals(200, api.handle(getRequest("/api/state", listOf("X-A" to "x".repeat(PanelApi.MAX_HEADER_CHARS)))).status)
        assertError(400, "bad_headers", api.handle(getRequest("/api/state", (0..PanelApi.MAX_HEADERS).map { "X-H$it" to "1" })))
        assertEquals(200, api.handle(getRequest("/api/state", (1..PanelApi.MAX_HEADERS).map { "X-H$it" to "1" })).status)
        assertError(400, "unexpected_body", api.handle(PanelRequest("GET", "/api/state", emptyList(), "{}".toByteArray())))
        assertEquals(200, api.handle(PanelRequest("GET", "/api/state", emptyList(), ByteArray(0))).status)
    }

    @Test
    fun headerPolicyForWrites() {
        val fixture = PanelFixture()
        val api = fixture.api
        val body = "{\"revision\":0,\"display.digits_row\":false}"
        val origin = "Origin" to PanelApi.ORIGIN
        assertError(403, "missing_marker", api.handle(putRequest(body, listOf(origin, "Content-Type" to "application/json"))))
        assertError(403, "missing_marker", api.handle(putRequest(body, listOf(origin, "X-YaJarvis" to "2", "Content-Type" to "application/json"))))
        assertError(403, "missing_marker", api.handle(putRequest(body, listOf(origin, "X-YaJarvis" to "1 ", "Content-Type" to "application/json"))))
        assertError(415, "unsupported_type", api.handle(putRequest(body, listOf(origin, "X-YaJarvis" to "1"))))
        assertError(415, "unsupported_type", api.handle(putRequest(body, listOf(origin, "X-YaJarvis" to "1", "Content-Type" to "text/plain"))))
        assertError(415, "unsupported_type", api.handle(putRequest(body, listOf(origin, "X-YaJarvis" to "1", "Content-Type" to "application/json; charset=utf-8"))))
        assertError(415, "unsupported_type", api.handle(putRequest(body, listOf(origin, "X-YaJarvis" to "1", "Content-Type" to "application/x-www-form-urlencoded"))))
        assertError(400, "bad_headers", api.handle(putRequest(body, WRITE_HEADERS + ("Origin" to "https://evil.example"))))
        assertError(403, "bad_origin", api.handle(putRequest(body, WRITE_HEADERS.filter { it.first != "Origin" } + ("Origin" to "https://evil.example"))))
        assertError(400, "missing_body", api.handle(PanelRequest("PUT", "/api/settings", WRITE_HEADERS, null)))
        assertEquals(0, fixture.store.writes)
        assertEquals(0L, fixture.repository.current().revision)
        val ok = api.handle(putRequest(body, listOf("x-yajarvis" to "1", "content-type" to "application/json", "origin" to PanelApi.ORIGIN)))
        assertEquals(ok.bodyText(), 200, ok.status)
    }

    @Test
    fun putWithoutTheExactOriginIsRefused() {
        val fixture = PanelFixture()
        val body = "{\"revision\":0,\"display.digits_row\":false}"
        val rest = listOf("X-YaJarvis" to "1", "Content-Type" to "application/json")
        assertError(403, "bad_origin", fixture.api.handle(putRequest(body, rest)))
        for (origin in listOf("null", "", "https://panel.yajarvis.invalid/", "https://PANEL.yajarvis.invalid", "http://panel.yajarvis.invalid", "https://panel.yajarvis.invalid:443")) {
            assertError(403, "bad_origin", fixture.api.handle(putRequest(body, rest + ("Origin" to origin))))
        }
        assertEquals("the origin check runs before the marker check", "{\"error\":\"bad_origin\"}", fixture.api.handle(putRequest(body, emptyList())).bodyText())
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
        assertEquals("GET keeps the optional origin", 200, fixture.api.handle(getRequest("/api/state")).status)
    }

    @Test
    fun bodySizeLimit() {
        val fixture = PanelFixture()
        val base = "{\"revision\":0,\"display.digits_row\":false}"
        val atLimit = base + " ".repeat(FlatJson.MAX_BYTES - base.length)
        assertError(413, "too_large", fixture.api.handle(putRequest("$atLimit ")))
        assertError(413, "too_large", fixture.api.handle(putRequest("{" + " ".repeat(100_000) + "}")))
        assertEquals(0, fixture.store.writes)
        assertEquals(200, fixture.api.handle(putRequest(atLimit)).status)
    }

    @Test
    fun oversizedBodyIsNotCopiedOrKept() {
        val big = ByteArray(1_000_000) { ' '.code.toByte() }
        val request = PanelRequest("PUT", PanelApi.SETTINGS_PATH, WRITE_HEADERS, big)
        assertTrue(request.isOversized)
        assertEquals(big.size, request.bodySize)
        assertNull("an oversized body is not retained", request.body())
        val atLimit = PanelRequest("PUT", PanelApi.SETTINGS_PATH, WRITE_HEADERS, ByteArray(FlatJson.MAX_BYTES))
        assertFalse(atLimit.isOversized)
        assertEquals(FlatJson.MAX_BYTES, atLimit.body()!!.size)
        val none = PanelRequest("PUT", PanelApi.SETTINGS_PATH, WRITE_HEADERS, null)
        assertFalse(none.isOversized)
        assertEquals(0, none.bodySize)
        assertNull(none.body())
        val fixture = PanelFixture()
        assertError(413, "too_large", fixture.api.handle(request))
        assertError(400, "unexpected_body", fixture.api.handle(PanelRequest("GET", "/api/state", emptyList(), big)))
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun interceptMatchesOnlyTheExactGetUrls() {
        assertEquals(
            listOf(
                "https://panel.yajarvis.invalid/index.html", "https://panel.yajarvis.invalid/panel.css",
                "https://panel.yajarvis.invalid/panel.js", "https://panel.yajarvis.invalid/api/state"
            ),
            PanelIntercept.URLS
        )
        assertEquals("GET", PanelIntercept.METHOD)
        for (url in PanelIntercept.URLS) assertEquals(url, url.removePrefix(PanelApi.ORIGIN), PanelIntercept.match("GET", url))
        val urls = listOf(
            "", "/index.html", "index.html", "https://panel.yajarvis.invalid", "https://panel.yajarvis.invalid/",
            "https://panel.yajarvis.invalid/api/settings", "http://panel.yajarvis.invalid/index.html",
            "https://PANEL.yajarvis.invalid/index.html", "HTTPS://panel.yajarvis.invalid/index.html",
            "https://panel.yajarvis.invalid:443/index.html", "https://user@panel.yajarvis.invalid/index.html",
            "https://panel.yajarvis.invalid/index.html?x=1", "https://panel.yajarvis.invalid/index.html#a",
            "https://panel.yajarvis.invalid/index.html/", "https://panel.yajarvis.invalid//index.html",
            "https://panel.yajarvis.invalid/./index.html", "https://panel.yajarvis.invalid/x/../index.html",
            "https://panel.yajarvis.invalid/%69ndex.html", "https://panel.yajarvis.invalid/api%2Fstate",
            "https://panel.yajarvis.invalid/INDEX.HTML", "https://panel.yajarvis.invalid/index.html ",
            " https://panel.yajarvis.invalid/index.html", "https://panel.yajarvis.invalid.evil.example/index.html",
            "https://evil.example/index.html", "file:///android_asset/panel/index.html", "data:text/html,x",
            "https://panel.yajarvis.invalid/settings.json", "https://panel.yajarvis.invalid/api/logs/report"
        )
        for (url in urls) assertNull(url, PanelIntercept.match("GET", url))
        for (method in listOf("PUT", "POST", "HEAD", "OPTIONS", "get", "GET ", "")) {
            for (url in PanelIntercept.URLS) assertNull("$method $url", PanelIntercept.match(method, url))
        }
    }

    @Test
    fun interceptServesMatchesAndGives404ForTheRest() {
        val fixture = PanelFixture()
        val api = fixture.api
        val page = api.intercept("GET", PanelApi.ENTRY_URL)
        assertEquals(200, page.status)
        assertArrayEquals(PanelAssets.INDEX.bytes(), page.body())
        assertEquals(api.stateJsonOrNull(), api.intercept("GET", "${PanelApi.ORIGIN}/api/state").bodyText())
        assertError(400, "bad_host", api.intercept("GET", PanelApi.ENTRY_URL, listOf("Host" to "evil.example")))
        assertError(404, "not_found", api.intercept("PUT", "${PanelApi.ORIGIN}/api/settings", WRITE_HEADERS))
        assertError(404, "not_found", api.intercept("GET", "${PanelApi.ORIGIN}/api/settings"))
        assertError(404, "not_found", api.intercept("GET", "/index.html"))
        assertError(404, "not_found", api.notFound())
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun closedApiGives404AndRefusesWrites() {
        val fixture = PanelFixture()
        assertFalse(fixture.api.isClosed)
        fixture.api.close()
        fixture.api.close()
        assertTrue(fixture.api.isClosed)
        for (path in PanelApi.PATHS) assertError(404, "not_found", fixture.api.handle(getRequest(path)))
        for (url in PanelIntercept.URLS) assertError(404, "not_found", fixture.api.intercept("GET", url))
        assertError(404, "not_found", fixture.api.handle(putRequest("{\"revision\":0,\"display.digits_row\":false}")))
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun lockedStateReadIsNullAfterClose() {
        val fixture = PanelFixture()
        assertEquals(fixture.api.handle(getRequest("/api/state")).bodyText(), fixture.api.stateJsonOrNull())
        fixture.api.close()
        assertNull("no state read after close returned", fixture.api.stateJsonOrNull())
        assertNull(fixture.api.stateJsonOrNull())
    }

    @Test
    fun responseTypeIsTwoValidatedValues() {
        val api = PanelFixture().api
        val expected = mapOf(
            "/index.html" to "text/html",
            "/panel.css" to "text/css",
            "/panel.js" to "text/javascript",
            "/api/state" to "application/json"
        )
        for ((path, mime) in expected) {
            val response = api.handle(getRequest(path))
            assertEquals(path, 200, response.status)
            assertEquals(path, mime, response.mimeType)
            assertEquals(path, "utf-8", response.charset)
            assertEquals(path, "$mime; charset=utf-8", response.contentType)
            assertTrue(path, response.headers.keys.none { it.equals("Content-Type", ignoreCase = true) })
        }
        for (response in listOf(api.notFound(), api.handle(putRequest("{\"revision\":0}")), api.handle(getRequest("/api/state", listOf("Host" to "x"))))) {
            assertEquals("application/json", response.mimeType)
            assertEquals("utf-8", response.charset)
        }
        for (bad in listOf("", "text/html; charset=utf-8", "Text/html", "text/ html", "text", "text/html\r\n", "/html", "text/")) {
            assertThrows(bad, IllegalArgumentException::class.java) { PanelResponse(200, bad, emptyMap(), ByteArray(0)) }
        }
    }

    @Test
    fun closeWaitsForARunningWriteAndNoWriteStartsAfterIt() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val store = PanelMemoryStore().apply { onWrite = { entered.countDown(); release.await() } }
        val fixture = PanelFixture(store)
        var first: PanelResponse? = null
        val writer = Thread { first = fixture.api.handle(putRequest("{\"revision\":0,\"display.digits_row\":false}")) }
        writer.start()
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val closer = Thread { fixture.api.close() }
        closer.start()
        closer.join(300)
        assertTrue("close waits while a write holds the lock", closer.isAlive)
        release.countDown()
        writer.join(10_000)
        closer.join(10_000)
        assertFalse(closer.isAlive)
        assertEquals(200, first!!.status)
        store.onWrite = null
        assertError(404, "not_found", fixture.api.handle(putRequest("{\"revision\":1,\"display.digits_row\":true}")))
        assertEquals(1, store.writes)
    }

    @Test
    fun onlyAvailableKeysAreReadAndWritten() {
        val available = local.yajarvis.settings.SettingsAvailability.of(listOf(SettingsRegistry.DIAG_TTS, SettingsRegistry.TEXT_SCALE))
        val fixture = PanelFixture(available = available)
        val state = fixture.api.handle(getRequest("/api/state")).bodyText()
        assertEquals(2, state.occurrences("{\"key\":"))
        assertTrue(state.indexOf("\"key\":\"display.text_scale\"") in 0 until state.indexOf("\"key\":\"diagnostics.tts\""))
        assertFalse(state.contains("display.digits_row"))
        assertFalse(state.contains("diagnostics.background_probe"))
        val hidden = fixture.api.handle(putRequest("{\"revision\":0,\"display.digits_row\":false}"))
        assertEquals(422, hidden.status)
        assertEquals("an unavailable key is unknown and not echoed", "{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"unknown_key\"}]}", hidden.bodyText())
        val mixed = fixture.api.handle(putRequest("{\"revision\":0,\"display.text_scale\":\"huge\",\"diagnostics.audio_screen\":false}"))
        assertEquals("all or nothing", 422, mixed.status)
        assertEquals(0, fixture.store.writes)
        val ok = fixture.api.handle(putRequest("{\"revision\":0,\"display.text_scale\":\"huge\",\"diagnostics.tts\":false}"))
        assertEquals(200, ok.status)
        assertEquals(2, ok.bodyText().occurrences("{\"key\":"))
        val stale = fixture.api.handle(putRequest("{\"revision\":0,\"diagnostics.tts\":false}"))
        assertEquals(409, stale.status)
        assertEquals(2, stale.bodyText().occurrences("{\"key\":"))
        val none = PanelFixture(available = local.yajarvis.settings.SettingsAvailability.NONE)
        assertEquals("{\"revision\":0,\"settings\":[]}", none.api.handle(getRequest("/api/state")).bodyText())
        assertEquals(422, none.api.handle(putRequest("{\"revision\":0,\"display.text_scale\":\"huge\"}")).status)
        assertEquals(0, none.store.writes)
    }

    @Test
    fun corruptStoreGives500AndKeepsTheStoredText() {
        val store = PanelMemoryStore("garbage\n")
        val fixture = PanelFixture(store)
        val response = fixture.api.handle(putRequest("{\"revision\":0,\"display.digits_row\":false}"))
        assertEquals(500, response.status)
        assertTrue(response.bodyText().startsWith("{\"error\":\"store_failed\",\"state\":{\"revision\":0,"))
        val reply = fixture.bridge.onMessage("{\"type\":\"write\",\"id\":1,\"revision\":0,\"diagnostics.tts\":false}")
        assertTrue(reply, reply.startsWith("{\"type\":\"result\",\"id\":1,\"status\":500,"))
        assertEquals(0, store.writes)
        assertEquals("garbage\n", store.text)
    }

    @Test
    fun badJsonGives400WithFixedDetail() {
        val fixture = PanelFixture()
        val cases = mapOf(
            "" to "empty",
            "[]" to "not_object",
            "{\"revision\":0,\"revision\":0}" to "duplicate_key",
            "{\"revision\":0,\"display.text_scale\":{\"a\":1}}" to "nested",
            "{\"revision\":0,\"display.digits_row\":null}" to "null_value",
            "{\"revision\":0.0}" to "fraction",
            "{\"revision\":-1}" to "negative",
            "{\"revision\":0,\"display.text_scale\":\"l\\u0061rge\"}" to "escape",
            "{\"revision\":0} {}" to "trailing_data",
            "{\"revision\":0,\"display.text_scale\":\"Крупный\"}" to "not_ascii"
        )
        for ((body, detail) in cases) {
            val response = fixture.api.handle(putRequest(body))
            assertEquals(body, 400, response.status)
            assertEquals("{\"error\":\"bad_json\",\"detail\":\"$detail\"}", response.bodyText())
            assertSecurityHeaders(response)
        }
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun revisionMustBeANumber() {
        val fixture = PanelFixture()
        for (body in listOf("{\"display.digits_row\":false}", "{\"revision\":\"0\",\"display.digits_row\":false}", "{\"revision\":true,\"display.digits_row\":false}")) {
            assertError(400, "bad_revision", fixture.api.handle(putRequest(body)))
        }
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun validWriteReturnsNewState() {
        val fixture = PanelFixture()
        val response = fixture.api.handle(putRequest("{\"revision\":0,\"display.text_scale\":\"huge\",\"commands.clarify_youtube\":false,\"diagnostics.tts\":false}"))
        assertEquals(response.bodyText(), 200, response.status)
        assertSecurityHeaders(response)
        val body = response.bodyText()
        assertTrue(body.startsWith("{\"revision\":1,"))
        assertTrue(body.contains("\"key\":\"display.text_scale\"") && body.contains("\"kind\":\"choice\",\"value\":\"huge\""))
        assertEquals("huge", fixture.repository.current().choice(SettingsRegistry.TEXT_SCALE))
        assertFalse(fixture.repository.current().flag(SettingsRegistry.CLARIFY_YOUTUBE))
        assertFalse(fixture.repository.current().flag(SettingsRegistry.DIAG_TTS))
        assertEquals(1, fixture.store.writes)
        assertEquals(body, fixture.api.handle(getRequest("/api/state")).bodyText())
    }

    @Test
    fun staleRevisionGives409WithCurrentState() {
        val fixture = PanelFixture()
        assertEquals(200, fixture.api.handle(putRequest("{\"revision\":0,\"display.digits_row\":false}")).status)
        for (rev in listOf("0", "2", "999999999999999999")) {
            val response = fixture.api.handle(putRequest("{\"revision\":$rev,\"display.text_scale\":\"large\"}"))
            assertEquals(409, response.status)
            assertTrue(response.bodyText().startsWith("{\"error\":\"stale\",\"state\":{\"revision\":1,"))
            assertSecurityHeaders(response)
        }
        assertEquals("normal", fixture.repository.current().choice(SettingsRegistry.TEXT_SCALE))
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun invalidPatchIsRejectedAllOrNothing() {
        val cases = mapOf(
            "{\"revision\":0,\"display.digits_row\":false,\"yandex_token\":\"x\"}" to "{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"unknown_key\"}]}",
            "{\"revision\":0,\"display.digits_row\":false,\"display.text_scale\":true}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.text_scale\",\"reason\":\"wrong_type\"}]}",
            "{\"revision\":0,\"display.digits_row\":\"false\"}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.digits_row\",\"reason\":\"wrong_type\"}]}",
            "{\"revision\":0,\"display.digits_row\":0}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.digits_row\",\"reason\":\"wrong_type\"}]}",
            "{\"revision\":0,\"display.answer_seconds\":15}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.answer_seconds\",\"reason\":\"wrong_type\"}]}",
            "{\"revision\":0,\"display.answer_seconds\":\"15\"}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.answer_seconds\",\"reason\":\"not_in_list\"}]}",
            "{\"revision\":0,\"display.text_scale\":\"Large\"}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.text_scale\",\"reason\":\"not_in_list\"}]}",
            "{\"revision\":0,\"display.digits_row\":false,\"diagnostics.tts\":true}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"diagnostics.tts\",\"reason\":\"restrict_only\"}]}",
            "{\"revision\":0,\"diagnostics.audio_screen\":true}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"diagnostics.audio_screen\",\"reason\":\"restrict_only\"}]}",
            "{\"revision\":0,\"diagnostics.background_probe\":true}" to "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"diagnostics.background_probe\",\"reason\":\"restrict_only\"}]}",
            "{\"revision\":0}" to "{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"empty_patch\"}]}",
            "{\"revision\":0,\"<script>\":true}" to "{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"unknown_key\"}]}"
        )
        for ((body, expected) in cases) {
            val fixture = PanelFixture()
            val response = fixture.api.handle(putRequest(body))
            assertEquals(body, 422, response.status)
            assertEquals(body, expected, response.bodyText())
            assertSecurityHeaders(response)
            assertEquals(0, fixture.store.writes)
            assertEquals(body, fixture.api.handle(getRequest("/api/state")).bodyText(), PanelFixture().api.handle(getRequest("/api/state")).bodyText())
        }
    }

    @Test
    fun webCanTurnDiagnosticsOffButNotOn() {
        val fixture = PanelFixture()
        val off = fixture.api.handle(putRequest("{\"revision\":0,\"diagnostics.audio_screen\":false,\"diagnostics.tts\":false,\"diagnostics.background_probe\":false}"))
        assertEquals(200, off.status)
        assertEquals(3, off.bodyText().occurrences("\"web\":\"restrict_only\",\"kind\":\"flag\",\"value\":false"))
        val again = fixture.api.handle(putRequest("{\"revision\":1,\"diagnostics.tts\":false}"))
        assertEquals("no-op keeps revision", 200, again.status)
        assertTrue(again.bodyText().startsWith("{\"revision\":1,"))
        assertEquals(422, fixture.api.handle(putRequest("{\"revision\":1,\"diagnostics.tts\":true}")).status)
        assertFalse(fixture.repository.current().flag(SettingsRegistry.DIAG_TTS))
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun storeFailureGives500AndChangesNothing() {
        val fixture = PanelFixture(PanelMemoryStore().apply { failWrites = true })
        val response = fixture.api.handle(putRequest("{\"revision\":0,\"display.digits_row\":false}"))
        assertEquals(500, response.status)
        assertTrue(response.bodyText().startsWith("{\"error\":\"store_failed\",\"state\":{\"revision\":0,"))
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun requestAndResponseBodiesAreCopies() {
        val bytes = "{\"revision\":0,\"display.digits_row\":false}".toByteArray()
        val request = PanelRequest("PUT", "/api/settings", WRITE_HEADERS, bytes)
        bytes.fill(' '.code.toByte())
        assertEquals(200, PanelFixture().api.handle(request).status)
        val response = PanelFixture().api.handle(getRequest("/index.html"))
        response.body().fill(0)
        assertArrayEquals(PanelAssets.INDEX.bytes(), response.body())
    }
}
