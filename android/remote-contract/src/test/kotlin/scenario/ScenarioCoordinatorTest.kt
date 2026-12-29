package local.yajarvis.remote.scenario

import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.FakeClock
import local.yajarvis.remote.HttpMethod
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

        /**
         * Runs in the transport after the credential read and before the permit consume: the send boundary barrier.
         * A non-null result ends the request there, before any byte.
         */
        var barrier: (WireRequest) -> TransportResult? = { null }

        /** Runs once at the next allowlist read, after the coordinator took its snapshot. */
        var onListRead: (() -> Unit)? = null

        val transport = RecordingTransport { request, cancel ->
            if (request.method == HttpMethod.GET) catalogReply() else launchReply(cancel)
        }.apply {
            beforeSend = { request, _ ->
                // The atomic binding of RemoteTransport: compare the generation in the same step as the value read.
                val held = stored ?: credential
                if (held.status != CredentialStatus.CONFIGURED_UNVERIFIED || held.generation != request.credentialGeneration) {
                    TransportResult.Failure(TransportError.CREDENTIAL_CHANGED, mayHaveBeenSent = false)
                } else {
                    barrier(request)
                }
            }
        }

        /** Requests that passed the generation check and the permit consume, so they may have left the device. */
        val sent: List<WireRequest> get() = transport.sent
        val admission = RemoteAdmission()
        val coordinator = ScenarioCoordinator(clock, { readList() }, { credential }, RemoteBinding.Connected(transport), admission)

        private fun readList(): ScenarioAllowlist {
            val snapshot = list
            onListRead?.let { hook ->
                onListRead = null
                hook()
            }
            return snapshot
        }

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
        // Connect fails before the send boundary: the permit is never consumed.
        rig.barrier = { if (it.method == HttpMethod.POST) TransportResult.Failure(TransportError.CONNECT, mayHaveBeenSent = false) else null }
        val outcome = rig.coordinator.launch(rig.approve())
        assertEquals(ScenarioFailure.TRANSPORT, (outcome as ScenarioOutcome.NotSent).failure)
        assertEquals("Запрос не отправлен. Сценарий не запускался", ScenarioText.outcome(outcome))
        assertTrue(rig.sentPosts.isEmpty())
    }

    @Test
    fun aFailureAfterTheConsumeMayHaveBeenSent() {
        // The transport claims "not sent" after it consumed the permit. The permit decides: the scenario may have run.
        val rig = Rig()
        rig.launchReply = { TransportResult.Failure(TransportError.CONNECT, mayHaveBeenSent = false) }
        assertSame(ScenarioOutcome.Unknown, rig.coordinator.launch(rig.approve()))
        assertEquals(1, rig.sentPosts.size)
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

    // Send admission (YJ-085). The barrier runs after the recheck and the credential read, before the consume.

    @Test
    fun aChangeAnnouncedAtTheSendBoundaryStopsThePost() {
        val changes: List<(Rig) -> Unit> = listOf(
            { it.list = it.list.unbind(ScenarioSlot.ONE) },
            { it.list = ScenarioFixtures.bind(it.list.unbind(ScenarioSlot.ONE), ScenarioSlot.ONE, ScenarioFixtures.ID2, ScenarioFixtures.loaded()) },
            // A rebind of the same ID is a new revision: the approval named the old one.
            { it.list = ScenarioFixtures.bind(it.list.unbind(ScenarioSlot.ONE), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded()) },
            // A credential replacement after the adapter read the old value.
            {
                it.credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
                it.list = it.list.forCredential(8)
            }
        )
        for ((index, change) in changes.withIndex()) {
            val rig = Rig()
            var revocation: Revocation? = null
            rig.barrier = { request ->
                if (request.method == HttpMethod.POST) {
                    change(rig)
                    revocation = rig.coordinator.allowlistOrCredentialChanged()
                }
                null
            }
            assertEquals("change $index", ScenarioRefusal.STALE, refusal(rig.coordinator.launch(rig.approve())))
            assertEquals("change $index", Revocation.REVOKED_BEFORE_SEND, revocation)
            // The POST reached the transport, but never passed the send boundary.
            assertEquals(1, rig.posts.size)
            assertTrue(rig.sentPosts.isEmpty())
            assertFalse(rig.admission.active)
        }
    }

    @Test
    fun leavingAtTheSendBoundarySendsNoPost() {
        for (returnAtOnce in listOf(false, true)) {
            val rig = Rig()
            rig.barrier = { request ->
                if (request.method == HttpMethod.POST) {
                    rig.coordinator.leave()
                    // A recreated screen comes back at once; the old attempt stays cancelled.
                    if (returnAtOnce) rig.coordinator.enterForeground()
                }
                null
            }
            assertEquals(ScenarioRefusal.CANCELLED, refusal(rig.coordinator.launch(rig.approve())))
            assertEquals(1, rig.posts.size)
            assertTrue(rig.sentPosts.isEmpty())
        }
    }

    @Test
    fun aChangeAnnouncedAfterTheRecheckReadStopsThePostBeforeTheTransport() {
        val rig = Rig()
        rig.catalogReply = {
            // The next allowlist read is the recheck after the GET. It gets the old list; the change is announced
            // while the coordinator still holds that old snapshot, so the recheck itself passes.
            rig.onListRead = {
                rig.list = rig.list.unbind(ScenarioSlot.ONE)
                rig.coordinator.allowlistOrCredentialChanged()
            }
            response(200, ScenarioFixtures.catalog())
        }
        assertEquals(ScenarioRefusal.STALE, refusal(rig.coordinator.launch(rig.approve())))
        // The gate version changed, so no permit was armed and the transport never saw the POST.
        assertTrue(rig.posts.isEmpty())
        assertEquals(1, rig.sent.size)
    }

    @Test
    fun aChangeAnnouncedDuringTheCheckStopsThePost() {
        val rig = Rig()
        rig.catalogReply = {
            // The repository publishes the same revision again: the recheck sees no difference, the gate does.
            rig.coordinator.allowlistOrCredentialChanged()
            response(200, ScenarioFixtures.catalog())
        }
        assertEquals(ScenarioRefusal.STALE, refusal(rig.coordinator.launch(rig.approve())))
        assertTrue(rig.posts.isEmpty())
    }

    @Test
    fun aChangeAfterTheSendBoundaryCannotUnsendThePost() {
        val rig = Rig()
        var revocation: Revocation? = null
        rig.launchReply = {
            rig.list = rig.list.unbind(ScenarioSlot.ONE)
            revocation = rig.coordinator.allowlistOrCredentialChanged()
            response(200, ScenarioFixtures.ACCEPTED)
        }
        // The POST was committed before the unbind took effect, and Yandex accepted it.
        assertTrue(rig.coordinator.launch(rig.approve()) is ScenarioOutcome.Accepted)
        assertEquals(Revocation.ALREADY_SENDING, revocation)
        assertEquals(1, rig.sentPosts.size)
    }

    @Test
    fun anUnannouncedChangeAtTheSendBoundaryIsNotSeen() {
        // The documented bound, not a wanted behavior: a writer that does not call allowlistOrCredentialChanged()
        // is invisible after the recheck. The connected allowlist repository must announce every change.
        val rig = Rig()
        rig.barrier = { request ->
            if (request.method == HttpMethod.POST) rig.list = rig.list.unbind(ScenarioSlot.ONE)
            null
        }
        assertTrue(rig.coordinator.launch(rig.approve()) is ScenarioOutcome.Accepted)
        assertEquals(1, rig.sentPosts.size)
    }

    @Test
    fun noCoordinatorLockIsHeldAcrossTheTransportCall() {
        val rig = Rig()
        var revocation: Revocation? = null
        var otherFinished = false
        rig.barrier = { request ->
            if (request.method == HttpMethod.POST) {
                // Another thread changes the allowlist and leaves while this thread is inside the transport.
                val other = Thread {
                    rig.list = rig.list.unbind(ScenarioSlot.ONE)
                    revocation = rig.coordinator.allowlistOrCredentialChanged()
                    rig.coordinator.leave()
                }
                other.start()
                other.join(5_000)
                otherFinished = !other.isAlive
            }
            null
        }
        val outcome = rig.coordinator.launch(rig.approve())
        assertTrue("a change or leave() waited for the transport", otherFinished)
        assertEquals(Revocation.REVOKED_BEFORE_SEND, revocation)
        assertEquals(ScenarioRefusal.CANCELLED, refusal(outcome))
        assertTrue(rig.sentPosts.isEmpty())
    }

    @Test
    fun aTransportThatSkipsTheConsumeGetsNoSuccess() {
        val list = ScenarioFixtures.bind(ScenarioAllowlist.empty(7), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded())
        // It ignores the permit and answers. Its answer is not used: the request may have been sent anyway.
        val transport = RemoteTransport { request, _, _, _ ->
            if (request.method == HttpMethod.GET) response(200, ScenarioFixtures.catalog()) else response(200, ScenarioFixtures.ACCEPTED)
        }
        for (verify in listOf(false, true)) {
            val coordinator = ScenarioCoordinator(
                FakeClock(), { list }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7) },
                RemoteBinding.Connected(transport), verifyBeforeLaunch = verify
            )
            coordinator.enterForeground()
            val preview = (coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Ready).preview
            val approval = (coordinator.confirm(preview) as ScenarioConfirmResult.Approved).approval
            val outcome = coordinator.launch(approval)
            if (verify) {
                // The check GET answer is not trusted either, so no POST follows.
                assertEquals(ScenarioFailure.TRANSPORT, (outcome as ScenarioOutcome.VerificationFailed).failure)
            } else {
                assertSame(ScenarioOutcome.Unknown, outcome)
            }
        }
    }

    @Test
    fun leavingAtTheCatalogSendBoundarySendsNothing() {
        val rig = Rig()
        rig.barrier = {
            rig.coordinator.leave()
            null
        }
        assertEquals(ScenarioFailure.CANCELLED, (rig.coordinator.loadCatalog() as CatalogResult.Failed).failure)
        assertEquals(1, rig.transport.requests.size)
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun leavingDuringTheCatalogDecodeDropsTheCatalog() {
        // The final check of loadCatalog() reads the clock after the decode and then the lifecycle state. The test
        // clock acts at that read: after the decode, before the return. No payload or hook in the main sources.
        for (late in listOf(false, true)) {
            val rig = Rig()
            var readsAfterReply = 0
            rig.catalogReply = {
                rig.clock.onRead = {
                    readsAfterReply++
                    // Read 1: the deadline check of exchange(), before the decode. Read 2: the final check, after it.
                    if (readsAfterReply == 2) {
                        if (late) rig.clock.now += ScenarioCoordinator.ATTEMPT_MILLIS + 1 else rig.coordinator.leave()
                    }
                }
                response(200, ScenarioFixtures.catalog())
            }
            val result = rig.coordinator.loadCatalog() as CatalogResult.Failed
            // Pins the seam: if exchange() reads the clock again, this test must be updated.
            assertEquals(2, readsAfterReply)
            assertEquals(if (late) ScenarioFailure.TRANSPORT else ScenarioFailure.CANCELLED, result.failure)
            assertEquals(1, rig.sent.size)
            assertFalse(rig.admission.active)
        }
    }

    // F3 (YJ-111): the rejected token generation is readable after the outcome returns.

    @Test
    fun bothRejectionStatusesExposeTheSentGenerationForEachRequest() {
        for (status in listOf(401, 403)) {
            val post = Rig()
            post.launchReply = { response(status, "{}") }
            assertNull(post.coordinator.rejectedGeneration())
            assertEquals(ScenarioFailure.ACCESS_REJECTED, (post.coordinator.launch(post.approve()) as ScenarioOutcome.Rejected).failure)
            assertEquals("POST $status", 7L, post.coordinator.rejectedGeneration())

            val check = Rig()
            check.catalogReply = { response(status, "{}") }
            val failed = check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed
            assertEquals(ScenarioFailure.ACCESS_REJECTED, failed.failure)
            assertEquals("check GET $status", 7L, check.coordinator.rejectedGeneration())
            assertTrue(check.posts.isEmpty())

            val load = Rig()
            load.catalogReply = { response(status, "{}") }
            assertEquals(ScenarioFailure.ACCESS_REJECTED, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)
            assertEquals("catalog GET $status", 7L, load.coordinator.rejectedGeneration())
        }
    }

    @Test
    fun successAndOtherAnswersExposeNoRejectedGeneration() {
        val accepted = Rig()
        assertTrue(accepted.coordinator.launch(accepted.approve()) is ScenarioOutcome.Accepted)
        assertTrue(accepted.coordinator.loadCatalog() is CatalogResult.Loaded)
        assertNull(accepted.coordinator.rejectedGeneration())

        for (status in listOf(400, 404, 429, 500)) {
            val post = Rig()
            post.launchReply = { response(status, "{}") }
            post.coordinator.launch(post.approve())
            assertNull("POST $status", post.coordinator.rejectedGeneration())
            val load = Rig()
            load.catalogReply = { response(status, "{}") }
            load.coordinator.loadCatalog()
            assertNull("catalog GET $status", load.coordinator.rejectedGeneration())
        }

        val list = ScenarioFixtures.bind(ScenarioAllowlist.empty(0), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded(generation = 0))
        assertNull(ScenarioCoordinator(FakeClock(), { list }).rejectedGeneration())
    }

    @Test
    fun aCancelledAttemptBeforeTheBoundaryExposesNoRejectedGeneration() {
        val post = Rig()
        post.launchReply = { response(401, "{}") }
        post.barrier = { request ->
            if (request.method == HttpMethod.POST) post.coordinator.leave()
            null
        }
        assertEquals(ScenarioRefusal.CANCELLED, refusal(post.coordinator.launch(post.approve())))
        assertNull(post.coordinator.rejectedGeneration())

        val load = Rig()
        load.catalogReply = { response(401, "{}") }
        load.barrier = {
            load.coordinator.leave()
            null
        }
        assertEquals(ScenarioFailure.CANCELLED, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)
        assertNull(load.coordinator.rejectedGeneration())
        assertTrue(post.sentPosts.isEmpty() && load.sent.isEmpty())
    }

    @Test
    fun aLateRejectionAfterLeavingIsStillExposed() {
        // The answer is not shown, but a 401/403 is evidence about the token and must reach the writer.
        val post = Rig()
        post.launchReply = {
            post.coordinator.leave()
            response(401, "{}")
        }
        assertSame(ScenarioOutcome.Unknown, post.coordinator.launch(post.approve()))
        assertEquals(7L, post.coordinator.rejectedGeneration())

        val check = Rig()
        check.catalogReply = {
            check.coordinator.leave()
            response(403, "{}")
        }
        assertEquals(ScenarioFailure.CANCELLED, (check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed).failure)
        assertEquals(7L, check.coordinator.rejectedGeneration())
        assertTrue(check.posts.isEmpty())

        val load = Rig()
        load.catalogReply = {
            load.coordinator.leave()
            response(401, "{}")
        }
        assertEquals(ScenarioFailure.CANCELLED, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)
        assertEquals(7L, load.coordinator.rejectedGeneration())

        // A late answer that is not a rejection records nothing.
        val other = Rig()
        other.catalogReply = {
            other.coordinator.leave()
            response(200, ScenarioFixtures.catalog())
        }
        other.coordinator.launch(other.approve())
        assertNull(other.coordinator.rejectedGeneration())
    }

    @Test
    fun aRejectedGenerationIsNeverReportedForANewerToken() {
        val rig = Rig()
        rig.launchReply = { response(401, "{}") }
        rig.coordinator.launch(rig.approve())
        // The owner replaced the token before the controller read the accessor.
        rig.credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
        rig.list = ScenarioFixtures.bind(rig.list.forCredential(8), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded(generation = 8))
        rig.coordinator.allowlistOrCredentialChanged()
        // The sent generation, not the current one: the writer compares it and leaves the newer token alone.
        assertEquals(7L, rig.coordinator.rejectedGeneration())
        assertTrue(rig.coordinator.status() is ScenarioStatus.Ready)
        rig.launchReply = { response(200, ScenarioFixtures.ACCEPTED) }
        assertTrue(rig.coordinator.launch(rig.approve()) is ScenarioOutcome.Accepted)
        assertEquals(7L, rig.coordinator.rejectedGeneration())
        // A rejection of the newer token replaces the value.
        rig.launchReply = { response(403, "{}") }
        rig.coordinator.launch(rig.approve())
        assertEquals(8L, rig.coordinator.rejectedGeneration())

        // A stale request stops at the atomic generation check: no answer, so no rejection.
        val stale = Rig()
        stale.catalogReply = { response(401, "{}") }
        stale.stored = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
        assertEquals(ScenarioRefusal.STALE, refusal(stale.coordinator.launch(stale.approve())))
        assertEquals(ScenarioRefusal.STALE, (stale.coordinator.loadCatalog() as CatalogResult.Refused).reason)
        assertNull(stale.coordinator.rejectedGeneration())
    }

    @Test
    fun theWriterReportsAfterTheOutcomeSoTheRejectedTokenIsNotSentAfterARestart() {
        val rig = Rig()
        rig.launchReply = { response(401, "{}") }
        assertTrue(rig.coordinator.launch(rig.approve()) is ScenarioOutcome.Rejected)
        // The session controller, after launch() returned: the writer marks the slot only if it holds that generation.
        val generation = requireNotNull(rig.coordinator.rejectedGeneration())
        if (rig.credential.generation == generation) rig.credential = CredentialState(CredentialStatus.REJECTED, generation)
        rig.coordinator.allowlistOrCredentialChanged()
        // A new process: the coordinator keeps nothing, the store keeps REJECTED.
        val restarted = ScenarioCoordinator(rig.clock, { rig.list }, { rig.credential }, RemoteBinding.Connected(rig.transport))
        restarted.enterForeground()
        assertNull(restarted.rejectedGeneration())
        assertEquals(ScenarioRefusal.ACCESS_REJECTED, (restarted.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Refused).reason)
        assertEquals(ScenarioRefusal.ACCESS_REJECTED, (restarted.loadCatalog() as CatalogResult.Refused).reason)
        assertEquals(1, rig.sentPosts.size)
    }

    @Test
    fun theRejectedGenerationReadNeverWaitsForTheTransport() {
        val rig = Rig()
        var read: Long? = -1L
        var otherFinished = false
        rig.launchReply = {
            val other = Thread { read = rig.coordinator.rejectedGeneration() }
            other.start()
            other.join(5_000)
            otherFinished = !other.isAlive
            response(401, "{}")
        }
        rig.coordinator.launch(rig.approve())
        assertTrue("the read waited for the transport", otherFinished)
        assertNull(read)
        assertEquals(7L, rig.coordinator.rejectedGeneration())
    }

    // F9 (YJ-111): a refused route and a malformed HTTP answer.

    @Test
    fun aRefusedRouteSendsNothing() {
        val post = Rig()
        post.barrier = { if (it.method == HttpMethod.POST) TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = false) else null }
        val notSent = post.coordinator.launch(post.approve()) as ScenarioOutcome.NotSent
        assertEquals(ScenarioFailure.TRANSPORT, notSent.failure)
        assertEquals("Запрос не отправлен. Сценарий не запускался", ScenarioText.outcome(notSent))
        assertEquals(1, post.posts.size)
        assertTrue(post.sentPosts.isEmpty())

        val check = Rig()
        check.barrier = { TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = false) }
        assertEquals(ScenarioFailure.TRANSPORT, (check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed).failure)
        assertTrue(check.sent.isEmpty() && check.posts.isEmpty())

        val load = Rig()
        load.barrier = { TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = false) }
        assertEquals(ScenarioFailure.TRANSPORT, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)
        assertTrue(load.sent.isEmpty())
        for (rig in listOf(post, check, load)) assertFalse(rig.admission.active)
    }

    @Test
    fun aRouteRefusalAfterTheConsumeIsUnknown() {
        // The transport broke its contract: the permit decides, so the scenario may have run.
        for (claimed in listOf(false, true)) {
            val rig = Rig()
            rig.launchReply = { TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = claimed) }
            assertSame(ScenarioOutcome.Unknown, rig.coordinator.launch(rig.approve()))
        }
    }

    @Test
    fun aMalformedHttpAnswerIsNeverSuccess() {
        for (claimed in listOf(true, false)) {
            val post = Rig()
            post.launchReply = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = claimed) }
            assertSame(ScenarioOutcome.Unknown, post.coordinator.launch(post.approve()))

            val check = Rig()
            check.catalogReply = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = claimed) }
            val failed = check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed
            assertEquals(ScenarioFailure.MALFORMED_RESPONSE, failed.failure)
            assertNull(failed.unbind)
            assertTrue(check.posts.isEmpty())

            val load = Rig()
            load.catalogReply = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = claimed) }
            assertEquals(ScenarioFailure.MALFORMED_RESPONSE, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)
            for (rig in listOf(post, check, load)) {
                assertNull(rig.coordinator.rejectedGeneration())
                assertFalse(rig.admission.active)
            }
        }
        // Before the boundary nothing left the device: a plain transport failure.
        val before = Rig()
        before.barrier = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = false) }
        assertEquals(ScenarioFailure.TRANSPORT, (before.coordinator.loadCatalog() as CatalogResult.Failed).failure)
        val beforePost = Rig()
        beforePost.barrier = { if (it.method == HttpMethod.POST) TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = false) else null }
        assertEquals(ScenarioFailure.TRANSPORT, (beforePost.coordinator.launch(beforePost.approve()) as ScenarioOutcome.NotSent).failure)
    }

    // YJ-123 (M2 of YJ-121): negative cases for the rejected generation, the reach flag and no retry.

    /** The owner replaces the token while a request is in flight, and the store announces it as required. */
    private fun replaceAndAnnounce(rig: Rig): Revocation {
        rig.credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8)
        rig.list = ScenarioFixtures.bind(rig.list.forCredential(8), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded(generation = 8))
        return rig.coordinator.allowlistOrCredentialChanged()
    }

    /** The writer of the session controller: it marks the slot only while the slot holds the reported generation. */
    private fun writerReports(rig: Rig) {
        val generation = rig.coordinator.rejectedGeneration() ?: return
        if (rig.credential.generation == generation) rig.credential = CredentialState(CredentialStatus.REJECTED, generation)
        rig.coordinator.allowlistOrCredentialChanged()
    }

    @Test
    fun aTokenReplacedAndAnnouncedDuringTheFlightThenALate401RecordsTheOldGenerationOnly() {
        for (status in listOf(401, 403)) {
            val post = Rig()
            var revocation: Revocation? = null
            post.launchReply = {
                revocation = replaceAndAnnounce(post)
                response(status, "{}")
            }
            assertEquals(ScenarioFailure.ACCESS_REJECTED, (post.coordinator.launch(post.approve()) as ScenarioOutcome.Rejected).failure)
            assertEquals(Revocation.ALREADY_SENDING, revocation)

            val check = Rig()
            check.catalogReply = {
                replaceAndAnnounce(check)
                response(status, "{}")
            }
            assertEquals(ScenarioFailure.ACCESS_REJECTED, (check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed).failure)
            assertTrue(check.posts.isEmpty())
            check.catalogReply = { response(200, ScenarioFixtures.catalog()) }

            val load = Rig()
            load.catalogReply = {
                replaceAndAnnounce(load)
                response(status, "{}")
            }
            assertEquals(ScenarioFailure.ACCESS_REJECTED, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)
            load.catalogReply = { response(200, ScenarioFixtures.catalog()) }

            for ((name, rig) in listOf("POST" to post, "check GET" to check, "catalog GET" to load)) {
                // The sent generation is recorded, never the new one.
                assertEquals("$name $status", 7L, rig.coordinator.rejectedGeneration())
                writerReports(rig)
                assertEquals("$name $status", CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8), rig.credential)
                // The new token is not blocked and goes out with its own generation.
                assertTrue("$name $status", rig.coordinator.status() is ScenarioStatus.Ready)
                rig.launchReply = { response(200, ScenarioFixtures.ACCEPTED) }
                assertTrue("$name $status", rig.coordinator.launch(rig.approve()) is ScenarioOutcome.Accepted)
                assertEquals("$name $status", 8L, rig.sentPosts.last().credentialGeneration)
            }
        }
    }

    @Test
    fun aTransportThatSkipsTheConsumeAndAnswers401Or403RecordsNothing() {
        val list = ScenarioFixtures.bind(ScenarioAllowlist.empty(7), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded())
        for (status in listOf(401, 403)) {
            val transport = RemoteTransport { _, _, _, _ -> response(status, "{}") }
            for (verify in listOf(false, true)) {
                val coordinator = ScenarioCoordinator(
                    FakeClock(), { list }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7) },
                    RemoteBinding.Connected(transport), verifyBeforeLaunch = verify
                )
                coordinator.enterForeground()
                val preview = (coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Ready).preview
                val approval = (coordinator.confirm(preview) as ScenarioConfirmResult.Approved).approval
                val outcome = coordinator.launch(approval)
                if (verify) {
                    assertEquals(ScenarioFailure.TRANSPORT, (outcome as ScenarioOutcome.VerificationFailed).failure)
                } else {
                    assertSame(ScenarioOutcome.Unknown, outcome)
                }
                assertEquals(ScenarioFailure.TRANSPORT, (coordinator.loadCatalog() as CatalogResult.Failed).failure)
                // The answer is not evidence of this send order, so it does not mark the token.
                assertNull("status $status, verify $verify", coordinator.rejectedGeneration())
                assertTrue(coordinator.status() is ScenarioStatus.Ready)
            }
        }
    }

    @Test
    fun aLateOversizedOrCompressedRejectionRecordsNothing() {
        val replies: List<Pair<String, (Rig, Int) -> TransportResult>> = listOf(
            "late" to { r: Rig, _: Int ->
                r.clock.now += ScenarioCoordinator.ATTEMPT_MILLIS + 1
                response(401, "{}")
            },
            "too large" to { _: Rig, limit: Int -> TransportResult.Response(401, ByteArray(limit + 1) { ' '.code.toByte() }) },
            "compressed" to { _: Rig, _: Int -> TransportResult.Response(403, "{}".toByteArray(), identityEncoding = false) }
        )
        val launchLimit = 64 * 1024
        val catalogLimit = 1 shl 20
        for ((name, reply) in replies) {
            val post = Rig()
            post.launchReply = { reply(post, launchLimit) }
            assertSame(name, ScenarioOutcome.Unknown, post.coordinator.launch(post.approve()))
            assertEquals(1, post.posts.size)

            val check = Rig()
            check.catalogReply = { reply(check, catalogLimit) }
            assertEquals(name, ScenarioFailure.TRANSPORT, (check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed).failure)
            assertTrue(check.posts.isEmpty())

            val load = Rig()
            load.catalogReply = { reply(load, catalogLimit) }
            assertEquals(name, ScenarioFailure.TRANSPORT, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)

            for (rig in listOf(post, check, load)) {
                assertNull(name, rig.coordinator.rejectedGeneration())
                assertTrue(name, rig.coordinator.status() is ScenarioStatus.Ready)
            }
        }
    }

    @Test
    fun aRouteRefusalThatClaimsAPossibleSendWithoutAConsumeIsAPossibleSend() {
        // A broken transport: ROUTE_REFUSED is valid only with mayHaveBeenSent = false. exchange() never downgrades.
        val claim = TransportResult.Failure(TransportError.ROUTE_REFUSED, mayHaveBeenSent = true)
        val post = Rig()
        post.barrier = { if (it.method == HttpMethod.POST) claim else null }
        assertSame(ScenarioOutcome.Unknown, post.coordinator.launch(post.approve()))
        assertEquals(1, post.posts.size)
        assertTrue(post.sentPosts.isEmpty())

        // A check GET has no side effect; any failure of it blocks the POST.
        val check = Rig()
        check.barrier = { claim }
        assertEquals(ScenarioFailure.TRANSPORT, (check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed).failure)
        assertTrue(check.posts.isEmpty())

        val load = Rig()
        load.barrier = { claim }
        assertEquals(ScenarioFailure.TRANSPORT, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)
        for (rig in listOf(post, check, load)) {
            assertNull(rig.coordinator.rejectedGeneration())
            assertFalse(rig.admission.active)
        }
    }

    @Test
    fun eachProtocolFailureIsOneRequestWithoutRetry() {
        for (claimed in listOf(true, false)) {
            val post = Rig()
            post.launchReply = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = claimed) }
            post.coordinator.launch(post.approve())
            assertEquals(listOf(HttpMethod.GET, HttpMethod.POST), post.transport.requests.map { it.method })

            val check = Rig()
            check.catalogReply = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = claimed) }
            check.coordinator.launch(check.approve())
            assertEquals(listOf(HttpMethod.GET), check.transport.requests.map { it.method })

            val load = Rig()
            load.catalogReply = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = claimed) }
            load.coordinator.loadCatalog()
            assertEquals(listOf(HttpMethod.GET), load.transport.requests.map { it.method })
        }
        val before = Rig()
        before.barrier = { TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = false) }
        before.coordinator.loadCatalog()
        assertEquals(1, before.transport.requests.size)
        assertTrue(before.sent.isEmpty())
    }

    @Test
    fun aProtocolFailureAfterLeavingIsCancelled() {
        val load = Rig()
        load.catalogReply = {
            load.coordinator.leave()
            TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = true)
        }
        assertEquals(ScenarioFailure.CANCELLED, (load.coordinator.loadCatalog() as CatalogResult.Failed).failure)

        val check = Rig()
        check.catalogReply = {
            check.coordinator.leave()
            TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = true)
        }
        val failed = check.coordinator.launch(check.approve()) as ScenarioOutcome.VerificationFailed
        assertEquals(ScenarioFailure.CANCELLED, failed.failure)
        assertNull(failed.unbind)
        assertTrue(check.posts.isEmpty())

        // After the POST the scenario may have run: Unknown, never a "not sent" or "cancelled" claim.
        val post = Rig()
        post.launchReply = {
            post.coordinator.leave()
            TransportResult.Failure(TransportError.PROTOCOL, mayHaveBeenSent = true)
        }
        assertSame(ScenarioOutcome.Unknown, post.coordinator.launch(post.approve()))
        for (rig in listOf(load, check, post)) {
            assertEquals(1, rig.sent.count { it.method == (if (rig === post) HttpMethod.POST else HttpMethod.GET) })
            assertFalse(rig.admission.active)
        }
    }

    @Test
    fun aRejectedPostWithoutTheCheckExposesTheSentGeneration() {
        val list = ScenarioFixtures.bind(ScenarioAllowlist.empty(7), ScenarioSlot.ONE, ScenarioFixtures.ID1, ScenarioFixtures.loaded())
        for (status in listOf(401, 403)) {
            val transport = RecordingTransport { _, _ -> response(status, "{}") }
            val coordinator = ScenarioCoordinator(
                FakeClock(), { list }, { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7) },
                RemoteBinding.Connected(transport), verifyBeforeLaunch = false
            )
            coordinator.enterForeground()
            val preview = (coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Ready).preview
            val approval = (coordinator.confirm(preview) as ScenarioConfirmResult.Approved).approval
            val outcome = coordinator.launch(approval) as ScenarioOutcome.Rejected
            assertEquals(ScenarioFailure.ACCESS_REJECTED, outcome.failure)
            assertNull(outcome.unbind)
            assertEquals("status $status", 7L, coordinator.rejectedGeneration())
            assertEquals(listOf(HttpMethod.POST), transport.requests.map { it.method })
            assertEquals(ScenarioRefusal.ACCESS_REJECTED, (coordinator.preview(ScenarioSlot.ONE) as ScenarioPreviewResult.Refused).reason)
        }
    }

    @Test
    fun aReusedGenerationValueBlocksANewToken() {
        // The documented bound, not a wanted behavior: the accessor value stays in RAM. If the writer gives a new token
        // a generation value that the slot had before, the coordinator treats the new token as rejected. The writer
        // must never use a generation value of the slot again in one process.
        val rig = Rig()
        rig.launchReply = { response(401, "{}") }
        rig.coordinator.launch(rig.approve())
        rig.credential = CredentialState(CredentialStatus.MISSING, 8)
        rig.coordinator.allowlistOrCredentialChanged()
        // A wrong writer stores the new token with the old value 7.
        rig.credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 7)
        rig.coordinator.allowlistOrCredentialChanged()
        assertEquals(ScenarioRefusal.ACCESS_REJECTED, (rig.coordinator.status() as ScenarioStatus.Blocked).reason)
        // A correct writer uses a new value: the token is not blocked.
        rig.credential = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 9)
        rig.list = rig.list.forCredential(9)
        rig.coordinator.allowlistOrCredentialChanged()
        assertTrue(rig.coordinator.status() is ScenarioStatus.Ready)
        assertEquals(1, rig.posts.size)
    }
}
