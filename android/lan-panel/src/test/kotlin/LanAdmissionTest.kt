package local.yajarvis.lan

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import local.yajarvis.settings.SettingsRegistry
import org.junit.Assert.*
import org.junit.Test

/**
 * Shared admission (YJ-122): the global request rate, the mutation rate of each session, one settings mutation at
 * a time across all sessions without a queue, the connection limit, session expiry, lost replies and no retry.
 */
class LanAdmissionTest {
    private fun assertError(status: Int, code: String, response: LanResponse) {
        assertEquals(response.bodyText(), status, response.status)
        assertEquals("{\"error\":\"$code\"}", response.bodyText())
    }

    private fun digitsRow(revision: Int, on: Boolean) = "{\"revision\":$revision,\"display.digits_row\":$on}"

    private fun LanFixture.index(): LanResponse = send(request("GET", "/index.html", baseHeaders()))

    @Test
    fun globalRequestRateRefusesTheExcessAtOnceAndCountsOnlyAdmittedRequests() {
        val fixture = LanFixture()
        repeat(LanLimits.MAX_REQUESTS_PER_SECOND) { assertEquals(200, fixture.index().status) }
        assertError(429, "rate_limited", fixture.index())
        fixture.clock.advance(LanLimits.RATE_WINDOW_MILLIS - 1)
        assertError(429, "rate_limited", fixture.index())
        fixture.clock.advance(1)
        assertEquals("refused requests do not extend the window", 200, fixture.index().status)
    }

    @Test
    fun globalRateIsSharedByAllSessions() {
        val fixture = LanFixture()
        val a = fixture.pair()
        fixture.clock.advance(1_000)
        val b = fixture.pair()
        fixture.clock.advance(1_000)
        repeat(LanLimits.MAX_REQUESTS_PER_SECOND / 2) {
            assertEquals(200, fixture.get("/api/state", a.cookie).status)
            assertEquals(200, fixture.get("/api/state", b.cookie).status)
        }
        assertError(429, "rate_limited", fixture.get("/api/state", a.cookie))
        assertError(429, "rate_limited", fixture.get("/api/state", b.cookie))
    }

    @Test
    fun eachSessionHasTwoMutationsPerSecond() {
        val fixture = LanFixture()
        val client = fixture.pair()
        assertEquals(200, fixture.putSettings(client, digitsRow(0, false)).status)
        assertEquals(200, fixture.putSettings(client, digitsRow(1, true)).status)
        assertError(429, "mutation_rate", fixture.putSettings(client, digitsRow(2, false)))
        assertError(429, "mutation_rate", fixture.mutate("POST", "/api/logout", "{}", client.cookie, client.csrf))
        assertEquals(1, fixture.gate.sessions().size)
        fixture.clock.advance(LanLimits.RATE_WINDOW_MILLIS)
        assertEquals(200, fixture.putSettings(client, digitsRow(2, false)).status)
        assertEquals(3, fixture.store.writes)
    }

    @Test
    fun oneSettingsMutationAtATimeAcrossSessionsAndTheExcessIsRefusedWithoutAWait() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = LanFixture(store = heldStore(entered, release))
        val a = fixture.pair()
        fixture.clock.advance(1_000)
        val b = fixture.pair()
        val first = Worker("put-a") { fixture.putSettings(a, digitsRow(0, false)) }
        try {
            first.start()
            assertTrue("the first write reached the store", entered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            assertTrue(fixture.gate.mutationInFlight())
            // The main thread gets each answer at once. A wait here would block until the release timeout.
            assertError(429, "mutation_busy", fixture.putSettings(b, digitsRow(0, true)))
            val readB = fixture.get("/api/state", b.cookie)
            assertEquals("a read of another session does not wait for the write", 200, readB.status)
            assertTrue(readB.bodyText(), readB.bodyText().startsWith("{\"revision\":0,"))
            assertError(429, "mutation_busy", fixture.get("/api/state", a.cookie))
        } finally {
            release.countDown()
            first.join()
        }
        assertEquals(200, first.result().status)
        assertTrue(first.result().bodyText().startsWith("{\"revision\":1,"))
        assertFalse(fixture.gate.mutationInFlight())
        assertEquals(1, fixture.store.writes)
        fixture.clock.advance(1_000)
        assertEquals(200, fixture.putSettings(b, digitsRow(1, true)).status)
        assertEquals(2, fixture.store.writes)
    }

