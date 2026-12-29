package local.yajarvis.credential.vault

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.connected.state.ConnectedStateRepository
import local.yajarvis.connected.state.FloorReservation
import local.yajarvis.connected.state.InvalidationTarget
import local.yajarvis.connected.state.MutationFailure
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.connected.state.MutationRefusal
import local.yajarvis.connected.state.StageId
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.Revocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * YJ-185: runtime readiness of the vault before C7 (YJ-180 M1, M2, M3 and L1). Synthetic canaries only; the ciphers
 * are test doubles, not the platform key store. Threads only in the barrier tests, with timeouts and no sleep.
 *
 * - M1: a second vault over the same storage never leases a value that another vault fenced, and never lowers a
 *   floor. The engine refuses a second vault over one files instance.
 * - M2: one key for each slot and generation; a key is deleted only after a durable floor, never reused; an old
 *   ciphertext never opens with a new key; a rollback of the records does not bring a deleted key back.
 * - M3: each stage and lease path erases its bytes; two-thread interleaves with barriers; each set-up step crashes.
 * - L1: a call for one slot erases the expired stages of all slots.
 */
class VaultReadinessTest {

    private fun state(status: CredentialStatus, generation: Long) = CredentialState(status, generation)

    private fun fence(disk: SimulatedDisk, slot: CredentialSlot): Long? =
        disk.peek(VaultFormat.fenceName(slot))?.let { VaultFormat.decodeFence(slot, it) }

    private fun envelope(disk: SimulatedDisk, slot: CredentialSlot): Envelope? =
        disk.peek(VaultFormat.valueName(slot))?.let { VaultFormat.decodeValue(slot, it) }

    private fun toy(p: VaultProcess) = p.cipher as ToyCipher

    /** A vault and an open repository over [files], as a second composition in the same process would make. */
    private fun secondComposition(p: VaultProcess, files: DurableFiles): Pair<CredentialVault, ConnectedStateRepository> {
        val vault = CredentialVault(files, p.cipher, p.clock, 7_000_000L)
        val repo = ConnectedStateRepository(vault)
        assertReceipt<MutationReceipt.Applied>(repo.open(InvalidationTarget { Revocation.NONE }, InvalidationTarget { Revocation.NONE }))
        return vault to repo
    }

    // M1: a second vault.

    @Test
    fun aSecondVaultOverTheSameFilesInstanceIsRefused() {
        val p = VaultProcess()
        try {
            CredentialVault(p.disk, p.cipher, p.clock, 3_000_000L)
            fail("a second vault over the same files")
        } catch (_: IllegalStateException) {
            // Expected.
        }
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        assertEquals(OLD, p.vault.leased(OPENAI_KEY, 1))
    }

    @Test
    fun aSecondVaultNeverLeasesAValueThatTheFirstOneFencedEvenWhenTheRecordAndTheKeyAreStillThere() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        val (stale, staleRepo) = secondComposition(p, sameStorage(p.disk))
        assertEquals(OLD, stale.leased(OPENAI_KEY, 1))

