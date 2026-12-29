package local.yajarvis.connected.transport

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.ai.AiProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T2 loopback gate (YJ-186, plan YJ-111 G2): the real [BoundedTlsTransport] and the real [PollingWatchdog] against a
 * real JSSE TLS server on 127.0.0.1, through the test-only [LoopbackChannels] adapter, with ephemeral keytool PKI and a
 * private per-test trust manager.
 *
 * What this proves: the engine send order, the send boundary, the TLS refusals, the watchdog close and the cleanup on
 * real JSSE sockets and real threads.
 *
 * Exact limits (not proven here):
 * - [PlatformTlsChannels] / PlatformTlsChannel is NOT called. Its platform trust, port 443, DNS resolve, the platform
 *   [HostnameCheck] and its close order are not run by any test (T3 emulator, T4 owner device).
 * - The adapter verifies the test-only name [LOOPBACK_TEST_NAME] by default, not the fixed [RemoteHost.authority]. One
 *   test shows that the fixed authority fails against the localhost test certificate.
 * - The JVM JSSE provider of the build JDK runs here, not Conscrypt of Android API 30.
 * - The TLS 1.1 case shows a refused handshake with a TLS 1.1 only server; the JDK disables TLS 1.1 on both sides by its
 *   own security settings, which this test does not change.
 * - Time bounds are generous wall-clock bounds for a shared machine (watchdog 2 s, cancel 1 s), not the 250 ms target
 *   of the plan. The deadlines run on [SteppedClock]; only the socket waits are real.
 */
class LoopbackTlsTest {
    private val closing = mutableListOf<AutoCloseable>()

    @After
    fun closeServers() {
        for (closeable in closing.asReversed()) {
            try {
                closeable.close()
            } catch (_: Exception) {
                // Test cleanup.
            }
        }
    }

    private inner class Loopback(
        mode: LoopbackTlsServer.Mode = LoopbackTlsServer.Mode.ANSWER,
        cert: LoopbackPki.ServerCert = LoopbackPki.ServerCert.GOOD,
        protocols: Array<String>? = null,
        verifiedName: (RemoteHost) -> String = { LOOPBACK_TEST_NAME },
        honorStepTimeouts: Boolean = true
    ) {
        val server = LoopbackTlsServer(mode, if (mode.tls) pki.serverContext(cert) else null, protocols).also { closing += it }
        val channels = LoopbackChannels(server.port, pki.clientTrust(), verifiedName, honorStepTimeouts)
        val clock = SteppedClock()
        val leases = FakeLeases(mutableListOf())
        val gate = ContractAccess.Gate()
        val permit = requireNotNull(gate.arm())
        val cancel = CancelSignal()
        val request = ContractAccess.aiRequest(AiProvider.OPENAI, USER_TEXT, GENERATION)
        val transport = BoundedTlsTransport(clock, leases, channels, PollingWatchdog())

        init {
            leases.generation = GENERATION
            leases.secret = TEST_CANARY.toByteArray(Charsets.US_ASCII)
            channels.permit = permit
        }

        /** [BoundedTlsTransport.execute] on its own worker thread. */
        fun start(remaining: Long = request.budget.totalMillis): FutureTask<TransportResult> {
            val task = FutureTask { transport.execute(request, permit, cancel, remaining) }
            Thread(task, WORKER).apply {
                isDaemon = true
                start()
            }
            return task
        }

        fun run(remaining: Long = request.budget.totalMillis): TransportResult =
            start(remaining).get(RUN_BOUND_SECONDS, TimeUnit.SECONDS)

        /** Call once, after the result: true when the transport consumed the permit. */
        fun consumed(): Boolean = gate.release(permit)

        fun serverDone() = assertTrue("server side ended", server.connectionDone.await(RUN_BOUND_SECONDS, TimeUnit.SECONDS))
    }

