package local.yajarvis.connected.session

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.connected.state.ConnectedStateRepository
import local.yajarvis.connected.state.CredentialStore
import local.yajarvis.connected.state.FloorReservation
import local.yajarvis.connected.state.MutationRefusal
import local.yajarvis.connected.state.StageId
import local.yajarvis.credential.vault.KeyCleanup
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-224: the credential save as an explicit QUEUED, STAGING, COMMITTING, DONE operation. The order of events comes
 * from latches only. A paused writer continues only after an explicit release from the test thread; the bounded waits
 * run on the test thread and only stop a hung test. No sleep, no network, synthetic values only.
 */
class SaveAdmissionTest {

    @Test
    fun aQueuedSaveIsErasedBeforeTheWriterRunsAndNeverReachesTheVaultOrTheRepository() {
        for (mode in listOf(LEAVE, SHUTDOWN, TICK, NO_TICK)) {
            val rig = Rig()
            rig.saveCredential(YANDEX, TOKEN_CANARY)
            val before = rig.state(YANDEX)
            rig.typeEntry(YANDEX, NEW_TOKEN_CANARY)
            rig.queueSave()
            val pending = checkNotNull(rig.session.pendingSaveBufferForErasureCheck())
            assertFalse(mode, allZero(pending))
            val staged = rig.provisioning.secrets.size
            val calls = rig.store.repositoryCalls()

            when (mode) {
                LEAVE -> rig.session.leave()
                SHUTDOWN -> rig.session.shutdown()
                TICK -> {
                    rig.clock.now += CredentialEntry.IDLE_MILLIS
                    rig.session.tick()
                }
                else -> rig.clock.now += CredentialEntry.IDLE_MILLIS
            }
            if (mode != NO_TICK) {
                // Erased on the calling thread, before the writer runs.
                assertTrue(mode, allZero(pending))
                assertNull(mode, rig.session.pendingSaveBufferForErasureCheck())
            }

            rig.writer.runAll()
            // Without a tick the writer checks the deadline itself and erases the copy without a stage call.
            assertTrue(mode, allZero(pending))
            assertEquals(mode, staged, rig.provisioning.secrets.size)
            assertEquals(mode, calls, rig.store.repositoryCalls())
            assertEquals(mode, before, rig.state(YANDEX))
            if (mode == TICK || mode == NO_TICK) assertEquals(mode, SessionText.IDLE_ERASED, rig.projection().notice)
            assertTrue(mode, rig.transport.calls.isEmpty())
        }
    }

    @Test
    fun lifecycleDuringABlockedStageReturnsAtOnceAndTheStageIsNeverCommitted() {
        for (mode in listOf(LEAVE, SHUTDOWN, TICK, NO_TICK)) {
            val rig = Rig()
            val pause = Pause()
            rig.provisioning.afterStage = { pause.hold() }
            rig.typeEntry(YANDEX, TOKEN_CANARY)
            rig.queueSave()
            val worker = WriterWorker(rig)
            try {
                pause.awaitReached("$mode: stage")
                // The main-thread actions end while the stage call is still blocked on the writer.
                runWhileWriterBlocked(mode) {
                    when (mode) {
                        LEAVE -> rig.session.leave()
                        SHUTDOWN -> rig.session.shutdown()
                        TICK -> {
                            rig.clock.now += CredentialEntry.IDLE_MILLIS
                            rig.session.tick()
                        }
                        else -> rig.clock.now += CredentialEntry.IDLE_MILLIS
                    }
                    rig.session.projection()
                    rig.session.isRemoteBusy()
                }
                // The stage call is still on the latch: nothing after it ran yet.
                pause.assertHolding(mode)
            } finally {
                pause.release()
            }
            worker.join(mode)
            rig.writer.runAll()

            // After the stage call: the copy is erased, the stage is gone, the repository was never called.
            assertTrue(mode, allZero(rig.provisioning.secrets.single()))
            assertFalse(mode, rig.vault.holdsStage(rig.provisioning.stages.single()))
            assertEquals(mode, 0, rig.store.repositoryCalls())
            assertEquals(mode, CredentialStatus.MISSING, rig.state(YANDEX).status)
            if (mode == TICK || mode == NO_TICK) assertEquals(mode, SessionText.IDLE_ERASED, rig.projection().notice)
            else assertNull(mode, rig.projection().notice)
        }
    }

