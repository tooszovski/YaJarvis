package local.yajarvis.connected.transport

import local.yajarvis.remote.Revocation
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.scenario.ScenarioCodec
import local.yajarvis.remote.scenario.ScenarioId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TR: the send boundary, the credential lease, the TLS acceptance, and cancel and timeout in each phase. No byte before
 * the consume, a truthful "may have been sent", and cleanup on each path.
 */
class SendBoundaryTest {
    private val launchId = requireNotNull(ScenarioId.parse("aaaaaaaa-0000-4000-8000-000000000001"))

    private fun launchRig() = Rig(ScenarioCodec.launchRequest(launchId, 7))

    private fun aiRig() = Rig(ContractAccess.aiRequest(AiProvider.OPENAI, USER_CANARY, 7))

    /** Nothing left the device and every resource is released. */
    private fun assertNotSent(rig: Rig, result: TransportResult, error: TransportError) {
        val failure = failure(result)
        assertEquals("$result", error, failure.error)
        assertFalse("$result", failure.mayHaveBeenSent)
        assertFalse("consumed", rig.consumed())
        assertEquals(0, rig.channel.writes)
        assertEquals(0, rig.channel.written.size())
        assertCleanedUp(rig)
    }

    private fun assertCleanedUp(rig: Rig) {
        assertEquals("lease closed", rig.leases.opened, rig.leases.closes)
        if (rig.channels.hosts.isNotEmpty()) assertTrue("channel closed", rig.channel.closed)
        assertEquals("watch stopped", rig.watchdog.started, rig.watchdog.stopped)
        assertTrue(rig.channel.writeArrays.all(::allZero))
        assertTrue(rig.leases.targets.all(::allZero))
        assertEquals(0, rig.channel.writesBeforeConsume)
    }

    private fun assertSentFailure(rig: Rig, result: TransportResult, error: TransportError) {
        val failure = failure(result)
        assertEquals("$result", error, failure.error)
        assertTrue("$result", failure.mayHaveBeenSent)
        assertTrue("consumed", rig.consumed())
        assertCleanedUp(rig)
    }

    // The credential lease.

    @Test
    fun throwingCopyErasesItsPartiallyWrittenTarget() {
        val rig = aiRig()
        rig.leases.throwAfterCopy = true
        assertNotSent(rig, rig.run(), TransportError.CREDENTIAL_CHANGED)
        assertEquals(1, rig.leases.targets.size)
        assertTrue(allZero(rig.leases.targets.single()))
    }

    @Test
    fun errorDuringCopyAlsoErasesTarget() {
        val rig = aiRig()
        rig.leases.errorAfterCopy = true
        try {
            rig.run()
            throw AssertionError("expected synthetic failure")
        } catch (error: AssertionError) {
            assertEquals("synthetic copy failure", error.message)
        }
        assertFalse(rig.consumed())
        assertEquals(1, rig.leases.targets.size)
        assertCleanedUp(rig)
    }

    @Test
    fun aStaleGenerationIsDeniedBeforeAnyConnection() {
        val rig = launchRig()
        rig.leases.generation = 8
        assertNotSent(rig, rig.run(), TransportError.CREDENTIAL_CHANGED)
        assertEquals(listOf(rig.request.credential to 7L), rig.leases.requested)
        assertTrue(rig.channels.hosts.isEmpty())
        assertEquals(0, rig.watchdog.started)
    }

    @Test
    fun anUnavailableStoreIsDeniedBeforeAnyConnection() {
        val rig = launchRig()
        rig.leases.throwOnLease = true
        assertNotSent(rig, rig.run(), TransportError.CREDENTIAL_CHANGED)
        assertTrue(rig.channels.hosts.isEmpty())
    }