    /** No application byte reached the server, nothing was written, one connection, and every resource was released. */
    private fun assertNotSent(loopback: Loopback, result: TransportResult, error: TransportError, copies: Int = 0) {
        val failure = failure(result)
        assertEquals("$result", error, failure.error)
        assertFalse("$result", failure.mayHaveBeenSent)
        assertFalse("consumed", loopback.consumed())
        assertEquals(0, loopback.channels.writes.get())
        assertEquals(copies, loopback.leases.copies)
        loopback.serverDone()
        assertEquals("application bytes at the server", 0, loopback.server.applicationBytes.get())
        assertOneConnection(loopback)
        assertReleased(loopback)
        assertNoCanary(result)
    }

    private fun assertOneConnection(loopback: Loopback) {
        assertEquals(listOf(RemoteHost.OPENAI), loopback.channels.hosts)
        assertEquals(1, loopback.channels.connects.get())
        assertEquals(1, loopback.server.accepted.get())
    }

    /**
     * The worker released the channel: the plain socket closed before the only SSLSocket close, and only the worker
     * closed the SSLSocket. The lease is closed and each buffer that held the canary is erased.
     */
    private fun assertReleased(loopback: Loopback) {
        val events = loopback.channels.events.toList()
        assertTrue("$events", events.contains("release:$WORKER"))
        assertEquals("$events", listOf("tls-close:$WORKER"), events.filter { it.startsWith("tls-close:") })
        val firstPlain = events.indexOfFirst { it.startsWith("plain-close:") }
        assertTrue("$events", firstPlain in 0 until events.indexOf("tls-close:$WORKER"))
        assertEquals("lease closed", loopback.leases.opened, loopback.leases.closes)
        assertTrue(loopback.leases.targets.all(::allZero))
        assertEquals(0, loopback.channels.writesBeforeConsume.get())
    }

    private fun assertNoCanary(vararg values: Any?) {
        for (value in values) assertFalse("$value", "$value".contains(TEST_CANARY))
    }

    /** The first close of the channel came from the watchdog thread and closed the plain socket, not the SSLSocket. */
    private fun assertWatchdogClosedPlainFirst(loopback: Loopback) {
        val events = loopback.channels.events.toList()
        assertEquals("$events", "close:$WATCHDOG", events.first { it.startsWith("close:") })
        val watchdogPlain = events.indexOf("plain-close:$WATCHDOG")
        assertTrue("$events", watchdogPlain in 0 until events.indexOf("tls-close:$WORKER"))
        assertFalse("$events", events.contains("tls-close:$WATCHDOG"))
    }