    @Test
    fun leaveBeforeTheCommitBoundaryWinsAndTheRepositoryIsNeverCalled() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val before = rig.state(YANDEX)
        val calls = rig.store.repositoryCalls()
        val pause = Pause()
        rig.session.beforeCommitAdmissionHook = { pause.hold() }
        rig.typeEntry(YANDEX, NEW_TOKEN_CANARY)
        rig.queueSave()
        val worker = WriterWorker(rig)
        try {
            pause.awaitReached("commit admission")
            runWhileWriterBlocked("leave") {
                rig.session.leave()
                rig.session.projection()
            }
            // The leave ended before the commit admission check ran.
            pause.assertHolding("leave")
        } finally {
            pause.release()
        }
        worker.join("leave")
        rig.session.beforeCommitAdmissionHook = null
        rig.writer.runAll()

        assertEquals(calls, rig.store.repositoryCalls())
        assertEquals(before, rig.state(YANDEX))
        assertTrue(allZero(rig.provisioning.secrets.last()))
        assertFalse(rig.vault.holdsStage(rig.provisioning.stages.last()))
        // Nothing was fenced: the old value is still the one that a request would carry.
        assertTrue(leasedValueIs(rig, before.generation, TOKEN_CANARY))
    }

    @Test
    fun anAdmittedCommitEndsWithItsRealReceiptWhileLeaveAndProjectionReturnAtOnce() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val before = rig.state(YANDEX)
        val fences = rig.store.count("fence")
        val commits = rig.store.count("commitStaged")
        val pause = Pause()
        rig.typeEntry(YANDEX, NEW_TOKEN_CANARY)
        rig.store.beforeFence = { pause.hold() }
        rig.queueSave()
        val worker = WriterWorker(rig)
        try {
            pause.awaitReached("store after the commit admission")
            // The writer stays inside the storage call until the release below. A main-thread action that needs the
            // session lock while the writer holds it during storage I/O cannot end, and the bounded wait fails.
            runWhileWriterBlocked("leave") {
                rig.session.leave()
                rig.session.projection()
                // A new epoch of the same screen: the late receipt notice must not appear in it.
                rig.session.enter(SessionScreen.CREDENTIALS)
                rig.session.projection()
            }
            pause.assertHolding("leave")
            assertEquals(fences + 1, rig.store.count("fence"))
            assertEquals(commits, rig.store.count("commitStaged"))
        } finally {
            pause.release()
        }
        worker.join("leave")
        rig.store.beforeFence = null
        rig.writer.runAll()

        // Exactly one real write: no rollback, no second attempt.
        assertEquals(fences + 1, rig.store.count("fence"))
        assertEquals(commits + 1, rig.store.count("commitStaged"))
        val after = rig.state(YANDEX)
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, after.status)
        assertEquals(before.generation + 1, after.generation)
        assertTrue(leasedValueIs(rig, after.generation, NEW_TOKEN_CANARY))
        // The slot states the truth; the stale notice is not shown, and nothing claims that the save was cancelled.
        val projection = rig.projection()
        assertNull(projection.notice)
        assertTrue(rig.slot(YANDEX).revocationText!!.contains(SessionText.LOGICAL_REVOCATION))
        assertEquals(SessionText.status(CredentialStatus.CONFIGURED_UNVERIFIED, false), rig.slot(YANDEX).statusText)
        assertTrue(rig.provisioning.secrets.all { allZero(it) })
    }

    @Test
    fun aCancelledStageNeverTouchesTheNextSaveAndOnlyTheNewValueIsCommittedOnce() {
        val rig = Rig()
        val pause = Pause()
        rig.provisioning.afterStage = {
            // One pause only: the stage of the next save runs freely.
            rig.provisioning.afterStage = null
            pause.hold()
        }
        rig.typeEntry(YANDEX, TOKEN_CANARY)
        rig.queueSave()
        val worker = WriterWorker(rig)
        val next = AtomicReference<CharArray?>()
        try {
            pause.awaitReached("first stage")
            runWhileWriterBlocked("re-entry") {
                rig.session.leave()
                // Re-entry and a new save while the cancelled stage call has not returned. No writer task runs here.
                rig.session.enter(SessionScreen.CREDENTIALS)
                accepted(rig.session.beginCredentialEntry(YANDEX))
                accepted(rig.session.acceptEntryNotice())
                for (c in NEW_TOKEN_CANARY) accepted(rig.session.typeCredentialChar(c))
                // The slot is still empty: no replacement step.
                accepted(rig.session.saveCredentialEntry())
                next.set(rig.session.pendingSaveBufferForErasureCheck())
            }
            pause.assertHolding("re-entry")
        } finally {
            pause.release()
        }
        worker.join("re-entry")
        val buffer = checkNotNull(next.get())

        // The old completion did not erase the new buffer, committed nothing and showed no notice in the new epoch.
        assertTrue(buffer.contentEquals(NEW_TOKEN_CANARY.toCharArray()))
        assertTrue(allZero(rig.provisioning.secrets.first()))
        assertFalse(rig.vault.holdsStage(rig.provisioning.stages.first()))
        assertEquals(0, rig.store.repositoryCalls())
        assertEquals(CredentialStatus.MISSING, rig.state(YANDEX).status)
        assertNull(rig.projection().notice)

        rig.writer.runAll()
        assertTrue(allZero(buffer))
        assertEquals(2, rig.provisioning.secrets.size)
        assertTrue(rig.provisioning.secrets.all { allZero(it) })
        assertEquals(1, rig.store.count("fence"))
        assertEquals(1, rig.store.count("commitStaged"))
        val after = rig.state(YANDEX)
        assertEquals(CredentialStatus.CONFIGURED_UNVERIFIED, after.status)
        assertTrue(leasedValueIs(rig, after.generation, NEW_TOKEN_CANARY))
        assertTrue(rig.projection().notice!!.contains(SessionText.NO_REQUEST_AFTER_SAVE))
    }

    @Test
    fun anExhaustedGenerationWithNeedsRotationOffersNoRetryAndRefusesSaveAndRemoval() {
        val store = TerminalStore()
        val provisioning = TerminalProvisioning(store)
        val writer = ManualRunner()
        val repository = ConnectedStateRepository(store)
        val session = ConnectedSession(repository, provisioning, FakeClock(), writer, ManualRunner(), OPEN_GATES)
        session.start()
        writer.runAll()
        session.enter(SessionScreen.CREDENTIALS)
        val terminal = CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, Long.MAX_VALUE - 1)
        assertEquals(terminal, repository.snapshot().credential(YANDEX))

        fun view() = session.projection().credentials.single { it.slot == YANDEX }
        // The explicit NEEDS_ROTATION text, and no retry button or retry call.
        assertEquals(KeyCleanup.NEEDS_ROTATION, view().keyCleanup)
        assertFalse(view().canRetryCleanup)
        assertEquals(SessionText.cleanup(KeyCleanup.NEEDS_ROTATION), view().revocationText)
        assertTrue(view().revocationText!!.contains("Если счётчик исчерпан"))
        assertRefused(ActionRefusal.INVALID_INPUT, session.retryKeyCleanup(YANDEX))
        writer.runAll()
        assertEquals(0, provisioning.retries)

        // A save is refused with GENERATION_EXHAUSTED: no fence, no commit, the copy erased and the stage removed.
        accepted(session.beginCredentialEntry(YANDEX))
        accepted(session.acceptEntryNotice())
        for (c in NEW_TOKEN_CANARY) accepted(session.typeCredentialChar(c))
        accepted(session.saveCredentialEntry())
        accepted(session.confirmCredentialReplacement())
        val pending = checkNotNull(session.pendingSaveBufferForErasureCheck())
        writer.runAll()
        val exhausted = SessionText.refusal(MutationRefusal.GENERATION_EXHAUSTED)
        assertEquals(exhausted, session.projection().notice)
        assertTrue(allZero(pending))
        assertTrue(allZero(provisioning.secrets.single()))
        assertTrue(store.staged.isEmpty())
        assertEquals(terminal, repository.snapshot().credential(YANDEX))

        // A removal is refused the same way.
        accepted(session.requestCredentialRemoval(YANDEX))
        accepted(session.confirmCredentialRemoval(YANDEX))
        writer.runAll()
        assertEquals(exhausted, session.projection().notice)
        assertEquals(terminal, repository.snapshot().credential(YANDEX))
        assertTrue(store.mutations().isEmpty())

        // Still no retry: no new recovery flow.
        assertFalse(view().canRetryCleanup)
        assertEquals(KeyCleanup.NEEDS_ROTATION, view().keyCleanup)
        assertEquals(0, provisioning.retries)
    }

    /** A synthetic store: the Yandex slot is one step below the end of the generation counter. */
    private class TerminalStore : CredentialStore {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        val staged: MutableSet<StageId> = Collections.synchronizedSet(HashSet())

        fun mutations(): List<String> =
            synchronized(calls) { calls.filter { it == "fence" || it == "commitStaged" || it == "commit" } }

        override fun loadStatus(): Map<CredentialSlot, CredentialState> =
            mapOf(YANDEX to CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, Long.MAX_VALUE - 1))

        override fun reserveFloor(slot: CredentialSlot, generation: Long): FloorReservation {
            calls += "fence"
            return FloorReservation.NOT_WRITTEN
        }

        override fun holdsStage(stage: StageId): Boolean {
            calls += "holds"
            return stage in staged
        }

        override fun commitStaged(stage: StageId, generation: Long): Boolean {
            calls += "commitStaged"
            staged.remove(stage)
            return false
        }

        override fun commit(slot: CredentialSlot, state: CredentialState): Boolean {
            calls += "commit"
            return false
        }

        override fun discardStaged(stage: StageId) {
            calls += "discard"
            staged.remove(stage)
        }

        override fun provenFloor(slot: CredentialSlot): Long? = null
    }

    /** Synthetic provisioning over [TerminalStore]: NEEDS_ROTATION for the Yandex slot. */
    private class TerminalProvisioning(private val store: TerminalStore) : CredentialProvisioning {
        val secrets: MutableList<CharArray> = Collections.synchronizedList(ArrayList())
        var retries = 0
        private var serial = 0L

        override fun stage(slot: CredentialSlot, secret: CharArray): StageId {
            secrets += secret
            serial += 1
            return StageId(slot, serial).also { store.staged += it }
        }

        override fun discardAllStages() {
            store.staged.clear()
        }

        override fun keyCleanup(slot: CredentialSlot): KeyCleanup =
            if (slot == YANDEX) KeyCleanup.NEEDS_ROTATION else KeyCleanup.CLEAN

        override fun retryKeyCleanup(slot: CredentialSlot): KeyCleanup {
            retries += 1
            return KeyCleanup.NEEDS_ROTATION
        }
    }

    /**
     * One pause point on the writer. The writer waits in [hold] with no time limit and continues only after [release].
     * Only the test thread calls [release], in a finally block. The test thread uses bounded waits only.
     */
    private class Pause {
        private val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val passed = CountDownLatch(1)

        /** Writer side. An interrupt does not end the wait: only [release] does. */
        fun hold() {
            reached.countDown()
            var interrupted = false
            while (released.count > 0L) {
                try {
                    released.await()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            passed.countDown()
            if (interrupted) Thread.currentThread().interrupt()
        }

        /** Test side: a bounded wait until the writer is in [hold]. */
        fun awaitReached(what: String) = awaitLatch(reached, "pause not reached: $what")

        /** Test side: the writer reached [hold] and did not continue after it. Not only "the thread is alive". */
        fun assertHolding(what: String) {
            assertEquals("pause not reached: $what", 0L, reached.count)
            assertEquals("the writer continued without a release: $what", 1L, passed.count)
        }

        fun release() = released.countDown()
    }

    /**
     * Runs the next writer task on its own thread. A failure of the task (also an assertion in a hook) goes to the
     * test thread in [join].
     */
    private class WriterWorker(rig: Rig) {
        private val failure = AtomicReference<Throwable?>()
        private val thread = Thread {
            try {
                check(rig.writer.runNext()) { "no writer task" }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }

        init {
            thread.isDaemon = true
            thread.start()
        }

        /** Test side: a bounded wait for the end of the task. A task that did not end or that failed fails the test. */
        fun join(what: String) {
            thread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
            assertFalse("writer did not end: $what", thread.isAlive)
            failure.get()?.let { throw AssertionError("writer failed: $what", it) }
        }
    }

    private companion object {
        const val LEAVE = "leave"
        const val SHUTDOWN = "shutdown"
        const val TICK = "timeout with tick"
        const val NO_TICK = "timeout without tick"
        const val WAIT_SECONDS = 5L

        /** Opens the credential screen and types [value] for [slot]. Drains the writer before the save. */
        fun Rig.typeEntry(slot: CredentialSlot, value: String) {
            session.enter(SessionScreen.CREDENTIALS)
            writer.runAll()
            accepted(session.beginCredentialEntry(slot))
            accepted(session.acceptEntryNotice())
            for (c in value) accepted(session.typeCredentialChar(c))
        }

        /** Queues the save of the typed entry, with the replacement step when the slot holds a value. No writer run. */
        fun Rig.queueSave() {
            accepted(session.saveCredentialEntry())
            if (projection().entry?.step == EntryStep.CONFIRM_REPLACE) accepted(session.confirmCredentialReplacement())
        }

        /** A bounded wait on the test thread only. A worker never uses it. */
        fun awaitLatch(latch: CountDownLatch, what: String) {
            assertTrue("timeout: $what", latch.await(WAIT_SECONDS, TimeUnit.SECONDS))
        }

        /**
         * Runs [block] as the main thread on another thread and checks that it ends while the writer is still
         * blocked. A block that waits for the writer fails the test here.
         */
        fun runWhileWriterBlocked(what: String, block: () -> Unit) {
            val done = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val main = Thread {
                try {
                    block()
                } catch (e: Throwable) {
                    failure.set(e)
                } finally {
                    done.countDown()
                }
            }
            main.isDaemon = true
            main.start()
            awaitLatch(done, "the main thread waited for the writer: $what")
            failure.get()?.let { throw AssertionError("main-thread action failed: $what", it) }
        }

        /** True when the lease of [generation] carries exactly [expected]. The value is never printed. */
        fun leasedValueIs(rig: Rig, generation: Long, expected: String): Boolean {
            val lease = rig.leases.leaseIfGeneration(YANDEX, generation) ?: return false
            val buffer = ByteArray(4096)
            return try {
                val count = lease.copyInto(buffer, 0, buffer.size)
                count == expected.length && String(buffer, 0, count, Charsets.US_ASCII) == expected
            } finally {
                lease.close()
                buffer.fill(0)
            }
        }
    }
}
