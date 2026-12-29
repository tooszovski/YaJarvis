package local.yajarvis.lan

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/**
 * Regression tests of YJ-131 (YJ-132):
 * - P1: local approve and deny bind to the opaque handle of one pending request, one window and one generation;
 * - P2: a request that paused after admission cannot act in a later generation or window;
 * - P2: a settings read reserves the contract of its session at admission, so a write of the same session is
 *   refused at once and no request waits for the contract lock or a store write.
 * The pause points are deterministic: [LanFixture.admit] stops a request after its admission, and a direct
 * [LanSessionGate.admitRead] holds a read reservation open until [LanSessionGate.endContract].
 */
class LanRaceTest {
    private fun assertError(status: Int, code: String, response: LanResponse) {
        assertEquals(response.bodyText(), status, response.status)
        assertEquals("{\"error\":\"$code\"}", response.bodyText())
    }

    private fun digitsRow(revision: Int, on: Boolean) = "{\"revision\":$revision,\"display.digits_row\":$on}"

    private fun LanFixture.pairRequest(code: String): LanRequest {
        val body = "{\"code\":\"$code\"}"
        return request("POST", "/api/pair", mutationHeaders(body), body)
    }

    private fun LanFixture.putRequest(client: PairedClient, body: String): LanRequest =
        request("PUT", "/api/settings", mutationHeaders(body, client.cookie, client.csrf), body)

    // P1: stale local approval.

    @Test
    fun aStaleApprovalAfterARearmDoesNotApproveTheNextBrowser() {
        val fixture = LanFixture()
        val first = fixture.arm()
        assertEquals(202, fixture.submitCode(first.display()).status)
        val shownA = fixture.gate.pendingPairing()!!.handle
        val second = fixture.arm()
        val cookieB = cookiePair(fixture.submitCode(second.display()), LanPanelServer.PAIR_COOKIE)!!
        val shownB = fixture.gate.pendingPairing()!!.handle

        assertFalse("the approval for browser A does not approve browser B", fixture.gate.approvePairing(shownA))
        assertFalse("the deny for browser A does not drop the window of browser B", fixture.gate.denyPairing(shownA))
        assertFalse(fixture.gate.pendingPairing()!!.approved)
        assertEquals("browser B still waits", 202, fixture.complete(cookieB).status)
        assertTrue(fixture.gate.sessions().isEmpty())

        assertTrue(fixture.gate.approvePairing(shownB))
        assertEquals(200, fixture.complete(cookieB).status)
        assertEquals(1, fixture.gate.sessions().size)
    }

    @Test
    fun aStaleApprovalAfterExpiryIsRefusedAlsoInTheNextWindow() {
        val fixture = LanFixture()
        assertEquals(202, fixture.submitCode(fixture.arm().display()).status)
        val old = fixture.gate.pendingPairing()!!.handle
        fixture.clock.advance(LanLimits.PAIRING_WINDOW_MILLIS)
        assertFalse(fixture.gate.approvePairing(old))

        val next = fixture.arm()
        val cookie = cookiePair(fixture.submitCode(next.display()), LanPanelServer.PAIR_COOKIE)!!
        assertFalse(fixture.gate.approvePairing(old))
        assertFalse(fixture.gate.denyPairing(old))
        assertNotNull("the deny of the old handle left the window", fixture.gate.pendingPairing())
        assertFalse(fixture.gate.pendingPairing()!!.approved)
        assertEquals(202, fixture.complete(cookie).status)
        assertTrue(fixture.gate.sessions().isEmpty())
    }

    @Test
    fun aStaleApprovalAfterDisableAndEnableIsRefused() {
        val fixture = LanFixture()
        assertEquals(202, fixture.submitCode(fixture.arm().display()).status)
        val old = fixture.gate.pendingPairing()!!.handle
        fixture.gate.disable(LanStopReason.LOCAL_DISABLE)
        assertFalse(fixture.gate.approvePairing(old))

        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        val cookie = cookiePair(fixture.submitCode(fixture.arm().display()), LanPanelServer.PAIR_COOKIE)!!
        assertFalse(fixture.gate.approvePairing(old))
        assertFalse(fixture.gate.denyPairing(old))
        assertFalse(fixture.gate.pendingPairing()!!.approved)
        assertEquals(202, fixture.complete(cookie).status)
        assertTrue(fixture.gate.sessions().isEmpty())
    }

