package local.yajarvis.credential.vault

import local.yajarvis.connected.state.MutationFailure
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-194 (YJ-180 M2): a change is a logical revocation; key destruction is a separate, non-secret result. A failed
 * deletion is reported as [KeyCleanup.PENDING], never as clean. Only an explicit, bounded [CredentialVault.retryKeyCleanup]
 * or a later change deletes again; the vault runs no deletion at load and none in the background. Synthetic canaries
 * only; [ToyCipher] is a test double, not the platform key store.
 */
class KeyCleanupTest {

    @Test
    fun terminalGenerationIsRefusedAndLoadedUnresolvedKeyIsRetained() {
        val seed = VaultProcess()
        val disk = seed.disk.afterPowerLoss()
        disk.put(VaultFormat.fenceName(OPENAI_KEY), VaultFormat.encodeFence(OPENAI_KEY, Long.MAX_VALUE - 1))
        val p = VaultProcess(disk)
        val cipher = toy(p)
        val staged = p.stage(OPENAI_KEY, NEW)
        p.disk.steps.clear()
        cipher.destroyed.clear()
        assertEquals(local.yajarvis.connected.state.FloorReservation.NOT_WRITTEN, p.vault.reserveFloor(OPENAI_KEY, Long.MAX_VALUE))
        assertFalse(p.vault.commitStaged(staged, Long.MAX_VALUE))
        assertTrue(p.disk.steps.isEmpty())
        assertTrue(cipher.destroyed.isEmpty())
        assertFalse(cipher.hasKey(OPENAI_KEY, Long.MAX_VALUE))
        assertEquals(0, cipher.seals)

        val maxDisk = seed.disk.afterPowerLoss()
        maxDisk.put(VaultFormat.fenceName(OPENAI_KEY), VaultFormat.encodeFence(OPENAI_KEY, Long.MAX_VALUE))
        val maxCipher = ToyCipher()
        maxCipher.seal(OPENAI_KEY, Long.MAX_VALUE, byteArrayOf(), byteArrayOf(1))
        val loaded = VaultProcess(maxDisk, maxCipher)
        assertEquals(KeyCleanup.NEEDS_ROTATION, loaded.vault.keyCleanup(OPENAI_KEY))
        assertEquals(KeyCleanup.NEEDS_ROTATION, loaded.vault.retryKeyCleanup(OPENAI_KEY))
        assertTrue(maxCipher.hasKey(OPENAI_KEY, Long.MAX_VALUE))
        assertEquals(listOf(OPENAI_KEY to Long.MAX_VALUE), maxCipher.destroyed)
        assertEquals(KeyCleanup.NEEDS_ROTATION, loaded.afterProcessDeath().vault.keyCleanup(OPENAI_KEY))
    }

    @Test
    fun sameProcessRetryChecksFenceBeforeDeleting() {
        for (unreadable in listOf(false, true)) {
            val p = VaultProcess()
            val cipher = toy(p)
            assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
            cipher.destroyThrows = true
            assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
            cipher.destroyThrows = false
            cipher.destroyed.clear()
            val name = VaultFormat.fenceName(OPENAI_KEY)
            if (unreadable) p.disk.unreadable += name else p.disk.damage(name) { null }
            assertEquals(KeyCleanup.PENDING, p.vault.retryKeyCleanup(OPENAI_KEY))
            assertTrue(cipher.destroyed.isEmpty())
            assertTrue(cipher.hasKey(OPENAI_KEY, 1))
            if (unreadable) {
                p.disk.unreadable -= name
                assertEquals(NEW, p.vault.leased(OPENAI_KEY, 2))
                assertEquals(KeyCleanup.CLEAN, p.vault.retryKeyCleanup(OPENAI_KEY))
            } else {
                assertNull(p.vault.stage(OPENAI_KEY, NEW.toCharArray()))
                assertEquals(KeyCleanup.PENDING, p.vault.retryKeyCleanup(OPENAI_KEY))
            }
        }
    }

    private fun state(status: CredentialStatus, generation: Long) = CredentialState(status, generation)

    private fun toy(p: VaultProcess) = p.cipher as ToyCipher

    private fun durableFence(disk: SimulatedDisk): Long? =
        disk.afterPowerLoss().peek(VaultFormat.fenceName(OPENAI_KEY))?.let { VaultFormat.decodeFence(OPENAI_KEY, it) }