    @Test
    fun aValueOutsideVisibleAsciiOrTheLengthIsNeverWritten() {
        val values = listOf(
            ByteArray(0),
            "abc def".toByteArray(),
            "abc\r\nX-Injected: 1".toByteArray(),
            byteArrayOf(0x61, 0x80.toByte(), 0x62),
            byteArrayOf(0x61, 0x7F, 0x62),
            ByteArray(BoundedTlsTransport.MAX_SECRET_BYTES + 1) { 0x61 }
        )
        for (value in values) {
            val rig = aiRig()
            rig.leases.secret = value
            assertNotSent(rig, rig.run(), TransportError.CREDENTIAL_CHANGED)
            // The check came after TLS: a connection was made and closed, and the copy was erased.
            assertEquals(1, rig.channels.hosts.size)
        }
        // The largest value passes.
        val largest = aiRig()
        largest.leases.secret = ByteArray(BoundedTlsTransport.MAX_SECRET_BYTES) { 0x61 }
        response(largest.run())
        assertTrue(largest.consumed())
    }

    // The send boundary.

    @Test
    fun aRevokeAtEachBarrierWritesNothing() {
        fun revokeAt(rig: Rig, step: Step): (Step) -> Unit = { if (it == step) rig.gate.invalidate() }
        val barriers: List<Pair<String, (Rig) -> Unit>> = listOf(
            "before the call" to { r: Rig ->
                r.gate.invalidate()
                Unit
            },
            "during the lease" to { r: Rig -> r.leases.onLease = { r.gate.invalidate() } },
            "after resolve" to { r: Rig -> r.channel.hook = revokeAt(r, Step.RESOLVE) },
            "while connect waits" to { r: Rig ->
                r.channel.blocking = setOf(Step.CONNECT)
                r.channel.hook = revokeAt(r, Step.CONNECT)
            },
            "after the handshake" to { r: Rig -> r.channel.hook = revokeAt(r, Step.HANDSHAKE) },
            "while the handshake waits" to { r: Rig ->
                r.channel.blocking = setOf(Step.HANDSHAKE)
                r.channel.hook = revokeAt(r, Step.HANDSHAKE)
            },
            "during the secret copy" to { r: Rig -> r.leases.onCopy = { r.gate.invalidate() } }
        )
        for ((name, arrange) in barriers) {
            val rig = aiRig()
            arrange(rig)
            val result = rig.run()
            assertNotSent(rig, result, TransportError.ADMISSION_REVOKED)
            assertFalse(name, rig.writtenText().contains(USER_CANARY))
        }
    }

    @Test
    fun aRevokeBeforeTheCallReadsNoCredential() {
        val rig = aiRig()
        assertEquals(Revocation.REVOKED_BEFORE_SEND, rig.gate.invalidate())
        assertNotSent(rig, rig.run(), TransportError.ADMISSION_REVOKED)
        assertTrue(rig.leases.requested.isEmpty())
        assertTrue(rig.channels.hosts.isEmpty())
    }

    @Test
    fun aRevokeAfterTheConsumeDoesNotStopTheAnswer() {
        val rig = aiRig()
        var revocation: Revocation? = null
        rig.channel.blocking = setOf(Step.WRITE, Step.READ)
        rig.channel.hook = { if (it == Step.WRITE) revocation = rig.gate.invalidate() }
        val answer = response(rig.run())
        assertEquals(200, answer.status)
        assertEquals(Revocation.ALREADY_SENDING, revocation)
        // The watchdog saw the consumed permit as committed and did not close the channel.
        assertEquals(0, rig.watchdog.aborts)
        assertTrue(rig.consumed())
        assertCleanedUp(rig)
    }