    @Test
    fun aLostReplyIsRecoveredByAReadAndAResubmissionIsStale() {
        val fixture = LanFixture()
        val client = fixture.pair()
        val body = digitsRow(0, false)
        val lost = fixture.putSettings(client, body)
        assertEquals("the commit happened; the page did not get this reply", 200, lost.status)
        fixture.clock.advance(1_000)
        val read = fixture.get("/api/state", client.cookie)
        assertTrue(read.bodyText(), read.bodyText().startsWith("{\"revision\":1,"))
        fixture.clock.advance(1_000)
        val again = fixture.putSettings(client, body)
        assertEquals(409, again.status)
        assertTrue(again.bodyText(), again.bodyText().startsWith("{\"error\":\"stale\",\"state\":{\"revision\":1,"))
        assertEquals("no second commit", 1, fixture.store.writes)
    }

    @Test
    fun aFailedCommitIsNotRetriedAndReleasesTheSlot() {
        val store = LanMemoryStore().apply { onWrite = { throw IllegalStateException("store fixture") } }
        val fixture = LanFixture(store = store)
        val client = fixture.pair()
        val failed = fixture.putSettings(client, digitsRow(0, false))
        assertEquals(500, failed.status)
        assertTrue(failed.bodyText(), failed.bodyText().startsWith("{\"error\":\"store_failed\",\"state\":{\"revision\":0,"))
        assertFalse(failed.bodyText().contains("fixture"))
        assertEquals("one try, no retry", 1, store.writes)
        assertFalse(fixture.gate.mutationInFlight())
        fixture.clock.advance(1_000)
        assertEquals(500, fixture.putSettings(client, digitsRow(0, false)).status)
        assertEquals(2, store.writes)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun fourConnectionsAtMostAndCloseIsIdempotent() {
        val fixture = LanFixture()
        val open = (1..LanLimits.MAX_CONNECTIONS).map { fixture.connect() }
        val refused = fixture.server.openConnection(fixture.tls)
        assertEquals(LanConnectionRefusal.CONNECTION_LIMIT, (refused as LanConnectionOpen.Refused).reason)
        open[0].close()
        open[0].close()
        assertTrue(open[0].isClosed)
        assertTrue(fixture.server.openConnection(fixture.tls) is LanConnectionOpen.Opened)
        assertTrue(fixture.server.openConnection(fixture.tls) is LanConnectionOpen.Refused)
    }

    @Test
    fun aConnectionServesOneRequestOnly() {
        val fixture = LanFixture()
        val connection = fixture.connect()
        val request = fixture.request("GET", "/index.html", fixture.baseHeaders())
        assertEquals(200, fixture.server.handle(connection, request).status)
        assertError(400, "connection_used", fixture.server.handle(connection, request))
        connection.close()
        assertError(503, "lan_closed", fixture.server.handle(connection, request))
    }

    @Test
    fun aConnectionOfAnotherGateIsRefused() {
        val one = LanFixture()
        val other = LanFixture()
        val foreign = other.connect()
        assertError(503, "lan_closed", one.server.handle(foreign, one.request("GET", "/index.html", one.baseHeaders())))
    }

    @Test
    fun tlsFactsMustMatchTheEnabledEndpointProtocolAndCertificate() {
        val fixture = LanFixture()
        val other = LanEndpoint.of("192.168.0.11", 8443)!!
        val cases = listOf(
            TlsFacts(other, "TLSv1.3", CERT_ID) to LanConnectionRefusal.WRONG_ENDPOINT,
            TlsFacts(fixture.endpoint, "TLSv1.2", CERT_ID) to LanConnectionRefusal.TLS_PROTOCOL,
            TlsFacts(fixture.endpoint, "", CERT_ID) to LanConnectionRefusal.TLS_PROTOCOL,
            TlsFacts(fixture.endpoint, "TLSv1.3", "cd".repeat(32)) to LanConnectionRefusal.WRONG_CERTIFICATE
        )
        for ((facts, reason) in cases) {
            assertEquals(reason, (fixture.server.openConnection(facts) as LanConnectionOpen.Refused).reason)
        }
        assertTrue(fixture.server.openConnection(fixture.tls) is LanConnectionOpen.Opened)
    }

    @Test
    fun aSessionExpiresAfterTenIdleMinutes() {
        val fixture = LanFixture()
        val client = fixture.pair()
        fixture.clock.advance(LanLimits.SESSION_IDLE_MILLIS - 1)
        assertEquals("a request inside the idle limit renews it", 200, fixture.get("/api/state", client.cookie).status)
        fixture.clock.advance(LanLimits.SESSION_IDLE_MILLIS - 1)
        assertEquals(200, fixture.get("/api/state", client.cookie).status)
        fixture.clock.advance(LanLimits.SESSION_IDLE_MILLIS)
        assertError(401, "unauthorized", fixture.get("/api/state", client.cookie))
        assertTrue(fixture.gate.sessions().isEmpty())
    }

    @Test
    fun aSessionEndsAfterThirtyMinutesAlsoWhenItIsInUse() {
        val fixture = LanFixture()
        val client = fixture.pair()
        val step = 5 * 60_000L
        repeat(5) {
            fixture.clock.advance(step)
            assertEquals(200, fixture.get("/api/state", client.cookie).status)
        }
        fixture.clock.advance(step - 1)
        assertEquals(200, fixture.get("/api/state", client.cookie).status)
        fixture.clock.advance(1)
        assertEquals(LanLimits.SESSION_LIFETIME_MILLIS, 6 * step)
        assertError(401, "unauthorized", fixture.get("/api/state", client.cookie))
        assertTrue(fixture.gate.sessions().isEmpty())
        assertTrue("a new pairing is possible", fixture.gate.armPairing() is PairingArm.Armed)
    }

    @Test
    fun limitsMatchTheDesign() {
        assertEquals(2048, LanLimits.MAX_SETTINGS_BODY_BYTES)
        assertEquals(32, LanLimits.MAX_HEADERS)
        assertEquals(1024, LanLimits.MAX_HEADER_VALUE_CHARS)
        assertEquals(16 * 1024, LanLimits.MAX_HEADER_BYTES)
        assertEquals(64 * 1024, LanLimits.MAX_RESPONSE_BYTES)
        assertEquals(4, LanLimits.MAX_CONNECTIONS)
        assertEquals(5_000L, LanLimits.HEADER_DEADLINE_MILLIS)
        assertEquals(5_000L, LanLimits.BODY_DEADLINE_MILLIS)
        assertEquals(10_000L, LanLimits.TOTAL_DEADLINE_MILLIS)
        assertEquals(120_000L, LanLimits.PAIRING_WINDOW_MILLIS)
        assertEquals(5, LanLimits.PAIRING_MAX_FAILURES)
        assertEquals(2, LanLimits.MAX_SESSIONS)
        assertEquals(600_000L, LanLimits.SESSION_IDLE_MILLIS)
        assertEquals(1_800_000L, LanLimits.SESSION_LIFETIME_MILLIS)
        assertEquals(10, LanLimits.MAX_REQUESTS_PER_SECOND)
        assertEquals(2, LanLimits.MAX_MUTATIONS_PER_SECOND)
    }
}
