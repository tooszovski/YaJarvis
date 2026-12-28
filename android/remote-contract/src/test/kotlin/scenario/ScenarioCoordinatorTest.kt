package local.yajarvis.remote.scenario

import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.FakeClock
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RecordingTransport
import local.yajarvis.remote.RemoteAdmission
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.WireRequest
import local.yajarvis.remote.response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScenarioCoordinatorTest {
    /** A connected coordinator over the test-only transport, with slot ONE bound to ID1. */
    private class Rig {
        val clock = FakeClock()
        var credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7)
        var list: ScenarioAllowlist =
            ScenarioFixtures.bind(ScenarioAllowlist.empty(7), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded())
        var catalogReply: () -> TransportResult = { response(200, ScenarioFixtures.catalog()) }
        var launchReply: (CancelSignal) -> TransportResult = { response(200, ScenarioFixtures.ACCEPTED) }

        /**
         * What the credential store holds at the moment the adapter reads the value. Null: the same state that the
         * coordinator sees. A test sets it to model a replacement after the last coordinator check.
         */
        var stored: CredentialState? = null

        /** Requests that passed the atomic generation check of the transport contract, so they left the device. */
        val sent = mutableListOf<WireRequest>()
        val transport = RecordingTransport { request, cancel ->
            // The atomic binding of RemoteTransport: compare the generation in the same step as the value read.
            val held = stored ?: credential
            if (held.status != CredentialStatus.CONFIGURED_UNVERIFIED || held.generation != request.credentialGeneration) {
                TransportResult.Failure(TransportError.CREDENTIAL_CHANGED, mayHaveBeenSent = false)
            } else {
                sent += request
                if (request.method == HttpMethod.GET) catalogReply() else launchReply(cancel)
            }
        }
        val admission = RemoteAdmission()
        val coordinator = ScenarioCoordinator(clock, { list }, { credential }, RemoteBinding.Connected(transport), admission)

        init {
            coordinator.enterForeground()
        }

        /** Launch requests that reached the transport, sent or refused by its generation check. */
        val posts: List<WireRequest> get() = transport.requests.filter { it.method == HttpMethod.POST }
        val sentPosts: List<WireRequest> get() = sent.filter { it.method == HttpMethod.POST }

        fun approve(slot: ScenarioSlot = ScenarioSlot.ONE): ScenarioApproval {
            val preview = (coordinator.preview(slot) as ScenarioPreviewResult.Ready).preview
            return (coordinator.confirm(preview) as ScenarioConfirmResult.Approved).approval
        }
    }

    private fun refusal(outcome: ScenarioOutcome) = (outcome as ScenarioOutcome.Refused).reason

    @Test
    fun defaultBuildIsUnavailableAndHasNoTransport() {
        val list = ScenarioFixtures.bind(ScenarioAllowlist.empty(0), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded(generation = 0))
        val coordinator = ScenarioCoordinator(FakeClock(), { list })
        coordinator.enterForeground()
        assertSame(ScenarioStatus.UnavailableInBuild, coordinator.status())
        assertEquals(ScenarioRefusal.UNAVAILABLE_IN_BUILD, (coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Refused).reason)
        assertEquals(ScenarioRefusal.UNAVAILABLE_IN_BUILD, (coordinator.loadCatalog() as CatalogResult.Refused).reason)
        assertEquals(
            "Запуск сценариев недоступен в этой сборке: нет разрешения на сеть",
            ScenarioText.status(coordinator.status())
        )
    }

    @Test
    fun connectedWithoutCredentialIsNotConfigured() {
        val rig = Rig()
        rig.credential = CredentialState(CredentialStatus.MISSING, 0)
        assertEquals("Не настроено", ScenarioText.status(rig.coordinator.status()))
        assertEquals(ScenarioRefusal.NOT_CONFIGURED, (rig.coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Refused).reason)
        assertTrue(rig.transport.requests.isEmpty())
    }

    @Test
    fun launchSendsOneCheckAndOnePostAndClaimsOnlyAcceptance() {
        val rig = Rig()
        val approval = rig.approve()
        val outcome = rig.coordinator.launch(approval)
        assertEquals("synthetic-req-2", (outcome as ScenarioOutcome.Accepted).requestId)
        assertEquals("Яндекс принял запрос запуска сценария. Результат устройств не проверен", ScenarioText.outcome(outcome))
        assertEquals(listOf(HttpMethod.GET, HttpMethod.POST), rig.transport.requests.map { it.method })
        assertEquals("/v1.0/scenarios/${ScenarioFixtures.ID1}/actions", rig.posts.single().path)
        // Both requests carry the approved credential generation for the atomic check of the transport.
        assertEquals(listOf(7L, 7L), rig.transport.requests.map { it.credentialGeneration })
        assertTrue(rig.transport.remaining.all { it in 1..ScenarioCoordinator.ATTEMPT_MILLIS })
        assertTrue(!rig.admission.active)
    }

    @Test
    fun doubleTapSendsOnce() {
        val rig = Rig()
        val approval = rig.approve()
        rig.coordinator.launch(approval)
        assertEquals(ScenarioRefusal.ALREADY_USED, refusal(rig.coordinator.launch(approval)))
        assertEquals(1, rig.posts.size)
    }

    @Test
    fun approvalExpiresAfterThirtySeconds() {
        val early = Rig()
        val first = early.approve()
        early.clock.now += ScenarioCoordinator.APPROVAL_MILLIS - 1
        assertTrue(early.coordinator.launch(first) is ScenarioOutcome.Accepted)

        val late = Rig()
        val second = late.approve()
        late.clock.now += ScenarioCoordinator.APPROVAL_MILLIS
        assertEquals(ScenarioRefusal.EXPIRED, refusal(late.coordinator.launch(second)))
        assertTrue(late.transport.requests.isEmpty())
    }

    @Test
    fun leavingTheScreenDropsTheApproval() {
        val rig = Rig()
        val approval = rig.approve()
        rig.coordinator.leave()
        rig.coordinator.enterForeground()
        assertEquals(ScenarioRefusal.STALE, refusal(rig.coordinator.launch(approval)))
        assertTrue(rig.transport.requests.isEmpty())
    }

    @Test
    fun previewIsRefusedOutsideForeground() {
        val rig = Rig()
        rig.coordinator.leave()
        assertEquals(ScenarioRefusal.NOT_FOREGROUND, (rig.coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Refused).reason)
    }

    @Test
    fun aChangedAllowlistOrCredentialMakesTheApprovalStale() {
        val changed = Rig()
        val first = changed.approve()
        changed.list = ScenarioFixtures.bind(changed.list, ScenarioSlot.TWO, ScenarioFixtures.ID2, ScenarioFixtures.loaded())
        assertEquals(ScenarioRefusal.STALE, refusal(changed.coordinator.launch(first)))

        val rebound = Rig()
        val second = rebound.approve()
        rebound.list = ScenarioFixtures.bind(rebound.list.unbind(ScenarioSlot.ONE), ScenarioSlot.ONE, ScenarioFixtures.ID2, ScenarioFixtures.loaded())
        assertEquals(ScenarioRefusal.STALE, refusal(rebound.coordinator.launch(second)))

        val replaced = Rig()
        val third = replaced.approve()
        replaced.credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
        assertEquals(ScenarioRefusal.STALE, refusal(replaced.coordinator.launch(third)))
        assertTrue(changed.transport.requests.isEmpty() && rebound.transport.requests.isEmpty() && replaced.transport.requests.isEmpty())
    }

    @Test
    fun aNewerApprovalReplacesTheOlderOne() {
        val rig = Rig()
        val older = rig.approve()
        val newer = rig.approve()
        assertEquals(ScenarioRefusal.STALE, refusal(rig.coordinator.launch(older)))
        assertTrue(rig.coordinator.launch(newer) is ScenarioOutcome.Accepted)
    }

    @Test
    fun anUnboundSlotIsRefused() {
        val rig = Rig()
        assertEquals(ScenarioRefusal.NOT_BOUND, (rig.coordinator.preview(ScenarioSlot.TWO) as ScenarioPreviewResult.Refused).reason)
    }

    @Test
    fun anInactiveOrMissingScenarioBlocksThePost() {
        val inactive = Rig()
        inactive.catalogReply = { response(200, ScenarioFixtures.catalog(firstActive = false)) }
        val outcome = inactive.coordinator.launch(inactive.approve()) as ScenarioOutcome.VerificationFailed
        assertEquals(ScenarioFailure.SCENARIO_INACTIVE, outcome.failure)
        assertNull(outcome.unbind)
        assertTrue(inactive.posts.isEmpty())

        val missing = Rig()
        missing.catalogReply = { response(200, ScenarioFixtures.catalog(includeFirst = false)) }
        val gone = missing.coordinator.launch(missing.approve()) as ScenarioOutcome.VerificationFailed
        assertEquals(ScenarioFailure.SCENARIO_MISSING, gone.failure)
        assertEquals(ScenarioSlot.ONE, gone.unbind)
        assertTrue(missing.posts.isEmpty())

        val broken = Rig()
        broken.catalogReply = { response(200, """{"status":"error"}""") }
        assertEquals(
            ScenarioFailure.PROVIDER_REPORTED_ERROR,
            (broken.coordinator.launch(broken.approve()) as ScenarioOutcome.VerificationFailed).failure
        )
        assertTrue(broken.posts.isEmpty())
    }

    @Test
    fun afterTheSendTheResultIsUnknownNotSuccess() {
        val cases = listOf(
            response(500, ScenarioFixtures.ACCEPTED),
            response(200, """{"status":"ok"}"""),
            response(200, "{"),
            TransportResult.Failure(TransportError.CONNECTION_LOST, mayHaveBeenSent = true),
            TransportResult.Failure(TransportError.TIMEOUT, mayHaveBeenSent = true),
            TransportResult.Response(200, ScenarioFixtures.ACCEPTED.toByteArray(), identityEncoding = false),
            TransportResult.Response(200, ByteArray(64 * 1024 + 1) { ' '.code.toByte() })
        )
        for (case in cases) {
            val rig = Rig()
            rig.launchReply = { case }
            val outcome = rig.coordinator.launch(rig.approve())
            assertSame(case.toString(), ScenarioOutcome.Unknown, outcome)
            assertEquals("Результат неизвестен; сценарий мог выполниться", ScenarioText.outcome(outcome))
            assertEquals(1, rig.posts.size)
        }
    }

    @Test
    fun aTransportExceptionIsAnUnknownSendWithoutRetry() {
        val rig = Rig()
        rig.launchReply = { throw IllegalStateException("synthetic") }
        assertSame(ScenarioOutcome.Unknown, rig.coordinator.launch(rig.approve()))
        assertEquals(1, rig.posts.size)
    }

    @Test
    fun aFailureBeforeTheSendIsNotSent() {
        val rig = Rig()
        rig.launchReply = { TransportResult.Failure(TransportError.CONNECT, mayHaveBeenSent = false) }
        val outcome = rig.coordinator.launch(rig.approve())
        assertEquals(ScenarioFailure.TRANSPORT, (outcome as ScenarioOutcome.NotSent).failure)
        assertEquals("Запрос не отправлен. Сценарий не запускался", ScenarioText.outcome(outcome))
    }

    @Test
    fun statusErrorWithHttp200IsNotSuccess() {
        val rig = Rig()
        rig.launchReply = { response(200, """{"status":"error","request_id":"r"}""") }
        val outcome = rig.coordinator.launch(rig.approve()) as ScenarioOutcome.Rejected
        assertEquals(ScenarioFailure.PROVIDER_REPORTED_ERROR, outcome.failure)
        assertEquals("Яндекс сообщил об ошибке. Запуск не подтверждён", ScenarioText.outcome(outcome))
    }

    @Test
    fun accessRejectionBlocksFurtherLaunchesUntilANewCredential() {
        val rig = Rig()
        rig.launchReply = { response(401, "{}") }
        val outcome = rig.coordinator.launch(rig.approve()) as ScenarioOutcome.Rejected
        assertEquals(ScenarioFailure.ACCESS_REJECTED, outcome.failure)
        assertEquals(ScenarioRefusal.ACCESS_REJECTED, (rig.coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Refused).reason)
        assertEquals(ScenarioRefusal.ACCESS_REJECTED, (rig.coordinator.status() as ScenarioStatus.Blocked).reason)

        rig.credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
        rig.list = rig.list.forCredential(8)
        rig.list = ScenarioFixtures.bind(rig.list, ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded(generation = 8))
        rig.launchReply = { response(200, ScenarioFixtures.ACCEPTED) }
        assertTrue(rig.coordinator.launch(rig.approve()) is ScenarioOutcome.Accepted)
    }

    @Test
    fun notFoundAsksToUnbindTheSlot() {
        val rig = Rig()
        rig.launchReply = { response(404, "{}") }
        val outcome = rig.coordinator.launch(rig.approve()) as ScenarioOutcome.Rejected
        assertEquals(ScenarioFailure.NOT_FOUND, outcome.failure)
        assertEquals(ScenarioSlot.ONE, outcome.unbind)
    }

    @Test
    fun aLateAnswerAfterTheAttemptBudgetIsUnknown() {
        val rig = Rig()
        rig.launchReply = {
            rig.clock.now += ScenarioCoordinator.ATTEMPT_MILLIS + 1
            response(200, ScenarioFixtures.ACCEPTED)
        }
        assertSame(ScenarioOutcome.Unknown, rig.coordinator.launch(rig.approve()))
    }

    @Test
    fun aSlowCheckLeavesNoBudgetAndThePostIsNotSent() {
        val rig = Rig()
        rig.catalogReply = {
            rig.clock.now += ScenarioCoordinator.ATTEMPT_MILLIS
            response(200, ScenarioFixtures.catalog())
        }
        val outcome = rig.coordinator.launch(rig.approve())
        assertTrue(outcome is ScenarioOutcome.NotSent)
        assertTrue(rig.posts.isEmpty())
    }

    @Test
    fun leavingDuringThePostCancelsTheWaitButNotTheScenario() {
        val rig = Rig()
        var seenCancelled = false
        rig.launchReply = { cancel ->
            rig.coordinator.leave()
            seenCancelled = cancel.cancelled
            TransportResult.Failure(TransportError.CANCELLED, mayHaveBeenSent = true)
        }
        assertSame(ScenarioOutcome.Unknown, rig.coordinator.launch(rig.approve()))
        assertTrue(seenCancelled)
    }

    @Test
    fun aLateValidAcceptanceAfterLeavingIsUnknown() {
        // A valid HTTP 200 "ok" with a request_id, and other decided answers, all arriving after leave().
        val replies = listOf(
            response(200, ScenarioFixtures.ACCEPTED),
            response(200, """{"status":"error","request_id":"r"}"""),
            response(404, "{}")
        )
        for (reply in replies) {
            val rig = Rig()
            rig.launchReply = {
                rig.coordinator.leave()
                reply
            }
            val outcome = rig.coordinator.launch(rig.approve())
            assertSame(reply.toString(), ScenarioOutcome.Unknown, outcome)
            assertEquals(1, rig.sentPosts.size)
        }
        // The same without the check GET.
        val clock = FakeClock()
        val list = ScenarioFixtures.bind(ScenarioAllowlist.empty(7), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded())
        lateinit var coordinator: ScenarioCoordinator
        val transport = RecordingTransport { _, _ ->
            coordinator.leave()
            response(200, ScenarioFixtures.ACCEPTED)
        }
        coordinator = ScenarioCoordinator(
            clock, { list }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7) },
            RemoteBinding.Connected(transport), verifyBeforeLaunch = false
        )
        coordinator.enterForeground()
        val preview = (coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Ready).preview
        val approval = (coordinator.confirm(preview) as ScenarioConfirmResult.Approved).approval
        assertSame(ScenarioOutcome.Unknown, coordinator.launch(approval))
    }

    @Test
    fun anAllowlistChangeDuringTheCheckBlocksThePost() {
        val changes: List<(Rig) -> Unit> = listOf(
            { it.list = it.list.unbind(ScenarioSlot.ONE) },
            { it.list = ScenarioFixtures.bind(it.list.unbind(ScenarioSlot.ONE), ScenarioSlot.ONE, ScenarioFixtures.ID2, ScenarioFixtures.loaded()) },
            // A change of another slot is a new revision too: the approval named the old revision.
            { it.list = ScenarioFixtures.bind(it.list, ScenarioSlot.TWO, ScenarioFixtures.ID2, ScenarioFixtures.loaded()) }
        )
        for (change in changes) {
            val rig = Rig()
            rig.catalogReply = {
                change(rig)
                response(200, ScenarioFixtures.catalog())
            }
            assertEquals(ScenarioRefusal.STALE, refusal(rig.coordinator.launch(rig.approve())))
            assertTrue(rig.posts.isEmpty())
            assertTrue(!rig.admission.active)
        }
    }

    @Test
    fun aCredentialChangeDuringTheCheckBlocksThePost() {
        val cases = listOf(
            CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8) to ScenarioRefusal.STALE,
            CredentialState(CredentialStatus.MISSING, 8) to ScenarioRefusal.NOT_CONFIGURED,
            CredentialState(CredentialStatus.REJECTED, 7) to ScenarioRefusal.ACCESS_REJECTED,
            CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 7) to ScenarioRefusal.STORAGE_UNAVAILABLE
        )
        for ((state, reason) in cases) {
            val rig = Rig()
            rig.catalogReply = {
                rig.credential = state
                response(200, ScenarioFixtures.catalog())
            }
            assertEquals(state.toString(), reason, refusal(rig.coordinator.launch(rig.approve())))
            assertTrue(rig.posts.isEmpty())
        }
    }

    @Test
    fun aCredentialReplacedBeforeTheAdapterReadsItIsNeverUsed() {
        // After the last coordinator check, before the adapter reads the value of the launch request.
        val atPost = Rig()
        atPost.catalogReply = {
            atPost.stored = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
            response(200, ScenarioFixtures.catalog())
        }
        assertEquals(ScenarioRefusal.STALE, refusal(atPost.coordinator.launch(atPost.approve())))
        assertEquals(7, atPost.posts.single().credentialGeneration)
        assertTrue(atPost.sentPosts.isEmpty())

        // Before the adapter reads the value of the check GET: nothing leaves, no POST follows.
        val atGet = Rig()
        val approval = atGet.approve()
        atGet.stored = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
        assertEquals(ScenarioRefusal.STALE, refusal(atGet.coordinator.launch(approval)))
        assertTrue(atGet.sent.isEmpty())
        assertTrue(atGet.posts.isEmpty())

        // A catalog load with a replaced key is refused as stale, not reported as a network failure.
        val load = Rig()
        load.stored = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
        assertEquals(ScenarioRefusal.STALE, (load.coordinator.loadCatalog() as CatalogResult.Refused).reason)
        assertTrue(load.sent.isEmpty())
    }

    @Test
    fun leavingDuringTheCheckSendsNoPost() {
        val rig = Rig()
        rig.catalogReply = {
            rig.coordinator.leave()
            response(200, ScenarioFixtures.catalog())
        }
        val outcome = rig.coordinator.launch(rig.approve()) as ScenarioOutcome.VerificationFailed
        assertEquals(ScenarioFailure.CANCELLED, outcome.failure)
        assertTrue(rig.posts.isEmpty())
    }

    @Test
    fun aSecondOperationIsRefusedNotQueued() {
        val rig = Rig()
        var nested: CatalogResult? = null
        rig.catalogReply = {
            nested = rig.coordinator.loadCatalog()
            response(200, ScenarioFixtures.catalog())
        }
        assertTrue(rig.coordinator.launch(rig.approve()) is ScenarioOutcome.Accepted)
        assertEquals(ScenarioRefusal.BUSY, (nested as CatalogResult.Refused).reason)
        assertEquals(2, rig.transport.requests.size)
    }

    @Test
    fun catalogLoadIsOneGetAndNeverLaunches() {
        val rig = Rig()
        val result = rig.coordinator.loadCatalog() as CatalogResult.Loaded
        assertEquals(3, result.catalog.entries.size)
        assertEquals(listOf(HttpMethod.GET), rig.transport.requests.map { it.method })
        assertEquals("Найдено сценариев: 3", ScenarioText.catalog(result))
    }

    @Test
    fun withoutTheCheckOnlyThePostIsSent() {
        val clock = FakeClock()
        val list = ScenarioFixtures.bind(ScenarioAllowlist.empty(7), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded())
        val transport = RecordingTransport { _, _ -> response(200, ScenarioFixtures.ACCEPTED) }
        val coordinator = ScenarioCoordinator(
            clock, { list }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7) },
            RemoteBinding.Connected(transport), verifyBeforeLaunch = false
        )
        coordinator.enterForeground()
        val preview = (coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Ready).preview
        val approval = (coordinator.confirm(preview) as ScenarioConfirmResult.Approved).approval
        assertTrue(coordinator.launch(approval) is ScenarioOutcome.Accepted)
        assertEquals(listOf(HttpMethod.POST), transport.requests.map { it.method })
    }
}
