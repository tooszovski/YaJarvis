package local.yajarvis.lan

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import local.yajarvis.settings.SettingsRegistry
import org.junit.Assert.*
import org.junit.Test

/**
 * Revocation and stop (YJ-122): revoke of one session, local disable, interface change, logout, the explicit
 * completion rule of an admitted commit, no automatic reopen, and no secret in any text form.
 */
class LanRevocationTest {
    private fun assertError(status: Int, code: String, response: LanResponse) {
        assertEquals(response.bodyText(), status, response.status)
        assertEquals("{\"error\":\"$code\"}", response.bodyText())
    }

    private fun digitsRow(revision: Int, on: Boolean) = "{\"revision\":$revision,\"display.digits_row\":$on}"

    @Test
    fun revokeEndsOneSessionOnlyAndIsIdempotent() {
        val fixture = LanFixture()
        val a = fixture.pair()
        fixture.clock.advance(1_000)
        val b = fixture.pair()
        val handleA = fixture.gate.sessions().first().handle
        assertTrue(fixture.gate.revokeSession(handleA))
        assertFalse(fixture.gate.revokeSession(handleA))
        val read = fixture.get("/api/state", a.cookie)
        assertError(401, "unauthorized", read)
        assertTrue("the browser drops the dead cookie", clearsCookie(read, LanPanelServer.SESSION_COOKIE))
        fixture.clock.advance(1_000)
        assertError(401, "unauthorized", fixture.putSettings(a, digitsRow(0, false)))
        assertEquals(200, fixture.get("/api/state", b.cookie).status)
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun disableStopsConnectionsSessionsAndPairingAndNeedsALocalEnable() {
        val fixture = LanFixture()
        val client = fixture.pair()
        val code = fixture.arm()
        val pairCookie = cookiePair(fixture.submitCode(code.display()), LanPanelServer.PAIR_COOKIE)!!
        val shown = fixture.gate.pendingPairing()!!.handle
        val accepted = fixture.connect()
        val generation = fixture.gate.generation
        fixture.gate.disable(LanStopReason.LEFT_FOREGROUND)

        assertFalse(fixture.gate.isEnabled)
        assertNull(fixture.gate.endpoint())
        assertTrue(fixture.gate.generation > generation)
        assertEquals(LanStopReason.LEFT_FOREGROUND, fixture.gate.lastStopReason())
        val stale = fixture.server.handle(accepted, fixture.request("GET", "/api/state", fixture.apiHeaders(client.cookie)))
        assertError(503, "lan_closed", stale)
        assertEquals(LanConnectionRefusal.DISABLED, (fixture.server.openConnection(fixture.tls) as LanConnectionOpen.Refused).reason)
        assertTrue(fixture.gate.sessions().isEmpty())
        assertNull(fixture.gate.pendingPairing())
        assertFalse(fixture.gate.approvePairing(shown))
        assertTrue(fixture.gate.armPairing() is PairingArm.Refused)
        assertFalse("nothing reopens by itself", fixture.gate.isEnabled)

        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        assertError(401, "unauthorized", fixture.get("/api/state", client.cookie))
        assertEquals("the old pending request is gone", 403, fixture.complete(pairCookie).status)
        assertEquals("the old code is gone", 403, fixture.submitCode(code.display()).status)
        assertTrue(fixture.gate.sessions().isEmpty())
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun interfaceChangeNeedsANewEnableOnTheNewAddress() {
        val fixture = LanFixture()
        val client = fixture.pair()
        fixture.gate.disable(LanStopReason.INTERFACE_CHANGED)
        val moved = LanEndpoint.of("10.0.0.2", 8443)!!
        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(moved, CERT_ID))
        assertEquals(moved, fixture.gate.endpoint())
        assertEquals(LanConnectionRefusal.WRONG_ENDPOINT, (fixture.server.openConnection(fixture.tls) as LanConnectionOpen.Refused).reason)

        val facts = TlsFacts(moved, "TLSv1.3", CERT_ID)
        val now = fixture.clock.now
        fun onMoved(host: String): LanResponse {
            val connection = (fixture.server.openConnection(facts) as LanConnectionOpen.Opened).connection
            val headers = listOf("Host" to host, "X-YaJarvis" to "1", "Sec-Fetch-Site" to "same-origin", "Cookie" to client.cookie)
            try {
                return fixture.server.handle(connection, LanRequest("GET", "/api/state", "HTTP/1.1", headers, null, now, now, now))
            } finally {
                connection.close()
            }
        }
        assertError(401, "unauthorized", onMoved(moved.authority))
        assertError(400, "bad_host", onMoved(fixture.endpoint.authority))
    }

    @Test
    fun logoutEndsTheSessionAndClearsTheCookie() {
        val fixture = LanFixture()
        val client = fixture.pair()
        assertError(400, "bad_body", fixture.mutate("POST", "/api/logout", "{\"x\":true}", client.cookie, client.csrf))
        val out = fixture.mutate("POST", "/api/logout", "{}", client.cookie, client.csrf)
        assertEquals(200, out.status)
        assertEquals("{\"paired\":false}", out.bodyText())
        assertTrue(clearsCookie(out, LanPanelServer.SESSION_COOKIE))
        assertTrue(fixture.gate.sessions().isEmpty())
        assertError(401, "unauthorized", fixture.get("/api/state", client.cookie))
    }

    /**
     * Completion rule: an admitted commit runs to its end. Revoke neither waits for it nor reverses it. Its reply
     * is 410 `revoked` without settings data, and the slot stays taken until the commit ends.
     */
    @Test
    fun revokeDuringAnAdmittedCommitDoesNotWaitAndTheReplyCarriesNoState() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = LanFixture(store = heldStore(entered, release))
        val a = fixture.pair()
        val put = Worker("put-a") { fixture.putSettings(a, digitsRow(0, false)) }
        try {
            put.start()
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            val revoke = Worker("revoke") { fixture.gate.revokeSession(fixture.gate.sessions().single().handle) }
            revoke.start()
            revoke.join()
            assertTrue("revoke returned while the store write is held", revoke.result())
            assertTrue(fixture.gate.sessions().isEmpty())
            assertTrue("the slot stays until the commit ends", fixture.gate.mutationInFlight())
            assertError(401, "unauthorized", fixture.get("/api/state", a.cookie))
        } finally {
            release.countDown()
            put.join()
        }
        val reply = put.result()
        assertError(410, "revoked", reply)
        assertTrue(clearsCookie(reply, LanPanelServer.SESSION_COOKIE))
        assertEquals("the admitted commit completed", 1, fixture.store.writes)
        assertFalse("revoke does not reverse it", fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
        assertFalse(fixture.gate.mutationInFlight())
    }

    @Test
    fun disableDuringAnAdmittedCommitKeepsTheSlotAcrossTheNewGeneration() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = LanFixture(store = heldStore(entered, release))
        val a = fixture.pair()
        val put = Worker("put-a") { fixture.putSettings(a, digitsRow(0, false)) }
        var b: PairedClient? = null
        try {
            put.start()
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            val disable = Worker("disable") { fixture.gate.disable(LanStopReason.LOCAL_DISABLE); true }
            disable.start()
            disable.join()
            assertTrue("disable returned while the store write is held", disable.result())
            assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
            val paired = fixture.pair()
            b = paired
            assertError(429, "mutation_busy", fixture.putSettings(paired, digitsRow(0, true)))
        } finally {
            release.countDown()
            put.join()
        }
        assertError(410, "revoked", put.result())
        assertFalse(fixture.gate.mutationInFlight())
        assertEquals(1, fixture.store.writes)
        fixture.clock.advance(1_000)
        val next = fixture.putSettings(b!!, digitsRow(1, true))
        assertEquals(next.bodyText(), 200, next.status)
        assertEquals(2, fixture.store.writes)
    }

