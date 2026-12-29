package local.yajarvis.connected.state

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.ai.AiBlock
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.ApprovalResult
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.BindRefusal
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** YJ-101 prototype tests. YJ-127 integration tests (F4, F5, races) are in [WriterIntegrationTest]. */
class ConnectedStateRepositoryTest {

    // Opening and fail-closed defaults.

    @Test
    fun beforeOpenEverySlotIsUnavailableAndNoWriteIsAccepted() {
        val store = FakeCredentialStore()
        val repo = ConnectedStateRepository(store)
        for (slot in CredentialSlot.entries) {
            assertEquals(CredentialStatus.STORAGE_UNAVAILABLE, repo.credentialStatusSource.state(slot).status)
        }
        assertFalse(repo.aiConfigurationSource.current().enabled)
        val staged = store.stage(YANDEX, "canary-yandex-1")
        assertRefused(MutationRefusal.NOT_OPEN, repo.replaceCredential(staged))
        // YJ-157 M3: a refused replacement leaves no staged value.
        assertFalse(store.holdsStage(staged))
        assertEquals(listOf(staged), store.discards)
        assertRefused(MutationRefusal.NOT_OPEN, repo.consentToShown())
        assertTrue(store.commits.isEmpty())
        assertEquals(0L, repo.snapshot().version)
    }

