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
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioFailure
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-127: the writer integration of the YJ-101 prototype, with the fixes F4 (failed load) and F5 (consent per
 * provider) of YJ-111 and the generation rule of YJ-126 gap 3. Pure JVM: fake store, fake Yandex transport, the
 * real coordinators of `:remote-contract`. No sleep: races use latches, transport hooks and the monitor state.
 */
class WriterIntegrationTest {

    private fun draft() = (TypedDraft.fromAiKeyboard("synthetic question") as DraftResult.Valid).draft

    // F4: a failed load refuses every write until restart.

    @Test
    fun aFailedLoadRefusesEveryWriteUntilRestart() {
        val h = Harness(loadFails = true)
        val failed = assertReceipt<MutationReceipt.Failed>(h.openReceipt)
        assertEquals(MutationFailure.STORAGE_LOAD_FAILED, failed.reason)
        assertFalse(failed.alreadySending)
        // The fail-closed state is published before the open returns, and both coordinators are told.
        assertEquals(listOf("scenario", "ai"), h.announced)
        h.announced.clear()
        val before = h.repo.snapshot()
        assertFalse(before.open)

        for (slot in CredentialSlot.entries) {
            val staged = h.store.stage(slot, "canary-$slot")
            assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.replaceCredential(staged))
            // YJ-157 M3 (C2 review): the refused stage does not stay staged.
            assertFalse("$slot", h.store.holdsStage(staged))
            assertNull("$slot", h.store.stagedId(slot))
            assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.removeCredential(slot))
            assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.rejectCredential(slot, 0))
            // YJ-157 M2: an unreadable store gives no floor for any slot.
            assertTrue("$slot", h.repo.snapshot().floorUnknown(slot))
        }
        assertEquals(CredentialSlot.entries.size, h.store.discards.size)
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.consentToShown())
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.recoverCredentialFloor(YANDEX))
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.selectAiModel(AiProvider.GROK, null))
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.unbindScenario(ScenarioSlot.ONE))
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.clearScenarios())
        assertRefused(MutationRefusal.ALREADY_OPEN, h.repo.open(NONE_TARGET, NONE_TARGET))

        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertTrue(h.store.commits.isEmpty())
        // Generation 0 never advances, so this process uses no generation value that the store may hold.
        for (slot in CredentialSlot.entries) {
            assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0), h.repo.snapshot().credential(slot))
        }
        // The coordinators read the unavailable store and send nothing.
        assertEquals(ScenarioRefusal.STORAGE_UNAVAILABLE, (h.scenario.status() as ScenarioStatus.Blocked).reason)
        h.scenario.enterForeground()
        val catalog = h.scenario.loadCatalog()
        assertTrue("unexpected result $catalog", catalog is CatalogResult.Refused)
        assertEquals(ScenarioRefusal.STORAGE_UNAVAILABLE, (catalog as CatalogResult.Refused).reason)
        h.ai.enterForeground()
        assertEquals(AiBlock.DISABLED, h.ai.preview(draft()).blocked)
        assertTrue(h.transport.sent.isEmpty())
    }

    @Test
    fun aRestartAfterAFailedLoadContinuesAboveTheStoredGeneration() {
        val failed = Harness(mapOf(YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 9)), loadFails = true)
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, failed.replaceYandex("canary-yandex-x"))
        // C2 review L5: a new process over the same durable store, now readable. The slot continues from the stored
        // generation, not from 0, and the stage of the failed process is gone.
        val restarted = failed.store.restart()
        val h = Harness(store = restarted)
        assertReceipt<MutationReceipt.Applied>(h.openReceipt)
        assertFalse(h.repo.snapshot().floorUnknown(YANDEX))
        assertNull(restarted.stagedId(YANDEX))
        assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-10"))
        assertEquals(listOf(YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 10)), h.store.commits)
    }

    // F4: one corrupt slot permits only overwrite and erase; the valid slots keep their policy.

    @Test
    fun oneCorruptSlotPermitsOnlyOverwriteAndEraseAndTheOtherSlotsKeepTheirPolicy() {
        val h = Harness(
            mapOf(
                YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 4),
                // Corrupt, the store knows the generation floor.
                OPENAI_KEY to CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 7),
                // Corrupt, the floor is unknown.
                GEMINI_KEY to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, -1),
                GROK_KEY to CredentialState(CredentialStatus.REJECTED, 3)
            )
        )
        assertReceipt<MutationReceipt.Applied>(h.openReceipt)
        val opened = h.repo.snapshot()
        assertTrue(opened.open)
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 7), opened.credential(OPENAI_KEY))
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0), opened.credential(GEMINI_KEY))
        h.announced.clear()

        // No request can carry the generation of a corrupt slot, so a rejection of it changes nothing.
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.rejectCredential(OPENAI_KEY, 7))
        assertRefused(MutationRefusal.STALE_GENERATION, h.repo.rejectCredential(OPENAI_KEY, 6))
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.rejectCredential(GEMINI_KEY, 0))
        assertSame(opened, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())

        // Overwrite continues above the reported floor.
        assertFalse(opened.floorUnknown(OPENAI_KEY))
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-8"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8), h.repo.snapshot().credential(OPENAI_KEY))
        // YJ-157 M2: with an unknown floor, neither overwrite nor erase is safe, so both are refused before the store.
        assertTrue(opened.floorUnknown(GEMINI_KEY))
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.removeCredential(GEMINI_KEY))
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.replace(GEMINI_KEY, "canary-gemini-1"))
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0), h.repo.snapshot().credential(GEMINI_KEY))

        // The valid slots keep their policy.
        assertReceipt<MutationReceipt.Applied>(h.repo.rejectCredential(YANDEX, 4))
        assertEquals(CredentialState(CredentialStatus.REJECTED, 5), h.repo.snapshot().credential(YANDEX))
        assertReceipt<MutationReceipt.Applied>(h.replace(GROK_KEY, "canary-grok-4"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 4), h.repo.snapshot().credential(GROK_KEY))

        assertEquals(
            listOf(
                OPENAI_KEY to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 8),
                YANDEX to CredentialState(CredentialStatus.REJECTED, 5),
                GROK_KEY to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 4)
            ),
            h.store.commits
        )
    }

    // YJ-126 gap 3: a slot never uses a generation value again in one process.

    @Test
    fun aSlotNeverUsesAGenerationValueTwice() {
        val h = Harness()
        val receipts = mutableListOf<MutationReceipt>()
        receipts += assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
        h.store.commitFails = true
        val falseCommit = assertReceipt<MutationReceipt.Failed>(h.replace(OPENAI_KEY, "canary-openai-2"))
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, falseCommit.reason)
        h.store.commitFails = false
        h.store.commitThrows = true
        val thrownCommit = assertReceipt<MutationReceipt.Failed>(h.replace(OPENAI_KEY, "canary-openai-3"))
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, thrownCommit.reason)
        h.store.commitThrows = false
        receipts += falseCommit
        receipts += thrownCommit
        receipts += assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-4"))
        // Erase, then a new entry.
        receipts += assertReceipt<MutationReceipt.Applied>(h.repo.removeCredential(OPENAI_KEY))
        receipts += assertReceipt<MutationReceipt.Unchanged>(h.repo.removeCredential(OPENAI_KEY))
        receipts += assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-6"))
        // Rejection, then a new entry.
        receipts += assertReceipt<MutationReceipt.Applied>(h.repo.rejectCredential(OPENAI_KEY, 6))
        receipts += assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-8"))

        val committed = h.store.commits.filter { it.first == OPENAI_KEY }.map { it.second.generation }
        assertEquals((1L..8L).toList(), committed)
        // What the AI coordinator saw: never a lower value after a higher one, and each value is new.
        val published = h.seen.map { it.credential(OPENAI_KEY).generation }.filter { it > 0 }
        assertEquals(published.sorted(), published)
        assertEquals((1L..8L).toList(), published.distinct())
        // No used generation leases a value again. Only the current one does.
        for (generation in 1L..7L) assertNull(h.store.leaseIfGeneration(OPENAI_KEY, generation))
        assertEquals("canary-openai-8", h.store.leaseIfGeneration(OPENAI_KEY, 8)!!.use { it.reveal() })
        // No receipt or snapshot text carries a value.
        val texts = receipts.map { it.toString() } + h.seen.map { it.toString() }
        for (text in texts) assertFalse(text, text.contains("canary"))
    }

    // Failed commits: fenced, announced, no fallback, no generation reuse.

    @Test
    fun aThrownAiKeyCommitFencesTheSlotAndALateRejectionIsStale() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replace(GEMINI_KEY, "canary-gemini-1"))
        h.announced.clear()
        h.store.commitThrows = true
        val failed = assertReceipt<MutationReceipt.Failed>(h.replace(GEMINI_KEY, "canary-gemini-2"))
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, failed.reason)
        assertEquals(Revocation.NONE, failed.revocation)
        // One announcement: the fence. There is no second publication without a commit.
        assertEquals(listOf("ai"), h.announced)
        val s = h.repo.snapshot()
        assertTrue(s.open)
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(GEMINI_KEY))
        assertEquals(2L, s.ai.generation)
        assertNull(h.store.leaseIfGeneration(GEMINI_KEY, 1))
        assertNull(h.store.leaseIfGeneration(GEMINI_KEY, 2))
        h.announced.clear()
        // A late 401 of the old key is stale. The fenced generation was never sent, so it cannot be rejected.
        assertRefused(MutationRefusal.STALE_GENERATION, h.repo.rejectCredential(GEMINI_KEY, 1))
        assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.rejectCredential(GEMINI_KEY, 2))
        assertTrue(h.announced.isEmpty())
        // The repository stays open for the other writes.
        h.store.commitThrows = false
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
    }

    @Test
    fun aFailedCommitWhileAPostIsPastItsBoundaryReportsAlreadySending() {
        val h = Harness()
        val approval = h.approvedLaunch()
        val staged = h.store.stage(YANDEX, "canary-yandex-2")
        h.store.commitFails = true
        var receipt: MutationReceipt? = null
        h.transport.at(Point.AFTER_CONSUME, HttpMethod.POST) { receipt = h.repo.replaceCredential(staged) }
        // The POST passed its send boundary before the change; the change cannot undo it.
        assertTrue(h.scenario.launch(approval) is ScenarioOutcome.Accepted)
        val failed = assertReceipt<MutationReceipt.Failed>(receipt)
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, failed.reason)
        assertEquals(Revocation.ALREADY_SENDING, failed.revocation)
        assertTrue(failed.alreadySending)
        assertEquals(listOf("scenario"), h.announced)
        val s = h.repo.snapshot()
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(YANDEX))
        assertTrue(s.allowlist.bindings.isEmpty())
        assertNull(h.store.leaseIfGeneration(YANDEX, 1))
        assertEquals(ScenarioRefusal.STORAGE_UNAVAILABLE, (h.scenario.status() as ScenarioStatus.Blocked).reason)
    }

    @Test
    fun aFailedAnnouncementAfterTheCommitClosesTheRepository() {
        val store = FakeCredentialStore()
        val repo = ConnectedStateRepository(store)
        var calls = 0
        var explodeAt = -1
        assertReceipt<MutationReceipt.Applied>(
            repo.open(NONE_TARGET, InvalidationTarget {
                calls++
                if (calls == explodeAt) throw IllegalStateException("synthetic")
                Revocation.NONE
            })
        )
        // The second announcement of the replacement: after the commit.
        explodeAt = calls + 2
        val staged = store.stage(OPENAI_KEY, "canary-openai-1")
        val failed = assertReceipt<MutationReceipt.Failed>(repo.replaceCredential(staged))
        assertEquals(MutationFailure.ANNOUNCE_FAILED, failed.reason)
        assertTrue(failed.alreadySending)
        assertEquals(1, store.commits.size)
        val s = repo.snapshot()
        assertFalse(s.open)
        assertFalse(s.ai.enabled)
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 1), s.credential(OPENAI_KEY))
        val late = store.stage(OPENAI_KEY, "canary-openai-2")
        assertRefused(MutationRefusal.CLOSED, repo.replaceCredential(late))
        assertFalse(store.holdsStage(late))
        assertRefused(MutationRefusal.CLOSED, repo.rejectCredential(OPENAI_KEY, 1))
    }

    // rejectCredential(slot, sentGeneration): after the return, fenced, idempotent.

    @Test
    fun aPostRejectionReportedAfterTheReturnAppliesOnceAndARepeatedReportChangesNothing() {
        val h = Harness()
        val approval = h.approvedLaunch()
        h.transport.answer(HttpMethod.POST, 401)
        val outcome = h.scenario.launch(approval)
        assertTrue("unexpected outcome $outcome", outcome is ScenarioOutcome.Rejected)
        assertEquals(ScenarioFailure.ACCESS_REJECTED, (outcome as ScenarioOutcome.Rejected).failure)
        // Nothing reached the writer during the call.
        assertTrue(h.announced.isEmpty())
        val sent = h.scenario.rejectedGeneration()
        assertEquals(1L, sent)

        val applied = assertReceipt<MutationReceipt.Applied>(h.repo.rejectCredential(YANDEX, sent!!))
        assertEquals(Revocation.NONE, applied.revocation)
        assertEquals(listOf("scenario", "scenario"), h.announced)
        assertEquals(CredentialState(CredentialStatus.REJECTED, 2), h.repo.snapshot().credential(YANDEX))
        assertTrue(h.repo.snapshot().allowlist.bindings.isEmpty())

        // The accessor keeps its value. The same report again publishes and announces nothing.
        h.announced.clear()
        val before = h.repo.snapshot()
        assertEquals(1L, h.scenario.rejectedGeneration())
        assertRefused(MutationRefusal.STALE_GENERATION, h.repo.rejectCredential(YANDEX, h.scenario.rejectedGeneration()!!))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertEquals(1, h.store.commits.count { it.second.status == CredentialStatus.REJECTED })
    }

    @Test
    fun aCatalogRejectionIsReportedAfterTheReturnAndANewTokenGetsAnUnusedGeneration() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-1"))
        h.scenario.enterForeground()
        h.transport.answer(HttpMethod.GET, 401)
        h.announced.clear()
        val result = h.scenario.loadCatalog()
        assertTrue("unexpected result $result", result is CatalogResult.Failed)
        assertEquals(ScenarioFailure.ACCESS_REJECTED, (result as CatalogResult.Failed).failure)
        assertTrue(h.announced.isEmpty())
        assertReceipt<MutationReceipt.Applied>(h.repo.rejectCredential(YANDEX, h.scenario.rejectedGeneration()!!))
        assertEquals(ScenarioRefusal.ACCESS_REJECTED, (h.scenario.status() as ScenarioStatus.Blocked).reason)

        h.transport.answer(HttpMethod.GET, 200)
        assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-3"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 3), h.repo.snapshot().credential(YANDEX))
        // The accessor still holds 1. The new generation 3 is not that value, so the new token is usable.
        assertEquals(1L, h.scenario.rejectedGeneration())
        assertTrue(h.scenario.status() is ScenarioStatus.Ready)
        assertTrue(h.scenario.loadCatalog() is CatalogResult.Loaded)
        assertEquals("canary-yandex-3", h.transport.sent.last().canary)
    }

    @Test
    fun aLateRejectionAfterAReplacementInFlightIsStaleAndTheNewTokenStays() {
        val h = Harness()
        val approval = h.approvedLaunch()
        h.transport.answer(HttpMethod.POST, 401)
        val staged = h.store.stage(YANDEX, "canary-yandex-2")
        var replaced: MutationReceipt? = null
        h.transport.at(Point.AFTER_CONSUME, HttpMethod.POST) { replaced = h.repo.replaceCredential(staged) }
        val outcome = h.scenario.launch(approval)
        // The coordinator records the old generation; the writer refuses it.
        assertTrue("unexpected outcome $outcome", outcome is ScenarioOutcome.Rejected)
        assertTrue(assertReceipt<MutationReceipt.Applied>(replaced).alreadySending)
        assertEquals(1L, h.scenario.rejectedGeneration())
        h.announced.clear()
        val before = h.repo.snapshot()
        assertRefused(MutationRefusal.STALE_GENERATION, h.repo.rejectCredential(YANDEX, h.scenario.rejectedGeneration()!!))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 2), before.credential(YANDEX))
        // The new token is not blocked and leases only its own value.
        h.transport.answer(HttpMethod.GET, 200)
        assertTrue(h.scenario.status() is ScenarioStatus.Ready)
        assertTrue(h.scenario.loadCatalog() is CatalogResult.Loaded)
        val last = h.transport.sent.last()
        assertEquals(2L, last.generation)
        assertEquals("canary-yandex-2", last.canary)
    }

    // Writer races.

    @Test(timeout = 10_000)
    fun aSecondWriterWaitsForACommitInProgressWhileReadersSeeTheFence() {
        val h = Harness()
        val inCommit = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.store.onCommit = { slot, _ ->
            if (slot == OPENAI_KEY) {
                inCommit.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        val staged = h.store.stage(OPENAI_KEY, "canary-openai-1")
        var first: MutationReceipt? = null
        var second: MutationReceipt? = null
        val writerA = Thread { first = h.repo.replaceCredential(staged) }
        writerA.start()
        assertTrue(inCommit.await(5, TimeUnit.SECONDS))
        // The fence is visible while the commit runs. A reader never waits for the writer.
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 1), h.repo.credentialStatusSource.state(OPENAI_KEY))
        assertEquals(1L, h.repo.aiConfigurationSource.current().generation)
        val writerB = Thread { second = h.repo.selectAiModel(AiProvider.GROK, null) }
        writerB.start()
        awaitBlocked(writerB)
        assertEquals(AiProvider.OPENAI, h.repo.snapshot().ai.provider)
        release.countDown()
        writerA.join(5_000)
        writerB.join(5_000)
        assertFalse(writerA.isAlive)
        assertFalse(writerB.isAlive)
        val one = assertReceipt<MutationReceipt.Applied>(first)
        val two = assertReceipt<MutationReceipt.Applied>(second)
        assertTrue(two.version > one.version)
        val s = h.repo.snapshot()
        assertEquals(two.version, s.version)
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), s.credential(OPENAI_KEY))
        assertEquals(AiProvider.GROK, s.ai.provider)
        assertEquals(2L, s.ai.generation)
    }

    // F5: AI consent never moves between providers.

    @Test
    fun eachProviderChangeDisablesConsentAndAnnouncesToAi() {
        for (from in AiProvider.entries) for (to in AiProvider.entries) {
            if (from == to) continue
            val pair = "$from -> $to"
            val h = Harness()
            if (from != AiProvider.OPENAI) assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(from, null))
            assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
            h.ai.enterForeground()
            // Enabled: the registry gate is the only block left in this build.
            assertEquals(pair, AiBlock.MODEL_UNREVIEWED, h.ai.preview(draft()).blocked)
            val before = h.repo.snapshot().ai
            h.announced.clear()

            val switched = assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(to, null))
            val after = h.repo.snapshot().ai
            assertEquals(pair, to, after.provider)
            assertFalse(pair, after.enabled)
            assertEquals(pair, before.generation + 1, after.generation)
            assertEquals(pair, listOf("ai"), h.announced)
            assertEquals(pair, switched.version, h.repo.snapshot().version)
            val preview = h.ai.preview(draft())
            assertEquals(pair, to, preview.provider)
            assertEquals(pair, AiBlock.DISABLED, preview.blocked)
        }
    }

    @Test
    fun theSameProviderAgainKeepsConsentAndPublishesNothing() {
        for (provider in AiProvider.entries) {
            val h = Harness()
            if (provider != AiProvider.OPENAI) h.repo.selectAiModel(provider, null)
            assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
            h.announced.clear()
            val before = h.repo.snapshot()
            assertReceipt<MutationReceipt.Unchanged>(h.repo.selectAiModel(provider, null))
            assertSame(before, h.repo.snapshot())
            assertTrue(h.repo.snapshot().ai.enabled)
            assertTrue(h.announced.isEmpty())
        }
    }

    @Test
    fun aProviderRoundTripNeverRestoresTheApprovedState() {
        val h = Harness()
        h.ai.enterForeground()
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
        // The state that an approval would hold (provider, model, enabled, generation).
        val approvedUnder = h.repo.snapshot().ai
        val oldPreview = h.ai.preview(draft())
        h.announced.clear()

        assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(AiProvider.GEMINI, null))
        assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(AiProvider.OPENAI, null))
        // Back on OpenAI, consent stays off until the owner enables it again.
        assertFalse(h.repo.snapshot().ai.enabled)
        assertEquals(AiBlock.DISABLED, (h.ai.approve(oldPreview) as ApprovalResult.Refused).reason)
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())

        val now = h.repo.snapshot().ai
        // Same content, never the same generation: an approval bound to the old one cannot match.
        assertEquals(approvedUnder.copy(generation = now.generation), now)
        assertEquals(approvedUnder.generation + 3, now.generation)
        // Each step dropped the one-use approval of the AI coordinator.
        assertEquals(listOf("ai", "ai", "ai"), h.announced)
        // The registry is empty in this build, so the old preview stays refused.
        assertEquals(AiBlock.MODEL_UNREVIEWED, (h.ai.approve(oldPreview) as ApprovalResult.Refused).reason)
    }

    @Test
    fun anUnreviewedModelOnAnotherProviderChangesNothing() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
        h.announced.clear()
        val before = h.repo.snapshot()
        for (provider in AiProvider.entries) {
            assertRefused(MutationRefusal.MODEL_UNREVIEWED, h.repo.selectAiModel(provider, "synthetic-model"))
        }
        assertSame(before, h.repo.snapshot())
        assertTrue(h.repo.snapshot().ai.enabled)
        assertTrue(h.announced.isEmpty())
    }
}