    @Test
    fun eachFailureAfterTheConsumeMayHaveBeenSent() {
        val write = aiRig()
        write.channel.failAt = Step.WRITE
        assertSentFailure(write, write.run(), TransportError.CONNECTION_LOST)
        assertEquals(1, write.channel.writes)

        val empty = aiRig()
        empty.channel.response = ByteArray(0)
        assertSentFailure(empty, empty.run(), TransportError.CONNECTION_LOST)

        val truncated = aiRig()
        truncated.channel.response = http("HTTP/1.1 200 OK", listOf("Content-Length: 10"), "{}")
        assertSentFailure(truncated, truncated.run(), TransportError.CONNECTION_LOST)

        val malformed = aiRig()
        malformed.channel.response = http("HTTP/1.0 200 OK", listOf("Content-Length: 2"), "{}")
        assertSentFailure(malformed, malformed.run(), TransportError.PROTOCOL)

        val redirect = aiRig()
        redirect.channel.response = http("HTTP/1.1 302 Found", listOf("Location: https://example.invalid/", "Content-Length: 0"))
        assertSentFailure(redirect, redirect.run(), TransportError.REDIRECT_REFUSED)

        val compressed = aiRig()
        compressed.channel.response = http("HTTP/1.1 200 OK", listOf("Content-Encoding: gzip", "Content-Length: 2"), "{}")
        assertSentFailure(compressed, compressed.run(), TransportError.COMPRESSED_REFUSED)

        val large = aiRig()
        large.channel.response = http("HTTP/1.1 200 OK", listOf("Content-Length: ${64 * 1024 + 1}"))
        assertSentFailure(large, large.run(), TransportError.BODY_TOO_LARGE)
    }

    @Test
    fun theConsumeHappensOnceAndOnlyOneConnectionIsMade() {
        val rig = aiRig()
        response(rig.run())
        // A consume after the transport returned fails: the one consume already happened inside.
        assertFalse(rig.permit.consume())
        assertTrue(rig.consumed())
        assertEquals(1, rig.channels.hosts.size)
        assertEquals(1, rig.log.count { it == "RESOLVE" })
        assertEquals(1, rig.log.count { it == "CONNECT" })
        assertEquals(1, rig.log.count { it == "HANDSHAKE" })
        assertEquals(1, rig.channel.writes)
    }

    // TLS acceptance: no secret before a validated session.

    @Test
    fun aRefusedTlsSessionGetsNoSecretAndNoByte() {
        val refused = listOf(
            TlsFacts("TLSv1.3", "http/1.1", 2, hostnameVerified = false),
            TlsFacts("TLSv1.1", "http/1.1", 2, true),
            TlsFacts("TLSv1", null, 2, true),
            TlsFacts("SSLv3", null, 2, true),
            TlsFacts("TLSv1.3", "h2", 2, true),
            TlsFacts("TLSv1.3", "http/1.0", 2, true),
            TlsFacts("TLSv1.3", "http/1.1", 0, true)
        )
        for (facts in refused) {
            val rig = aiRig()
            rig.channel.facts = facts
            assertNotSent(rig, rig.run(), TransportError.TLS)
            assertEquals("$facts", 0, rig.leases.copies)
        }
    }

    @Test
    fun anAcceptedTlsSessionIsTls13Or12WithHttp11OrNoAlpn() {
        for (facts in listOf(
            TlsFacts("TLSv1.3", "http/1.1", 1, true),
            TlsFacts("TLSv1.2", "http/1.1", 3, true),
            TlsFacts("TLSv1.3", "", 1, true),
            TlsFacts("TLSv1.2", null, 1, true)
        )) {
            val rig = aiRig()
            rig.channel.facts = facts
            assertEquals("$facts", 200, response(rig.run()).status)
        }
    }

    @Test
    fun aHandshakeFailureIsTlsAndNotSent() {
        val rig = aiRig()
        rig.channel.failAt = Step.HANDSHAKE
        assertNotSent(rig, rig.run(), TransportError.TLS)
        assertEquals(0, rig.leases.copies)
    }

    @Test
    fun aResolveOrConnectFailureIsConnectAndNotSent() {
        for (step in listOf(Step.RESOLVE, Step.CONNECT)) {
            val rig = aiRig()
            rig.channel.failAt = step
            assertNotSent(rig, rig.run(), TransportError.CONNECT)
            assertEquals(0, rig.leases.copies)
        }
    }

    // Cancel and timeout in each phase.

