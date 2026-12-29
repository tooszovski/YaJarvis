package local.yajarvis.credential.vault

import local.yajarvis.connected.state.FloorReservation
import local.yajarvis.connected.state.MutationFailure
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.connected.state.MutationRefusal
import local.yajarvis.connected.state.StageId
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * YJ-172: the vault rules over the simulated disk, with the real `ConnectedStateRepository` on top. Synthetic
 * canaries only. No file, no thread, no sleep.
 */
class CredentialVaultTest {

    private fun renames(disk: SimulatedDisk) =
        disk.steps.filter { it.second == SimulatedDisk.Step.RENAME }.map { it.first }

    private fun fence(disk: SimulatedDisk, slot: CredentialSlot): Long? =
        disk.peek(VaultFormat.fenceName(slot))?.let { VaultFormat.decodeFence(slot, it) }

    private fun value(disk: SimulatedDisk, slot: CredentialSlot): Envelope? =
        disk.peek(VaultFormat.valueName(slot))?.let { VaultFormat.decodeValue(slot, it) }

    private fun state(status: CredentialStatus, generation: Long) = CredentialState(status, generation)

    // Set-up and load.

    @Test
    fun aFreshVaultWritesTheFloorRecordsBeforeTheReadyRecordAndHoldsNothing() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.openReceipt)
        for (slot in CredentialSlot.entries) {
            assertEquals(state(CredentialStatus.MISSING, 0), p.repo.snapshot().credential(slot))
            assertFalse(p.repo.snapshot().floorUnknown(slot))
            assertEquals(0L, fence(p.disk, slot))
            assertNull(p.disk.peek(VaultFormat.valueName(slot)))
        }
        assertEquals(listOf("slot1.fence", "slot2.fence", "slot3.fence", "slot4.fence", VaultFormat.READY), renames(p.disk))
        // Each set-up write is durable: a power loss keeps it, and the next process writes nothing at load.
        val next = p.afterPowerLoss()
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        assertTrue(next.disk.steps.isEmpty())
        for (slot in CredentialSlot.entries) assertEquals(state(CredentialStatus.MISSING, 0), next.repo.snapshot().credential(slot))
        // Only the vault names reach the disk.
        assertTrue(VaultFormat.names().containsAll(p.disk.allRecords().keys))
    }

    @Test
    fun aSetUpThatIsNotDurableFailsTheLoadAndTheNextProcessCompletesIt() {
        val disk = SimulatedDisk()
        disk.onStep = { name, step -> if (name == "slot3.fence" && step == SimulatedDisk.Step.SYNC_DIR) SimulatedDisk.Fault.FAILS else null }
        val p = VaultProcess(disk)
        assertEquals(MutationFailure.STORAGE_LOAD_FAILED, assertReceipt<MutationReceipt.Failed>(p.openReceipt).reason)
        assertNull(p.vault.stage(OPENAI_KEY, "canary-openai-1".toCharArray()))
        assertEquals(FloorReservation.NOT_WRITTEN, p.vault.reserveFloor(OPENAI_KEY, 1))
        for (image in listOf(p.afterProcessDeath(), p.afterPowerLoss())) {
            assertReceipt<MutationReceipt.Applied>(image.openReceipt)
            for (slot in CredentialSlot.entries) assertEquals(state(CredentialStatus.MISSING, 0), image.repo.snapshot().credential(slot))
            assertNotNull(image.disk.peek(VaultFormat.READY))
        }
    }

    @Test
    fun anUnreadableReadyRecordMakesTheWholeVaultUnavailable() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        val disk = p.disk.afterPowerLoss().apply { unreadable += VaultFormat.READY }
        val next = VaultProcess(disk, p.cipher)
        assertEquals(MutationFailure.STORAGE_LOAD_FAILED, assertReceipt<MutationReceipt.Failed>(next.openReceipt).reason)
        assertNull(next.vault.leased(OPENAI_KEY, 1))
        assertTrue(next.disk.steps.isEmpty())
    }

    @Test
    fun aRestartReportsEachSlotFromItsFloorAndItsValueRecord() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        assertReceipt<MutationReceipt.Applied>(p.replace(GEMINI_KEY, "canary-gemini-1"))
        assertReceipt<MutationReceipt.Applied>(p.repo.removeCredential(GEMINI_KEY))
        assertReceipt<MutationReceipt.Applied>(p.replace(GROK_KEY, "canary-grok-1"))
        assertReceipt<MutationReceipt.Applied>(p.repo.rejectCredential(GROK_KEY, 1))

        val next = p.afterPowerLoss()
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        val s = next.repo.snapshot()
        assertEquals(state(CredentialStatus.CONFIGURED_UNVERIFIED, 1), s.credential(OPENAI_KEY))
        assertEquals(state(CredentialStatus.MISSING, 2), s.credential(GEMINI_KEY))
        assertEquals(state(CredentialStatus.REJECTED, 2), s.credential(GROK_KEY))
        assertEquals(state(CredentialStatus.MISSING, 0), s.credential(YANDEX))
        for (slot in CredentialSlot.entries) assertFalse(s.floorUnknown(slot))
        assertEquals("canary-openai-1", next.vault.leased(OPENAI_KEY, 1))
        assertNull(next.vault.leased(GEMINI_KEY, 1))
        assertNull(next.vault.leased(GROK_KEY, 1))
        assertNull(next.vault.leased(GROK_KEY, 2))
    }

    @Test
    fun aDamagedValueRecordIsUnavailableAtItsKnownFloor() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        assertReceipt<MutationReceipt.Applied>(p.replace(GEMINI_KEY, "canary-gemini-1"))
        val disk = p.disk.afterPowerLoss()
        disk.damage(VaultFormat.valueName(OPENAI_KEY)) { it.also { b -> b[25] = (b[25].toInt() xor 0x10).toByte() } }
        val next = VaultProcess(disk, p.cipher)
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 1), next.repo.snapshot().credential(OPENAI_KEY))
        assertFalse(next.repo.snapshot().floorUnknown(OPENAI_KEY))
        assertNull(next.vault.leased(OPENAI_KEY, 1))
        // The other slot is isolated.
        assertEquals("canary-gemini-1", next.vault.leased(GEMINI_KEY, 1))
        // Overwrite continues above the floor.
        assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, "canary-openai-2"))
        assertEquals("canary-openai-2", next.vault.leased(OPENAI_KEY, 2))
    }

    @Test
    fun aValueRecordBelowTheFloorIsAStaleTombstone() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(YANDEX, "canary-yandex-1"))
        val old = p.disk.peek(VaultFormat.valueName(YANDEX))!!
        assertReceipt<MutationReceipt.Applied>(p.replace(YANDEX, "canary-yandex-2"))
        // A medium that brings the older value record back (for example a lost later write).
        val disk = p.disk.afterPowerLoss().apply { put(VaultFormat.valueName(YANDEX), old) }
        val next = VaultProcess(disk, p.cipher)
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 2), next.repo.snapshot().credential(YANDEX))
        assertNull(next.vault.leased(YANDEX, 1))
        assertNull(next.vault.leased(YANDEX, 2))
    }

    @Test
    fun aValueRecordAboveTheFloorMakesTheFloorUnknown() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(YANDEX, "canary-yandex-1"))
        assertReceipt<MutationReceipt.Applied>(p.replace(YANDEX, "canary-yandex-2"))
        val disk = p.disk.afterPowerLoss().apply { put(VaultFormat.fenceName(YANDEX), VaultFormat.encodeFence(YANDEX, 1)) }
        val next = VaultProcess(disk, p.cipher)
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 0), next.repo.snapshot().credential(YANDEX))
        assertTrue(next.repo.snapshot().floorUnknown(YANDEX))
        assertNull(next.vault.leased(YANDEX, 2))
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, next.repo.removeCredential(YANDEX))
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, next.repo.recoverCredentialFloor(YANDEX))
        assertNull(next.vault.stage(YANDEX, "canary-yandex-3".toCharArray()))
    }

    @Test
    fun aDamagedOrLostFloorRecordIsUnknownAndNeverNeverHeld() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(GEMINI_KEY, "canary-gemini-1"))
        val disk = p.disk.afterPowerLoss()
        disk.damage(VaultFormat.fenceName(GEMINI_KEY)) { it.also { b -> b[9] = 0x7F } }
        // C2 review L6: GROK never held a value, but its floor record is lost after the set-up: unknown, not absent.
        disk.damage(VaultFormat.fenceName(GROK_KEY)) { null }
        val next = VaultProcess(disk, p.cipher)
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        for (slot in listOf(GEMINI_KEY, GROK_KEY)) {
            assertEquals("$slot", state(CredentialStatus.STORAGE_UNAVAILABLE, 0), next.repo.snapshot().credential(slot))
            assertTrue("$slot", next.repo.snapshot().floorUnknown(slot))
            assertRefused(MutationRefusal.FLOOR_UNKNOWN, next.repo.removeCredential(slot))
            // No proof: a damaged or missing record is not read again as a proof.
            assertRefused(MutationRefusal.FLOOR_UNKNOWN, next.repo.recoverCredentialFloor(slot))
        }
        assertNull(next.vault.leased(GEMINI_KEY, 1))
        assertTrue(next.disk.steps.isEmpty())
    }

    @Test
    fun anUnreadableFloorRecordIsProvenOnlyByASuccessfulReadAgain() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        val disk = p.disk.afterPowerLoss().apply { unreadable += VaultFormat.fenceName(OPENAI_KEY) }
        val next = VaultProcess(disk, p.cipher)
        assertTrue(next.repo.snapshot().floorUnknown(OPENAI_KEY))
        // Still unreadable: no proof, and a later call may read again.
        assertRefused(MutationRefusal.FLOOR_UNKNOWN, next.repo.recoverCredentialFloor(OPENAI_KEY))
        disk.unreadable.clear()
        assertReceipt<MutationReceipt.Applied>(next.repo.recoverCredentialFloor(OPENAI_KEY))
        val s = next.repo.snapshot()
        assertFalse(s.floorUnknown(OPENAI_KEY))
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 1), s.credential(OPENAI_KEY))
        // The value record was not checked at load, so it stays unusable until a new commit.
        assertNull(next.vault.leased(OPENAI_KEY, 1))
        assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, "canary-openai-2"))
        assertEquals("canary-openai-2", next.vault.leased(OPENAI_KEY, 2))
    }

    // Order of one change on the disk.

    @Test
    fun eachChangeWritesTheFloorRecordBeforeTheValueRecord() {
        val p = VaultProcess()
        p.disk.steps.clear()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        assertReceipt<MutationReceipt.Applied>(p.repo.rejectCredential(OPENAI_KEY, 1))
        assertReceipt<MutationReceipt.Applied>(p.repo.removeCredential(OPENAI_KEY))
        assertEquals(listOf("slot2.fence", "slot2.value").let { it + it + it }, renames(p.disk))
        assertEquals(3L, fence(p.disk, OPENAI_KEY))
        val envelope = value(p.disk, OPENAI_KEY)!!
        assertEquals(CredentialStatus.MISSING, envelope.status)
        assertEquals(3L, envelope.generation)
        assertEquals(0, envelope.body.size)
    }

    // Lease.

    @Test
    fun aLeaseMatchesOnlyTheExactGenerationAndIsSingleUse() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        assertNull(p.vault.leaseIfGeneration(OPENAI_KEY, 0))
        assertNull(p.vault.leaseIfGeneration(OPENAI_KEY, 2))
        assertNull(p.vault.leaseIfGeneration(GEMINI_KEY, 1))

        val lease = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
        assertEquals("canary-openai-1".length, lease.length)
        assertEquals("CredentialLease(OPENAI_OWNER_KEY, generation=1)", lease.toString())
        val small = ByteArray(4)
        try {
            lease.consumeInto(small, 0)
            fail("no room")
        } catch (_: IllegalStateException) {
            // Expected.
        }
        assertArrayEquals(ByteArray(4), small)
        assertEquals(0, lease.length)

        val again = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
        val out = ByteArray(32)
        assertEquals(15, again.consumeInto(out, 2))
        assertEquals("canary-openai-1", String(out, 2, 15, Charsets.US_ASCII))
        assertEquals(0, again.length)
        try {
            again.consumeInto(out, 0)
            fail("single use")
        } catch (_: IllegalStateException) {
            // Expected.
        }
        again.close()
        again.close()
    }

    @Test
    fun noLeaseRunsWhileAChangeWaitsForItsCommit() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        var duringFence: CredentialLease? = null
        var duringCommit: CredentialLease? = null
        p.disk.onStep = { name, step ->
            if (step == SimulatedDisk.Step.RENAME && name == "slot2.fence") duringFence = p.vault.leaseIfGeneration(OPENAI_KEY, 1)
            if (step == SimulatedDisk.Step.WRITE_TEMP && name == "slot2.value") duringCommit = p.vault.leaseIfGeneration(OPENAI_KEY, 1)
            null
        }
        // The vault lock is reentrant for this thread: a lease from inside a port call still sees the change.
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-2"))
        assertNull(duringFence)
        assertNull(duringCommit)
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertEquals("canary-openai-2", p.vault.leased(OPENAI_KEY, 2))
    }

    @Test
    fun aLostKeyOrADamagedRecordBlocksLeasesUntilANewCommit() {
        val p = VaultProcess()
        val cipher = p.cipher as ToyCipher
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        cipher.lostKeys += OPENAI_KEY
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        cipher.lostKeys.clear()
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-2"))
        assertEquals("canary-openai-2", p.vault.leased(OPENAI_KEY, 2))
        // A transient cipher error gives no lease but does not block the slot.
        cipher.openThrows = true
        assertNull(p.vault.leased(OPENAI_KEY, 2))
        cipher.openThrows = false
        assertEquals("canary-openai-2", p.vault.leased(OPENAI_KEY, 2))
        // A record that changes under the vault blocks the slot.
        p.disk.damage(VaultFormat.valueName(OPENAI_KEY)) { it.also { b -> b[b.size - 6] = (b[b.size - 6].toInt() xor 1).toByte() } }
        assertNull(p.vault.leased(OPENAI_KEY, 2))
    }

    // Commits and reservations straight on the vault.

    @Test
    fun theVaultRefusesACommitThatIsNotAtTheReservedFloor() {
        val p = VaultProcess()
        val staged = p.stage(OPENAI_KEY, "canary-openai-1")
        // No reservation: refused, and the stage is gone.
        assertFalse(p.vault.commitStaged(staged, 1))
        assertFalse(p.vault.holdsStage(staged))
        assertFalse(p.vault.commit(OPENAI_KEY, state(CredentialStatus.MISSING, 1)))
        // Not above the floor.
        assertEquals(FloorReservation.NOT_WRITTEN, p.vault.reserveFloor(OPENAI_KEY, 0))
        assertEquals(FloorReservation.DURABLE, p.vault.reserveFloor(OPENAI_KEY, 1))
        assertEquals(FloorReservation.NOT_WRITTEN, p.vault.reserveFloor(OPENAI_KEY, 1))
        // Another generation, a stored status that a commit never takes, then the right one.
        assertFalse(p.vault.commitStaged(p.stage(OPENAI_KEY, "canary-openai-1"), 2))
        assertFalse(p.vault.commit(OPENAI_KEY, state(CredentialStatus.CONFIGURED_UNVERIFIED, 1)))
        assertFalse(p.vault.commit(OPENAI_KEY, state(CredentialStatus.STORAGE_UNAVAILABLE, 1)))
        assertTrue(p.vault.commitStaged(p.stage(OPENAI_KEY, "canary-openai-1"), 1))
        assertEquals("canary-openai-1", p.vault.leased(OPENAI_KEY, 1))
        // After the commit the reservation is used: a second commit at 1 is refused.
        assertFalse(p.vault.commit(OPENAI_KEY, state(CredentialStatus.MISSING, 1)))
    }

    @Test
    fun aSealFailureFailsTheCommitAndTheOldValueNeverComesBack() {
        val p = VaultProcess()
        val cipher = p.cipher as ToyCipher
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-1"))
        cipher.sealThrows = true
        val failed = assertReceipt<MutationReceipt.Failed>(p.replace(OPENAI_KEY, "canary-openai-2"))
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, failed.reason)
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        cipher.sealThrows = false
        for (next in listOf(p.afterProcessDeath(), p.afterPowerLoss())) {
            assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 2), next.repo.snapshot().credential(OPENAI_KEY))
            assertNull(next.vault.leased(OPENAI_KEY, 1))
        }
    }

    // Stages.

    @Test
    fun aStageAcceptsOnlyOneToFourThousandNinetySixPrintableAsciiCharacters() {
        val p = VaultProcess()
        val refused = listOf("", "a b", "a\u007Fb", "é", "a\nb", "x".repeat(4097))
        for (text in refused) assertNull(text.length.toString(), p.vault.stage(OPENAI_KEY, text.toCharArray()))
        val input = "!~".toCharArray()
        assertNotNull(p.vault.stage(OPENAI_KEY, input))
        // The vault never changes the input; the caller erases it.
        assertArrayEquals("!~".toCharArray(), input)
        assertNotNull(p.vault.stage(OPENAI_KEY, "x".repeat(4096).toCharArray()))
        assertReceipt<MutationReceipt.Applied>(p.repo.replaceCredential(p.stage(GEMINI_KEY, "z".repeat(4096))))
        assertEquals("z".repeat(4096), p.vault.leased(GEMINI_KEY, 1))
    }

    @Test
    fun aSlotHoldsOneStageAndANewStageEndsTheOlderOne() {
        val p = VaultProcess()
        val first = p.stage(OPENAI_KEY, "canary-openai-1")
        val second = p.stage(OPENAI_KEY, "canary-openai-2")
        val other = p.stage(GEMINI_KEY, "canary-gemini-1")
        assertFalse(p.vault.holdsStage(first))
        assertTrue(p.vault.holdsStage(second))
        assertTrue(p.vault.holdsStage(other))
        assertTrue(second.serial > first.serial)
        assertRefused(MutationRefusal.STAGE_UNKNOWN, p.repo.replaceCredential(first))
        assertReceipt<MutationReceipt.Applied>(p.repo.replaceCredential(second))
        assertEquals("canary-openai-2", p.vault.leased(OPENAI_KEY, 1))
        p.vault.discardAllStages()
        assertFalse(p.vault.holdsStage(other))
        assertRefused(MutationRefusal.STAGE_UNKNOWN, p.repo.replaceCredential(other))
    }

    @Test
    fun aStageEndsAfterItsLifetime() {
        val p = VaultProcess()
        val staged = p.stage(OPENAI_KEY, "canary-openai-1")
        p.now += CredentialVault.DEFAULT_STAGE_LIFETIME_MILLIS - 1
        assertTrue(p.vault.holdsStage(staged))
        p.now += 1
        assertFalse(p.vault.holdsStage(staged))
        assertRefused(MutationRefusal.STAGE_UNKNOWN, p.repo.replaceCredential(staged))
        assertEquals(state(CredentialStatus.MISSING, 0), p.repo.snapshot().credential(OPENAI_KEY))
        // A stage that ends between the check of the repository and the commit fails the commit (fenced, no value).
        val late = p.stage(OPENAI_KEY, "canary-openai-2")
        p.disk.onStep = { name, step ->
            if (name == "slot2.fence" && step == SimulatedDisk.Step.SYNC_DIR) p.now += CredentialVault.DEFAULT_STAGE_LIFETIME_MILLIS
            null
        }
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, assertReceipt<MutationReceipt.Failed>(p.repo.replaceCredential(late)).reason)
        assertFalse(p.vault.holdsStage(late))
    }

    @Test
    fun aStageIdOfAnEarlierProcessNeverMatchesAStageOfALaterOne() {
        val p = VaultProcess(serialBase = 5_000_000L)
        val old = p.stage(OPENAI_KEY, "canary-openai-1")
        assertTrue(old.serial > 5_000_000L)
        val next = p.afterProcessDeath(serialBase = 9_000_000L)
        val fresh = next.stage(OPENAI_KEY, "canary-openai-2")
        assertTrue(fresh.serial != old.serial)
        assertFalse(next.vault.holdsStage(old))
        assertRefused(MutationRefusal.STAGE_UNKNOWN, next.repo.replaceCredential(old))
        // The refusal discards the old ID only; the stage of the new process stays.
        assertTrue(next.vault.holdsStage(fresh))
    }

    @Test
    fun aStageIsRefusedBeforeTheLoad() {
        val p = VaultProcess(open = false)
        assertNull(p.vault.stage(OPENAI_KEY, "canary-openai-1".toCharArray()))
        assertNull(p.vault.leaseIfGeneration(OPENAI_KEY, 0))
        assertFalse(p.vault.holdsStage(StageId(OPENAI_KEY, 1)))
    }

    // Privacy.

    @Test
    fun noCanaryReachesAnyTextOrAnyRecordWithEitherCipher() {
        for (cipher in listOf<SlotCipher>(ToyCipher(), JceTestCipher())) {
            val p = VaultProcess(cipher = cipher)
            val texts = mutableListOf<String>()
            val staged = p.stage(OPENAI_KEY, "canary-openai-1")
            texts += staged.toString()
            texts += p.vault.toString()
            texts += p.repo.replaceCredential(staged).toString()
            texts += p.replace(GEMINI_KEY, "canary-gemini-1").toString()
            texts += p.repo.removeCredential(GEMINI_KEY).toString()
            val lease = p.vault.leaseIfGeneration(OPENAI_KEY, 1)!!
            texts += lease.toString()
            lease.close()
            texts += p.vault.toString()
            texts += p.repo.snapshot().toString()
            texts += p.disk.allRecords().values.map { ReadResult.Bytes(it).toString() }
            for (text in texts) assertFalse(text, text.contains("canary"))
            val canary = "canary".toByteArray(Charsets.US_ASCII)
            for ((name, bytes) in p.disk.allRecords()) assertFalse(name, contains(bytes, canary))
        }
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { start -> needle.indices.all { haystack[start + it] == needle[it] } }
}