    @Test
    fun noSecretInAnyTextForm() {
        val fixture = LanFixture()
        val code = fixture.arm()
        val armedText = code.toString()
        val submitted = fixture.submitCode(code.display())
        val pairCookie = cookiePair(submitted, LanPanelServer.PAIR_COOKIE)!!
        val pendingText = fixture.gate.pendingPairing().toString()
        val handleText = fixture.gate.pendingPairing()!!.handle.toString()
        assertTrue(fixture.approve())
        val completed = fixture.complete(pairCookie)
        val cookie = cookiePair(completed, LanPanelServer.SESSION_COOKIE)!!
        val session = fixture.get("/api/session", cookie)
        val csrf = session.bodyText().removePrefix("{\"csrf\":\"").removeSuffix("\"}")
        val request = fixture.request("PUT", "/api/settings", fixture.mutationHeaders("{}", cookie, csrf), "{}")
        val texts = listOf(
            armedText, pendingText, handleText, submitted.toString(), completed.toString(), session.toString(), request.toString(),
            fixture.gate.sessions().toString(), fixture.gate.toString(), fixture.connect().toString(), fixture.tls.toString()
        )
        val secrets = listOf(code.display(), pairCookie.substringAfter('='), cookie.substringAfter('='), csrf)
        for (secret in secrets) assertTrue(secret.length >= 8)
        for (text in texts) for (secret in secrets) assertFalse(text, text.contains(secret))
    }
}
