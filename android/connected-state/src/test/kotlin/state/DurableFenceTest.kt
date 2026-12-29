package local.yajarvis.connected.state

import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.Revocation
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioRefusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * YJ-172 (F6 of YJ-111, open in YJ-168): the durable floor is written before any publication, and a process death
 * at each point of a replacement, a removal and a rejection never brings an older value back. Also C2 review L1
 * (discard after a JVM error). Pure JVM over [FakeCredentialStore], synthetic canaries only, no sleep.
 */
class DurableFenceTest {

    private fun FakeCredentialStore.leased(slot: CredentialSlot, generation: Long): String? =
        leaseIfGeneration(slot, generation)?.use { it.reveal() }

    /** The three kinds of change that move a configured slot to a new generation. */
    private enum class Change { REPLACE, REMOVE, REJECT }

    private fun Harness.perform(change: Change, slot: CredentialSlot, sent: Long, canary: String): MutationReceipt =
        when (change) {
            Change.REPLACE -> replace(slot, canary)
            Change.REMOVE -> repo.removeCredential(slot)
            Change.REJECT -> repo.rejectCredential(slot, sent)
        }

    private fun Change.target(generation: Long): CredentialState = when (this) {
        Change.REPLACE -> CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, generation)
        Change.REMOVE -> CredentialState(CredentialStatus.MISSING, generation)
        Change.REJECT -> CredentialState(CredentialStatus.REJECTED, generation)
    }

    // Order: durable floor, then publication.

    @Test
    fun theDurableFloorIsWrittenBeforeTheFirstPublicationOfEachChange() {
        for (change in Change.entries) {
            val store = FakeCredentialStore()
            val repo = ConnectedStateRepository(store)
            // At each announcement: the published state of the slot, the number of reservations and of commits.
            val seen = mutableListOf<Triple<CredentialState, Int, Int>>()
            assertReceipt<MutationReceipt.Applied>(
                repo.open(NONE_TARGET, InvalidationTarget {
                    seen += Triple(repo.snapshot().credential(OPENAI_KEY), store.fences.size, store.commits.size)
                    Revocation.NONE
                })
            )
            assertReceipt<MutationReceipt.Applied>(repo.replaceCredential(store.stage(OPENAI_KEY, "canary-openai-1")))
            seen.clear()
            store.fences.clear()
            store.commits.clear()
            // Inside the reservation, nothing of the change is published yet.
            var atFence: CredentialState? = null
            store.onFence = { slot, _ -> atFence = repo.snapshot().credential(slot) }

            val receipt = when (change) {
                Change.REPLACE -> repo.replaceCredential(store.stage(OPENAI_KEY, "canary-openai-2"))
                Change.REMOVE -> repo.removeCredential(OPENAI_KEY)
                Change.REJECT -> repo.rejectCredential(OPENAI_KEY, 1)
            }
            assertReceipt<MutationReceipt.Applied>(receipt)
            assertEquals("$change", CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), atFence)
            assertEquals("$change", listOf(OPENAI_KEY to 2L), store.fences)
            assertEquals("$change", 2, seen.size)
            // First announcement: the fence, after the durable floor and before the commit.
            assertEquals("$change", Triple(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), 1, 0), seen[0])
            // Second announcement: the new status, after the commit.
            assertEquals("$change", Triple(change.target(2), 1, 1), seen[1])
        }
    }

    // Process death at each point.

    @Test
    fun aProcessDeathBeforeTheFloorIsDurableKeepsTheOldValueBecauseNothingWasAcknowledged() {
        for (change in Change.entries) {
            val h = Harness()
            assertReceipt<MutationReceipt.Applied>(h.replace(GEMINI_KEY, "canary-gemini-1"))
            var afterDeath: FakeCredentialStore? = null
            // The process dies at the start of the reservation: the floor record is not written.
            h.store.onFence = { _, _ -> if (afterDeath == null) afterDeath = h.store.restart() }
            h.perform(change, GEMINI_KEY, 1, "canary-gemini-2")

            val next = Harness(store = afterDeath!!)
            assertReceipt<MutationReceipt.Applied>(next.openReceipt)
            assertEquals("$change", CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), next.repo.snapshot().credential(GEMINI_KEY))
            assertEquals("$change", "canary-gemini-1", next.store.leased(GEMINI_KEY, 1))
            assertNull("$change", next.store.stagedId(GEMINI_KEY))
        }
    }

    @Test
    fun aProcessDeathAfterTheDurableFloorNeverRestoresTheOldValueForEachChange() {
        for (change in Change.entries) {
            val h = Harness()
            assertReceipt<MutationReceipt.Applied>(h.replace(GROK_KEY, "canary-grok-1"))
            var afterDeath: FakeCredentialStore? = null
            // The floor is durable and the fence is announced; the process dies before the commit.
            h.store.onCommit = { _, _ -> if (afterDeath == null) afterDeath = h.store.restart() }
            h.perform(change, GROK_KEY, 1, "canary-grok-2")

            val durable = afterDeath!!
            val next = Harness(store = durable)
            assertReceipt<MutationReceipt.Applied>(next.openReceipt)
            val s = next.repo.snapshot()
            assertEquals("$change", CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(GROK_KEY))
            assertFalse("$change", s.floorUnknown(GROK_KEY))
            assertNull("$change", durable.leased(GROK_KEY, 1))
            assertNull("$change", durable.leased(GROK_KEY, 2))
            // A rejection of the old generation after the restart is stale; a new value continues above the floor.
            assertRefused(MutationRefusal.STALE_GENERATION, next.repo.rejectCredential(GROK_KEY, 1))
            assertReceipt<MutationReceipt.Applied>(next.replace(GROK_KEY, "canary-grok-3"))
            assertEquals("$change", "canary-grok-3", durable.leased(GROK_KEY, 3))
            assertNull("$change", durable.leased(GROK_KEY, 1))
        }
    }

    @Test
    fun aProcessDeathAfterTheCommitKeepsTheNewStateForEachChange() {
        for (change in Change.entries) {
            val h = Harness()
            assertReceipt<MutationReceipt.Applied>(h.replaceYandex("canary-yandex-1"))
            // The process dies at the second announcement, after the commit.
            assertReceipt<MutationReceipt.Applied>(h.perform(change, YANDEX, 1, "canary-yandex-2"))
            val durable = h.store.restart()
            val next = Harness(store = durable)
            assertEquals("$change", change.target(2), next.repo.snapshot().credential(YANDEX))
            assertNull("$change", durable.leased(YANDEX, 1))
            assertEquals("$change", if (change == Change.REPLACE) "canary-yandex-2" else null, durable.leased(YANDEX, 2))
        }
    }

    @Test
    fun aRemovalWhoseCommitFailsStaysATombstoneAfterARestart() {
        val h = Harness()
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
        h.store.commitThrows = true
        val failed = assertReceipt<MutationReceipt.Failed>(h.repo.removeCredential(OPENAI_KEY))
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, failed.reason)
        assertNull(h.store.leased(OPENAI_KEY, 1))
        // The fake keeps the old value record, as a real failed write can; the durable floor alone hides it.
        val next = Harness(store = h.store.restart())
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), next.repo.snapshot().credential(OPENAI_KEY))
        assertNull(next.store.leased(OPENAI_KEY, 1))
        assertReceipt<MutationReceipt.Applied>(next.repo.removeCredential(OPENAI_KEY))
        assertEquals(CredentialState(CredentialStatus.MISSING, 3), next.repo.snapshot().credential(OPENAI_KEY))
    }

    @Test
    fun aRejectionWhoseCommitFailsNeverSendsTheRejectedTokenAgainAfterARestart() {
        val h = Harness()
        val approval = h.approvedLaunch()
        h.store.commitFails = true
        assertReceipt<MutationReceipt.Failed>(h.repo.rejectCredential(YANDEX, 1))
        assertRefusedOutcome(ScenarioRefusal.STORAGE_UNAVAILABLE, h.scenario.launch(approval))
        val next = Harness(store = h.store.restart())
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), next.repo.snapshot().credential(YANDEX))
        next.scenario.enterForeground()
        val catalog = next.scenario.loadCatalog()
        assertTrue("unexpected result $catalog", catalog is CatalogResult.Refused)
        assertTrue(next.transport.sent.isEmpty())
        assertTrue(h.transport.sent.isEmpty())
    }

    // A reservation that is not written.

    @Test
    fun aFloorThatIsNotWrittenChangesNothingAndTheOldValueStaysUsable() {
        for (change in Change.entries) {
            val h = Harness()
            assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
            h.store.fenceResult = FloorReservation.NOT_WRITTEN
            h.announced.clear()
            val before = h.repo.snapshot()
            val staged = if (change == Change.REPLACE) h.store.stage(OPENAI_KEY, "canary-openai-x") else null

            val receipt = if (staged != null) h.repo.replaceCredential(staged) else h.perform(change, OPENAI_KEY, 1, "")
            assertRefused(MutationRefusal.FENCE_NOT_WRITTEN, receipt)
            assertSame("$change", before, h.repo.snapshot())
            assertTrue("$change", h.announced.isEmpty())
            assertEquals("$change", 1, h.store.commits.size)
            assertEquals("$change", "canary-openai-1", h.store.leased(OPENAI_KEY, 1))
            if (staged != null) assertFalse(h.store.holdsStage(staged))

            // A later attempt may try again. The generation 2 was never published, so it is still unused.
            h.store.fenceResult = null
            assertReceipt<MutationReceipt.Applied>(h.perform(change, OPENAI_KEY, 1, "canary-openai-2"))
            assertEquals("$change", change.target(2), h.repo.snapshot().credential(OPENAI_KEY))
            assertNull("$change", h.store.leased(OPENAI_KEY, 1))
        }
    }

    // An uncertain reservation.

    @Test
    fun anUncertainFloorFailsClosedAndThisProcessNeverWritesTheSlotAgain() {
        for (change in Change.entries) {
            val h = Harness()
            assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
            h.store.fenceResult = FloorReservation.UNCERTAIN
            h.announced.clear()

            val failed = assertReceipt<MutationReceipt.Failed>(h.perform(change, OPENAI_KEY, 1, "canary-openai-2"))
            assertEquals("$change", MutationFailure.FENCE_UNCERTAIN, failed.reason)
            assertEquals("$change", Revocation.NONE, failed.revocation)
            // Published fail-closed and announced: unavailable at the new generation, floor unknown.
            assertEquals("$change", listOf("ai"), h.announced)
            val s = h.repo.snapshot()
            assertEquals("$change", failed.version, s.version)
            assertTrue("$change", s.open)
            assertEquals("$change", CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(OPENAI_KEY))
            assertTrue("$change", s.floorUnknown(OPENAI_KEY))
            assertTrue("$change", h.store.commits.size == 1)
            assertNull("$change", h.store.leased(OPENAI_KEY, 1))
            assertNull("$change", h.store.stagedId(OPENAI_KEY))

            // No runtime retry of the uncertain slot, and no recovery by a read.
            h.store.fenceResult = null
            h.store.provenFloors[OPENAI_KEY] = 2
            h.announced.clear()
            val after = h.repo.snapshot()
            val retry = h.store.stage(OPENAI_KEY, "canary-openai-3")
            assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.replaceCredential(retry))
            assertFalse(h.store.holdsStage(retry))
            assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.removeCredential(OPENAI_KEY))
            assertRefused(MutationRefusal.STALE_GENERATION, h.repo.rejectCredential(OPENAI_KEY, 1))
            assertRefused(MutationRefusal.STORAGE_UNAVAILABLE, h.repo.rejectCredential(OPENAI_KEY, 2))
            assertRefused(MutationRefusal.FLOOR_UNKNOWN, h.repo.recoverCredentialFloor(OPENAI_KEY))
            assertTrue("$change", h.store.proofRequests.isEmpty())
            assertSame("$change", after, h.repo.snapshot())
            assertTrue("$change", h.announced.isEmpty())
            assertEquals("$change", listOf(OPENAI_KEY to 2L), h.store.fences.filter { it.second == 2L })
            // The other slots keep their policy.
            assertReceipt<MutationReceipt.Applied>(h.replace(GEMINI_KEY, "canary-gemini-1"))
        }
    }

    @Test
    fun afterAnUncertainFloorTheRestartDecidesBetweenTheOldValueAndATombstone() {
        for (lands in listOf(true, false)) {
            val h = Harness()
            assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-1"))
            h.store.fenceResult = FloorReservation.UNCERTAIN
            h.store.uncertainFenceLands = lands
            assertReceipt<MutationReceipt.Failed>(h.replace(OPENAI_KEY, "canary-openai-2"))

            val next = Harness(store = h.store.restart())
            assertReceipt<MutationReceipt.Applied>(next.openReceipt)
            val s = next.repo.snapshot()
            assertFalse("lands=$lands", s.floorUnknown(OPENAI_KEY))
            if (lands) {
                // The floor reached the disk: the old key is a tombstone.
                assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(OPENAI_KEY))
                assertNull(next.store.leased(OPENAI_KEY, 1))
            } else {
                // No floor and no change was acknowledged: the old key is kept, and the new one was never written.
                assertEquals(CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1), s.credential(OPENAI_KEY))
                assertEquals("canary-openai-1", next.store.leased(OPENAI_KEY, 1))
            }
            assertNull("lands=$lands", next.store.leased(OPENAI_KEY, 2))
            // The new process may write again, above the durable floor.
            assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, "canary-openai-3"))
            val generation = next.repo.snapshot().credential(OPENAI_KEY).generation
            assertEquals("lands=$lands", if (lands) 3L else 2L, generation)
            assertEquals("lands=$lands", "canary-openai-3", next.store.leased(OPENAI_KEY, generation))
        }
    }

    @Test
    fun aThrownReservationCountsAsUncertainAndRevokesAnApprovedLaunch() {
        val h = Harness()
        val approval = h.approvedLaunch()
        h.store.fenceThrows = true
        val failed = assertReceipt<MutationReceipt.Failed>(h.repo.removeCredential(YANDEX))
        assertEquals(MutationFailure.FENCE_UNCERTAIN, failed.reason)
        assertEquals(listOf("scenario"), h.announced)
        val s = h.repo.snapshot()
        assertEquals(CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, 2), s.credential(YANDEX))
        assertTrue(s.allowlist.bindings.isEmpty())
        assertTrue(s.floorUnknown(YANDEX))
        val outcome = h.scenario.launch(approval)
        assertTrue("unexpected outcome $outcome", outcome is ScenarioOutcome.Refused)
        assertTrue(h.transport.sent.isEmpty())
        assertNull(h.store.leased(YANDEX, 1))
    }

    // C2 review L1: a JVM error inside the write still discards the stage.

    @Test
    fun aJvmErrorInsideTheCommitStillDiscardsTheStage() {
        val h = Harness()
        h.store.onCommit = { _, _ -> throw LinkageError("synthetic") }
        val staged = h.store.stage(OPENAI_KEY, "canary-openai-1")
        try {
            h.repo.replaceCredential(staged)
            fail("the error must leave the write")
        } catch (_: LinkageError) {
            // Expected: the repository catches exceptions only.
        }
        assertFalse(h.store.holdsStage(staged))
        assertEquals(listOf(staged), h.store.discards)
        assertNull(h.store.leased(OPENAI_KEY, 1))
        // The writer is not left busy.
        h.store.onCommit = null
        assertReceipt<MutationReceipt.Applied>(h.replace(OPENAI_KEY, "canary-openai-2"))
    }

    @Test
    fun noCanaryReachesAReceiptOrASnapshotOfTheFencePaths() {
        val h = Harness()
        val texts = mutableListOf<String>()
        texts += h.replace(OPENAI_KEY, "canary-openai-1").toString()
        h.store.fenceResult = FloorReservation.NOT_WRITTEN
        texts += h.replace(OPENAI_KEY, "canary-openai-2").toString()
        h.store.fenceResult = FloorReservation.UNCERTAIN
        texts += h.replace(OPENAI_KEY, "canary-openai-3").toString()
        texts += h.repo.snapshot().toString()
        texts += FloorReservation.entries.toString()
        for (text in texts) assertFalse(text, text.contains("canary"))
    }
}
