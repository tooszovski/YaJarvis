package local.yajarvis.remote.ai

import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.FakeClock
import local.yajarvis.remote.RecordingTransport
import local.yajarvis.remote.RemoteAdmission
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.RemoteTransport
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.WireRequest
import local.yajarvis.remote.response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalAiCoordinatorTest {
    private class Rig(provider: AiProvider = AiProvider.OPENAI, registry: ModelRegistry = AiFixtures.REGISTRY) {
        val clock = FakeClock()
        var config = AiConfiguration(provider, AiFixtures.model(provider).id, enabled = true, generation = 3)
        val keys = HashMap<CredentialSlot, CredentialState>().apply {
            for (p in AiProvider.entries) put(p.credential, CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 5))
        }
        var reply: () -> TransportResult = { response(200, AiFixtures.ok(config.provider)) }

        /** What the key store holds when the adapter reads the value. Absent: the state the coordinator sees. */
        val stored = HashMap<CredentialSlot, CredentialState>()

        /**
         * Runs in the transport after the key read and before the permit consume: the send boundary barrier.
         * A non-null result ends the request there, before any byte.
         */
        var barrier: () -> TransportResult? = { null }

        val transport = RecordingTransport { _, _ -> reply() }.apply {
            beforeSend = { request, _ ->
                // The atomic binding of RemoteTransport: compare the generation in the same step as the value read.
                val held = stored[request.credential] ?: keys.getValue(request.credential)
                if (held.status != CredentialStatus.CONFIGURED_UNVERIFIED || held.generation != request.credentialGeneration) {
                    TransportResult.Failure(TransportError.CREDENTIAL_CHANGED, mayHaveBeenSent = false)
                } else {
                    barrier()
                }
            }
        }

        /** Requests that passed the key generation check and the permit consume, so they may have left the device. */
        val sent: List<WireRequest> get() = transport.sent
        val admission = RemoteAdmission()

        /** Runs before each credential read of the coordinator; a test uses it to change state between checks. */
        var onCredentialRead: () -> Unit = {}
        val coordinator = ExternalAiCoordinator(
            clock, { config }, { onCredentialRead(); keys.getValue(it) }, RemoteBinding.Connected(transport), registry, admission
        )

        init {
            coordinator.enterForeground()
        }

        fun preview(text: String = "Привет, Джарвис"): RequestPreview =
            coordinator.preview((TypedDraft.fromAiKeyboard(text) as DraftResult.Valid).draft)

        fun approve(text: String = "Привет, Джарвис"): ApprovedTextAsk =
            (coordinator.approve(preview(text)) as ApprovalResult.Approved).ask
    }

    private fun blocked(outcome: AiOutcome) = (outcome as AiOutcome.Blocked).reason

    @Test
    fun defaultBuildShowsThePreviewButNeverSends() {
        val coordinator = ExternalAiCoordinator(FakeClock(), { AiConfiguration() })
        coordinator.enterForeground()
        val preview = coordinator.preview((TypedDraft.fromAiKeyboard("Привет") as DraftResult.Valid).draft)
        assertEquals("Привет", preview.text)
        assertEquals(AiBlock.UNAVAILABLE_IN_BUILD, preview.blocked)
        assertFalse(preview.sendable)
        assertEquals(AiBlock.UNAVAILABLE_IN_BUILD, (coordinator.approve(preview) as ApprovalResult.Refused).reason)
        assertEquals("В этой сборке отправка недоступна: нет разрешения на сеть", AiText.block(preview.blocked!!))
    }

    @Test
    fun defaultConfigurationIsDisabledAndTheProductionRegistryIsEmpty() {
        assertFalse(AiConfiguration().enabled)
        assertTrue(ModelRegistry.REVIEWED.profiles.isEmpty())
        val rig = Rig(registry = ModelRegistry.REVIEWED)
        assertEquals(AiBlock.MODEL_UNREVIEWED, rig.preview().blocked)
        assertEquals(AiBlock.MODEL_UNREVIEWED, (rig.coordinator.approve(rig.preview()) as ApprovalResult.Refused).reason)
        rig.config = rig.config.copy(enabled = false)
        assertEquals(AiBlock.DISABLED, rig.preview().blocked)
        assertTrue(rig.transport.requests.isEmpty())
    }

    @Test
    fun anUnknownModelIdIsNeverSent() {
        val rig = Rig()
        rig.config = rig.config.copy(modelProfileId = "gpt-anything")
        assertEquals(AiBlock.MODEL_UNREVIEWED, rig.preview().blocked)
        // A profile of another provider does not match either.
        rig.config = rig.config.copy(modelProfileId = AiFixtures.GEMINI.id)
        assertEquals(AiBlock.MODEL_UNREVIEWED, rig.preview().blocked)
    }

    @Test
    fun credentialStatusBlocksTheSend() {
        val rig = Rig()
        rig.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.MISSING, 0)
        assertEquals(AiBlock.CREDENTIAL_MISSING, rig.preview().blocked)
        rig.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0)
        assertEquals(AiBlock.STORAGE_UNAVAILABLE, rig.preview().blocked)
        rig.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.REJECTED, 0)
        assertEquals(AiBlock.CREDENTIAL_REJECTED, rig.preview().blocked)
    }

    @Test
    fun theSelectedProviderReceivesTheExactApprovedText() {
        for (provider in AiProvider.entries) {
            val rig = Rig(provider)
            val ask = rig.approve()
            assertEquals("Привет, Джарвис", ask.text)
            val outcome = rig.coordinator.send(ask)
            assertEquals(provider.name, "Синтетический ответ", (outcome as AiOutcome.Text).value)
            val request = rig.transport.requests.single()
            assertSame(provider.host, request.host)
            assertSame(provider.credential, request.credential)
            assertEquals(5, request.credentialGeneration)
            assertTrue(rig.transport.remaining.single() in 1..30_000L)
            assertFalse(rig.admission.active)
        }
    }

    @Test
    fun doubleTapSendsOnce() {
        val rig = Rig()
        val ask = rig.approve()
        rig.coordinator.send(ask)
        assertEquals(AiBlock.ALREADY_USED, blocked(rig.coordinator.send(ask)))
        assertEquals(1, rig.transport.requests.size)
    }

    @Test
    fun approvalExpiresAfterThirtySeconds() {
        val early = Rig()
        val first = early.approve()
        early.clock.now += ExternalAiCoordinator.APPROVAL_MILLIS - 1
        assertTrue(early.coordinator.send(first) is AiOutcome.Text)

        val late = Rig()
        val second = late.approve()
        late.clock.now += ExternalAiCoordinator.APPROVAL_MILLIS
        assertEquals(AiBlock.EXPIRED, blocked(late.coordinator.send(second)))
        assertTrue(late.transport.requests.isEmpty())
    }

    @Test
    fun editsConfigurationChangesAndLeavingDropTheApproval() {
        val edited = Rig()
        val a = edited.approve()
        edited.coordinator.invalidate()
        assertEquals(AiBlock.STALE, blocked(edited.coordinator.send(a)))

        val reconfigured = Rig()
        val b = reconfigured.approve()
        reconfigured.config = reconfigured.config.copy(generation = 4)
        assertEquals(AiBlock.STALE, blocked(reconfigured.coordinator.send(b)))

        val switched = Rig()
        val c = switched.approve()
        // A provider switch without a new generation is still refused.
        switched.config = AiConfiguration(AiProvider.GROK, AiFixtures.GROK.id, enabled = true, generation = 3)
        assertEquals(AiBlock.STALE, blocked(switched.coordinator.send(c)))

        val rekeyed = Rig()
        val d = rekeyed.approve()
        rekeyed.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)
        assertEquals(AiBlock.STALE, blocked(rekeyed.coordinator.send(d)))

        val left = Rig()
        val e = left.approve()
        left.coordinator.leave()
        left.coordinator.enterForeground()
        assertEquals(AiBlock.STALE, blocked(left.coordinator.send(e)))

        for (rig in listOf(edited, reconfigured, switched, rekeyed, left)) assertTrue(rig.transport.requests.isEmpty())
    }

    @Test
    fun aPreviewFromBeforeAnEditCannotBeApproved() {
        val rig = Rig()
        val preview = rig.preview()
        rig.coordinator.invalidate()
        assertEquals(AiBlock.STALE, (rig.coordinator.approve(preview) as ApprovalResult.Refused).reason)
        rig.coordinator.leave()
        assertEquals(AiBlock.NOT_FOREGROUND, rig.preview().blocked)
    }

    @Test
    fun leavingDuringTheSendDropsTheLateAnswer() {
        val rig = Rig()
        rig.reply = {
            rig.coordinator.leave()
            response(200, AiFixtures.OPENAI_OK)
        }
        val outcome = rig.coordinator.send(rig.approve())
        assertTrue((outcome as AiOutcome.Cancelled).mayHaveReachedProvider)
        assertEquals("Ожидание остановлено; провайдер мог получить текст и начислить оплату", AiText.outcome(outcome))
    }

    @Test
    fun aLateValidAnswerAfterStopEditOrLeaveIsNeverShown() {
        val actions: List<(ExternalAiCoordinator) -> Unit> = listOf(
            { it.stopWaiting() },
            { it.invalidate() },
            { it.leave() }
        )
        for ((index, action) in actions.withIndex()) {
            val rig = Rig()
            rig.reply = {
                action(rig.coordinator)
                response(200, AiFixtures.OPENAI_OK)
            }
            val outcome = rig.coordinator.send(rig.approve())
            // The answer decodes to valid text, but it belongs to an abandoned attempt.
            assertTrue("action $index: $outcome", outcome is AiOutcome.Cancelled)
            assertTrue((outcome as AiOutcome.Cancelled).mayHaveReachedProvider)
            assertEquals(1, rig.sent.size)
        }
    }

    @Test
    fun aKeyReplacedBeforeTheAdapterReadsItIsNeverUsed() {
        val rig = Rig()
        val ask = rig.approve()
        rig.stored[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)
        assertEquals(AiBlock.STALE, blocked(rig.coordinator.send(ask)))
        assertEquals(5, rig.transport.requests.single().credentialGeneration)
        assertTrue(rig.sent.isEmpty())
        assertFalse(rig.admission.active)

        val removed = Rig()
        val removedAsk = removed.approve()
        removed.stored[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.MISSING, 6)
        assertEquals(AiBlock.STALE, blocked(removed.coordinator.send(removedAsk)))
        assertTrue(removed.sent.isEmpty())
    }

    @Test
    fun aChangeAfterTheFirstSendCheckIsCaughtBeforeTheTransport() {
        val changes: List<Pair<(Rig) -> Unit, AiBlock>> = listOf(
            { r: Rig -> r.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6) } to AiBlock.STALE,
            { r: Rig -> r.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.MISSING, 6) } to AiBlock.CREDENTIAL_MISSING,
            { r: Rig -> r.config = r.config.copy(generation = 4) } to AiBlock.STALE,
            { r: Rig -> r.config = r.config.copy(enabled = false) } to AiBlock.DISABLED
        )
        for ((index, pair) in changes.withIndex()) {
            val (change, reason) = pair
            val rig = Rig()
            val ask = rig.approve()
            // The first read in send() sees the approved state; the change lands before the last check.
            var reads = 0
            rig.onCredentialRead = { if (++reads == 2) change(rig) }
            assertEquals("change $index", reason, blocked(rig.coordinator.send(ask)))
            assertTrue(rig.transport.requests.isEmpty())
            assertFalse(rig.admission.active)
        }
    }

    @Test
    fun stopWaitingBeforeTheSendReportsNoDelivery() {
        // The transport sees the cancel itself and stops, or it reaches the boundary and finds the permit revoked.
        for (transportStops in listOf(true, false)) {
            val rig = Rig()
            rig.barrier = {
                rig.coordinator.stopWaiting()
                if (transportStops) TransportResult.Failure(TransportError.CANCELLED, mayHaveBeenSent = false) else null
            }
            val outcome = rig.coordinator.send(rig.approve()) as AiOutcome.Cancelled
            assertFalse(outcome.mayHaveReachedProvider)
            assertTrue(rig.sent.isEmpty())
        }
    }

    @Test
    fun transportFailuresAreTypedAndNeverRetried() {
        // Before the send boundary: the permit is never consumed.
        val before = Rig()
        before.barrier = { TransportResult.Failure(TransportError.CONNECT, mayHaveBeenSent = false) }
        assertFalse((before.coordinator.send(before.approve()) as AiOutcome.TransportFailure).mayHaveReachedProvider)
        assertTrue(before.sent.isEmpty())

        // After the send boundary. A "not sent" claim after the consume is upgraded: the permit decides.
        val cases = mapOf(
            TransportResult.Failure(TransportError.CONNECT, mayHaveBeenSent = false) to true,
            TransportResult.Failure(TransportError.TIMEOUT, mayHaveBeenSent = true) to true,
            TransportResult.Failure(TransportError.REDIRECT_REFUSED, mayHaveBeenSent = true) to true,
            TransportResult.Response(200, ByteArray(64 * 1024 + 1) { ' '.code.toByte() }) to true,
            TransportResult.Response(200, AiFixtures.OPENAI_OK.toByteArray(), identityEncoding = false) to true
        )
        for ((result, reached) in cases) {
            val rig = Rig()
            rig.reply = { result }
            val outcome = rig.coordinator.send(rig.approve()) as AiOutcome.TransportFailure
            assertEquals(result.toString(), reached, outcome.mayHaveReachedProvider)
            assertEquals(1, rig.transport.requests.size)
        }
    }

    @Test
    fun aStopEditKeyChangeOrLeaveAtTheSendBoundarySendsNothing() {
        val actions: List<(Rig) -> Revocation?> = listOf(
            { it.coordinator.stopWaiting(); null },
            { it.coordinator.invalidate() },
            {
                // A key replacement after the adapter read the old key, announced as the wiring requires.
                it.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)
                it.coordinator.invalidate()
            },
            { it.coordinator.leave(); null }
        )
        for ((index, action) in actions.withIndex()) {
            val rig = Rig()
            var revocation: Revocation? = null
            rig.barrier = {
                revocation = action(rig)
                null
            }
            val outcome = rig.coordinator.send(rig.approve())
            assertFalse("action $index: $outcome", (outcome as AiOutcome.Cancelled).mayHaveReachedProvider)
            if (revocation != null) assertEquals(Revocation.REVOKED_BEFORE_SEND, revocation)
            assertEquals(1, rig.transport.requests.size)
            assertTrue(rig.sent.isEmpty())
            assertFalse(rig.admission.active)
        }
    }

    @Test
    fun anInvalidationAfterTheSendBoundaryReportsThatTheProviderMayHaveTheText() {
        val rig = Rig()
        var revocation: Revocation? = null
        rig.reply = {
            revocation = rig.coordinator.invalidate()
            response(200, AiFixtures.OPENAI_OK)
        }
        assertTrue((rig.coordinator.send(rig.approve()) as AiOutcome.Cancelled).mayHaveReachedProvider)
        assertEquals(Revocation.ALREADY_SENDING, revocation)
    }

    @Test
    fun aTransportThatSkipsTheConsumeGetsNoText() {
        val rig = Rig()
        val skipping = ExternalAiCoordinator(
            rig.clock, { rig.config }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 5) },
            RemoteBinding.Connected(RemoteTransport { _, _, _, _ -> response(200, AiFixtures.OPENAI_OK) }),
            AiFixtures.REGISTRY
        )
        skipping.enterForeground()
        val ask = (skipping.approve(skipping.preview((TypedDraft.fromAiKeyboard("x") as DraftResult.Valid).draft)) as ApprovalResult.Approved).ask
        // The answer is not shown, and the text may have reached the provider.
        assertTrue((skipping.send(ask) as AiOutcome.TransportFailure).mayHaveReachedProvider)
    }

    @Test
    fun aLateAnswerAfterTheDeadlineIsDropped() {
        val rig = Rig()
        rig.reply = {
            rig.clock.now += 30_001
            response(200, AiFixtures.OPENAI_OK)
        }
        assertTrue(rig.coordinator.send(rig.approve()) is AiOutcome.TransportFailure)
    }

    @Test
    fun authenticationRejectionBlocksThisKeyGenerationOnly() {
        val rig = Rig()
        rig.reply = { response(401, "{}") }
        assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
        assertEquals(AiBlock.CREDENTIAL_REJECTED, rig.preview().blocked)
        rig.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)
        assertNull(rig.preview().blocked)
        // Another provider is not affected.
        rig.config = AiConfiguration(AiProvider.GEMINI, AiFixtures.GEMINI.id, enabled = true, generation = 4)
        assertNull(rig.preview().blocked)
    }

    @Test
    fun aSecondSendIsRefusedNotQueued() {
        val rig = Rig()
        var nested: ApprovalResult? = null
        rig.reply = {
            nested = rig.coordinator.approve(rig.preview("Второй"))
            response(200, AiFixtures.OPENAI_OK)
        }
        assertTrue(rig.coordinator.send(rig.approve()) is AiOutcome.Text)
        assertEquals(AiBlock.BUSY, (nested as ApprovalResult.Refused).reason)
        assertEquals(1, rig.transport.requests.size)
    }

    @Test
    fun theSharedAdmissionRefusesAParallelOperation() {
        val admission = RemoteAdmission()
        val first = Rig()
        val transport = RecordingTransport { _, _ -> response(200, AiFixtures.OPENAI_OK) }
        val second = ExternalAiCoordinator(
            first.clock, { first.config }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 5) },
            RemoteBinding.Connected(transport), AiFixtures.REGISTRY, admission
        )
        second.enterForeground()
        val ask = (second.approve(second.preview((TypedDraft.fromAiKeyboard("x") as DraftResult.Valid).draft)) as ApprovalResult.Approved).ask
        val holder = ExternalAiCoordinator(
            first.clock, { first.config }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 5) },
            RemoteBinding.Connected(RecordingTransport { _, _ ->
                outcomeInside = second.send(ask)
                response(200, AiFixtures.OPENAI_OK)
            }), AiFixtures.REGISTRY, admission
        )
        holder.enterForeground()
        val held = (holder.approve(holder.preview((TypedDraft.fromAiKeyboard("y") as DraftResult.Valid).draft)) as ApprovalResult.Approved).ask
        assertTrue(holder.send(held) is AiOutcome.Text)
        assertEquals(AiBlock.BUSY, blocked(outcomeInside!!))
        assertTrue(transport.requests.isEmpty())
    }

    private var outcomeInside: AiOutcome? = null
}