    @Test
    fun openPublishesLoadedStatusOnlyAndRestoresNoAllowlistOrAiSelection() {
        val h = Harness(
            mapOf(
                YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 4),
                OPENAI_KEY to CredentialState(CredentialStatus.REJECTED, 2),
                GEMINI_KEY to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, -1)
            )
        )
        assertReceipt<MutationReceipt.Applied>(h.openReceipt)
        assertEquals(listOf("scenario", "ai"), h.announced)
        val s = h.repo.snapshot()
        assertTrue(s.open)
        assertEquals(4L, s.allowlist.credentialGeneration)
        assertEquals(0L, s.allowlist.revision)
        assertTrue(s.allowlist.bindings.isEmpty())
        assertFalse(s.ai.enabled)
        assertNull(s.ai.modelProfileId)
        assertEquals(CredentialState(CredentialStatus.REJECTED, 2), s.credential(OPENAI_KEY))
        assertEquals(CredentialStatus.STORAGE_UNAVAILABLE, s.credential(GEMINI_KEY).status)
        assertEquals(CredentialState(CredentialStatus.MISSING, 0), s.credential(GROK_KEY))
        assertTrue((h.scenario.status() as ScenarioStatus.Ready).bindings.isEmpty())
        assertRefused(MutationRefusal.ALREADY_OPEN, h.repo.open(NONE_TARGET, NONE_TARGET))
    }

    @Test
    fun anUnreadableStoreOpensWithEverySlotUnavailable() {
        val store = FakeCredentialStore().apply { loadFails = true }
        val repo = ConnectedStateRepository(store)
        // YJ-111 F4: the open publishes a fail-closed state and reports the failed load.
        val failed = assertReceipt<MutationReceipt.Failed>(repo.open(NONE_TARGET, NONE_TARGET))
        assertEquals(MutationFailure.STORAGE_LOAD_FAILED, failed.reason)
        assertEquals(Revocation.NONE, failed.revocation)
        assertFalse(repo.snapshot().open)
        for (slot in CredentialSlot.entries) {
            assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0), repo.snapshot().credential(slot))
        }
    }

    // Publication and announcement.

    @Test
    fun eachWriteIsVisibleBeforeItsInvalidationAndCompleteWhenItReturns() {
        val store = FakeCredentialStore()
        val repo = ConnectedStateRepository(store)
        // What the AI target saw when it ran: the published snapshot and the number of store commits so far.
        val seen = mutableListOf<Pair<ConnectedSnapshot, Int>>()
        assertReceipt<MutationReceipt.Applied>(
            repo.open(NONE_TARGET, InvalidationTarget { seen += repo.snapshot() to store.commits.size; Revocation.NONE })
        )
        seen.clear()

        val enabled = assertReceipt<MutationReceipt.Applied>(repo.consentToShown())
        assertEquals(enabled.version, seen.single().first.version)
        assertTrue(seen.single().first.ai.enabled)
        assertEquals(1L, seen.single().first.ai.generation)
        seen.clear()

        val replaced = assertReceipt<MutationReceipt.Applied>(repo.replaceCredential(store.stage(OPENAI_KEY, "canary-openai-1")))
        assertEquals(2, seen.size)
        // First announcement: fenced, before the store commit.
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 1), seen[0].first.credential(OPENAI_KEY))
        assertEquals(2L, seen[0].first.ai.generation)
        assertEquals(0, seen[0].second)
        // Second announcement: committed status, after the store commit.
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), seen[1].first.credential(OPENAI_KEY))
        assertEquals(1, seen[1].second)
        assertEquals(replaced.version, seen[1].first.version)
        assertSame(seen[1].first, repo.snapshot())
    }

    @Test
    fun aWriteWithoutChangeNeitherPublishesNorInvalidates() {
        val h = Harness()
        h.announced.clear()
        val before = h.repo.snapshot()
        assertReceipt<MutationReceipt.Unchanged>(h.repo.revokeAiConsent())
        assertReceipt<MutationReceipt.Unchanged>(h.repo.selectAiModel(AiProvider.OPENAI, null))
        assertReceipt<MutationReceipt.Unchanged>(h.repo.removeCredential(GROK_KEY))
        assertReceipt<MutationReceipt.Unchanged>(h.repo.unbindScenario(ScenarioSlot.TWO))
        assertReceipt<MutationReceipt.Unchanged>(h.repo.clearScenarios())
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertTrue(h.store.commits.isEmpty())
    }

    @Test
    fun publishedSnapshotsNeverChange() {
        val h = Harness()
        val before = h.repo.snapshot()
        h.replaceYandex("canary-yandex-1")
        h.repo.consentToShown()
        h.repo.selectAiModel(AiProvider.GEMINI, null)
        assertNotSame(before, h.repo.snapshot())
        assertEquals(CredentialState(CredentialStatus.MISSING, 0), before.credential(YANDEX))
        assertFalse(before.ai.enabled)
        assertEquals(AiProvider.OPENAI, before.ai.provider)
        assertEquals(0L, before.ai.generation)
    }

    @Test
    fun aFailedInvalidationClosesTheRepository() {
        val repo = ConnectedStateRepository(FakeCredentialStore())
        var explode = false
        assertReceipt<MutationReceipt.Applied>(
            repo.open(NONE_TARGET, InvalidationTarget {
                if (explode) throw IllegalStateException("synthetic")
                Revocation.NONE
            })
        )
        assertReceipt<MutationReceipt.Applied>(repo.consentToShown())
        explode = true
        val failed = assertReceipt<MutationReceipt.Failed>(repo.selectAiModel(AiProvider.GROK, null))
        assertEquals(MutationFailure.ANNOUNCE_FAILED, failed.reason)
        // The invalidation result is unknown, so a send under the old state is assumed.
        assertTrue(failed.alreadySending)
        val s = repo.snapshot()
        assertEquals(failed.version, s.version)
        assertFalse(s.open)
        assertFalse(s.ai.enabled)
        for (slot in CredentialSlot.entries) assertEquals(CredentialStatus.STORAGE_UNAVAILABLE, s.credential(slot).status)
        explode = false
        assertRefused(MutationRefusal.CLOSED, repo.consentToShown())
    }

    @Test
    fun aWriteFromInsideAnInvalidationIsRefused() {
        val repo = ConnectedStateRepository(FakeCredentialStore())
        var armed = false
        var nested: MutationReceipt? = null
        assertReceipt<MutationReceipt.Applied>(
            repo.open(NONE_TARGET, InvalidationTarget {
                if (armed) {
                    armed = false
                    nested = repo.revokeAiConsent()
                }
                Revocation.NONE
            })
        )
        armed = true
        assertReceipt<MutationReceipt.Applied>(repo.consentToShown())
        assertRefused(MutationRefusal.BUSY, nested)
        assertTrue(repo.snapshot().ai.enabled)
    }

    @Test
    fun generationOverflowIsRefusedBeforeAnyPublication() {
        val h = Harness(mapOf(YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, Long.MAX_VALUE)))
        h.announced.clear()
        val before = h.repo.snapshot()
        val staged = h.store.stage(YANDEX, "canary-yandex-1")
        assertRefused(MutationRefusal.GENERATION_EXHAUSTED, h.repo.replaceCredential(staged))
        assertRefused(MutationRefusal.GENERATION_EXHAUSTED, h.repo.removeCredential(YANDEX))
        assertRefused(MutationRefusal.GENERATION_EXHAUSTED, h.repo.rejectCredential(YANDEX, Long.MAX_VALUE))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertTrue(h.store.commits.isEmpty())
        // YJ-172: an exhausted generation never reaches the durable floor either.
        assertTrue(h.store.fences.isEmpty())
        assertFalse(h.store.holdsStage(staged))
    }

    @Test
    fun terminalCredentialGenerationIsRefusedBeforeReservation() {
        val h = Harness(mapOf(YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, Long.MAX_VALUE - 1)))
        h.announced.clear()
        val before = h.repo.snapshot()
        val staged = h.store.stage(YANDEX, "boundary-canary")
        assertRefused(MutationRefusal.GENERATION_EXHAUSTED, h.repo.replaceCredential(staged))
        assertRefused(MutationRefusal.GENERATION_EXHAUSTED, h.repo.removeCredential(YANDEX))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.store.fences.isEmpty())
        assertTrue(h.store.commits.isEmpty())
        assertTrue(h.announced.isEmpty())
        assertFalse(h.store.holdsStage(staged))
    }

    // AI selection and keys.

    @Test
    fun anUnreviewedModelIsRefusedWithoutPublication() {
        val h = Harness()
        h.announced.clear()
        val before = h.repo.snapshot()
        assertRefused(MutationRefusal.MODEL_UNREVIEWED, h.repo.selectAiModel(AiProvider.OPENAI, "synthetic-model"))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
    }

    @Test
    fun anAiSelectionChangeInvalidatesTheRealAiCoordinator() {
        val h = Harness()
        h.ai.enterForeground()
        val draft = (TypedDraft.fromAiKeyboard("synthetic question") as DraftResult.Valid).draft
        assertEquals(AiBlock.DISABLED, h.ai.preview(draft).blocked)
        h.announced.clear()
        assertEquals(Revocation.NONE, assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown()).revocation)
        assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(AiProvider.GEMINI, null))
        assertEquals(listOf("ai", "ai"), h.announced)
        assertEquals(2L, h.repo.snapshot().ai.generation)
        // YJ-111 F5: the consent of OpenAI does not move to Gemini.
        assertEquals(AiBlock.DISABLED, h.ai.preview(draft).blocked)
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
        assertEquals(3L, h.repo.snapshot().ai.generation)
        val preview = h.ai.preview(draft)
        assertEquals(AiProvider.GEMINI, preview.provider)
        // The reviewed registry is empty in this build: nothing can be approved or sent.
        assertEquals(AiBlock.MODEL_UNREVIEWED, preview.blocked)
        assertTrue(h.ai.approve(preview) is ApprovalResult.Refused)
    }

    @Test
    fun anAiKeyChangeRaisesTheAiGenerationAndAnnouncesOnlyToAi() {
        val h = Harness()
        h.announced.clear()
        assertReceipt<MutationReceipt.Applied>(h.replace(GROK_KEY, "canary-grok-1"))
        assertEquals(listOf("ai", "ai"), h.announced)
        val s = h.repo.snapshot()
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), s.credential(GROK_KEY))
        assertEquals(1L, s.ai.generation)
        assertEquals(0L, s.allowlist.revision)
        h.announced.clear()
        assertReceipt<MutationReceipt.Applied>(h.repo.removeCredential(GROK_KEY))
        assertEquals(listOf("ai", "ai"), h.announced)
        assertEquals(CredentialState(CredentialStatus.MISSING, 2), h.repo.snapshot().credential(GROK_KEY))
        assertNull(h.store.leaseIfGeneration(GROK_KEY, 1))
    }

    // Yandex token and allowlist, with the real ScenarioCoordinator.

    @Test
    fun aBoundScenarioLaunchesOnceWithTheApprovedGeneration() {
        val h = Harness()
        val approval = h.approvedLaunch()
        assertTrue(h.scenario.launch(approval) is ScenarioOutcome.Accepted)
        assertEquals(listOf(HttpMethod.GET, HttpMethod.POST), h.transport.sentMethods())
        assertTrue(h.transport.sent.all { it.generation == 1L && it.canary == "canary-yandex-1" })
    }

    @Test
    fun clearingTheAllowlistIsOneAnnouncedWrite() {
        val h = Harness()
        h.approvedLaunch()
        assertReceipt<MutationReceipt.Applied>(h.repo.bindScenario(ScenarioSlot.TWO, h.catalog.entries[1], h.catalog))
        assertEquals(2, h.repo.snapshot().allowlist.bindings.size)
        h.announced.clear()
        assertReceipt<MutationReceipt.Applied>(h.repo.clearScenarios())
        assertEquals(listOf("scenario"), h.announced)
        assertTrue(h.repo.snapshot().allowlist.bindings.isEmpty())
    }

    @Test
    fun aYandexReplacementClearsBindingsAndInvalidatesOnlyScenarios() {
        val h = Harness()
        val approval = h.approvedLaunch()
        val revision = h.repo.snapshot().allowlist.revision
        val replaced = assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-2"))
        assertEquals(Revocation.NONE, replaced.revocation)
        assertEquals(listOf("scenario", "scenario"), h.announced)
        val s = h.repo.snapshot()
        assertEquals(2L, s.allowlist.credentialGeneration)
        assertTrue(s.allowlist.bindings.isEmpty())
        assertTrue(s.allowlist.revision > revision)
        assertEquals(0L, s.ai.generation)
        assertRefusedOutcome(ScenarioRefusal.STALE, h.scenario.launch(approval))
        assertTrue(h.transport.sent.isEmpty())
        // The catalog of the old token cannot bind under the new one.
        val stale = assertReceipt<MutationReceipt.Refused>(
            h.repo.bindScenario(ScenarioSlot.ONE, h.catalog.entries[0], h.catalog)
        )
        assertEquals(MutationRefusal.BIND_REFUSED, stale.reason)
        assertEquals(BindRefusal.STALE_CATALOG, stale.bindRefusal)
    }

    @Test
    fun aStaleRejectionNeverOverwritesANewerCredential() {
        val h = Harness()
        h.replaceYandex("canary-yandex-1")
        h.replaceYandex("canary-yandex-2")
        h.announced.clear()
        val before = h.repo.snapshot()
        assertRefused(MutationRefusal.STALE_GENERATION, h.repo.rejectCredential(YANDEX, 1))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 2), before.credential(YANDEX))
        assertEquals("canary-yandex-2", h.store.leaseIfGeneration(YANDEX, 2)!!.use { it.reveal() })
    }

    @Test
    fun aCurrentRejectionBlocksTheTokenAndClearsBindings() {
        val h = Harness()
        val approval = h.approvedLaunch()
        assertReceipt<MutationReceipt.Applied>(h.repo.rejectCredential(YANDEX, 1))
        val s = h.repo.snapshot()
        assertEquals(CredentialState(CredentialStatus.REJECTED, 2), s.credential(YANDEX))
        assertTrue(s.allowlist.bindings.isEmpty())
        assertEquals(ScenarioRefusal.ACCESS_REJECTED, (h.scenario.status() as ScenarioStatus.Blocked).reason)
        assertRefusedOutcome(ScenarioRefusal.ACCESS_REJECTED, h.scenario.launch(approval))
        assertRefused(MutationRefusal.CREDENTIAL_UNUSABLE, h.repo.bindScenario(ScenarioSlot.TWO, h.catalog.entries[1], h.catalog))
        // A late second 401 of the same request generation changes nothing.
        assertRefused(MutationRefusal.STALE_GENERATION, h.repo.rejectCredential(YANDEX, 1))
        assertTrue(h.transport.sent.isEmpty())
    }

    @Test
    fun aStorageCommitFailureFailsClosedWithoutFallback() {
        val h = Harness()
        val approval = h.approvedLaunch()
        h.store.commitFails = true
        val failed = assertReceipt<MutationReceipt.Failed>(h.replaceYandex("canary-yandex-2"))
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, failed.reason)
        assertEquals(Revocation.NONE, failed.revocation)
        assertEquals(listOf("scenario"), h.announced)
        val s = h.repo.snapshot()
        assertTrue(s.open)
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(YANDEX))
        assertTrue(s.allowlist.bindings.isEmpty())
        assertNull(h.store.leaseIfGeneration(YANDEX, 1))
        assertRefusedOutcome(ScenarioRefusal.STORAGE_UNAVAILABLE, h.scenario.launch(approval))
        assertTrue(h.transport.sent.isEmpty())
        // A later successful commit gets a new generation; the failed one is never reused.
        h.store.commitFails = false
        assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-3"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 3), h.repo.snapshot().credential(YANDEX))
    }

    // Races at the send boundary. Each hook runs on the transport thread at a fixed point, so the order is exact.

    @Test
    fun aTokenReplacementBeforeThePostConsumeSendsNoPost() {
        val h = Harness()
        val approval = h.approvedLaunch()
        val staged = h.store.stage(YANDEX, "canary-yandex-2")
        var receipt: MutationReceipt? = null
        h.transport.at(Point.BEFORE_CONSUME, HttpMethod.POST) { receipt = h.repo.replaceCredential(staged) }
        assertRefusedOutcome(ScenarioRefusal.STALE, h.scenario.launch(approval))
        val applied = assertReceipt<MutationReceipt.Applied>(receipt)
        assertEquals(Revocation.REVOKED_BEFORE_SEND, applied.revocation)
        assertFalse(applied.alreadySending)
        assertEquals(listOf(HttpMethod.GET), h.transport.sentMethods())
        assertTrue(h.repo.snapshot().allowlist.bindings.isEmpty())
    }

    @Test
    fun aTokenReplacementAfterThePostConsumeReportsAlreadySending() {
        val h = Harness()
        val approval = h.approvedLaunch()
        val staged = h.store.stage(YANDEX, "canary-yandex-2")
        var receipt: MutationReceipt? = null
        h.transport.at(Point.AFTER_CONSUME, HttpMethod.POST) { receipt = h.repo.replaceCredential(staged) }
        // The POST was committed before the change. The change cannot undo it, and the receipt says so.
        assertTrue(h.scenario.launch(approval) is ScenarioOutcome.Accepted)
        val applied = assertReceipt<MutationReceipt.Applied>(receipt)
        assertEquals(Revocation.ALREADY_SENDING, applied.revocation)
        assertTrue(applied.alreadySending)
        val post = h.transport.sent.single { it.method == HttpMethod.POST }
        assertEquals(1L, post.generation)
        assertEquals("canary-yandex-1", post.canary)
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 2), h.repo.snapshot().credential(YANDEX))
        assertTrue(h.repo.snapshot().allowlist.bindings.isEmpty())
    }

    @Test
    fun anUnbindBeforeTheCheckGetConsumeStopsTheWholeAttempt() {
        val h = Harness()
        val approval = h.approvedLaunch()
        var receipt: MutationReceipt? = null
        h.transport.at(Point.BEFORE_CONSUME, HttpMethod.GET) { receipt = h.repo.unbindScenario(ScenarioSlot.ONE) }
        assertRefusedOutcome(ScenarioRefusal.STALE, h.scenario.launch(approval))
        assertEquals(Revocation.REVOKED_BEFORE_SEND, assertReceipt<MutationReceipt.Applied>(receipt).revocation)
        assertTrue(h.transport.sent.isEmpty())
    }

    @Test
    fun anUnbindBetweenTheCheckGetAndThePostStopsThePost() {
        val h = Harness()
        val approval = h.approvedLaunch()
        var receipt: MutationReceipt? = null
        h.transport.at(Point.AFTER_CONSUME, HttpMethod.GET) { receipt = h.repo.unbindScenario(ScenarioSlot.ONE) }
        assertRefusedOutcome(ScenarioRefusal.STALE, h.scenario.launch(approval))
        // ALREADY_SENDING names the side-effect-free check GET that had passed its boundary.
        assertEquals(Revocation.ALREADY_SENDING, assertReceipt<MutationReceipt.Applied>(receipt).revocation)
        assertEquals(listOf(HttpMethod.GET), h.transport.sentMethods())
    }

    @Test
    fun aTokenRemovalBeforeThePostLeaseSendsNoPost() {
        val h = Harness()
        val approval = h.approvedLaunch()
        var receipt: MutationReceipt? = null
        h.transport.at(Point.BEFORE_LEASE, HttpMethod.POST) { receipt = h.repo.removeCredential(YANDEX) }
        assertRefusedOutcome(ScenarioRefusal.STALE, h.scenario.launch(approval))
        assertEquals(Revocation.REVOKED_BEFORE_SEND, assertReceipt<MutationReceipt.Applied>(receipt).revocation)
        assertEquals(listOf(HttpMethod.GET), h.transport.sentMethods())
        assertEquals(CredentialState(CredentialStatus.MISSING, 2), h.repo.snapshot().credential(YANDEX))
        assertEquals(ScenarioRefusal.NOT_CONFIGURED, (h.scenario.status() as ScenarioStatus.Blocked).reason)
    }

    @Test
    fun aCatalogGetStopsWhenTheTokenChangesBeforeItsConsume() {
        val h = Harness()
        h.replaceYandex("canary-yandex-1")
        h.scenario.enterForeground()
        val staged = h.store.stage(YANDEX, "canary-yandex-2")
        var receipt: MutationReceipt? = null
        h.transport.at(Point.BEFORE_CONSUME, HttpMethod.GET) { receipt = h.repo.replaceCredential(staged) }
        val result = h.scenario.loadCatalog()
        assertTrue("unexpected result $result", result is CatalogResult.Refused)
        assertEquals(ScenarioRefusal.STALE, (result as CatalogResult.Refused).reason)
        assertEquals(Revocation.REVOKED_BEFORE_SEND, assertReceipt<MutationReceipt.Applied>(receipt).revocation)
        assertTrue(h.transport.sent.isEmpty())
    }

    @Test(timeout = 10_000)
    fun aWriterDoesNotWaitForARequestInFlight() {
        val h = Harness()
        val approval = h.approvedLaunch()
        val inside = CountDownLatch(1)
        val resume = CountDownLatch(1)
        h.transport.at(Point.AFTER_CONSUME, HttpMethod.POST) {
            inside.countDown()
            resume.await(5, TimeUnit.SECONDS)
        }
        var outcome: ScenarioOutcome? = null
        val worker = Thread { outcome = h.scenario.launch(approval) }
        worker.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        // The POST is past its send boundary and its worker is parked inside the transport. No lock of the
        // repository is held across that call, so the removal completes now.
        val removed = assertReceipt<MutationReceipt.Applied>(h.repo.removeCredential(YANDEX))
        assertTrue(removed.alreadySending)
        assertEquals(CredentialState(CredentialStatus.MISSING, 2), h.repo.snapshot().credential(YANDEX))
        resume.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertTrue(outcome is ScenarioOutcome.Accepted)
    }

    // Privacy.

    @Test
    fun noCanaryReachesPublishedStateReceiptsOrStatus() {
        val h = Harness()
        val approval = h.approvedLaunch()
        val texts = mutableListOf(h.repo.snapshot().toString(), approval.toString())
        texts += h.replaceYandex("canary-yandex-2").toString()
        texts += h.repo.snapshot().toString()
        texts += h.scenario.status().toString()
        texts += h.store.leaseIfGeneration(YANDEX, 2).toString()
        // YJ-157: a stage ID, a consent prompt and the receipt of a refused stage carry no value either.
        val staged = h.store.stage(YANDEX, "canary-yandex-3")
        texts += staged.toString()
        texts += h.repo.snapshot().aiConsentPrompt().toString()
        texts += h.repo.removeCredential(YANDEX).toString()
        texts += h.repo.replaceCredential(staged).toString()
        texts += h.repo.snapshot().toString()
        for (text in texts) assertFalse(text, text.contains("canary"))
    }
}