    @Test
    fun aCancelBeforeTheBoundaryIsNotSentInEachPhase() {
        for (step in listOf(Step.RESOLVE, Step.CONNECT, Step.HANDSHAKE)) {
            for (waiting in listOf(true, false)) {
                val rig = aiRig()
                if (waiting) rig.channel.blocking = setOf(step)
                rig.channel.hook = { if (it == step) rig.cancel.cancel() }
                assertNotSent(rig, rig.run(), TransportError.CANCELLED)
                assertEquals("$step", 0, rig.leases.copies)
                // A waiting step ends because the watchdog closed the channel.
                assertEquals("$step waiting $waiting", if (waiting) 1 else 0, rig.watchdog.aborts)
            }
        }
    }

    @Test
    fun theConnectBudgetEndsEachConnectStep() {
        for (step in listOf(Step.RESOLVE, Step.CONNECT, Step.HANDSHAKE)) {
            // The step waits until the connect deadline: the watchdog closes the channel.
            val waiting = aiRig()
            waiting.channel.blocking = setOf(step)
            waiting.channel.hook = { if (it == step) waiting.clock.now += 5_000 }
            assertNotSent(waiting, waiting.run(), TransportError.TIMEOUT)
            assertEquals("$step", 1, waiting.watchdog.aborts)
            // The platform timeout of the step.
            val timed = aiRig()
            timed.channel.timeoutAt = step
            assertNotSent(timed, timed.run(), TransportError.TIMEOUT)
        }
    }

    @Test
    fun aCancelAfterTheBoundaryOnlyStopsTheWait() {
        for (step in listOf(Step.WRITE, Step.READ)) {
            val rig = aiRig()
            rig.channel.blocking = setOf(step)
            rig.channel.hook = { if (it == step) rig.cancel.cancel() }
            assertSentFailure(rig, rig.run(), TransportError.CANCELLED)
            assertEquals("$step", 1, rig.watchdog.aborts)
        }
    }

    @Test
    fun theDeadlineAfterTheBoundaryIsATimeoutThatMayHaveBeenSent() {
        for (step in listOf(Step.WRITE, Step.READ)) {
            val waiting = aiRig()
            waiting.channel.blocking = setOf(step)
            waiting.channel.hook = { if (it == step) waiting.clock.now += 30_000 }
            assertSentFailure(waiting, waiting.run(), TransportError.TIMEOUT)
            assertEquals("$step", 1, waiting.watchdog.aborts)
        }
        val read = aiRig()
        read.channel.timeoutAt = Step.READ
        assertSentFailure(read, read.run(), TransportError.TIMEOUT)
        val lost = aiRig()
        lost.channel.failAt = Step.READ
        assertSentFailure(lost, lost.run(), TransportError.CONNECTION_LOST)
    }

    @Test
    fun theWatchdogDoesNothingOnAHealthyAttempt() {
        val rig = aiRig()
        rig.channel.blocking = Step.entries.toSet()
        assertEquals(200, response(rig.run()).status)
        assertEquals(0, rig.watchdog.aborts)
        assertTrue(rig.consumed())
    }

    @Test
    fun noResultOrTextCarriesTheSecretOrTheUserText() {
        val results = mutableListOf<Any>()
        for (arrange in listOf<(Rig) -> Unit>(
            {},
            { it.channel.failAt = Step.HANDSHAKE },
            { it.channel.failAt = Step.READ },
            { it.channel.response = http("HTTP/1.1 302 $SECRET_CANARY", listOf("Location: $SECRET_CANARY")) },
            { it.channel.response = http("HTTP/1.1 400 $SECRET_CANARY", listOf("X-Error: $SECRET_CANARY", "Content-Length: 2"), "{}") }
        )) {
            val rig = aiRig()
            arrange(rig)
            val result = rig.run()
            results += result
            results += rig.channel.facts
            results += rig.transport
        }
        for (value in results) {
            val text = value.toString()
            assertFalse(text, text.contains(SECRET_CANARY))
            assertFalse(text, text.contains(USER_CANARY))
        }
    }
}
