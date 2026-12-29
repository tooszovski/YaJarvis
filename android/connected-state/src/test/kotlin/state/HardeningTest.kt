package local.yajarvis.connected.state

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.ai.AiBlock
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * YJ-157: the three MEDIUM findings of the C2 review (YJ-137) before the real vault and transport.
 * - M1: consent is bound to the provider and the AI generation that the UI showed at the tap.
 * - M2: a slot with an unknown generation floor refuses every credential write; only a proven floor reopens it.
 * - M3: a replacement commits exactly one staged ID, and every path that does not apply it discards it.
 * - The process death model: a new process over the durable part of [FakeCredentialStore] (see `restart()`).
 * Pure JVM, synthetic canaries only, no sleep.
 */
class HardeningTest {

    private fun draft() = (TypedDraft.fromAiKeyboard("synthetic question") as DraftResult.Valid).draft

    private fun FakeCredentialStore.leased(slot: CredentialSlot, generation: Long): String? =
        leaseIfGeneration(slot, generation)?.use { it.reveal() }

    // M1: consent bound to the shown provider identity.

    @Test
    fun aConsentPromptGrantsConsentOnlyForTheProviderItShows() {
        val h = Harness()
        val prompt = h.repo.snapshot().aiConsentPrompt()
        assertEquals(AiProvider.OPENAI, prompt.provider)
        h.announced.clear()
        val granted = assertReceipt<MutationReceipt.Applied>(h.repo.grantAiConsent(prompt))
        assertEquals(listOf("ai"), h.announced)
        val ai = h.repo.snapshot().ai
        assertEquals(granted.version, h.repo.snapshot().version)
        assertTrue(ai.enabled)
        assertEquals(AiProvider.OPENAI, ai.provider)
        assertEquals(1L, ai.generation)
    }

    @Test
    fun aProviderChangeQueuedBeforeTheTapMakesTheShownConsentStaleForEveryPair() {
        for (from in AiProvider.entries) for (to in AiProvider.entries) {
            if (from == to) continue
            val pair = "$from -> $to"
            val h = Harness()
            if (from != AiProvider.OPENAI) assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(from, null))
            // The UI shows the consent text of [from]. Before the tap reaches the writer, a change to [to] runs.
            val shown = h.repo.snapshot().aiConsentPrompt()
            assertEquals(pair, from, shown.provider)
            assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(to, null))
            h.announced.clear()
            val before = h.repo.snapshot()