    private fun millisSince(startNanos: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

    // The positive path.

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aTrustedServerGetsOneRequestWhoseFirstByteComesAfterTheConsume() {
        val loopback = Loopback()
        val armedAtFirstByte = AtomicReference<Boolean?>(null)
        loopback.server.onFirstApplicationByte = { armedAtFirstByte.set(!loopback.permit.revoked) }

        val result = loopback.run()

        val answer = response(result)
        assertEquals(200, answer.status)
        assertEquals("{}", answer.body().toString(Charsets.US_ASCII))
        loopback.serverDone()
        // The server saw its first application byte when the permit was no longer armed. Nothing revoked it in this
        // test, and the release below confirms the consume: so the first byte came strictly after the consume.
        assertEquals(false, armedAtFirstByte.get())
        assertTrue("consumed", loopback.consumed())
        assertEquals(1, loopback.channels.writes.get())
        assertEquals(0, loopback.channels.writesBeforeConsume.get())
        assertOneConnection(loopback)
        assertEquals(1, loopback.server.handshakes.get())
        // The real session: TLS 1.3, ALPN http/1.1, a chain, the SAN of the test name.
        val facts = requireNotNull(loopback.channels.facts)
        assertEquals("TLSv1.3", facts.protocol)
        assertEquals(BoundedTlsTransport.ALPN_HTTP_11, facts.applicationProtocol)
        assertTrue(facts.peerCertificates >= 1)
        assertTrue(facts.hostnameVerified)
        // The bytes on the wire: one request, the canary once, as the last header line.
        val wire = loopback.server.request.toString(Charsets.ISO_8859_1)
        assertTrue(LoopbackTlsServer.requestComplete(loopback.server.request))
        assertEquals(loopback.server.applicationBytes.get(), loopback.server.request.size)
        assertTrue(wire.startsWith("POST /"))
        assertTrue(wire.contains("\r\nHost: ${RemoteHost.OPENAI.authority}\r\n"))
        assertEquals(1, occurrences(wire, TEST_CANARY))
        assertTrue(wire.contains("\r\nAuthorization: Bearer $TEST_CANARY\r\n\r\n"))
        assertEquals(1, occurrences(wire, " HTTP/1.1\r\n"))
        // The lease: exact generation, one copy, closed, erased.
        assertEquals(listOf(loopback.request.credential to GENERATION), loopback.leases.requested)
        assertEquals(1, loopback.leases.copies)
        assertReleased(loopback)
        // A healthy attempt: the watchdog never closed the channel.
        assertFalse(loopback.channels.events.toString(), loopback.channels.events.any { it == "close:$WATCHDOG" })
        assertNoCanary(result, facts, loopback.transport, loopback.request)
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aTls12OnlyServerIsAlsoAccepted() {
        val loopback = Loopback(protocols = arrayOf("TLSv1.2"))
        assertEquals(200, response(loopback.run()).status)
        assertEquals("TLSv1.2", requireNotNull(loopback.channels.facts).protocol)
        assertTrue(loopback.consumed())
        loopback.serverDone()
        assertOneConnection(loopback)
        assertReleased(loopback)
    }

    // TLS refusals: no secret copy, no application byte.

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aCertificateWithAWrongSanIsRefused() {
        val loopback = Loopback(cert = LoopbackPki.ServerCert.WRONG_SAN)
        assertNotSent(loopback, loopback.run(), TransportError.TLS)
        assertNull(loopback.channels.facts)
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun theFixedHostAuthorityDoesNotMatchTheLocalhostTestCertificate() {
        val loopback = Loopback(verifiedName = { it.authority })
        assertNotSent(loopback, loopback.run(), TransportError.TLS)
        assertNull(loopback.channels.facts)
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aCertificateOfAnUntrustedCaIsRefused() {
        val loopback = Loopback(cert = LoopbackPki.ServerCert.ROGUE)
        assertNotSent(loopback, loopback.run(), TransportError.TLS)
        assertNull(loopback.channels.facts)
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aTls11OnlyServerIsRefused() {
        val loopback = Loopback(protocols = arrayOf("TLSv1.1"))
        assertNotSent(loopback, loopback.run(), TransportError.TLS)
        assertNull(loopback.channels.facts)
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aPlaintextServerIsRefused() {
        val loopback = Loopback(mode = LoopbackTlsServer.Mode.PLAINTEXT)
        assertNotSent(loopback, loopback.run(), TransportError.TLS)
        assertNull(loopback.channels.facts)
    }

    // A stalled handshake: the watchdog, the cancel and the step timeout.

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun theWatchdogEndsAStalledHandshakeAtTheConnectDeadline() {
        val loopback = Loopback(mode = LoopbackTlsServer.Mode.STALL_HANDSHAKE, honorStepTimeouts = false)
        val task = loopback.start()
        // The client hello arrived: the worker now waits inside the real JSSE handshake.
        assertTrue(loopback.server.clientBytesSeen.await(RUN_BOUND_SECONDS, TimeUnit.SECONDS))
        val advanced = System.nanoTime()
        loopback.clock.advance(loopback.request.budget.connectMillis + 1)
        val result = task.get(RUN_BOUND_SECONDS, TimeUnit.SECONDS)
        val elapsed = millisSince(advanced)

        assertNotSent(loopback, result, TransportError.TIMEOUT)
        assertTrue("$elapsed ms", elapsed < WATCHDOG_BOUND_MILLIS)
        assertWatchdogClosedPlainFirst(loopback)
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aCancelDuringAStalledHandshakeEndsSoonAndWritesNothing() {
        val loopback = Loopback(mode = LoopbackTlsServer.Mode.STALL_HANDSHAKE, honorStepTimeouts = false)
        val task = loopback.start()
        assertTrue(loopback.server.clientBytesSeen.await(RUN_BOUND_SECONDS, TimeUnit.SECONDS))
        val cancelled = System.nanoTime()
        loopback.cancel.cancel()
        val result = task.get(RUN_BOUND_SECONDS, TimeUnit.SECONDS)
        val elapsed = millisSince(cancelled)

        assertNotSent(loopback, result, TransportError.CANCELLED)
        assertTrue("$elapsed ms", elapsed < CANCEL_BOUND_MILLIS)
        assertWatchdogClosedPlainFirst(loopback)
        assertTrue(loopback.leases.requested.isNotEmpty())
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun theStepTimeoutAlsoEndsAStalledHandshake() {
        val loopback = Loopback(mode = LoopbackTlsServer.Mode.STALL_HANDSHAKE)
        val started = System.nanoTime()
        // The overall time left is 300 ms, so the connect budget and the handshake read timeout are 300 ms.
        val result = loopback.run(remaining = 300)
        val elapsed = millisSince(started)

        assertNotSent(loopback, result, TransportError.TIMEOUT)
        assertTrue("$elapsed ms", elapsed in 200 until STEP_TIMEOUT_BOUND_MILLIS)
        // The platform timeout ended it, not the watchdog: the stepped clock did not move.
        assertFalse(loopback.channels.events.toString(), loopback.channels.events.contains("close:$WATCHDOG"))
    }

    // After a real handshake, before the send boundary.

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aCancelAfterTheHandshakeWritesNoApplicationByte() {
        val loopback = Loopback()
        loopback.leases.onCopy = { loopback.cancel.cancel() }
        val result = loopback.run()
        assertNotNull("the real handshake completed", loopback.channels.facts)
        assertNotSent(loopback, result, TransportError.CANCELLED, copies = 1)
    }

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aRevokeAfterTheHandshakeWritesNoApplicationByte() {
        val loopback = Loopback()
        loopback.leases.onCopy = { loopback.gate.invalidate() }
        val result = loopback.run()
        assertNotNull("the real handshake completed", loopback.channels.facts)
        assertNotSent(loopback, result, TransportError.ADMISSION_REVOKED, copies = 1)
    }

    // After the send boundary.

    @Test(timeout = TEST_TIMEOUT_MILLIS)
    fun aSilentServerEndsAtTheOverallDeadlineAndMayHaveBeenSent() {
        val loopback = Loopback(mode = LoopbackTlsServer.Mode.SILENT_ANSWER, honorStepTimeouts = false)
        val task = loopback.start()
        assertTrue(loopback.server.requestReceived.await(RUN_BOUND_SECONDS, TimeUnit.SECONDS))
        val advanced = System.nanoTime()
        loopback.clock.advance(loopback.request.budget.totalMillis + 1)
        val result = task.get(RUN_BOUND_SECONDS, TimeUnit.SECONDS)
        val elapsed = millisSince(advanced)

        val failure = failure(result)
        assertEquals(TransportError.TIMEOUT, failure.error)
        assertTrue(failure.mayHaveBeenSent)
        assertTrue("$elapsed ms", elapsed < WATCHDOG_BOUND_MILLIS)
        assertTrue("consumed", loopback.consumed())
        assertEquals(1, loopback.channels.writes.get())
        assertTrue(loopback.server.applicationBytes.get() > 0)
        loopback.serverDone()
        assertOneConnection(loopback)
        // The watchdog close or the reader deadline check ended the wait; which one comes first is a race.
        assertReleased(loopback)
        assertNoCanary(result)
    }

    private companion object {
        const val WORKER = "t2-worker"

        /** The thread name of [PollingWatchdog]. */
        const val WATCHDOG = "remote-watchdog"
        const val GENERATION = 7L
        const val USER_TEXT = "t2 loopback synthetic text"
        const val RUN_BOUND_SECONDS = 20L
        const val WATCHDOG_BOUND_MILLIS = 2_000L
        const val CANCEL_BOUND_MILLIS = 1_000L
        const val STEP_TIMEOUT_BOUND_MILLIS = 3_000L
        const val TEST_TIMEOUT_MILLIS = 60_000L

        /** One PKI for the class: about ten keytool runs. */
        val pki: LoopbackPki by lazy { LoopbackPki.create() }
    }
}
