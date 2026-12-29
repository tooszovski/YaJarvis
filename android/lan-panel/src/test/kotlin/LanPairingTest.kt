package local.yajarvis.lan

import local.yajarvis.settings.SettingsRegistry
import org.junit.Assert.*
import org.junit.Test

/** Enable and disable, the local pairing window, one-use challenge, local approval and the session issue (YJ-122). */
class LanPairingTest {

    @Test
    fun aNewGateIsDisabledAndNoBrowserInputEnablesIt() {
        val fixture = LanFixture(enable = false)
        assertFalse(fixture.gate.isEnabled)
        assertNull(fixture.gate.endpoint())
        val refused = fixture.server.openConnection(fixture.tls)
        assertTrue("no connection while disabled", refused is LanConnectionOpen.Refused)
        assertEquals(LanConnectionRefusal.DISABLED, (refused as LanConnectionOpen.Refused).reason)
        assertTrue("no pairing window while disabled", fixture.gate.armPairing() is PairingArm.Refused)
        assertFalse(fixture.gate.isEnabled)
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun enableNeedsAPrivateEndpointAndAValidCertificateIdAndIsExplicit() {
        val fixture = LanFixture(enable = false)
        assertEquals(LanEnableResult.INVALID_CERTIFICATE, fixture.gate.enable(fixture.endpoint, "fixture"))
        assertEquals(LanEnableResult.INVALID_CERTIFICATE, fixture.gate.enable(fixture.endpoint, "AB".repeat(32)))
        assertFalse(fixture.gate.isEnabled)
        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        assertEquals(LanEnableResult.ALREADY_ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        assertEquals(fixture.endpoint, fixture.gate.endpoint())
        fixture.gate.disable(LanStopReason.LOCAL_DISABLE)
        assertFalse(fixture.gate.isEnabled)
        assertEquals(LanStopReason.LOCAL_DISABLE, fixture.gate.lastStopReason())
    }

    @Test
    fun endpointIsOnePrivateIpv4AddressAndOneFixedPort() {
        for (address in listOf("192.168.0.10", "10.0.0.2", "172.16.5.4", "172.31.255.254")) {
            assertNotNull(address, LanEndpoint.of(address, 8443))
        }
        val refused = listOf(
            "0.0.0.0", "127.0.0.1", "8.8.8.8", "172.32.0.1", "169.254.1.1", "192.168.0.256", "192.168.00.1",
            "192.168.0", "192.168.0.1.1", " 192.168.0.1", "192.168.0.1 ", "+192.168.0.1", "::", "::1", "fd00::1",
            "fe80::1", "[fd00::1]", "localhost", "panel.local", ""
        )
        for (address in refused) assertNull(address, LanEndpoint.of(address, 8443))
        for (port in listOf(0, 80, 443, 1023, 65536, -1)) assertNull("port $port", LanEndpoint.of("192.168.0.10", port))
        val endpoint = LanEndpoint.of("192.168.0.10", 1024)!!
        assertEquals("192.168.0.10:1024", endpoint.authority)
        assertEquals("https://192.168.0.10:1024", endpoint.origin)
    }

    @Test
    fun theFullFlowIssuesOneSessionThatReadsTheAvailableSettings() {
        val fixture = LanFixture()
        val client = fixture.pair()
        assertEquals(64, client.csrf.length)
        val state = fixture.get("/api/state", client.cookie)
        assertEquals(state.bodyText(), 200, state.status)
        assertTrue(state.bodyText().startsWith("{\"revision\":0,\"settings\":["))
        assertEquals(1, fixture.gate.sessions().size)
        assertNull("the window closed after the issue", fixture.gate.pendingPairing())
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun pairingCodeIsShownOnlyLocallyAndRedactedInText() {
        val fixture = LanFixture()
        val armed = fixture.gate.armPairing() as PairingArm.Armed
        val digits = armed.code.display()
        assertTrue(digits, Regex("^[0-9]{8}$").matches(digits))
        assertEquals(fixture.clock.now + LanLimits.PAIRING_WINDOW_MILLIS, armed.expiresAtMillis)
        assertFalse(armed.code.toString().contains(digits))
        assertFalse(armed.toString().contains(digits))
        val submitted = fixture.submitCode(digits)
        assertEquals(202, submitted.status)
        assertFalse("the code is never echoed", submitted.bodyText().contains(digits))
        val pending = fixture.gate.pendingPairing()!!
        assertTrue(submitted.bodyText(), submitted.bodyText().contains("\"match\":\"${pending.match}\""))
        assertFalse(pending.approved)
    }

    @Test
    fun aSessionNeedsExplicitLocalApproval() {
        val fixture = LanFixture()
        val code = fixture.arm()
        val pairCookie = cookiePair(fixture.submitCode(code.display()), LanPanelServer.PAIR_COOKIE)!!
        repeat(3) {
            val waiting = fixture.complete(pairCookie)
            assertEquals(202, waiting.status)
            assertEquals("{\"pairing\":\"pending\"}", waiting.bodyText())
            assertNull(cookiePair(waiting, LanPanelServer.SESSION_COOKIE))
        }
        assertTrue(fixture.gate.sessions().isEmpty())
        assertTrue(fixture.approve())
        assertEquals(200, fixture.complete(pairCookie).status)
        assertEquals(1, fixture.gate.sessions().size)
    }

    @Test
    fun localDenyEndsThePendingRequestAndNeedsARearm() {
        val fixture = LanFixture()
        val code = fixture.arm()
        val pairCookie = cookiePair(fixture.submitCode(code.display()), LanPanelServer.PAIR_COOKIE)!!
        val shown = fixture.gate.pendingPairing()!!.handle
        assertTrue(fixture.gate.denyPairing(shown))
        assertFalse("a denied request cannot be approved later", fixture.gate.approvePairing(shown))
        assertFalse(fixture.gate.denyPairing(shown))
        val refused = fixture.complete(pairCookie)
        assertEquals(403, refused.status)
        assertEquals("{\"error\":\"pairing_closed\"}", refused.bodyText())
        assertTrue(clearsCookie(refused, LanPanelServer.PAIR_COOKIE))
        assertEquals("the code of the denied window is gone", 403, fixture.submitCode(code.display()).status)
        assertTrue(fixture.gate.sessions().isEmpty())
    }

    @Test
    fun theChallengeIsOneUseAndOnlyOneRequestIsPending() {
        val fixture = LanFixture()
        val code = fixture.arm()
        val first = fixture.submitCode(code.display())
        assertEquals(202, first.status)
        val replay = fixture.submitCode(code.display())
        assertEquals(409, replay.status)
        assertEquals("{\"error\":\"pairing_busy\"}", replay.bodyText())
        assertNull("a second browser gets no pending token", cookiePair(replay, LanPanelServer.PAIR_COOKIE))
        assertTrue(fixture.approve())
        val pairCookie = cookiePair(first, LanPanelServer.PAIR_COOKIE)!!
        assertEquals(200, fixture.complete(pairCookie).status)
        assertEquals("the pending token is one-use", 403, fixture.complete(pairCookie).status)
        assertEquals("the code is one-use", 403, fixture.submitCode(code.display()).status)
        assertEquals(1, fixture.gate.sessions().size)
    }

    @Test
    fun windowExpiresAfterTwoMinutes() {
        val fixture = LanFixture()
        val code = fixture.arm()
        fixture.clock.advance(LanLimits.PAIRING_WINDOW_MILLIS)
        assertEquals("{\"error\":\"pairing_closed\"}", fixture.submitCode(code.display()).bodyText())

        val again = fixture.arm()
        val pairCookie = cookiePair(fixture.submitCode(again.display()), LanPanelServer.PAIR_COOKIE)!!
        val shown = fixture.gate.pendingPairing()!!.handle
        fixture.clock.advance(LanLimits.PAIRING_WINDOW_MILLIS - 1)
        assertTrue("approval inside the window", fixture.gate.approvePairing(shown))
        fixture.clock.advance(1)
        assertEquals("completion after the window", 403, fixture.complete(pairCookie).status)
        assertNull(fixture.gate.pendingPairing())
        assertFalse("approval after the window", fixture.gate.approvePairing(shown))
        assertTrue(fixture.gate.sessions().isEmpty())
    }

    @Test
    fun fiveFailedAttemptsLockTheWindowUntilALocalRearm() {
        val fixture = LanFixture()
        val code = fixture.arm()
        repeat(LanLimits.PAIRING_MAX_FAILURES) {
            val failed = fixture.submitCode(wrongCode(code.display()))
            assertEquals(403, failed.status)
            assertEquals("{\"error\":\"pairing_failed\"}", failed.bodyText())
            fixture.clock.advance(1_000)
        }
        val locked = fixture.submitCode(code.display())
        assertEquals("the correct code is refused after five failures", 403, locked.status)
        assertEquals("{\"error\":\"pairing_locked\"}", locked.bodyText())
        assertNull(fixture.gate.pendingPairing())
        val rearmed = fixture.arm()
        assertEquals(202, fixture.submitCode(rearmed.display()).status)
    }

    @Test
    fun malformedCodeBodiesAreRefusedWithoutAnAttempt() {
        val fixture = LanFixture()
        val code = fixture.arm().display()
        // The code in FULLWIDTH DIGIT forms (U+FF10..U+FF19): the same digits, but not ASCII.
        val fullWidth = String(code.map { (0xFF10 + (it - '0')).toChar() }.toCharArray())
        val bodies = listOf(
            "{\"code\":\"${code.dropLast(1)}\"}", "{\"code\":\"${code}0\"}", "{\"code\":$code}", "{ \"code\":\"$code\"}",
            "{\"code\":\"$code\",\"code\":\"$code\"}", "{\"Code\":\"$code\"}", "[]", "", "{\"code\":\"$fullWidth\"}"
        )
        for (body in bodies) {
            val response = fixture.mutate("POST", "/api/pair", body)
            assertEquals(body, 400, response.status)
            assertFalse(response.bodyText().contains(code))
            fixture.clock.advance(200)
        }
        assertEquals("malformed bodies do not count as failures", 202, fixture.submitCode(code).status)
    }

    @Test
    fun rearmReplacesTheWindowAndItsCode() {
        val fixture = LanFixture()
        val old = fixture.arm()
        val new = fixture.arm()
        assertNotEquals(old.display(), new.display())
        assertEquals(403, fixture.submitCode(old.display()).status)
        assertEquals(202, fixture.submitCode(new.display()).status)
    }

    @Test
    fun twoSessionsAtMostAndArmIsRefusedAtTheLimit() {
        val fixture = LanFixture()
        fixture.pair()
        fixture.clock.advance(1_000)
        fixture.pair()
        assertEquals(LanLimits.MAX_SESSIONS, fixture.gate.sessions().size)
        val refused = fixture.gate.armPairing()
        assertTrue(refused is PairingArm.Refused)
        assertEquals(LanRefusal.SESSION_LIMIT, (refused as PairingArm.Refused).reason)
        assertTrue(fixture.gate.revokeSession(fixture.gate.sessions().first().handle))
        assertTrue(fixture.gate.armPairing() is PairingArm.Armed)
    }

    @Test
    fun brokenEntropyFailsClosed() {
        val zero = LanFixture(entropy = LanEntropy { it.fill(0) })
        val refused = zero.gate.armPairing()
        assertEquals(LanRefusal.ENTROPY_FAILED, (refused as PairingArm.Refused).reason)

        val throwing = LanFixture(entropy = LanEntropy { throw IllegalStateException("entropy fixture") })
        assertEquals(LanRefusal.ENTROPY_FAILED, (throwing.gate.armPairing() as PairingArm.Refused).reason)

        // The same bytes on each call: a session id would equal the live pending token, so the issue is refused.
        val repeating = LanFixture(entropy = LanEntropy { for (i in it.indices) it[i] = (i + 1).toByte() })
        val code = repeating.arm()
        val pairCookie = cookiePair(repeating.submitCode(code.display()), LanPanelServer.PAIR_COOKIE)!!
        assertTrue(repeating.approve())
        val completed = repeating.complete(pairCookie)
        assertEquals(503, completed.status)
        assertEquals("{\"error\":\"entropy_failed\"}", completed.bodyText())
        assertTrue(repeating.gate.sessions().isEmpty())
    }

    @Test
    fun aRefusedSettingsStoreOpensNoSession() {
        val fixture = LanFixture(store = LanMemoryStore("garbage\n"))
        val code = fixture.arm()
        val pairCookie = cookiePair(fixture.submitCode(code.display()), LanPanelServer.PAIR_COOKIE)!!
        assertTrue(fixture.approve())
        val completed = fixture.complete(pairCookie)
        assertEquals(503, completed.status)
        assertEquals("{\"error\":\"settings_unavailable\"}", completed.bodyText())
        assertTrue(fixture.gate.sessions().isEmpty())
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun sessionCookieAttributesAreStrict() {
        val fixture = LanFixture()
        val code = fixture.arm()
        val submitted = fixture.submitCode(code.display())
        val pairHeader = submitted.headers.single { it.first == "Set-Cookie" }.second
        assertTrue(pairHeader, pairHeader.startsWith("${LanPanelServer.PAIR_COOKIE}="))
        assertTrue(fixture.approve())
        val completed = fixture.complete(pairHeader.substringBefore(';'))
        val setCookies = completed.headers.filter { it.first == "Set-Cookie" }.map { it.second }
        assertEquals(2, setCookies.size)
        val session = setCookies.single { it.startsWith("${LanPanelServer.SESSION_COOKIE}=") }
        for (header in listOf(pairHeader, session)) {
            assertTrue(header, header.startsWith("__Host-"))
            assertTrue(header, header.endsWith("; Path=/; Secure; HttpOnly; SameSite=Strict"))
            assertFalse("host-only", header.contains("Domain", ignoreCase = true))
            assertFalse("no persistent cookie in the browser", header.contains("Expires", ignoreCase = true))
        }
        assertTrue(clearsCookie(completed, LanPanelServer.PAIR_COOKIE))
        assertFalse("no session material in the body", completed.bodyText().contains(session.substringAfter('=').substringBefore(';')))
        assertEquals("{\"paired\":true}", completed.bodyText())
    }

    @Test
    fun noSettingsWithoutASession() {
        val fixture = LanFixture()
        fixture.arm()
        for (cookie in listOf(null, "${LanPanelServer.SESSION_COOKIE}=${"0".repeat(64)}", "${LanPanelServer.SESSION_COOKIE}=", "other=1")) {
            val response = fixture.get("/api/state", cookie)
            assertEquals(cookie.toString(), 401, response.status)
            assertFalse(response.bodyText().contains(SettingsRegistry.DIGITS_ROW.id))
            assertEquals(401, fixture.get("/api/session", cookie).status)
        }
    }
}