    @Test
    fun aFailedDeletionIsPendingAndAnExplicitRetryDeletesTheKeyWithoutBringingAnyBack() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        assertEquals(KeyCleanup.CLEAN, p.vault.keyCleanup(OPENAI_KEY))
        // Both records of generation 1, for a rollback later.
        val beforeRemoval = p.disk.afterPowerLoss()

        cipher.destroyThrows = true
        assertReceipt<MutationReceipt.Applied>(p.repo.removeCredential(OPENAI_KEY))
        // Logical revocation: a durable tombstone at 2 and no lease of 1, although the key of 1 is still there.
        assertEquals(state(CredentialStatus.MISSING, 2), p.repo.snapshot().credential(OPENAI_KEY))
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertTrue(cipher.hasKey(OPENAI_KEY, 1))
        // The removal is not reported as key destruction.
        assertEquals(KeyCleanup.PENDING, p.vault.keyCleanup(OPENAI_KEY))
        assertEquals(KeyCleanup.CLEAN, p.vault.keyCleanup(GEMINI_KEY))
        // A retry that fails again stays pending.
        assertEquals(KeyCleanup.PENDING, p.vault.retryKeyCleanup(OPENAI_KEY))
        assertTrue(cipher.hasKey(OPENAI_KEY, 1))

        // A retry that succeeds: the bound of the tombstone (above 2), and no fence write, because this process made
        // floor 2 durable itself.
        cipher.destroyThrows = false
        cipher.destroyed.clear()
        p.disk.steps.clear()
        assertEquals(KeyCleanup.CLEAN, p.vault.retryKeyCleanup(OPENAI_KEY))
        assertEquals(listOf(OPENAI_KEY to 3L), cipher.destroyed)
        assertTrue(p.disk.steps.isEmpty())
        assertTrue(cipher.keyGenerations(OPENAI_KEY).isEmpty())
        assertEquals(KeyCleanup.CLEAN, p.vault.keyCleanup(OPENAI_KEY))
        // A clean slot: the retry touches nothing.
        assertEquals(KeyCleanup.CLEAN, p.vault.retryKeyCleanup(OPENAI_KEY))
        assertEquals(1, cipher.destroyed.size)
        assertEquals(state(CredentialStatus.MISSING, 2), p.repo.snapshot().credential(OPENAI_KEY))