    @Test
    fun aHandleEndsWithTheSessionIssueAndDoesNotApproveTheNextClient() {
        val fixture = LanFixture()
        val cookieA = cookiePair(fixture.submitCode(fixture.arm().display()), LanPanelServer.PAIR_COOKIE)!!
        val shownA = fixture.gate.pendingPairing()!!.handle
        assertTrue(fixture.gate.approvePairing(shownA))
        assertTrue("approve is idempotent for the same request", fixture.gate.approvePairing(shownA))
        assertEquals(200, fixture.complete(cookieA).status)
        assertFalse(fixture.gate.approvePairing(shownA))

        fixture.clock.advance(1_000)
        val cookieB = cookiePair(fixture.submitCode(fixture.arm().display()), LanPanelServer.PAIR_COOKIE)!!
        assertFalse("a new client needs a new local approval", fixture.gate.approvePairing(shownA))
        assertEquals(202, fixture.complete(cookieB).status)
        assertEquals(1, fixture.gate.sessions().size)
    }

    @Test
    fun anApprovalBeforeARearmDoesNotCarryToTheNextBrowser() {
        val fixture = LanFixture()
        assertEquals(202, fixture.submitCode(fixture.arm().display()).status)
        assertTrue(fixture.approve())
        val cookieB = cookiePair(fixture.submitCode(fixture.arm().display()), LanPanelServer.PAIR_COOKIE)!!
        assertFalse("the new request starts without an approval", fixture.gate.pendingPairing()!!.approved)
        assertEquals(202, fixture.complete(cookieB).status)
        assertTrue(fixture.gate.sessions().isEmpty())
    }

    @Test
    fun closePairingDropsTheWindowWithoutAHandleAndGrantsNothing() {
        val fixture = LanFixture()
        val armed = fixture.arm()
        fixture.gate.closePairing()
        assertError(403, "pairing_closed", fixture.submitCode(armed.display()))

        val again = fixture.arm()
        val cookie = cookiePair(fixture.submitCode(again.display()), LanPanelServer.PAIR_COOKIE)!!
        val shown = fixture.gate.pendingPairing()!!.handle
        fixture.gate.closePairing()
        assertNull(fixture.gate.pendingPairing())
        assertFalse(fixture.gate.approvePairing(shown))
        assertEquals(403, fixture.complete(cookie).status)
        assertTrue(fixture.gate.sessions().isEmpty())
    }

    // P2: a request that paused after admission.

    @Test
    fun aRequestAdmittedBeforeDisableDoesNotSpendTheBudgetOfTheNextWindow() {
        val fixture = LanFixture()
        val old = fixture.arm()
        val paused = fixture.admit()
        val request = fixture.pairRequest(wrongCode(old.display()))
        fixture.gate.disable(LanStopReason.LOCAL_DISABLE)
        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        val code = fixture.arm()

        assertError(503, "lan_closed", fixture.server.serve(paused, request))
        repeat(LanLimits.PAIRING_MAX_FAILURES - 1) {
            fixture.clock.advance(1_000)
            assertError(403, "pairing_failed", fixture.submitCode(wrongCode(code.display())))
        }
        fixture.clock.advance(1_000)
        assertEquals("the new window kept its full budget", 202, fixture.submitCode(code.display()).status)
    }

    @Test
    fun aRequestAdmittedBeforeARearmDoesNotSpendTheBudgetOfTheNewWindow() {
        val fixture = LanFixture()
        val old = fixture.arm()
        val paused = fixture.admit()
        val request = fixture.pairRequest(wrongCode(old.display()))
        val code = fixture.arm()

        assertError(403, "pairing_closed", fixture.server.serve(paused, request))
        repeat(LanLimits.PAIRING_MAX_FAILURES - 1) {
            fixture.clock.advance(1_000)
            assertError(403, "pairing_failed", fixture.submitCode(wrongCode(code.display())))
        }
        fixture.clock.advance(1_000)
        assertEquals("the new window kept its full budget", 202, fixture.submitCode(code.display()).status)
    }

