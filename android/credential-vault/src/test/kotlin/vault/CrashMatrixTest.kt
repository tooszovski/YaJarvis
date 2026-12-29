package local.yajarvis.credential.vault

import local.yajarvis.connected.state.MutationFailure
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.connected.state.MutationRefusal
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-172, F6: the crash matrix of the real repository over the real vault and the simulated disk.
 *
 * One change of a slot runs eight disk steps: the fence record (write temp, sync temp, rename, sync directory) and
 * then the value record (the same four steps). For each change kind, each step and each restart image:
 * - a process death before the step ([aProcessDeathBeforeEachStepNeverBringsAnOlderValueBack]);
 * - an I/O fault at the step, then a restart ([anIoFaultAtEachStepFailsClosedAndNeverBringsAnOlderValueBack]).
 * The process death image keeps every rename; the power loss image keeps only what was synced (see [SimulatedDisk]).
 *
 * Expected state after the restart:
 * - fence record not on the disk: the old state (no change was acknowledged; the old value is kept);
 * - fence record on the disk, value record not: STORAGE_UNAVAILABLE at the new generation (the old value is a
 *   tombstone);
 * - both on the disk: the new state.
 * In every case: after a durable fence no older value is ever leased again, no stage survives, the floor is known,
 * and a new value after the restart gets a higher generation and is the only one that is leased.
 */
class CrashMatrixTest {

    private enum class Op { FIRST_REPLACE, REPLACE, REMOVE, REJECT }

    private enum class Image { PROCESS_DEATH, POWER_LOSS }

    private val Op.oldGeneration get() = if (this == Op.FIRST_REPLACE) 0L else 1L
    private val Op.newGeneration get() = oldGeneration + 1