        // No older key comes back: not after a restart, and not after a rollback of both records.
        val next = p.afterProcessDeath()
        assertEquals(state(CredentialStatus.MISSING, 2), next.repo.snapshot().credential(OPENAI_KEY))
        assertNull(next.vault.leased(OPENAI_KEY, 1))
        val rolledBack = VaultProcess(beforeRemoval, p.cipher)
        assertEquals(state(CredentialStatus.CONFIGURED_UNVERIFIED, 1), rolledBack.repo.snapshot().credential(OPENAI_KEY))
        assertNull(rolledBack.vault.leased(OPENAI_KEY, 1))
        assertFalse(cipher.hasKey(OPENAI_KEY, 1))
    }

    @Test
    fun theRetryIsExplicitAndBoundedAndAChangeWithANewFloorCleansUp() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        cipher.destroyThrows = true
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        var calls = 0
        cipher.onDestroy = { _, _ -> calls++ }

        // Leases, stages, expiry and status reads never delete a key: no automatic or background deletion.
        assertEquals(NEW, p.vault.leased(OPENAI_KEY, 2))
        p.vault.discardStaged(p.stage(OPENAI_KEY, "canary-idle"))
        p.stage(GEMINI_KEY, "canary-expires")
        p.now += 2 * CredentialVault.DEFAULT_STAGE_LIFETIME_MILLIS
        assertEquals(KeyCleanup.PENDING, p.vault.keyCleanup(OPENAI_KEY))
        assertEquals(0, calls)

        // Each retry makes one attempt, up to the limit.
        for (i in 1..CredentialVault.MAX_CLEANUP_ATTEMPTS) {
            val expected = if (i < CredentialVault.MAX_CLEANUP_ATTEMPTS) KeyCleanup.PENDING else KeyCleanup.RETRY_LIMIT
            assertEquals("attempt $i", expected, p.vault.retryKeyCleanup(OPENAI_KEY))
            assertEquals("attempt $i", i, calls)
        }
        // After the limit nothing reaches the key store, also when it works again.
        cipher.destroyThrows = false
        assertEquals(KeyCleanup.RETRY_LIMIT, p.vault.retryKeyCleanup(OPENAI_KEY))
        assertEquals(KeyCleanup.RETRY_LIMIT, p.vault.keyCleanup(OPENAI_KEY))
        assertEquals(CredentialVault.MAX_CLEANUP_ATTEMPTS, calls)
        assertTrue(cipher.hasKey(OPENAI_KEY, 1))
        // The pending key changes nothing for the values: the old one stays revoked, the new one stays usable.
        assertNull(p.vault.leased(OPENAI_KEY, 1))
        assertEquals(NEW, p.vault.leased(OPENAI_KEY, 2))

        // A change makes a new durable floor; its deletion covers the older pending bound.
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEWEST))
        assertEquals(KeyCleanup.CLEAN, p.vault.keyCleanup(OPENAI_KEY))
        assertEquals(listOf(3L), cipher.keyGenerations(OPENAI_KEY))
        assertEquals(NEWEST, p.vault.leased(OPENAI_KEY, 3))
        for (g in 0L..2L) assertNull("generation $g", p.vault.leased(OPENAI_KEY, g))
    }

    @Test
    fun aRestartReportsTheUnresolvedFloorKeyAndTheRetryMakesTheLoadedFloorDurableBeforeItDeletes() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        // The fence of generation 2 becomes visible, but its directory sync fails: it is not durable.
        p.disk.onStep = { name, step ->
            if (name == "slot2.fence" && step == SimulatedDisk.Step.SYNC_DIR) SimulatedDisk.Fault.FAILS else null
        }
        assertEquals(MutationFailure.FENCE_UNCERTAIN, assertReceipt<MutationReceipt.Failed>(p.repo.removeCredential(OPENAI_KEY)).reason)
        // A slot that failed closed is pending and its retry does nothing.
        assertEquals(KeyCleanup.PENDING, p.vault.keyCleanup(OPENAI_KEY))
        assertEquals(KeyCleanup.PENDING, p.vault.retryKeyCleanup(OPENAI_KEY))
        assertTrue(cipher.hasKey(OPENAI_KEY, 1))

        // A process death before the kernel wrote the cache back: the next process reads floor 2, the durable floor
        // is still 1. The load deletes nothing. No value record is at floor 2, so the key of 2 is unresolved too
        // (YJ-203): the slot needs a rotation, never CLEAN.
        cipher.destroyed.clear()
        val next = VaultProcess(p.disk.afterProcessDeathWithCache(), p.cipher)
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 2), next.repo.snapshot().credential(OPENAI_KEY))
        assertEquals(1L, durableFence(next.disk))
        assertEquals(KeyCleanup.NEEDS_ROTATION, next.vault.keyCleanup(OPENAI_KEY))
        assertTrue(cipher.destroyed.isEmpty())
        assertTrue(cipher.hasKey(OPENAI_KEY, 1))

        // A retry whose fence write is certainly not applied deletes nothing, and the slot stays usable.
        next.disk.onStep = { name, step ->
            if (name == "slot2.fence" && step == SimulatedDisk.Step.WRITE_TEMP) SimulatedDisk.Fault.FAILS else null
        }
        assertEquals(KeyCleanup.NEEDS_ROTATION, next.vault.retryKeyCleanup(OPENAI_KEY))
        assertTrue(cipher.destroyed.isEmpty())
        assertFalse(next.repo.snapshot().floorUnknown(OPENAI_KEY))

        // The next retry writes floor 2 again; the deletion runs only after that write is durable, and only below 2.
        next.disk.onStep = null
        next.disk.steps.clear()
        cipher.onDestroy = { slot, bound ->
            assertEquals(OPENAI_KEY to 2L, slot to bound)
            assertEquals(2L, durableFence(next.disk))
        }
        assertEquals(KeyCleanup.NEEDS_ROTATION, next.vault.retryKeyCleanup(OPENAI_KEY))
        cipher.onDestroy = null
        assertEquals(SimulatedDisk.Step.entries.map { "slot2.fence" to it }, next.disk.steps)
        assertFalse(cipher.hasKey(OPENAI_KEY, 1))
        assertEquals(listOf(OPENAI_KEY to 2L), cipher.destroyed)

        // A later power loss keeps floor 2, so the deleted key had no usable value; the key of 2 stays unresolved.
        val later = next.afterPowerLoss()
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 2), later.repo.snapshot().credential(OPENAI_KEY))
        assertEquals(KeyCleanup.NEEDS_ROTATION, later.vault.keyCleanup(OPENAI_KEY))
        assertNull(later.vault.leased(OPENAI_KEY, 1))
        // The owner change makes a new durable floor above 2: only that resolves the slot.
        assertReceipt<MutationReceipt.Applied>(later.replace(OPENAI_KEY, NEWEST))
        assertEquals(NEWEST, later.vault.leased(OPENAI_KEY, 3))
        assertEquals(listOf(3L), cipher.keyGenerations(OPENAI_KEY))
        assertEquals(KeyCleanup.CLEAN, later.vault.keyCleanup(OPENAI_KEY))
    }

    @Test
    fun aFenceRecordThatContradictsTheFloorAtTheRetryFailsTheSlotClosedAndDeletesNothing() {
        val p = VaultProcess()
        val cipher = toy(p)
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        cipher.destroyThrows = true
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        cipher.destroyThrows = false
        val next = p.afterProcessDeath()
        assertEquals(KeyCleanup.PENDING, next.vault.keyCleanup(OPENAI_KEY))
        assertEquals(NEW, next.vault.leased(OPENAI_KEY, 2))

        // The fence record goes back after the load (a second writer or a rollback).
        next.disk.put(VaultFormat.fenceName(OPENAI_KEY), VaultFormat.encodeFence(OPENAI_KEY, 1))
        cipher.destroyed.clear()
        next.disk.steps.clear()
        assertEquals(KeyCleanup.PENDING, next.vault.retryKeyCleanup(OPENAI_KEY))
        assertTrue(cipher.destroyed.isEmpty())
        assertTrue(next.disk.steps.isEmpty())
        assertTrue(cipher.hasKey(OPENAI_KEY, 1))
        // Failed closed until restart: no lease, and later retries do nothing.
        assertNull(next.vault.leased(OPENAI_KEY, 2))
        assertNull(next.vault.leased(OPENAI_KEY, 1))
        assertEquals(KeyCleanup.PENDING, next.vault.retryKeyCleanup(OPENAI_KEY))
        assertTrue(cipher.destroyed.isEmpty())
    }

    @Test
    fun aFreshVaultAndALoadedFloorOfOneAreClean() {
        val p = VaultProcess()
        for (slot in listOf(YANDEX, OPENAI_KEY, GEMINI_KEY, GROK_KEY)) assertEquals(KeyCleanup.CLEAN, p.vault.keyCleanup(slot))
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        // No generation below 1 has a key, so a loaded floor of 1 has nothing pending.
        val next = p.afterProcessDeath()
        assertEquals(KeyCleanup.CLEAN, next.vault.keyCleanup(OPENAI_KEY))
        // Before the load nothing is known.
        assertEquals(KeyCleanup.PENDING, VaultProcess(open = false).vault.keyCleanup(OPENAI_KEY))
    }

    // YJ-203: the key of the current floor F after a restart. A missing, older or unknown value record at F gives no
    // proof that no record uses the key of F, so the slot needs a rotation (never CLEAN) and no retry deletes that key.

    /** The value record of [OPENAI_KEY] certainly gets no write: its temporary record fails ([WriteOutcome.NOT_APPLIED]). */
    private fun failValueWrite(p: VaultProcess) {
        p.disk.onStep = { name, step ->
            if (name == VaultFormat.valueName(OPENAI_KEY) && step == SimulatedDisk.Step.WRITE_TEMP) SimulatedDisk.Fault.FAILS else null
        }
    }

    /**
     * A process with [floor] - 1 applied replacements of [OPENAI_KEY], then a replacement at [floor] whose value write
     * certainly fails and whose key deletions all fail. The key of [floor] (and of [floor] - 1) stays in the key store.
     */
    private fun failedWriteAndFailedDeletion(floor: Long): VaultProcess {
        val p = VaultProcess()
        val cipher = toy(p)
        for (g in 1 until floor) assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, "canary-openai-g$g"))
        failValueWrite(p)
        cipher.destroyThrows = true
        assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, assertReceipt<MutationReceipt.Failed>(p.replace(OPENAI_KEY, NEW)).reason)
        p.disk.onStep = null
        cipher.destroyThrows = false
        cipher.destroyed.clear()
        assertEquals((maxOf(1L, floor - 1)..floor).toList(), cipher.keyGenerations(OPENAI_KEY))
        // In this process the write certainly wrote nothing: the deletion of the key of the floor is only pending.
        assertEquals(KeyCleanup.PENDING, p.vault.keyCleanup(OPENAI_KEY))
        return p
    }

    @Test
    fun aFailedWriteAndAFailedDeletionAtFloorOneNeedARotationAfterEachRestartUntilANewDurableFloor() {
        val p = failedWriteAndFailedDeletion(1)
        val cipher = toy(p)
        // An alternative timeline: a restart at this moment, with its own copy of the key store.
        val restarted = p.forkAfterProcessDeath()
        val restartedCipher = toy(restarted)

        // The process that continues has the proof (NOT_APPLIED in this process): its retry deletes the key of 1.
        assertEquals(KeyCleanup.CLEAN, p.vault.retryKeyCleanup(OPENAI_KEY))
        assertEquals(listOf(OPENAI_KEY to 2L), cipher.destroyed)
        assertTrue(cipher.keyGenerations(OPENAI_KEY).isEmpty())

        // After the restart the proof is gone: floor 1, no value record. Never CLEAN, and no retry touches the key.
        assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 1), restarted.repo.snapshot().credential(OPENAI_KEY))
        assertEquals(KeyCleanup.NEEDS_ROTATION, restarted.vault.keyCleanup(OPENAI_KEY))
        restarted.disk.steps.clear()
        for (i in 1..CredentialVault.MAX_CLEANUP_ATTEMPTS + 1) {
            assertEquals("attempt $i", KeyCleanup.NEEDS_ROTATION, restarted.vault.retryKeyCleanup(OPENAI_KEY))
        }
        assertTrue(restartedCipher.destroyed.isEmpty())
        assertTrue(restarted.disk.steps.isEmpty())
        assertEquals(listOf(1L), restartedCipher.keyGenerations(OPENAI_KEY))
        assertNull(restarted.vault.leased(OPENAI_KEY, 1))

        // The status stays across a further restart; the key stays too.
        val again = restarted.afterProcessDeath()
        assertEquals(KeyCleanup.NEEDS_ROTATION, again.vault.keyCleanup(OPENAI_KEY))
        assertEquals(listOf(1L), restartedCipher.keyGenerations(OPENAI_KEY))

        // An owner replacement makes floor 2 durable and deletes each key below it, the key of 1 too.
        val replaced = again.forkAfterProcessDeath()
        assertReceipt<MutationReceipt.Applied>(replaced.replace(OPENAI_KEY, NEWEST))
        assertEquals(listOf(2L), toy(replaced).keyGenerations(OPENAI_KEY))
        assertEquals(KeyCleanup.CLEAN, replaced.vault.keyCleanup(OPENAI_KEY))
        assertEquals(NEWEST, replaced.vault.leased(OPENAI_KEY, 2))

        // An owner removal does the same, and its durable tombstone at 2 settles the key of 2 after a restart.
        assertReceipt<MutationReceipt.Applied>(again.repo.removeCredential(OPENAI_KEY))
        assertEquals(state(CredentialStatus.MISSING, 2), again.repo.snapshot().credential(OPENAI_KEY))
        assertTrue(restartedCipher.keyGenerations(OPENAI_KEY).isEmpty())
        assertEquals(KeyCleanup.CLEAN, again.vault.keyCleanup(OPENAI_KEY))
        val afterRemoval = again.afterProcessDeath()
        assertEquals(KeyCleanup.PENDING, afterRemoval.vault.keyCleanup(OPENAI_KEY))
        assertEquals(KeyCleanup.CLEAN, afterRemoval.vault.retryKeyCleanup(OPENAI_KEY))
    }

    @Test
    fun aFailedWriteAndAFailedDeletionAtAHigherFloorNeverLetARetryDeleteTheFloorKeyAfterARestart() {
        for (floor in listOf(2L, 3L)) {
            val p = failedWriteAndFailedDeletion(floor)
            val cipher = toy(p)
            val restarted = p.forkAfterProcessDeath()
            val restartedCipher = toy(restarted)

            // The process that continues has the proof: its retry deletes up to and including the key of the floor.
            assertEquals("floor $floor", KeyCleanup.CLEAN, p.vault.retryKeyCleanup(OPENAI_KEY))
            assertEquals(listOf(OPENAI_KEY to floor + 1), cipher.destroyed)
            assertTrue(cipher.keyGenerations(OPENAI_KEY).isEmpty())

            // After the restart: the retry makes the floor durable and deletes only below it. The key of the floor
            // stays and the slot still needs a rotation.
            assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, floor), restarted.repo.snapshot().credential(OPENAI_KEY))
            assertEquals(KeyCleanup.NEEDS_ROTATION, restarted.vault.keyCleanup(OPENAI_KEY))
            restartedCipher.onDestroy = { _, bound -> assertTrue("bound $bound above floor $floor", bound <= floor) }
            assertEquals(KeyCleanup.NEEDS_ROTATION, restarted.vault.retryKeyCleanup(OPENAI_KEY))
            assertEquals(listOf(OPENAI_KEY to floor), restartedCipher.destroyed)
            assertEquals(listOf(floor), restartedCipher.keyGenerations(OPENAI_KEY))
            // Nothing below the floor is left: later retries make no call and never reach the key of the floor.
            restarted.disk.steps.clear()
            for (i in 1..CredentialVault.MAX_CLEANUP_ATTEMPTS + 1) {
                assertEquals("attempt $i", KeyCleanup.NEEDS_ROTATION, restarted.vault.retryKeyCleanup(OPENAI_KEY))
            }
            assertEquals(1, restartedCipher.destroyed.size)
            assertTrue(restarted.disk.steps.isEmpty())
            for (g in 0L..floor) assertNull("generation $g", restarted.vault.leased(OPENAI_KEY, g))

            // A further restart: still a rotation; its retry again deletes only below the floor.
            val again = restarted.afterProcessDeath()
            assertEquals(KeyCleanup.NEEDS_ROTATION, again.vault.keyCleanup(OPENAI_KEY))
            assertEquals(KeyCleanup.NEEDS_ROTATION, again.vault.retryKeyCleanup(OPENAI_KEY))
            assertEquals(listOf(floor), restartedCipher.keyGenerations(OPENAI_KEY))
            restartedCipher.onDestroy = null

            // The owner change makes the next durable floor; only that deletes the key of the old floor.
            assertReceipt<MutationReceipt.Applied>(again.replace(OPENAI_KEY, NEWEST))
            assertEquals(listOf(floor + 1), restartedCipher.keyGenerations(OPENAI_KEY))
            assertEquals(KeyCleanup.CLEAN, again.vault.keyCleanup(OPENAI_KEY))
            assertEquals(NEWEST, again.vault.leased(OPENAI_KEY, floor + 1))
        }
    }

    @Test
    fun anUncertainWriteKeepsTheKeyOfTheFloorInTheProcessAndAfterEachRestart() {
        for (afterEffect in listOf(false, true)) {
            val p = VaultProcess()
            val cipher = toy(p)
            assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
            p.disk.onStep = { name, step ->
                if (name == VaultFormat.valueName(OPENAI_KEY) && step == SimulatedDisk.Step.RENAME) {
                    if (afterEffect) SimulatedDisk.Fault.FAILS_AFTER_EFFECT else SimulatedDisk.Fault.FAILS
                } else {
                    null
                }
            }
            assertEquals(MutationFailure.STORAGE_COMMIT_FAILED, assertReceipt<MutationReceipt.Failed>(p.replace(OPENAI_KEY, NEW)).reason)
            p.disk.onStep = null
            assertEquals(listOf(2L), cipher.keyGenerations(OPENAI_KEY))
            val deathImage = p.forkAfterProcessDeath()
            val powerImage = p.forkAfterPowerLoss()

            // In this process: the record at 2 can be visible after a restart, so the key of 2 stays and the slot
            // needs a rotation. No retry deletes it.
            assertEquals("afterEffect $afterEffect", KeyCleanup.NEEDS_ROTATION, p.vault.keyCleanup(OPENAI_KEY))
            cipher.destroyed.clear()
            for (i in 1..CredentialVault.MAX_CLEANUP_ATTEMPTS + 1) {
                assertEquals("attempt $i", KeyCleanup.NEEDS_ROTATION, p.vault.retryKeyCleanup(OPENAI_KEY))
            }
            assertTrue(cipher.destroyed.isEmpty())
            assertEquals(listOf(2L), cipher.keyGenerations(OPENAI_KEY))

            // Power loss image: the old record at 1 under floor 2. The key of 2 stays and the slot needs a rotation.
            assertEquals(state(CredentialStatus.STORAGE_UNAVAILABLE, 2), powerImage.repo.snapshot().credential(OPENAI_KEY))
            assertEquals(KeyCleanup.NEEDS_ROTATION, powerImage.vault.keyCleanup(OPENAI_KEY))
            assertEquals(KeyCleanup.NEEDS_ROTATION, powerImage.vault.retryKeyCleanup(OPENAI_KEY))
            assertEquals(listOf(2L), toy(powerImage).keyGenerations(OPENAI_KEY))

            // Process death image: with the switch, the record at 2 uses the key of 2, which stays usable.
            if (afterEffect) {
                assertEquals(NEW, deathImage.vault.leased(OPENAI_KEY, 2))
                assertEquals(KeyCleanup.PENDING, deathImage.vault.keyCleanup(OPENAI_KEY))
                assertEquals(KeyCleanup.CLEAN, deathImage.vault.retryKeyCleanup(OPENAI_KEY))
                assertEquals(listOf(2L), toy(deathImage).keyGenerations(OPENAI_KEY))
                assertEquals(NEW, deathImage.vault.leased(OPENAI_KEY, 2))
            } else {
                assertEquals(KeyCleanup.NEEDS_ROTATION, deathImage.vault.keyCleanup(OPENAI_KEY))
                assertEquals(KeyCleanup.NEEDS_ROTATION, deathImage.vault.retryKeyCleanup(OPENAI_KEY))
                assertEquals(listOf(2L), toy(deathImage).keyGenerations(OPENAI_KEY))
            }

            // An owner change in the process makes floor 3 durable and deletes the key of 2.
            assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEWEST))
            assertEquals(listOf(3L), cipher.keyGenerations(OPENAI_KEY))
            assertEquals(KeyCleanup.CLEAN, p.vault.keyCleanup(OPENAI_KEY))
        }
    }

    @Test
    fun aContradictoryFenceRecordAtTheRetryDeletesNoKeyOfTheFloor() {
        for (floor in listOf(1L, 2L)) for (restart in listOf(false, true)) for (other in listOf(floor - 1, floor + 1)) {
            val label = "floor $floor restart $restart fence $other"
            val failed = failedWriteAndFailedDeletion(floor)
            val p = if (restart) failed.forkAfterProcessDeath() else failed
            val cipher = toy(p)
            val keys = cipher.keyGenerations(OPENAI_KEY)
            assertEquals(label, if (restart) KeyCleanup.NEEDS_ROTATION else KeyCleanup.PENDING, p.vault.keyCleanup(OPENAI_KEY))

            // The fence record changes after the load (a second writer or a rollback).
            p.disk.put(VaultFormat.fenceName(OPENAI_KEY), VaultFormat.encodeFence(OPENAI_KEY, other))
            p.disk.steps.clear()
            cipher.destroyed.clear()
            val result = p.vault.retryKeyCleanup(OPENAI_KEY)
            assertTrue(label, result != KeyCleanup.CLEAN)
            assertTrue(label, cipher.destroyed.isEmpty())
            assertTrue(label, p.disk.steps.isEmpty())
            assertEquals(label, keys, cipher.keyGenerations(OPENAI_KEY))
            assertTrue(label, cipher.hasKey(OPENAI_KEY, floor))
            if (restart && floor == 1L) {
                // Nothing below floor 1 can exist, so the retry makes no call at all.
                assertEquals(label, KeyCleanup.NEEDS_ROTATION, result)
            } else {
                // The retry read the fence record and failed the slot closed: no stage, and later retries do nothing.
                assertEquals(label, KeyCleanup.PENDING, result)
                assertNull(label, p.vault.stage(OPENAI_KEY, NEWEST.toCharArray()))
                assertEquals(label, KeyCleanup.PENDING, p.vault.retryKeyCleanup(OPENAI_KEY))
                assertTrue(label, cipher.destroyed.isEmpty())
            }
        }
    }

    private companion object {
        const val OLD = "canary-openai-old"
        const val NEW = "canary-openai-new"
        const val NEWEST = "canary-openai-newest"
    }
}