    @Test
    fun aPausedCompletionOfAnOldGenerationIssuesNothing() {
        val fixture = LanFixture()
        val oldCookie = cookiePair(fixture.submitCode(fixture.arm().display()), LanPanelServer.PAIR_COOKIE)!!
        assertTrue(fixture.approve())
        val paused = fixture.admit()
        val request = fixture.request("POST", "/api/pair/complete", fixture.mutationHeaders("{}", oldCookie), "{}")
        fixture.gate.disable(LanStopReason.LOCAL_DISABLE)
        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        val newCookie = cookiePair(fixture.submitCode(fixture.arm().display()), LanPanelServer.PAIR_COOKIE)!!
        assertTrue(fixture.approve())

        assertError(503, "lan_closed", fixture.server.serve(paused, request))
        assertTrue(fixture.gate.sessions().isEmpty())
        assertNotNull("the paused request left the new window", fixture.gate.pendingPairing())
        assertEquals(200, fixture.complete(newCookie).status)
        assertEquals(1, fixture.gate.sessions().size)
    }

    @Test
    fun aPausedSettingsWriteOfAnOldGenerationTouchesNoSessionAndNoStore() {
        val fixture = LanFixture()
        val a = fixture.pair()
        val paused = fixture.admit()
        val request = fixture.putRequest(a, digitsRow(0, false))
        val read = fixture.request("GET", "/api/state", fixture.apiHeaders(a.cookie))
        val pausedRead = fixture.admit()
        fixture.gate.disable(LanStopReason.LOCAL_DISABLE)
        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        val b = fixture.pair()

        assertError(503, "lan_closed", fixture.server.serve(paused, request))
        assertError(503, "lan_closed", fixture.server.serve(pausedRead, read))
        assertEquals(0, fixture.store.writes)
        assertFalse(fixture.gate.mutationInFlight())
        fixture.clock.advance(1_000)
        assertEquals(200, fixture.putSettings(b, digitsRow(0, false)).status)
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun aPausedLogoutOfAnOldGenerationEndsNoSessionOfTheNewGeneration() {
        val fixture = LanFixture()
        val a = fixture.pair()
        val paused = fixture.admit()
        val request = fixture.request("POST", "/api/logout", fixture.mutationHeaders("{}", a.cookie, a.csrf), "{}")
        fixture.gate.disable(LanStopReason.LOCAL_DISABLE)
        assertEquals(LanEnableResult.ENABLED, fixture.gate.enable(fixture.endpoint, CERT_ID))
        val b = fixture.pair()

        assertError(503, "lan_closed", fixture.server.serve(paused, request))
        assertEquals(1, fixture.gate.sessions().size)
        assertEquals(200, fixture.get("/api/state", b.cookie).status)
    }

    @Test
    fun aPausedRequestOnAConnectionThatTheTransportClosedChangesNothing() {
        val fixture = LanFixture()
        val a = fixture.pair()
        val connection = fixture.connect()
        val paused = (fixture.gate.beginRequest(connection) as RequestAdmission.Admitted).ticket
        connection.close()

        assertError(503, "lan_closed", fixture.server.serve(paused, fixture.putRequest(a, digitsRow(0, false))))
        assertEquals(0, fixture.store.writes)
        fixture.clock.advance(1_000)
        assertEquals("the stale request used no mutation rate", 200, fixture.putSettings(a, digitsRow(0, false)).status)
        assertEquals(200, fixture.putSettings(a, digitsRow(1, true)).status)
        assertEquals(2, fixture.store.writes)
    }

    // P2: the read reservation.

    @Test
    fun aReadAdmittedFirstRefusesAWriteOfTheSameSessionAtOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = LanFixture(store = heldStore(entered, release))
        val a = fixture.pair()
        val read = fixture.gate.admitRead(fixture.admit(), sessionId(a), reserve = true) as Admission.Granted
        val put = Worker("put-a") { fixture.putSettings(a, digitsRow(0, false)) }
        try {
            put.start()
            put.join()
            assertError(429, "session_busy", put.result())
            assertEquals("the write did not reach the store", 1L, entered.count)
            assertError(429, "session_busy", fixture.get("/api/state", a.cookie))
            // The paused read resumes. It would wait for the contract lock if the write had entered.
            val outcome = read.session.contract.read()
            assertEquals(200, outcome.status)
            assertTrue(outcome.json, outcome.json.startsWith("{\"revision\":0,"))
            assertTrue(fixture.gate.endContract(read.ticket!!))
        } finally {
            release.countDown()
            put.join()
        }
        assertEquals(0, fixture.store.writes)
        fixture.clock.advance(1_000)
        assertEquals("the released reservation admits the next write", 200, fixture.putSettings(a, digitsRow(0, false)).status)
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun aReservedReadKeepsTheGlobalSlotRulesForAllSessions() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = LanFixture(store = heldStore(entered, release))
        val a = fixture.pair()
        fixture.clock.advance(1_000)
        val b = fixture.pair()
        fixture.clock.advance(1_000)
        val readA = fixture.gate.admitRead(fixture.admit(), sessionId(a), reserve = true) as Admission.Granted
        // The default is true; use false to ensure this fixture reaches the held store.
        val putB = Worker("put-b") { fixture.putSettings(b, digitsRow(0, false)) }
        try {
            putB.start()
            assertTrue("the write of B reached the store", entered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            assertTrue(fixture.gate.mutationInFlight())
            assertError(429, "session_busy", fixture.putSettings(a, digitsRow(0, false)))
            assertEquals("the read of A does not wait for the store write of B", 200, readA.session.contract.read().status)
            assertTrue(fixture.gate.endContract(readA.ticket!!))
            assertError(429, "mutation_busy", fixture.putSettings(a, digitsRow(0, false)))
            assertError(429, "mutation_busy", fixture.get("/api/state", b.cookie))
            assertEquals(200, fixture.get("/api/state", a.cookie).status)
        } finally {
            release.countDown()
            putB.join()
        }
        assertEquals(200, putB.result().status)
        assertFalse(fixture.gate.mutationInFlight())
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun revokeDuringAReservedReadDoesNotCloseTheContractBeforeTheReadEnds() {
        val fixture = LanFixture()
        val a = fixture.pair()
        val read = fixture.gate.admitRead(fixture.admit(), sessionId(a), reserve = true) as Admission.Granted
        assertTrue(fixture.gate.revokeSession(fixture.gate.sessions().single().handle))
        assertFalse("the close waits for the end of the reservation", read.session.contract.isClosed)
        assertEquals(200, read.session.contract.read().status)
        assertFalse("the session ended", fixture.gate.endContract(read.ticket!!))
        assertTrue("the end of the read closes the contract", read.session.contract.isClosed)
        assertError(401, "unauthorized", fixture.get("/api/state", a.cookie))
    }

    @Test
    fun logoutDuringAReservedReadDoesNotWait() {
        val fixture = LanFixture()
        val a = fixture.pair()
        val read = fixture.gate.admitRead(fixture.admit(), sessionId(a), reserve = true) as Admission.Granted
        val out = fixture.mutate("POST", "/api/logout", "{}", a.cookie, a.csrf)
        assertEquals(200, out.status)
        assertTrue(fixture.gate.sessions().isEmpty())
        assertFalse(read.session.contract.isClosed)
        assertFalse(fixture.gate.endContract(read.ticket!!))
        assertTrue(read.session.contract.isClosed)
    }

    @Test
    fun theCsrfReadReservesNothing() {
        val fixture = LanFixture()
        val a = fixture.pair()
        val read = fixture.gate.admitRead(fixture.admit(), sessionId(a), reserve = true) as Admission.Granted
        assertEquals(200, fixture.get("/api/session", a.cookie).status)
        assertTrue(fixture.gate.endContract(read.ticket!!))
        assertEquals(200, fixture.get("/api/state", a.cookie).status)
    }
}