    private fun Op.oldState() =
        if (this == Op.FIRST_REPLACE) CredentialState(CredentialStatus.MISSING, 0)
        else CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1)

    private fun Op.newState() = when (this) {
        Op.FIRST_REPLACE, Op.REPLACE -> CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, newGeneration)
        Op.REMOVE -> CredentialState(CredentialStatus.MISSING, newGeneration)
        Op.REJECT -> CredentialState(CredentialStatus.REJECTED, newGeneration)
    }

    private fun Op.fenced() = CredentialState(CredentialStatus.STORAGE_UNAVAILABLE, newGeneration)

    private fun prepared(op: Op): VaultProcess {
        val p = VaultProcess()
        if (op != Op.FIRST_REPLACE) assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        p.disk.steps.clear()
        return p
    }

    private fun run(op: Op, p: VaultProcess): MutationReceipt = when (op) {
        Op.FIRST_REPLACE, Op.REPLACE -> p.replace(OPENAI_KEY, NEW)
        Op.REMOVE -> p.repo.removeCredential(OPENAI_KEY)
        Op.REJECT -> p.repo.rejectCredential(OPENAI_KEY, 1)
    }

    private fun restart(p: VaultProcess, image: Image) =
        if (image == Image.PROCESS_DEATH) p.afterProcessDeath() else p.afterPowerLoss()

    @Test
    fun eachChangeRunsTheFenceStepsBeforeTheValueSteps() {
        for (op in Op.entries) {
            val p = prepared(op)
            assertReceipt<MutationReceipt.Applied>(run(op, p))
            assertEquals("$op", STEPS, p.disk.steps)
        }
    }

    /**
     * YJ-194: the harness itself. Alternative timelines of one moment never share key store state; sequential
     * processes of one timeline do.
     */
    @Test
    fun siblingTimelinesHaveIndependentKeyStoresAndOneTimelineSharesItsKeyStore() {
        val p = VaultProcess()
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, OLD))
        val a = p.forkAfterProcessDeath()
        val b = p.forkAfterPowerLoss()
        // The process that continues deletes the key of generation 1 and makes the key of generation 2.
        assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEW))
        assertEquals(listOf(2L), (p.cipher as ToyCipher).keyGenerations(OPENAI_KEY))
        // Neither image sees that: each one still opens generation 1 and makes its own key of generation 2.
        for (image in listOf(a, b)) {
            assertEquals(listOf(1L), (image.cipher as ToyCipher).keyGenerations(OPENAI_KEY))
            assertEquals(OLD, image.vault.leased(OPENAI_KEY, 1))
            assertReceipt<MutationReceipt.Applied>(image.replace(OPENAI_KEY, NEWEST))
            assertEquals(NEWEST, image.vault.leased(OPENAI_KEY, 2))
        }
        assertEquals(NEW, p.vault.leased(OPENAI_KEY, 2))
        // A sequential restart of one timeline keeps the key store of that timeline.
        val later = a.afterProcessDeath()
        assertSame(a.cipher, later.cipher)
        assertEquals(NEWEST, later.vault.leased(OPENAI_KEY, 2))
    }

    @Test
    fun aProcessDeathBeforeEachStepNeverBringsAnOlderValueBack() {
        for (op in Op.entries) for (k in 0..STEPS.size) for (image in Image.entries) {
            val label = "$op death before step $k, $image"
            val p = prepared(op)
            var count = 0
            p.disk.onStep = { _, _ -> if (count++ == k) throw SimulatedDisk.ProcessDeath() else null }
            val died = try {
                assertReceipt<MutationReceipt.Applied>(run(op, p))
                false
            } catch (_: SimulatedDisk.ProcessDeath) {
                true
            }
            assertEquals(label, k < STEPS.size, died)
            // F6: nothing of the change was published before the fence record was durable.
            val published = p.repo.snapshot().credential(OPENAI_KEY)
            when {
                k <= FENCE_SYNC -> assertEquals(label, op.oldState(), published)
                k <= VALUE_SYNC -> assertEquals(label, op.fenced(), published)
                else -> assertEquals(label, op.newState(), published)
            }
            val fenceOnDisk = if (image == Image.PROCESS_DEATH) k > FENCE_RENAME else k > FENCE_SYNC
            val valueOnDisk = if (image == Image.PROCESS_DEATH) k > VALUE_RENAME else k > VALUE_SYNC
            checkRestart(label, op, restart(p, image), fenceOnDisk, valueOnDisk, fenceAcknowledged = k > FENCE_SYNC)
        }
    }

    @Test
    fun anIoFaultAtEachStepFailsClosedAndNeverBringsAnOlderValueBack() {
        for (op in Op.entries) for (k in STEPS.indices) {
            val faults = if (STEPS[k].second == SimulatedDisk.Step.RENAME) SimulatedDisk.Fault.entries
            else listOf(SimulatedDisk.Fault.FAILS)
            for (fault in faults) {
                val label = "$op $fault at step $k"
                val p = prepared(op)
                var count = 0
                p.disk.onStep = { _, _ -> if (count++ == k) fault else null }
                val before = p.repo.snapshot()
                val receipt = run(op, p)
                // Take both restart images now, before this process changes anything more. The process that
                // continues and the two images are three alternative timelines of the same moment: each one gets
                // its own copy of the disk AND of the key store (YJ-194), so that a key that one of them makes or
                // deletes never changes a sibling.
                val afterDeath = p.forkAfterProcessDeath()
                val afterPowerLoss = p.forkAfterPowerLoss()

                // A rename that fails after its effect, or a failed directory sync, leaves the new record visible.
                val afterEffect = fault == SimulatedDisk.Fault.FAILS_AFTER_EFFECT
                val fenceVisible = k >= FENCE_SYNC || (k == FENCE_RENAME && afterEffect)
                val fenceDurable = k > FENCE_SYNC
                val valueVisible = k == VALUE_SYNC || (k == VALUE_RENAME && afterEffect)
                checkInProcess(label, op, p, k, receipt, before)
                checkRestart("$label, process death", op, afterDeath, fenceVisible, valueVisible, fenceDurable)
                checkRestart("$label, power loss", op, afterPowerLoss, fenceDurable, false, fenceDurable)
            }
        }
    }

    /** The result in the process that saw the fault, and the rules for the rest of that process. */
    private fun checkInProcess(label: String, op: Op, p: VaultProcess, k: Int, receipt: MutationReceipt, before: Any) {
        val s = p.repo.snapshot()
        when {
            k < FENCE_RENAME -> {
                // The fence record certainly did not change: nothing published, the old value stays usable.
                assertRefused(MutationRefusal.FENCE_NOT_WRITTEN, receipt)
                assertTrue(label, before === s)
                if (op != Op.FIRST_REPLACE) assertEquals(label, OLD, p.vault.leased(OPENAI_KEY, 1))
                p.disk.onStep = null
                assertReceipt<MutationReceipt.Applied>(run(op, p))
                assertEquals(label, op.newState(), p.repo.snapshot().credential(OPENAI_KEY))
            }
            k <= FENCE_SYNC -> {
                // Uncertain fence: fail closed, floor unknown, no runtime retry of the slot.
                assertEquals(label, MutationFailure.FENCE_UNCERTAIN, assertReceipt<MutationReceipt.Failed>(receipt).reason)
                assertEquals(label, op.fenced(), s.credential(OPENAI_KEY))
                assertTrue(label, s.floorUnknown(OPENAI_KEY))
                assertNull(label, p.vault.leased(OPENAI_KEY, op.oldGeneration))
                assertNull(label, p.vault.stage(OPENAI_KEY, "canary-retry".toCharArray()))
                assertRefused(MutationRefusal.FLOOR_UNKNOWN, p.repo.removeCredential(OPENAI_KEY))
                assertRefused(MutationRefusal.FLOOR_UNKNOWN, p.repo.recoverCredentialFloor(OPENAI_KEY))
                // The other slots keep working.
                assertReceipt<MutationReceipt.Applied>(p.replace(GEMINI_KEY, "canary-gemini-1"))
            }
            else -> {
                // The fence is durable, the value record failed: fenced, never the old value, a retry is safe.
                assertEquals(label, MutationFailure.STORAGE_COMMIT_FAILED, assertReceipt<MutationReceipt.Failed>(receipt).reason)
                assertEquals(label, op.fenced(), s.credential(OPENAI_KEY))
                assertFalse(label, s.floorUnknown(OPENAI_KEY))
                assertNull(label, p.vault.leased(OPENAI_KEY, op.oldGeneration))
                assertNull(label, p.vault.leased(OPENAI_KEY, op.newGeneration))
                assertReceipt<MutationReceipt.Applied>(p.replace(OPENAI_KEY, NEWEST))
                assertEquals(label, NEWEST, p.vault.leased(OPENAI_KEY, op.newGeneration + 1))
            }
        }
    }

    private fun checkRestart(
        label: String,
        op: Op,
        next: VaultProcess,
        fenceOnDisk: Boolean,
        valueOnDisk: Boolean,
        fenceAcknowledged: Boolean
    ) {
        assertReceipt<MutationReceipt.Applied>(next.openReceipt)
        val s = next.repo.snapshot()
        val expected = when {
            !fenceOnDisk -> op.oldState()
            valueOnDisk -> op.newState()
            else -> op.fenced()
        }
        assertEquals(label, expected, s.credential(OPENAI_KEY))
        assertFalse(label, s.floorUnknown(OPENAI_KEY))
        // The old value: usable only when the restart reports the old state, never after an acknowledged fence.
        if (op != Op.FIRST_REPLACE) {
            val old = next.vault.leased(OPENAI_KEY, op.oldGeneration)
            if (fenceAcknowledged || fenceOnDisk) assertNull(label, old) else assertEquals(label, OLD, old)
        }
        // The new value: only at the new generation, only when its record is on the disk.
        val replacing = op == Op.FIRST_REPLACE || op == Op.REPLACE
        assertEquals(label, if (replacing && valueOnDisk) NEW else null, next.vault.leased(OPENAI_KEY, op.newGeneration))
        // No stage survives a restart; the other slots are untouched.
        for (slot in listOf(YANDEX, GEMINI_KEY, GROK_KEY)) {
            assertEquals(label, CredentialState(CredentialStatus.MISSING, 0), s.credential(slot))
        }
        // The new process continues above the floor, and only the newest value is leased.
        assertReceipt<MutationReceipt.Applied>(next.replace(OPENAI_KEY, NEWEST))
        val generation = next.repo.snapshot().credential(OPENAI_KEY).generation
        assertTrue(label, generation > expected.generation)
        assertEquals(label, NEWEST, next.vault.leased(OPENAI_KEY, generation))
        for (g in 0 until generation) assertNull("$label generation $g", next.vault.leased(OPENAI_KEY, g))
    }

    private companion object {
        const val OLD = "canary-openai-old"
        const val NEW = "canary-openai-new"
        const val NEWEST = "canary-openai-newest"

        val STEPS = listOf("slot2.fence", "slot2.value").flatMap { name -> SimulatedDisk.Step.entries.map { name to it } }
        const val FENCE_RENAME = 2
        const val FENCE_SYNC = 3
        const val VALUE_RENAME = 6
        const val VALUE_SYNC = 7
    }
}