        // The first vault fences generation 2. The commit fails and the key deletion fails, so the value record of
        // generation 1 and its key stay: only the fence record tells the stale vault about the change.
        cipher.sealThrows = true
        cipher.destroyThrows = true
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, assertReceipt<MutationReceipt.Failed>(p.replace(OPENAI_KEY, NEW)).reason)
        cipher.sealThrows = false
        cipher.destroyThrows = false
        assertTrue(cipher.hasKey(OPENAI_KEY, 1))
        assertEquals(1L, envelope(p.disk, OPENAI_KEY)!!.generation)
        assertEquals(2L, fence(p.disk, OPENAI_KEY))

        // The authoritative floor: no lease, and the stale vault fails the slot closed.
        assertNull(stale.leased(OPENAI_KEY, 1))
        assertNull(stale.stage(OPENAI_KEY, "canary-stale".toCharArray()))
        val failed = assertReceipt<MutationReceipt.Failed>(staleRepo.removeCredential(OPENAI_KEY))
        assertEquals(MutationFailure.FENCE_UNCERTAIN, failed.reason)
        assertTrue(staleRepo.snapshot().floorUnknown(OPENAI_KEY))
        assertEquals(2L, fence(p.disk, OPENAI_KEY))
        // The first vault continues above its floor.
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEWEST))
        assertEquals(NEWEST, p.vault.leased(OPENAI_KEY, 3))
        assertNull(stale.leased(OPENAI_KEY, 3))
    }

    @Test
    fun aStaleVaultNeverLowersAFloorThatAnotherVaultRaised() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        val (stale, staleRepo) = secondComposition(p, sameStorage(p.disk))
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        assertReceipt<MutationReceipt.Applied>(p.repo.removeCredential(OPENAI_KEY))
        assertEquals(3L, fence(p.disk, OPENAI_KEY))
        p.disk.steps.clear()
        // Without the read of the fence record, this change would write floor 2 over floor 3.
        val failed = assertReceipt<MutationReceipt.Failed>(staleRepo.rejectCredential(OPENAI_KEY, 1))
        assertEquals(MutationFailure.FENCE_UNCERTAIN, failed.reason)
        assertTrue(p.disk.steps.isEmpty())
        assertEquals(3L, fence(p.disk, OPENAI_KEY))
        assertEquals(FloorReservation.UNCERTAIN, stale.reserveFloor(OPENAI_KEY, 4))
        assertNull(stale.provenFloor(OPENAI_KEY))
        assertNull(stale.leased(OPENAI_KEY, 1))
        // The check is for each slot: another slot of the stale vault still works on its own floor.
        assertReceipt<MutationReceipt.Applied>(staleRepo.replaceCredential(checkNotNull(stale.stage(GEMINI_KEY, "canary-gemini-1".toCharArray()))))
        assertEquals("canary-gemini-1", stale.leased(GEMINI_KEY, 1))
    }

    @Test
    fun aFenceRecordThatWentBackFailsTheSlotClosed() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        p.disk.put(VaultFormat.fenceName(OPENAI_KEY), VaultFormat.encodeFence(OPENAI_KEY, 1))
        assertNull(p.vault.leased(OPENAI_KEY, 2))
        assertNull(p.vault.stage(OPENAI_KEY, "canary-after".toCharArray()))
        p.disk.steps.clear()
        assertEquals(MutationFailure.FENCE_UNCERTAIN, assertReceipt<MutationReceipt.Failed>(p.repo.removeCredential(OPENAI_KEY)).reason)
        assertTrue(p.repo.snapshot().floorUnknown(OPENAI_KEY))
        assertTrue(p.disk.steps.isEmpty())
        // A missing fence record is a contradiction too.
        assertReceipt<MutationReceipt.Applied>(p.replace(GEMINI_KEY, "canary-gemini-1"))
        p.disk.damage(VaultFormat.fenceName(GEMINI_KEY)) { null }
        assertNull(p.vault.leased(GEMINI_KEY, 1))
        assertEquals(MutationFailure.FENCE_UNCERTAIN, assertReceipt<MutationReceipt.Failed>(p.repo.removeCredential(GEMINI_KEY)).reason)
    }

    @Test
    fun aFenceRecordThatCannotBeReadNowGivesNoLeaseAndNoWriteButDoesNotBlockTheSlot() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        p.disk.unreadable += VaultFormat.fenceName(OPENAI_KEY)
        p.disk.steps.clear()
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertRefused(MutationRefusal.FENCE_NOT_WRITTEN, p.repo.removeCredential(OPENAI_KEY))
        assertTrue(p.disk.steps.isEmpty())
        p.disk.unreadable.clear()
        assertEquals(OLD, p.vault.leased(OPENAI_KEY, 1))
        assertReceipt<MutationReceipt.Applied>(p.repo.removeCredential(OPENAI_KEY))
    }

    // M2: keys.

    @Test
    fun eachValueGetsItsOwnKeyAndEachChangeDeletesTheOlderKeysAfterItsDurableFloor() {
        val p = VaultProcess()
        val cipher = toy(p)
        cipher.onDestroy = { slot, bound -> assertKeyDeletionIsSafe("onDestroy", p.disk, cipher, slot, bound) }
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        assertEquals(listOf(1L), cipher.keyGenerations(OPENAI_KEY))
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        assertEquals(listOf(2L), cipher.keyGenerations(OPENAI_KEY))
        assertReceipt<MutationReceipt.Applied>(p.repo.rejectCredential(OPENAI_KEY, 2))
        assertTrue(cipher.keyGenerations(OPENAI_KEY).isEmpty())
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEWEST))
        assertEquals(listOf(4L), cipher.keyGenerations(OPENAI_KEY))
        assertReceipt<MutationReceipt.Applied>(p.repo.removeCredential(OPENAI_KEY))
        assertTrue(cipher.keyGenerations(OPENAI_KEY).isEmpty())
        // The order: the fence of g, then the deletion below g; a tombstone at g, then the deletion of g.
        assertEquals(
            listOf(OPENAI_KEY to 1L, OPENAI_KEY to 2L, OPENAI_KEY to 3L, OPENAI_KEY to 4L, OPENAI_KEY to 4L, OPENAI_KEY to 5L, OPENAI_KEY to 6L),
            cipher.destroyed
        )
        // Keys of other slots are never touched.
        assertReceipt<MutationReceipt.Applied>(p.replace(GEMINI_KEY, "canary-gemini-1"))
        assertReceipt<MutationReceipt.Applied>(p.replace(GROK_KEY, "canary-grok-1"))
        assertReceipt<MutationReceipt.Applied>(p.replace(GROK_KEY, "canary-grok-2"))
        assertEquals(listOf(1L), cipher.keyGenerations(GEMINI_KEY))
        assertEquals("canary-gemini-1", p.vault.leased(GEMINI_KEY, 1))
    }

    @Test
    fun anOldCiphertextNeverOpensWithTheNewKeyAndANewOneNeverWithTheOldKey() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        val oldBytes = p.disk.peek(VaultFormat.valueName(OPENAI_KEY))!!
        val old = VaultFormat.decodeValue(OPENAI_KEY, oldBytes)!!
        // Keep the old key, to show that the keys differ (not only that the old one is gone).
        cipher.destroyThrows = true
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        cipher.destroyThrows = false
        assertTrue(cipher.hasKey(OPENAI_KEY, 1) && cipher.hasKey(OPENAI_KEY, 2))
        val new = envelope(p.disk, OPENAI_KEY)!!
        assertNull(cipher.open(OPENAI_KEY, 2, old.header, old.iv, old.body))
        assertNull(cipher.open(OPENAI_KEY, 1, new.header, new.iv, new.body))
        // The same header and nonce under the new key fail too: the key itself differs.
        assertNull(cipher.open(OPENAI_KEY, 2, new.header, old.iv, old.body))
        // The old record put back is never leased, at either generation.
        p.disk.put(VaultFormat.valueName(OPENAI_KEY), oldBytes)
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertNull(p.vault.leased(OPENAI_KEY, 2))
        // The next durable floor deletes both keys below it.
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEWEST))
        assertEquals(listOf(3L), cipher.keyGenerations(OPENAI_KEY))
    }

    @Test
    fun aRollbackOfBothRecordsToAnOlderSnapshotFindsNoKey() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        val snapshot = p.disk.afterPowerLoss()
        assertReceipt<MutationReceipt.Applied>(p.repo.removeCredential(OPENAI_KEY))
        // The records alone cannot show the rollback; the deleted key of generation 1 can.
        val rolledBack = VaultProcess(snapshot, p.cipher)
        assertEquals(state(CredentialStatus.CONFIGURED_UNVERIFIED, 1), rolledBack.repo.snapshot().credential(OPENAI_KEY))
        assertNull(rolledBack.vault.leased(OPENAI_KEY, 1))
    }

    @Test
    fun aReservationAllowsOneCommitAttemptAndNoKeyIsEverMadeTwice() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertEquals(FloorReservation.DURABLE, p.vault.reserveFloor(OPENAI_KEY, 1))
        cipher.sealThrows = true
        assertFalse(p.vault.commitStaged(p.stage(OPENAI_KEY, "canary-a"), 1))
        cipher.sealThrows = false
        // The reservation is used: no second seal at generation 1, and no tombstone at it either.
        assertFalse(p.vault.commitStaged(p.stage(OPENAI_KEY, "canary-b"), 1))
        assertFalse(p.vault.commit(OPENAI_KEY, state(CredentialStatus.MISSING, 1)))
        assertEquals(0, cipher.seals)
        // A key that already exists for a generation is never used: seal refuses it, the commit fails, and the key
        // goes, because no record uses it.
        assertEquals(FloorReservation.DURABLE, p.vault.reserveFloor(OPENAI_KEY, 2))
        cipher.seal(OPENAI_KEY, 2, ByteArray(VaultFormat.HEADER_BYTES), ByteArray(1) { 0x41 })
        assertFalse(p.vault.commitStaged(p.stage(OPENAI_KEY, "canary-c"), 2))
        assertFalse(cipher.hasKey(OPENAI_KEY, 2))
        assertEquals(FloorReservation.DURABLE, p.vault.reserveFloor(OPENAI_KEY, 3))
        assertTrue(p.vault.commitStaged(p.stage(OPENAI_KEY, "canary-d"), 3))
        assertEquals("canary-d", p.vault.leased(OPENAI_KEY, 3))
        assertEquals(listOf(3L), cipher.keyGenerations(OPENAI_KEY))
    }

    @Test
    fun aCommitThatCertainlyWroteNothingDeletesItsKeyAndAnUncertainOneKeepsIt() {
        // Certainly not written: the temporary record fails.
        val a = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(a.replace(OPENAI_KEY, OLD))
        a.disk.onStep = { name, step -> if (name == "slot2.value" && step == SimulatedDisk.Step.WRITE_TEMP) SimulatedDisk.Fault.FAILS else null }
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, assertReceipt<MutationReceipt.Failed>(a.replace(OPENAI_KEY, NEW)).reason)
        assertTrue(toy(a).keyGenerations(OPENAI_KEY).isEmpty())

        // Uncertain: the rename happens, then fails. The new record can be visible after a restart, so its key stays.
        val b = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(b.replace(OPENAI_KEY, OLD))
        b.disk.onStep = { name, step ->
            if (name == "slot2.value" && step == SimulatedDisk.Step.RENAME) SimulatedDisk.Fault.FAILS_AFTER_EFFECT else null
        }
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, assertReceipt<MutationReceipt.Failed>(b.replace(OPENAI_KEY, NEW)).reason)
        assertEquals(listOf(2L), toy(b).keyGenerations(OPENAI_KEY))
        assertNull(b.vault.leased(OPENAI_KEY, 2))
        val afterDeath = b.afterProcessDeath()
        val afterPowerLoss = b.afterPowerLoss()
        assertEquals(NEW, afterDeath.vault.leased(OPENAI_KEY, 2))
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 2), afterPowerLoss.repo.snapshot().credential(OPENAI_KEY))
        assertNull(afterPowerLoss.vault.leased(OPENAI_KEY, 1))
    }

    @Test
    fun anUncertainFenceDeletesNoKeyAndAFailedDeletionIsRepeatedByTheNextChange() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        cipher.destroyed.clear()
        p.disk.onStep = { name, step -> if (name == "slot2.fence" && step == SimulatedDisk.Step.RENAME) SimulatedDisk.Fault.FAILS else null }
        assertEquals(MutationFailure.FENCE_UNCERTAIN, assertReceipt<MutationReceipt.Failed>(p.repo.removeCredential(OPENAI_KEY)).reason)
        assertTrue(cipher.destroyed.isEmpty())
        // The fence did not reach the disk: the next process uses the old value with its old key.
        val next = p.afterPowerLoss()
        assertEquals(OLD, next.vault.leased(OPENAI_KEY, 1))

        // A deletion that fails does not fail the change; the next durable floor deletes the key.
        cipher.destroyThrows = true
        assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, NEW))
        assertEquals(listOf(1L, 2L), cipher.keyGenerations(OPENAI_KEY))
        assertNull(next.vault.leased(OPENAI_KEY, 1))
        cipher.destroyThrows = false
        assertReceipt<MutationReceipt.Applied>(next.repo.removeCredential(OPENAI_KEY))
        assertTrue(cipher.keyGenerations(OPENAI_KEY).isEmpty())
    }

    @Test
    fun aProcessDeathAtEachStepDeletesNoKeyBeforeTheDurableFloor() {
        val ops = listOf("replace", "remove", "reject")
        for (op in ops) for (k in 0..CHANGE_STEPS) for (powerLoss in listOf(false, true)) {
            val label = "$op death before step $k, power loss $powerLoss"
            val p = VaultProcess()
            val cipher = toy(p)
            assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
            cipher.destroyed.clear()
            cipher.onDestroy = { slot, bound -> assertKeyDeletionIsSafe(label, p.disk, cipher, slot, bound) }
            var count = 0
            p.disk.onStep = { _, _ -> if (count++ == k) throw SimulatedDisk.ProcessDeath() else null }
            try {
                when (op) {
                    "replace" -> p.replace(OPENAI_KEY, NEW)
                    "remove" -> p.repo.removeCredential(OPENAI_KEY)
                    else -> p.repo.rejectCredential(OPENAI_KEY, 1)
                }
            } catch (_: SimulatedDisk.ProcessDeath) {
                // The process died at step k.
            }
            if (k <= FENCE_SYNC) assertTrue(label, cipher.destroyed.isEmpty()) else assertEquals(label, OPENAI_KEY to 2L, cipher.destroyed.first())
            cipher.onDestroy = null
            val next = if (powerLoss) p.afterPowerLoss() else p.afterProcessDeath()
            val fenceOnDisk = if (powerLoss) k > FENCE_SYNC else k > FENCE_RENAME
            assertEquals(label, if (fenceOnDisk) null else OLD, next.vault.leased(OPENAI_KEY, 1))
            // The next change deletes each older key, also the one of a change that died.
            assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, NEWEST))
            val generation = next.repo.snapshot().credential(OPENAI_KEY).generation
            assertEquals(label, listOf(generation), cipher.keyGenerations(OPENAI_KEY))
            assertEquals(label, NEWEST, next.vault.leased(OPENAI_KEY, generation))
        }
    }

    @Test
    fun aStaleGenerationNeverGetsTheNewValue() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        // A lease taken before the change holds the old value of generation 1 only.
        val early = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        assertNull(p.vault.leaseIfGeneration(OPENAI_KEY, 1))
        assertEquals(1L, early.generation)
        val out = ByteArray(early.length)
        early.consumeInto(out, 0)
        assertEquals(OLD, String(out, Charsets.US_ASCII))
        assertEquals(NEW, p.vault.leased(OPENAI_KEY, 2))
    }

    // M3: erasure.

    @Test
    fun everyStagePathErasesTheStagedBytes() {
        val p = VaultProcess()
        val cipher = toy(p)
        fun staged(slot: CredentialSlot, text: String): Pair<StageId, ByteArray> {
            val id = p.stage(slot, text)
            val bytes = p.stageBuffers.last()
            assertFalse(text, allZero(bytes))
            return id to bytes
        }
        val lifetime = CredentialVault.DEFAULT_STAGE_LIFETIME_MILLIS

        // A commit: seal sees the stage buffer itself, and the vault erases it after the commit.
        val (committed, committedBytes) = staged(OPENAI_KEY, "canary-commit")
        assertReceipt<MutationReceipt.Applied>(p.repo.replaceCredential(committed))
        assertSame(committedBytes, cipher.sealed.last())
        assertTrue(allZero(committedBytes))
        // A new stage of the slot ends the older one.
        val (_, older) = staged(GEMINI_KEY, "canary-older")
        val (_, newer) = staged(GEMINI_KEY, "canary-newer")
        assertTrue(allZero(older))
        // discardStaged and discardAllStages.
        val (discarded, discardedBytes) = staged(GROK_KEY, "canary-discard")
        p.vault.discardStaged(discarded)
        assertTrue(allZero(discardedBytes))
        val (_, all1) = staged(GROK_KEY, "canary-all-1")
        val (_, all2) = staged(YANDEX, "canary-all-2")
        p.vault.discardAllStages()
        assertTrue(allZero(newer) && allZero(all1) && allZero(all2))
        // A commit under another stage ID destroys the held stage.
        val (_, otherId) = staged(OPENAI_KEY, "canary-other-id")
        assertFalse(p.vault.commitStaged(StageId(OPENAI_KEY, 1), 2))
        assertTrue(allZero(otherId))
        // A refused stage ID through the repository: the held stage of the slot stays, the refused one is gone.
        val (_, kept) = staged(OPENAI_KEY, "canary-kept")
        assertRefused(MutationRefusal.STAGE_UNKNOWN, p.repo.replaceCredential(StageId(OPENAI_KEY, 2)))
        assertFalse(allZero(kept))
        p.vault.discardAllStages()
        assertTrue(allZero(kept))
        // Expiry: a call for another slot erases it (YJ-180 L1).
        val (_, expired) = staged(OPENAI_KEY, "canary-expired")
        p.now += lifetime
        assertFalse(p.vault.holdsStage(StageId(GEMINI_KEY, 1)))
        assertTrue(allZero(expired))
        // A seal failure.
        val (sealFails, sealFailsBytes) = staged(OPENAI_KEY, "canary-seal-fails")
        cipher.sealThrows = true
        assertReceipt<MutationReceipt.Failed>(p.repo.replaceCredential(sealFails))
        cipher.sealThrows = false
        assertTrue(allZero(sealFailsBytes))
        // A value write that fails.
        val (writeFails, writeFailsBytes) = staged(OPENAI_KEY, "canary-write-fails")
        p.disk.onStep = { name, step -> if (name == "slot2.value" && step == SimulatedDisk.Step.SYNC_TEMP) SimulatedDisk.Fault.FAILS else null }
        assertReceipt<MutationReceipt.Failed>(p.repo.replaceCredential(writeFails))
        assertTrue(allZero(writeFailsBytes))
        // A stage that ends between the fence and the commit.
        val (late, lateBytes) = staged(OPENAI_KEY, "canary-late")
        p.disk.onStep = { name, step ->
            if (name == "slot2.fence" && step == SimulatedDisk.Step.SYNC_DIR) p.now += lifetime
            null
        }
        assertReceipt<MutationReceipt.Failed>(p.repo.replaceCredential(late))
        assertTrue(allZero(lateBytes))
        // An uncertain fence erases the stage of the slot, and a later stage of that slot is refused and erased.
        val (uncertain, uncertainBytes) = staged(YANDEX, "canary-uncertain")
        p.disk.onStep = { name, step -> if (name == "slot1.fence" && step == SimulatedDisk.Step.RENAME) SimulatedDisk.Fault.FAILS else null }
        assertEquals(MutationFailure.FENCE_UNCERTAIN, assertReceipt<MutationReceipt.Failed>(p.repo.replaceCredential(uncertain)).reason)
        assertTrue(allZero(uncertainBytes))
        p.disk.onStep = null
        val before = p.stageBuffers.size
        assertNull(p.vault.stage(YANDEX, "canary-refused".toCharArray()))
        assertEquals(before + 1, p.stageBuffers.size)
        assertTrue(allZero(p.stageBuffers.last()))
        // Each buffer that the vault ever made is zero now.
        for ((i, bytes) in p.stageBuffers.withIndex()) assertTrue("buffer $i", allZero(bytes))
    }

    @Test
    fun aStageBeforeTheLoadIsErased() {
        val p = VaultProcess(open = false)
        assertNull(p.vault.stage(OPENAI_KEY, "canary-early".toCharArray()))
        assertEquals(1, p.stageBuffers.size)
        assertTrue(allZero(p.stageBuffers.single()))
    }

    @Test
    fun everyLeasePathErasesThePlaintext() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))

        val consumed = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
        val consumedBytes = cipher.plaintexts.last()
        assertFalse(allZero(consumedBytes))
        val out = ByteArray(64)
        consumed.consumeInto(out, 0)
        assertTrue(allZero(consumedBytes))
        out.fill(0)

        val closed = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
        val closedBytes = cipher.plaintexts.last()
        closed.close()
        assertTrue(allZero(closedBytes))
        assertEquals(0, closed.length)

        val noRoom = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
        val noRoomBytes = cipher.plaintexts.last()
        try {
            noRoom.consumeInto(ByteArray(2), 0)
            fail("no room")
        } catch (_: IllegalStateException) {
            // Expected.
        }
        assertTrue(allZero(noRoomBytes))

        val thrown = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
        val thrownBytes = cipher.plaintexts.last()
        try {
            thrown.use { throw IllegalArgumentException("synthetic caller failure") }
        } catch (_: IllegalArgumentException) {
            // Expected: use {} closes the lease on the failure path.
        }
        assertTrue(allZero(thrownBytes))

        // A provider that returns the wrong size: no lease, and the vault erases what it got.
        cipher.openWrongSize = true
        assertNull(p.vault.leaseIfGeneration(OPENAI_KEY, 1))
        cipher.openWrongSize = false
        for ((i, bytes) in cipher.plaintexts.withIndex()) assertTrue("plaintext $i", allZero(bytes))
    }

    // M3: two threads with barriers.

    @Test(timeout = 30_000)
    fun aLeaseOnAnotherThreadWaitsWhileTheFloorIsWrittenAndThenGetsNoOldValue() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        val staged = p.stage(OPENAI_KEY, NEW)
        val inFence = CountDownLatch(1)
        val readerWaited = AtomicBoolean(false)
        val leased = AtomicReference<String?>(UNSET)
        val failure = AtomicReference<Throwable?>(null)
        val reader = Thread {
            try {
                check(inFence.await(10, TimeUnit.SECONDS)) { "no fence" }
                leased.set(p.vault.leased(OPENAI_KEY, 1))
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        p.disk.onStep = { name, step ->
            if (name == "slot2.fence" && step == SimulatedDisk.Step.RENAME) {
                inFence.countDown()
                // The writer holds the vault lock here, in the middle of the floor write.
                readerWaited.set(waitUntilBlocked(reader))
            }
            null
        }
        reader.start()
        val receipt = AtomicReference<MutationReceipt?>(null)
        val writer = Thread { receipt.set(p.repo.replaceCredential(staged)) }
        writer.start()
        writer.join(20_000)
        reader.join(20_000)
        assertNull(failure.get())
        assertTrue("the reader did not wait on the vault lock", readerWaited.get())
        assertNull(leased.get())
        assertReceipt<MutationReceipt.Applied>(receipt.get())
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertEquals(NEW, p.vault.leased(OPENAI_KEY, 2))
    }

    @Test(timeout = 30_000)
    fun aChangeOnAnotherThreadWaitsForALeaseInProgress() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        val staged = p.stage(OPENAI_KEY, NEW)
        val inOpen = CountDownLatch(1)
        val receipt = AtomicReference<MutationReceipt?>(null)
        val writer = Thread {
            if (inOpen.await(10, TimeUnit.SECONDS)) receipt.set(p.repo.replaceCredential(staged))
        }
        val first = AtomicBoolean(true)
        val writerWaited = AtomicBoolean(false)
        cipher.onOpen = {
            if (first.getAndSet(false)) {
                inOpen.countDown()
                // This thread holds the vault lock inside the lease.
                writerWaited.set(waitUntilBlocked(writer))
            }
        }
        writer.start()
        val leased = p.vault.leased(OPENAI_KEY, 1)
        writer.join(20_000)
        cipher.onOpen = null
        assertTrue("the writer did not wait on the vault lock", writerWaited.get())
        // The lease is ordered before the change: it got the old value, and the change then fenced it.
        assertEquals(OLD, leased)
        assertReceipt<MutationReceipt.Applied>(receipt.get())
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertEquals(NEW, p.vault.leased(OPENAI_KEY, 2))
        for (bytes in cipher.plaintexts) assertTrue(allZero(bytes))
    }

    @Test(timeout = 60_000)
    fun racingLeasesAndChangesNeverGiveTheValueOfAnotherGeneration() {
        val p = VaultProcess()
        val rounds = 150
        fun value(g: Int) = "canary-race-$g"
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, value(1)))
        val barrier = CyclicBarrier(2)
        val failures = ConcurrentLinkedQueue<String>()
        val writer = Thread {
            try {
                for (g in 1 until rounds) {
                    val stage = p.stage(OPENAI_KEY, value(g + 1))
                    barrier.await(10, TimeUnit.SECONDS)
                    val receipt = p.repo.replaceCredential(stage)
                    if (receipt !is MutationReceipt.Applied) failures += "round $g: $receipt"
                    barrier.await(10, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                failures += "writer: ${t.javaClass.simpleName}"
            }
        }
        val reader = Thread {
            try {
                for (g in 1 until rounds) {
                    barrier.await(10, TimeUnit.SECONDS)
                    var sawNew = false
                    repeat(4) {
                        val old = p.vault.leased(OPENAI_KEY, g.toLong())
                        if (old != null && (old != value(g) || sawNew)) failures += "round $g: old generation after the new one"
                        val new = p.vault.leased(OPENAI_KEY, g + 1L)
                        if (new != null) {
                            if (new != value(g + 1)) failures += "round $g: another value at the new generation"
                            sawNew = true
                        }
                    }
                    barrier.await(10, TimeUnit.SECONDS)
                    if (p.vault.leased(OPENAI_KEY, g.toLong()) != null) failures += "round $g: old generation after the change"
                }
            } catch (t: Throwable) {
                failures += "reader: ${t.javaClass.simpleName}"
            }
        }
        writer.start()
        reader.start()
        writer.join(50_000)
        reader.join(50_000)
        assertTrue(failures.joinToString(), failures.isEmpty())
        assertEquals(value(rounds), p.vault.leased(OPENAI_KEY, rounds.toLong()))
        assertEquals(listOf(rounds.toLong()), toy(p).keyGenerations(OPENAI_KEY))
    }

    // M3: the set-up.

    @Test
    fun aDeathOrAFaultAtEachSetUpStepNeverLosesAFloor() {
        val setUp = (CredentialSlot.entries.map { VaultFormat.fenceName(it) } + VaultFormat.READY)
            .flatMap { name -> SimulatedDisk.Step.entries.map { name to it } }
        assertEquals(setUp, VaultProcess().disk.steps)
        for (k in setUp.indices) for (death in listOf(true, false)) {
            val label = "${if (death) "death before" else "fault at"} set-up step $k ${setUp[k]}"
            val disk = SimulatedDisk()
            var count = 0
            disk.onStep = { _, _ ->
                if (count++ != k) null else if (death) throw SimulatedDisk.ProcessDeath() else SimulatedDisk.Fault.FAILS
            }
            val first = try {
                VaultProcess(disk)
            } catch (_: SimulatedDisk.ProcessDeath) {
                null
            }
            if (death) {
                assertNull(label, first)
            } else {
                assertEquals(label, MutationFailure.STORAGE_LOAD_FAILED, assertReceipt<MutationReceipt.Failed>(first!!.openReceipt).reason)
            }
            val images = mapOf(
                "process death" to disk.afterProcessDeath(),
                "power loss" to disk.afterPowerLoss(),
                "process death, cache not written" to disk.afterProcessDeathWithCache()
            )
            for ((name, image) in images) {
                val next = VaultProcess(image)
                assertFresh("$label, $name", next)
                // What this set-up made durable survives a later power loss: no floor is lost.
                val later = next.afterPowerLoss()
                assertFresh("$label, $name, then power loss", later)
                assertReceipt<MutationReceipt.Applied>(later.replace(OPENAI_KEY, NEWEST))
                assertEquals("$label, $name", NEWEST, later.vault.leased(OPENAI_KEY, 1))
            }
        }
    }

    private fun assertFresh(label: String, p: VaultProcess) {
        assertReceipt<MutationReceipt.Applied>(p.openReceipt)
        val s = p.repo.snapshot()
        for (slot in CredentialSlot.entries) {
            assertEquals("$label $slot", state(CredentialStatus.MISSING, 0), s.credential(slot))
            assertFalse("$label $slot", s.floorUnknown(slot))
        }
        assertNotNull(label, p.disk.peek(VaultFormat.READY))
    }

    /**
     * The rule for each key that a [SlotCipher.destroyKeysBelow] call deletes: its generation is at most the durable
     * floor, and at the durable floor no record (visible or durable) is a value of that generation.
     */
    private fun assertKeyDeletionIsSafe(label: String, disk: SimulatedDisk, cipher: ToyCipher, slot: CredentialSlot, bound: Long) {
        val durable = disk.afterPowerLoss()
        val floor = fence(durable, slot)
        assertNotNull("$label: no durable floor", floor)
        for (generation in cipher.keyGenerations(slot)) {
            if (generation >= bound) continue
            assertTrue("$label: key $generation above durable floor $floor", generation <= floor!!)
            if (generation < floor) continue
            for (image in listOf(disk, durable)) {
                val value = envelope(image, slot)
                val inUse = value != null && value.status == CredentialStatus.CONFIGURED_UNVERIFIED && value.generation == generation
                assertFalse("$label: key $generation of a value on the disk", inUse)
            }
        }
    }

    /** Polls the state of [thread] until it waits on a monitor. No sleep; a bounded spin with yields. */
    private fun waitUntilBlocked(thread: Thread): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) return true
            Thread.yield()
        }
        return false
    }

    private companion object {
        const val OLD = "canary-openai-old"
        const val NEW = "canary-openai-new"
        const val NEWEST = "canary-openai-newest"
        const val UNSET = "unset"

        /** Fence steps 0..3, value steps 4..7 (see [CrashMatrixTest]). */
        const val FENCE_RENAME = 2
        const val FENCE_SYNC = 3
        const val CHANGE_STEPS = 8
    }
}
