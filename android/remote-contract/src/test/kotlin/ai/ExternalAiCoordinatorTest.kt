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
import local.yajarvis.remote.USER_CANARY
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
    fun defaultConfigurationIsDisabledAndTheProductionRegistryHoldsOnlyReviewedProfiles() {
        assertFalse(AiConfiguration().enabled)
        assertNull(AiConfiguration().modelProfileId)
        // YJ-191: exactly the three reviewed IDs. The test profiles of this rig are not among them.
        assertEquals(
            listOf("gpt-6.1-terra", "gemini-4-hydrogen", "grok-4.20-0309-non-reasoning"),
            ModelRegistry.REVIEWED.profiles.map { it.id }
        )
        for (provider in AiProvider.entries) assertNull(ModelRegistry.REVIEWED.find(provider, AiFixtures.model(provider).id))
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

    // F3 (YJ-111): the rejected key generation is readable after the outcome returns.

    @Test
    fun bothRejectionStatusesExposeTheSentGenerationAfterTheOutcome() {
        for (status in listOf(401, 403)) {
            val rig = Rig()
            rig.reply = { response(status, "{}") }
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
            assertEquals("status $status", 5L, rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            // The other slots of the namespace are not touched.
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.GEMINI))
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.GROK))
            assertEquals(1, rig.sent.size)
        }
        for (provider in AiProvider.entries) {
            val rig = Rig(provider)
            rig.reply = { response(401, "{}") }
            assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
            for (other in AiProvider.entries) {
                assertEquals("$provider/$other", if (other == provider) 5L else null, rig.coordinator.rejectedGeneration(other))
            }
        }
    }

    @Test
    fun successAndOtherAnswersExposeNoRejectedGeneration() {
        val replies = listOf(
            response(200, AiFixtures.OPENAI_OK),
            response(400, "{}"),
            response(429, "{}"),
            response(500, "{}"),
            TransportResult.Failure(TransportError.TIMEOUT, mayHaveBeenSent = true)
        )
        for (reply in replies) {
            val rig = Rig()
            rig.reply = { reply }
            rig.coordinator.send(rig.approve())
            for (provider in AiProvider.entries) assertNull(reply.toString(), rig.coordinator.rejectedGeneration(provider))
        }
        val offline = ExternalAiCoordinator(FakeClock(), { AiConfiguration() })
        for (provider in AiProvider.entries) assertNull(offline.rejectedGeneration(provider))
    }

    @Test
    fun aCancelledSendBeforeTheBoundaryExposesNoRejectedGeneration() {
        for (transportStops in listOf(true, false)) {
            val rig = Rig()
            rig.reply = { response(401, "{}") }
            rig.barrier = {
                rig.coordinator.stopWaiting()
                if (transportStops) TransportResult.Failure(TransportError.CANCELLED, mayHaveBeenSent = false) else null
            }
            assertFalse((rig.coordinator.send(rig.approve()) as AiOutcome.Cancelled).mayHaveReachedProvider)
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            assertTrue(rig.sent.isEmpty())
        }
    }

    @Test
    fun aReportFromInsideTheSendTurnsTheRejectionIntoCancelledButTheGenerationStaysReadable() {
        // A writer that reports during the send calls invalidate(); so does a stop or leaving the screen.
        val actions: List<(ExternalAiCoordinator) -> Unit> = listOf(
            { it.stopWaiting() },
            { it.invalidate() },
            { it.leave() }
        )
        for ((index, action) in actions.withIndex()) {
            val rig = Rig()
            rig.reply = {
                action(rig.coordinator)
                response(401, "{}")
            }
            val outcome = rig.coordinator.send(rig.approve())
            assertTrue("action $index: $outcome", (outcome as AiOutcome.Cancelled).mayHaveReachedProvider)
            assertEquals("action $index", 5L, rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            rig.coordinator.enterForeground()
            assertEquals(AiBlock.CREDENTIAL_REJECTED, rig.preview().blocked)
        }
    }

    @Test
    fun aRejectedGenerationIsNeverReportedForANewerKey() {
        val rig = Rig()
        rig.reply = { response(403, "{}") }
        assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
        // The owner replaced the key before the controller read the accessor.
        rig.keys[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)
        rig.coordinator.invalidate()
        // The sent generation, not the current one: the writer compares it and leaves the newer key alone.
        assertEquals(5L, rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
        assertNull(rig.preview().blocked)
        rig.reply = { response(200, AiFixtures.OPENAI_OK) }
        assertTrue(rig.coordinator.send(rig.approve()) is AiOutcome.Text)
        assertEquals(5L, rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
        // A rejection of the newer key replaces the value.
        rig.reply = { response(401, "{}") }
        assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
        assertEquals(6L, rig.coordinator.rejectedGeneration(AiProvider.OPENAI))

        // A stale request stops at the atomic generation check: no answer, so no rejection.
        val stale = Rig()
        stale.reply = { response(401, "{}") }
        val ask = stale.approve()
        stale.stored[CredentialSlot.OPENAI_OWNER_KEY] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)
        assertEquals(AiBlock.STALE, blocked(stale.coordinator.send(ask)))
        assertNull(stale.coordinator.rejectedGeneration(AiProvider.OPENAI))
    }

    @Test
    fun theWriterReportsAfterTheOutcomeSoTheRejectedKeyIsNotSentAfterARestart() {
        val rig = Rig()
        rig.reply = { response(401, "{}") }
        assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
        // The session controller, after send() returned: the writer marks the slot only if it holds that generation.
        val generation = requireNotNull(rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
        val slot = AiProvider.OPENAI.credential
        if (rig.keys.getValue(slot).generation == generation) rig.keys[slot] = CredentialState(CredentialStatus.REJECTED, generation)
        rig.coordinator.invalidate()
        // A new process: the coordinator keeps nothing, the store keeps REJECTED.
        val restarted = ExternalAiCoordinator(
            rig.clock, { rig.config }, { rig.keys.getValue(it) }, RemoteBinding.Connected(rig.transport), AiFixtures.REGISTRY
        )
        restarted.enterForeground()
        assertNull(restarted.rejectedGeneration(AiProvider.OPENAI))
        val preview = restarted.preview((TypedDraft.fromAiKeyboard("x") as DraftResult.Valid).draft)
        assertEquals(AiBlock.CREDENTIAL_REJECTED, preview.blocked)
        assertEquals(AiBlock.CREDENTIAL_REJECTED, (restarted.approve(preview) as ApprovalResult.Refused).reason)
        assertEquals(1, rig.transport.requests.size)
    }

    @Test
    fun theRejectedGenerationReadNeverWaitsForTheTransport() {
        val rig = Rig()
        var read: Long? = -1L
        var otherFinished = false
        rig.reply = {
            val other = Thread { read = rig.coordinator.rejectedGeneration(AiProvider.OPENAI) }
            other.start()
            other.join(5_000)
            otherFinished = !other.isAlive
            response(401, "{}")
        }
        assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
        assertTrue("the read waited for the transport", otherFinished)
        assertNull(read)
    }

    // F9 (YJ-111): a refused route and a malformed HTTP answer.

    @Test
    fun aRefusedRouteSendsNothingAndSaysSo() {
        val rig = Rig()
        rig.barrier = { TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = false) }
        val outcome = rig.coordinator.send(rig.approve()) as AiOutcome.TransportFailure
        assertFalse(outcome.mayHaveReachedProvider)
        assertEquals("Не удалось связаться с провайдером. Текст не отправлен", AiText.outcome(outcome))
        assertEquals(1, rig.transport.requests.size)
        assertTrue(rig.sent.isEmpty())
        assertFalse(rig.admission.active)
    }

    @Test
    fun aRouteRefusalAfterTheConsumeIsAPossibleSend() {
        // The transport broke its contract: the permit decides, so the text may have reached the provider.
        for (claimed in listOf(false, true)) {
            val rig = Rig()
            rig.reply = { TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = claimed) }
            assertTrue((rig.coordinator.send(rig.approve()) as AiOutcome.TransportFailure).mayHaveReachedProvider)
        }
    }

    @Test
    fun aMalformedHttpAnswerKeepsTheChargeWarningAndIsNeverText() {
        // YJ-123 M1. After the consume, a "not sent" claim is upgraded. The text may have reached the provider, so
        // the outcome must keep the may-have-sent and charge warning. ProtocolFailure has no reach flag.
        for (claimed in listOf(true, false)) {
            val rig = Rig()
            rig.reply = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = claimed) }
            val outcome = rig.coordinator.send(rig.approve())
            assertTrue("claimed $claimed: $outcome", (outcome as AiOutcome.TransportFailure).mayHaveReachedProvider)
            assertEquals("Связь прервана; провайдер мог получить текст и начислить оплату", AiText.outcome(outcome))
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            assertEquals(1, rig.transport.requests.size)
            assertEquals(1, rig.sent.size)
            assertFalse(rig.admission.active)
        }
        // Before the boundary nothing left the device: the pre-boundary failure stays "not sent".
        val before = Rig()
        before.barrier = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = false) }
        val notSent = before.coordinator.send(before.approve()) as AiOutcome.TransportFailure
        assertFalse(notSent.mayHaveReachedProvider)
        assertEquals("Не удалось связаться с провайдером. Текст не отправлен", AiText.outcome(notSent))
        assertTrue(before.sent.isEmpty())
        assertEquals(1, before.transport.requests.size)
        // After leaving the screen it is a stopped wait, like every late result.
        val left = Rig()
        left.reply = {
            left.coordinator.leave()
            TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = true)
        }
        assertTrue((left.coordinator.send(left.approve()) as AiOutcome.Cancelled).mayHaveReachedProvider)
        assertEquals(1, left.transport.requests.size)
    }

    // YJ-123 (M2 of YJ-121): negative cases for the rejected generation and the reach flag.

    @Test
    fun aKeyReplacedAndAnnouncedDuringTheFlightThenALate401RecordsTheOldGenerationOnly() {
        for (status in listOf(401, 403)) {
            val rig = Rig()
            val slot = AiProvider.OPENAI.credential
            var revocation: Revocation? = null
            rig.reply = {
                // The owner replaces the key while the request is in flight; the store announces it as required.
                rig.keys[slot] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)
                revocation = rig.coordinator.invalidate()
                response(status, "{}")
            }
            val outcome = rig.coordinator.send(rig.approve())
            assertTrue("status $status: $outcome", (outcome as AiOutcome.Cancelled).mayHaveReachedProvider)
            assertEquals(Revocation.ALREADY_SENDING, revocation)
            // The sent generation is recorded, never the new one.
            assertEquals(5L, rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            // The writer compares the generation and leaves the newer key alone.
            val generation = requireNotNull(rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            if (rig.keys.getValue(slot).generation == generation) rig.keys[slot] = CredentialState(CredentialStatus.REJECTED, generation)
            assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6), rig.keys.getValue(slot))
            // The new key is not blocked and goes out with its own generation.
            assertNull(rig.preview().blocked)
            rig.reply = { response(200, AiFixtures.OPENAI_OK) }
            assertTrue(rig.coordinator.send(rig.approve()) is AiOutcome.Text)
            assertEquals(listOf(5L, 6L), rig.sent.map { it.credentialGeneration })
        }
    }

    @Test
    fun aTransportThatSkipsTheConsumeAndAnswers401Or403RecordsNothing() {
        for (status in listOf(401, 403)) {
            val rig = Rig()
            val skipping = ExternalAiCoordinator(
                rig.clock, { rig.config }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 5) },
                RemoteBinding.Connected(RemoteTransport { _, _, _, _ -> response(status, "{}") }),
                AiFixtures.REGISTRY
            )
            skipping.enterForeground()
            val preview = skipping.preview((TypedDraft.fromAiKeyboard("x") as DraftResult.Valid).draft)
            val ask = (skipping.approve(preview) as ApprovalResult.Approved).ask
            // The answer is not used: it is not evidence of this send order. The text may have reached the provider.
            assertTrue((skipping.send(ask) as AiOutcome.TransportFailure).mayHaveReachedProvider)
            for (provider in AiProvider.entries) assertNull("status $status", skipping.rejectedGeneration(provider))
            assertNull(skipping.preview((TypedDraft.fromAiKeyboard("x") as DraftResult.Valid).draft).blocked)
        }
    }

    @Test
    fun aLateOversizedOrCompressedRejectionRecordsNothing() {
        val replies: List<Pair<String, (Rig) -> TransportResult>> = listOf(
            "late" to { r: Rig ->
                r.clock.now += 30_001
                response(401, "{}")
            },
            "too large" to { _: Rig -> TransportResult.Response(401, ByteArray(64 * 1024 + 1) { ' '.code.toByte() }) },
            "compressed" to { _: Rig -> TransportResult.Response(403, "{}".toByteArray(), identityEncoding = false) }
        )
        for ((name, reply) in replies) {
            val rig = Rig()
            rig.reply = { reply(rig) }
            val outcome = rig.coordinator.send(rig.approve())
            assertTrue("$name: $outcome", (outcome as AiOutcome.TransportFailure).mayHaveReachedProvider)
            for (provider in AiProvider.entries) assertNull(name, rig.coordinator.rejectedGeneration(provider))
            assertNull(name, rig.preview().blocked)
            assertEquals(1, rig.transport.requests.size)
        }
    }

    @Test
    fun a401AfterAProviderSwitchRecordsTheSlotOfTheSentProvider() {
        for (announced in listOf(true, false)) {
            val rig = Rig()
            rig.reply = {
                rig.config = AiConfiguration(AiProvider.GEMINI, AiFixtures.GEMINI.id, enabled = true, generation = 4)
                if (announced) rig.coordinator.invalidate()
                response(401, "{}")
            }
            val outcome = rig.coordinator.send(rig.approve())
            if (announced) {
                assertTrue((outcome as AiOutcome.Cancelled).mayHaveReachedProvider)
            } else {
                assertSame(AiOutcome.AuthenticationRejected, outcome)
            }
            // The slot of ask.provider, not of the provider that the configuration names now.
            assertEquals("announced $announced", 5L, rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.GEMINI))
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.GROK))
            // The newly selected provider is not blocked.
            assertNull(rig.preview().blocked)
            assertEquals(AiProvider.GEMINI, rig.preview().provider)
        }
    }

    @Test
    fun aRouteRefusalThatClaimsAPossibleSendWithoutAConsumeKeepsTheWarning() {
        // A broken transport: ROUTE_REFUSED is valid only with mayHaveBeenSent = false. exchange() never downgrades.
        val rig = Rig()
        rig.barrier = { TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = true) }
        val outcome = rig.coordinator.send(rig.approve()) as AiOutcome.TransportFailure
        assertTrue(outcome.mayHaveReachedProvider)
        assertEquals("Связь прервана; провайдер мог получить текст и начислить оплату", AiText.outcome(outcome))
        assertTrue(rig.sent.isEmpty())
        assertEquals(1, rig.transport.requests.size)
        assertNull(rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
    }

    @Test
    fun aReusedGenerationValueBlocksANewKey() {
        // The documented bound, not a wanted behavior: the accessor value stays in RAM. If the writer gives a new key
        // a generation value that this slot had before, the coordinator treats the new key as rejected. The writer
        // must never use a generation value of a slot again in one process.
        val rig = Rig()
        rig.reply = { response(401, "{}") }
        assertSame(AiOutcome.AuthenticationRejected, rig.coordinator.send(rig.approve()))
        rig.keys[AiProvider.OPENAI.credential] = CredentialState(CredentialStatus.MISSING, 6)
        rig.coordinator.invalidate()
        // A wrong writer stores the new key with the old value 5.
        rig.keys[AiProvider.OPENAI.credential] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 5)
        rig.coordinator.invalidate()
        assertEquals(AiBlock.CREDENTIAL_REJECTED, rig.preview().blocked)
        // A correct writer uses a new value: the key is not blocked.
        rig.keys[AiProvider.OPENAI.credential] = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7)
        rig.coordinator.invalidate()
        assertNull(rig.preview().blocked)
        assertEquals(1, rig.transport.requests.size)
    }

    // YJ-173 M3: an HTTP answer that is not usable text still came after the send, so it may be billable.

    @Test
    fun aSemanticFailureInAnHttp200KeepsTheChargeWarning() {
        val refusal = """{"status":"completed","error":null,"output":[{"type":"message","role":"assistant",""" +
            """"content":[{"type":"refusal","refusal":"$USER_CANARY"}]}]}"""
        val cases: List<Pair<TransportResult, AiOutcome>> = listOf(
            response(200, """{"status":"incomplete","error":null,"output":[]}""") to AiOutcome.Incomplete,
            response(200, refusal) to AiOutcome.Refused,
            response(200, "not json") to AiOutcome.ProtocolFailure,
            response(200, """{"status":"failed","error":{"message":"$USER_CANARY"},"output":[]}""") to AiOutcome.ProtocolFailure,
            response(400, """{"error":{"message":"$USER_CANARY"}}""") to AiOutcome.ProtocolFailure,
            response(302, "{}") to AiOutcome.ProtocolFailure
        )
        for ((reply, expected) in cases) {
            val rig = Rig()
            rig.reply = { reply }
            val outcome = rig.coordinator.send(rig.approve())
            assertSame("$reply", expected, outcome)
            val text = AiText.outcome(outcome)
            assertTrue(text, text.endsWith("провайдер мог начислить оплату"))
            // The provider body is never shown, also not its error text.
            assertFalse(text, text.contains(USER_CANARY))
            assertEquals(1, rig.sent.size)
            assertNull(rig.coordinator.rejectedGeneration(AiProvider.OPENAI))
            assertFalse(rig.admission.active)
        }
    }

    @Test
    fun noOutcomeWithoutAReachFlagClaimsThatNothingWasSent() {
        // Each text of an outcome that only an answer produces carries the charge warning and never "not sent".
        for (outcome in listOf(AiOutcome.Refused, AiOutcome.Incomplete, AiOutcome.ProtocolFailure)) {
            val text = AiText.outcome(outcome)
            assertTrue(text, text.contains("начислить оплату"))
            assertFalse(text, text.contains("не отправлен"))
        }
    }

    private var outcomeInside: AiOutcome? = null
}