            assertRefused(MutationRefusal.STALE_CONSENT, h.repo.grantAiConsent(shown))
            assertSame(pair, before, h.repo.snapshot())
            assertTrue(pair, h.announced.isEmpty())
            assertFalse(pair, h.repo.snapshot().ai.enabled)
            h.ai.enterForeground()
            val preview = h.ai.preview(draft())
            assertEquals(pair, to, preview.provider)
            assertEquals(pair, AiBlock.DISABLED, preview.blocked)
        }
    }

    @Test
    fun aProviderRoundTripMakesTheOldPromptStaleAlthoughTheProviderMatches() {
        val h = Harness()
        val shown = h.repo.snapshot().aiConsentPrompt()
        assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(AiProvider.GEMINI, null))
        assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(AiProvider.OPENAI, null))
        assertEquals(shown.provider, h.repo.snapshot().ai.provider)
        assertRefused(MutationRefusal.STALE_CONSENT, h.repo.grantAiConsent(shown))
        assertFalse(h.repo.snapshot().ai.enabled)
        // The text that the UI shows now grants consent.
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
        assertTrue(h.repo.snapshot().ai.enabled)
    }

    @Test
    fun anAiKeyChangeAfterThePromptMakesTheConsentStale() {
        val h = Harness()
        val shown = h.repo.snapshot().aiConsentPrompt()
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
        assertRefused(MutationRefusal.STALE_CONSENT, h.repo.grantAiConsent(shown))
        assertFalse(h.repo.snapshot().ai.enabled)
    }

    @Test
    fun aPromptOfAnotherRepositoryIsStale() {
        val one = Harness()
        val two = Harness()
        val foreign = one.repo.snapshot().aiConsentPrompt()
        assertEquals(two.repo.snapshot().ai, one.repo.snapshot().ai)
        assertRefused(MutationRefusal.STALE_CONSENT, two.repo.grantAiConsent(foreign))
        assertFalse(two.repo.snapshot().ai.enabled)
    }

    @Test
    fun aSecondTapWithTheSamePromptChangesNothing() {
        val h = Harness()
        val shown = h.repo.snapshot().aiConsentPrompt()
        assertReceipt<MutationReceipt.Applied>(h.repo.grantAiConsent(shown))
        h.announced.clear()
        val before = h.repo.snapshot()
        assertRefused(MutationRefusal.STALE_CONSENT, h.repo.grantAiConsent(shown))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertTrue(h.repo.snapshot().ai.enabled)
        // A tap on the current text while consent is on is a no-op.
        assertReceipt<MutationReceipt.Unchanged>(h.repo.consentToShown())
    }

    @Test
    fun revokingConsentNeedsNoPromptAndIsNeverRefusedForAMismatch() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.repo.selectAiModel(AiProvider.GROK, null))
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
        h.announced.clear()
        assertReceipt<MutationReceipt.Applied>(h.repo.revokeAiConsent())
        assertEquals(listOf("ai"), h.announced)
        assertFalse(h.repo.snapshot().ai.enabled)
        assertEquals(AiProvider.GROK, h.repo.snapshot().ai.provider)
        assertReceipt<MutationReceipt.Unchanged>(h.repo.revokeAiConsent())
    }

    @Test(timeout = 10_000)
    fun aTapQueuedWithAProviderChangeOnTheWriterNeverEnablesTheOtherProvider() {
        val h = Harness()
        val shown = h.repo.snapshot().aiConsentPrompt()
        val inCommit = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.store.onCommit = { slot, _ ->
            if (slot == YANDEX) {
                inCommit.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        // A Yandex commit holds the writer. It does not change the AI generation, so the prompt is still current.
        val staged = h.store.stage(YANDEX, "canary-yandex-1")
        val holder = Thread { h.repo.replaceCredential(staged) }
        holder.start()
        assertTrue(inCommit.await(5, TimeUnit.SECONDS))
        var switched: MutationReceipt? = null
        var tapped: MutationReceipt? = null
        val switcher = Thread { switched = h.repo.selectAiModel(AiProvider.GEMINI, null) }
        val tapper = Thread { tapped = h.repo.grantAiConsent(shown) }
        switcher.start()
        awaitBlocked(switcher)
        tapper.start()
        awaitBlocked(tapper)
        release.countDown()
        for (thread in listOf(holder, switcher, tapper)) {
            thread.join(5_000)
            assertFalse(thread.isAlive)
        }
        assertReceipt<MutationReceipt.Applied>(switched)
        // Either order is possible. The OpenAI consent never lands on Gemini.
        when (val receipt = tapped) {
            is MutationReceipt.Applied -> Unit // The tap ran first; the provider change then turned consent off.
            is MutationReceipt.Refused -> assertEquals(MutationRefusal.STALE_CONSENT, receipt.reason)
            else -> fail("unexpected receipt $receipt")
        }
        val ai = h.repo.snapshot().ai
        assertEquals(AiProvider.GEMINI, ai.provider)
        assertFalse(ai.enabled)
    }

    // M2: an unknown floor refuses unsafe writes; only a proven floor reopens the slot.

    @Test
    fun anUnknownFloorRefusesEveryCredentialWriteAndNeverReachesTheStore() {
        val h = Harness(mapOf(GEMINI_KEY to CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, -1)))
        // The real floor that the store holds durably but could not report.
        h.store.floors[GEMINI_KEY] = 5
        assertReceipt<MutationReceipt.Applied>(h.openReceipt)
        val opened = h.repo.snapshot()
        assertTrue(opened.floorUnknown(GEMINI_KEY))
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 0), opened.credential(GEMINI_KEY))
        for (slot in listOf(YANDEX, OPENAI_KEY, GROK_KEY)) assertFalse("$slot", opened.floorUnknown(slot))
        h.announced.clear()

        // Many attempts: none reaches the store and none uses a generation, so no attempt writes below the floor.
        repeat(10) {
            val staged = h.store.stage(GEMINI_KEY, "canary-gemini-$it")
            assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.replaceCredential(staged))
            assertFalse(h.store.holdsStage(staged))
            assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.removeCredential(GEMINI_KEY))
            assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.rejectCredential(GEMINI_KEY, 0))
        }
        assertSame(opened, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertTrue(h.store.commits.isEmpty())
        // YJ-172: no floor reservation either, so the hidden durable floor never moves.
        assertTrue(h.store.fences.isEmpty())
        // The other slots keep their policy.
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
    }

    @Test
    fun aFloorRecoveryWithoutProofChangesNothing() {
        val h = Harness(mapOf(GEMINI_KEY to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, -1)))
        h.announced.clear()
        val before = h.repo.snapshot()
        // No proof.
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.recoverCredentialFloor(GEMINI_KEY))
        // A negative proof is no proof.
        h.store.provenFloors[GEMINI_KEY] = -3
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.recoverCredentialFloor(GEMINI_KEY))
        // A store that throws gives no proof, and the repository stays open.
        h.store.provenFloors[GEMINI_KEY] = 4
        h.store.provenFloorThrows = true
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.recoverCredentialFloor(GEMINI_KEY))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertTrue(h.repo.snapshot().floorUnknown(GEMINI_KEY))
        assertReceipt<MutationReceipt.Applied>(h.repo.consentToShown())
        // A slot whose floor is known needs no recovery.
        assertReceipt<MutationReceipt.Unchanged>(h.repo.recoverCredentialFloor(OPENAI_KEY))
    }

    @Test
    fun aProvenFloorReopensTheSlotAboveIt() {
        val h = Harness(mapOf(GEMINI_KEY to CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, -1)))
        h.store.floors[GEMINI_KEY] = 5
        h.store.provenFloors[GEMINI_KEY] = 5
        h.announced.clear()
        val aiBefore = h.repo.snapshot().ai.generation

        val recovered = assertReceipt<MutationReceipt.Applied>(h.repo.recoverCredentialFloor(GEMINI_KEY))
        assertEquals(Revocation.NONE, recovered.revocation)
        assertEquals(listOf("ai"), h.announced)
        val s = h.repo.snapshot()
        assertEquals(recovered.version, s.version)
        assertFalse(s.floorUnknown(GEMINI_KEY))
        // Still unavailable: only the floor is known now, not a value.
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 5), s.credential(GEMINI_KEY))
        assertEquals(aiBefore + 1, s.ai.generation)
        assertTrue(h.store.commits.isEmpty())
        assertReceipt<MutationReceipt.Unchanged>(h.repo.recoverCredentialFloor(GEMINI_KEY))

        // The next replacement continues above the proven floor, and the store accepts it.
        assertReceipt<MutationReceipt.Applied>(h.replace(GEMINI_KEY, "canary-gemini-6"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6), h.repo.snapshot().credential(GEMINI_KEY))
        assertEquals(listOf(GEMINI_KEY to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 6)), h.store.commits)
        assertEquals("canary-gemini-6", h.store.leased(GEMINI_KEY, 6))
        // What the AI coordinator saw for the slot never went down.
        val published = h.seen.map { it.credential(GEMINI_KEY).generation }
        assertEquals(published.sorted(), published)
    }

    @Test
    fun aProvenYandexFloorMovesTheAllowlistToTheNewGeneration() {
        val h = Harness(mapOf(YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, -1)))
        h.store.floors[YANDEX] = 3
        h.store.provenFloors[YANDEX] = 3
        assertEquals(0L, h.repo.snapshot().allowlist.credentialGeneration)
        assertEquals(ScenarioRefusal.STORAGE_UNAVAILABLE, (h.scenario.status() as ScenarioStatus.Blocked).reason)
        h.announced.clear()

        assertReceipt<MutationReceipt.Applied>(h.repo.recoverCredentialFloor(YANDEX))
        assertEquals(listOf("scenario"), h.announced)
        val s = h.repo.snapshot()
        assertEquals(3L, s.allowlist.credentialGeneration)
        assertTrue(s.allowlist.bindings.isEmpty())
        assertEquals(0L, s.ai.generation)

        assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-4"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 4), h.repo.snapshot().credential(YANDEX))
        h.scenario.enterForeground()
        assertTrue(h.scenario.loadCatalog() is CatalogResult.Loaded)
        assertEquals(4L, h.transport.sent.last().generation)
        assertEquals("canary-yandex-4", h.transport.sent.last().canary)
    }

    // M3: exact staged ID, discard on every path that does not apply it.

    @Test
    fun aReplacementCommitsExactlyItsStage() {
        val h = Harness()
        val staged = h.store.stage(OPENAI_KEY, "canary-openai-1")
        assertReceipt<MutationReceipt.Applied>(h.repo.replaceCredential(staged))
        assertEquals("canary-openai-1", h.store.leased(OPENAI_KEY, 1))
        assertNull(h.store.stagedId(OPENAI_KEY))
        assertTrue(h.store.discards.isEmpty())
    }

    @Test
    fun aSecondStageBeforeTheCommitNeverChangesTheCommittedValue() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
        val first = h.store.stage(OPENAI_KEY, "canary-openai-2")
        val second = h.store.stage(OPENAI_KEY, "canary-openai-3")
        h.announced.clear()
        val before = h.repo.snapshot()

        // The first stage is gone. Its replacement is refused before the fence: the good key stays usable.
        assertRefused(MutationRefusal.STAGE_UNKNOWN, h.repo.replaceCredential(first))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertEquals(1, h.store.commits.size)
        assertEquals("canary-openai-1", h.store.leased(OPENAI_KEY, 1))
        // The second stage belongs to its own flow and is untouched by the refusal of the first.
        assertEquals(second, h.store.stagedId(OPENAI_KEY))
        assertReceipt<MutationReceipt.Applied>(h.repo.replaceCredential(second))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 2), h.repo.snapshot().credential(OPENAI_KEY))
        assertEquals("canary-openai-3", h.store.leased(OPENAI_KEY, 2))
    }

    @Test
    fun aStageReplacedDuringTheCommitFailsClosedAndCommitsNeitherValue() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
        val staged = h.store.stage(OPENAI_KEY, "canary-openai-2")
        var armed = true
        // Another provisioning flow stages a value after the repository checked the stage, before the commit.
        h.store.onCommit = { slot, _ ->
            if (armed) {
                armed = false
                h.store.stage(slot, "canary-openai-x")
            }
        }
        val failed = assertReceipt<MutationReceipt.Failed>(h.repo.replaceCredential(staged))
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, failed.reason)
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), h.repo.snapshot().credential(OPENAI_KEY))
        assertNull(h.store.stagedId(OPENAI_KEY))
        assertNull(h.store.leased(OPENAI_KEY, 1))
        assertNull(h.store.leased(OPENAI_KEY, 2))
        // A new stage recovers under an unused generation.
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-3"))
        assertEquals("canary-openai-3", h.store.leased(OPENAI_KEY, 3))
    }

    @Test
    fun aReplacementWithoutAHeldStageNeverFencesAGoodCredential() {
        val h = Harness()
        val applied = h.store.stage(YANDEX, "canary-yandex-1")
        assertReceipt<MutationReceipt.Applied>(h.repo.replaceCredential(applied))
        h.announced.clear()
        val before = h.repo.snapshot()
        // C2 review L3: an ID that the store never staged, and a replay of the stage that was already applied.
        assertRefused(MutationRefusal.STAGE_UNKNOWN, h.repo.replaceCredential(StageId(YANDEX, 999)))
        assertRefused(MutationRefusal.STAGE_UNKNOWN, h.repo.replaceCredential(applied))
        assertSame(before, h.repo.snapshot())
        assertTrue(h.announced.isEmpty())
        assertEquals(1, h.store.commits.size)
        assertTrue(h.scenario.status() is ScenarioStatus.Ready)
        assertEquals("canary-yandex-1", h.store.leased(YANDEX, 1))
    }

    @Test
    fun aFailedCommitLeavesNoStage() {
        val h = Harness()
        h.store.commitFails = true
        val falseCommit = h.store.stage(GROK_KEY, "canary-grok-1")
        assertReceipt<MutationReceipt.Failed>(h.repo.replaceCredential(falseCommit))
        assertFalse(h.store.holdsStage(falseCommit))
        h.store.commitFails = false
        h.store.commitThrows = true
        val thrownCommit = h.store.stage(GROK_KEY, "canary-grok-2")
        assertReceipt<MutationReceipt.Failed>(h.repo.replaceCredential(thrownCommit))
        assertFalse(h.store.holdsStage(thrownCommit))
        assertNull(h.store.stagedId(GROK_KEY))
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), h.repo.snapshot().credential(GROK_KEY))
    }

    @Test
    fun aFailedFenceAnnouncementDiscardsTheStageBeforeAnyCommit() {
        val store = FakeCredentialStore()
        val repo = ConnectedStateRepository(store)
        var explode = false
        assertReceipt<MutationReceipt.Applied>(
            repo.open(NONE_TARGET, InvalidationTarget {
                if (explode) throw IllegalStateException("synthetic")
                Revocation.NONE
            })
        )
        val staged = store.stage(OPENAI_KEY, "canary-openai-1")
        explode = true
        val failed = assertReceipt<MutationReceipt.Failed>(repo.replaceCredential(staged))
        assertEquals(MutationFailure.ANNOUNCE_FAILED, failed.reason)
        assertTrue(store.commits.isEmpty())
        assertFalse(store.holdsStage(staged))
        assertEquals(listOf(staged), store.discards)
        assertNull(store.leaseIfGeneration(OPENAI_KEY, 1))
    }

    @Test
    fun aReplacementFromInsideAnInvalidationIsBusyAndDiscardsItsStage() {
        val store = FakeCredentialStore()
        val repo = ConnectedStateRepository(store)
        var armed = false
        var nested: MutationReceipt? = null
        lateinit var inner: StageId
        assertReceipt<MutationReceipt.Applied>(
            repo.open(NONE_TARGET, InvalidationTarget {
                if (armed) {
                    armed = false
                    nested = repo.replaceCredential(inner)
                }
                Revocation.NONE
            })
        )
        inner = store.stage(GROK_KEY, "canary-grok-1")
        armed = true
        assertReceipt<MutationReceipt.Applied>(repo.consentToShown())
        assertRefused(MutationRefusal.BUSY, nested)
        assertFalse(store.holdsStage(inner))
        assertTrue(store.commits.isEmpty())
    }

    // Process death model: a new process over the durable part of the store.

    @Test
    fun aProcessDeathAfterTheStageDropsTheStagedValue() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-1"))
        val pending = h.store.stage(YANDEX, "canary-yandex-2")

        val next = Harness(store = h.store.restart())
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), next.repo.snapshot().credential(YANDEX))
        assertFalse(next.store.holdsStage(pending))
        assertNull(next.store.stagedId(YANDEX))
        next.announced.clear()
        val before = next.repo.snapshot()
        assertRefused(MutationRefusal.STAGE_UNKNOWN, next.repo.replaceCredential(pending))
        assertSame(before, next.repo.snapshot())
        assertTrue(next.announced.isEmpty())
        assertTrue(next.store.commits.isEmpty())
        next.scenario.enterForeground()
        assertTrue(next.scenario.loadCatalog() is CatalogResult.Loaded)
        assertEquals("canary-yandex-1", next.transport.sent.last().canary)
    }

    /**
     * YJ-172 inverts the YJ-157 test of the same point. Before YJ-172 the fence was in RAM only and the old key came
     * back after this death (YJ-168 F6). Now the durable floor is written before the fence is published.
     */
    @Test
    fun aProcessDeathBetweenTheFenceAndTheCommitNeverRestoresTheOldValue() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
        var afterDeath: FakeCredentialStore? = null
        // The durable floor is written, the fence is published and announced; the process dies before the commit.
        h.store.onCommit = { _, _ -> if (afterDeath == null) afterDeath = h.store.restart() }
        val doomed = h.store.stage(OPENAI_KEY, "canary-openai-2")
        h.repo.replaceCredential(doomed)
        val durable = afterDeath!!

        val next = Harness(store = durable)
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        // The durable floor is 2 and the value record is 1: the old key is a tombstone, the floor is known.
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), next.repo.snapshot().credential(OPENAI_KEY))
        assertFalse(next.repo.snapshot().floorUnknown(OPENAI_KEY))
        assertNull(durable.stagedId(OPENAI_KEY))
        assertRefused(MutationRefusal.STAGE_UNKNOWN, next.repo.replaceCredential(doomed))
        assertNull(durable.leased(OPENAI_KEY, 1))
        assertNull(durable.leased(OPENAI_KEY, 2))
        // The next replacement continues above the durable floor.
        assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, "canary-openai-3"))
        assertEquals(listOf(OPENAI_KEY to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 3)), durable.commits)
        assertEquals("canary-openai-3", durable.leased(OPENAI_KEY, 3))
        assertNull(durable.leased(OPENAI_KEY, 1))
    }

    @Test
    fun aProcessDeathAfterTheCommitRestoresTheNewValueAndNoStage() {
        val h = Harness()
        val staged = h.store.stage(GEMINI_KEY, "canary-gemini-1")
        assertReceipt<MutationReceipt.Applied>(h.repo.replaceCredential(staged))

        val next = Harness(store = h.store.restart())
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), next.repo.snapshot().credential(GEMINI_KEY))
        assertEquals("canary-gemini-1", next.store.leased(GEMINI_KEY, 1))
        assertNull(next.store.stagedId(GEMINI_KEY))
        assertRefused(MutationRefusal.STAGE_UNKNOWN, next.repo.replaceCredential(staged))
        assertReceipt<MutationReceipt.Applied>(next.replace(GEMINI_KEY, "canary-gemini-2"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 2), next.repo.snapshot().credential(GEMINI_KEY))
    }

    @Test
    fun aProcessDeathAfterAFailedCommitKeepsTheTombstoneAndNeverTheOldValue() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
        h.store.commitFails = true
        assertReceipt<MutationReceipt.Failed>(h.replace(OPENAI_KEY, "canary-openai-2"))
        assertNull(h.store.stagedId(OPENAI_KEY))

        val next = Harness(store = h.store.restart())
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        val s = next.repo.snapshot()
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(OPENAI_KEY))
        assertFalse(s.floorUnknown(OPENAI_KEY))
        assertNull(next.store.leased(OPENAI_KEY, 1))
        assertNull(next.store.leased(OPENAI_KEY, 2))
        assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, "canary-openai-3"))
        assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 3), next.repo.snapshot().credential(OPENAI_KEY))
    }

    @Test
    fun aRemovalSurvivesARestartAsATombstoneAndGenerationsStayMonotonic() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replace(GROK_KEY, "canary-grok-1"))
        assertReceipt<MutationReceipt.Applied>(h.repo.removeCredential(GROK_KEY))

        val next = Harness(store = h.store.restart())
        assertEquals(CredentialState(CredentialStatus.MISSING, 2), next.repo.snapshot().credential(GROK_KEY))
        assertNull(next.store.leased(GROK_KEY, 1))
        assertReceipt<MutationReceipt.Applied>(next.replace(GROK_KEY, "canary-grok-3"))
        val generations = (h.store.commits + next.store.commits).filter { it.first == GROK_KEY }.map { it.second.generation }
        assertEquals(listOf(1L, 2L, 3L), generations)
    }

    // Privacy of the new types.

    @Test
    fun noCanaryReachesAStageIdAPromptOrAReceiptOfTheNewPaths() {
        val h = Harness(mapOf(GEMINI_KEY to CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, -1)))
        val texts = mutableListOf<String>()
        val refused = h.store.stage(GEMINI_KEY, "canary-gemini-1")
        texts += refused.toString()
        texts += h.repo.replaceCredential(refused).toString()
        texts += h.repo.recoverCredentialFloor(GEMINI_KEY).toString()
        val stale = h.repo.snapshot().aiConsentPrompt()
        h.repo.selectAiModel(AiProvider.GROK, null)
        texts += stale.toString()
        texts += h.repo.grantAiConsent(stale).toString()
        texts += h.repo.replaceCredential(StageId(OPENAI_KEY, 1)).toString()
        texts += h.repo.snapshot().toString()
        texts += h.store.discards.toString()
        for (text in texts) assertFalse(text, text.contains("canary"))
    }
}
