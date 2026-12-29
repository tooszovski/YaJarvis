package local.yajarvis.connected.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shutdown result for the composition: [ConnectedSession.cleanupSucceeded]. The composition calls it in a writer
 * task behind a remote task, both queued after [ConnectedSession.shutdown]. Here the manual workers run in the same
 * order: first the remote queue, then the writer queue. Synthetic values only, no network.
 */
class CleanupResultTest {

    /** The remote barrier and then the writer barrier of the composition, with the manual workers. */
    private fun Rig.barrier() {
        remote.runAll()
        writer.runAll()
    }

    /** An active catalog load on the scenario screen. The remote worker has not run it yet. */
    private fun Rig.activeCatalogLoad() {
        saveCredential(YANDEX, TOKEN_CANARY)
        session.enter(SessionScreen.SCENARIOS)
        writer.runAll()
        accepted(session.requestCatalogLoad())
        accepted(session.confirmCatalogLoad(checkNotNull(projection().scenarios.catalogNotice).serial))
        assertTrue(session.isRemoteBusy())
    }

    @Test
    fun aShutdownWithAConfirmedDiscardSucceedsAfterTheBarrier() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        rig.writer.runAll()
        val discards = rig.provisioning.discards
        rig.session.shutdown()
        rig.barrier()
        assertEquals(discards + 1, rig.provisioning.discards)
        assertTrue(rig.session.cleanupSucceeded())
        assertTrue(rig.transport.calls.isEmpty())
    }

    @Test
    fun noShutdownIsNoSuccess() {
        val rig = Rig()
        // Idle and drained, but not shut down.
        rig.barrier()
        assertFalse(rig.session.cleanupSucceeded())
        // A leave also discards, but it is not a shutdown.
        rig.session.enter(SessionScreen.CREDENTIALS)
        rig.session.leave()
        rig.barrier()
        assertFalse(rig.session.cleanupSucceeded())
        rig.session.shutdown()
        rig.barrier()
        assertTrue(rig.session.cleanupSucceeded())
    }

    @Test
    fun aPendingDiscardIsNoSuccessUntilTheWriterRanIt() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        rig.writer.runAll()
        rig.session.shutdown()
        assertEquals(1, rig.writer.pending)
        assertFalse(rig.session.cleanupSucceeded())
        rig.barrier()
        assertEquals(0, rig.writer.pending)
        assertTrue(rig.session.cleanupSucceeded())
    }

    @Test
    fun anActiveOperationAndItsPendingCompletionAreNoSuccessUntilTheRemoteThenWriterBarrier() {
        val rig = Rig()
        rig.activeCatalogLoad()
        rig.session.shutdown()
        // The writer alone is not enough: the operation is still active.
        rig.writer.runAll()
        assertTrue(rig.session.isRemoteBusy())
        assertFalse(rig.session.cleanupSucceeded())
        // The remote worker ends the cancelled operation and queues its completion on the writer.
        rig.remote.runAll()
        assertEquals(1, rig.writer.pending)
        assertFalse(rig.session.cleanupSucceeded())
        rig.writer.runAll()
        assertFalse(rig.session.isRemoteBusy())
        assertTrue(rig.session.cleanupSucceeded())
        // The cancelled operation never started.
        assertTrue(rig.transport.calls.isEmpty())
    }

    @Test
    fun aRejectedDiscardLatchesTheFailure() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        rig.writer.runAll()
        val discards = rig.provisioning.discards
        rig.writer.accepting = false
        rig.session.shutdown()
        rig.barrier()
        // No active operation and no pending write: only the failure is left.
        assertFalse(rig.session.isRemoteBusy())
        assertEquals(0, rig.writer.pending)
        assertEquals(discards, rig.provisioning.discards)
        assertFalse(rig.session.cleanupSucceeded())
        // A later discard that works does not clear the latch.
        rig.writer.accepting = true
        rig.session.leave()
        rig.barrier()
        assertEquals(discards + 1, rig.provisioning.discards)
        assertFalse(rig.session.cleanupSucceeded())
    }

    @Test
    fun aRejectedCompletionLatchesTheFailure() {
        val rig = Rig()
        rig.activeCatalogLoad()
        rig.session.shutdown()
        rig.writer.runAll()
        // The writer refuses the completion of the operation.
        rig.writer.accepting = false
        rig.remote.runAll()
        assertFalse(rig.session.isRemoteBusy())
        assertEquals(0, rig.writer.pending)
        assertFalse(rig.session.cleanupSucceeded())
        assertTrue(rig.transport.calls.isEmpty())
    }

    @Test
    fun aDiscardThatThrowsLatchesTheFailure() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        rig.writer.runAll()
        val discards = rig.provisioning.discards
        rig.provisioning.discardThrows = true
        rig.session.shutdown()
        rig.barrier()
        assertTrue(rig.provisioning.discards > discards)
        assertFalse(rig.session.isRemoteBusy())
        assertEquals(0, rig.writer.pending)
        assertFalse(rig.session.cleanupSucceeded())
        // A later discard that works does not clear the latch.
        rig.provisioning.discardThrows = false
        rig.session.leave()
        rig.barrier()
        assertFalse(rig.session.cleanupSucceeded())
    }

    @Test
    fun aDiscardThatThrowsBeforeShutdownAlsoLatchesTheFailure() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        rig.writer.runAll()
        rig.provisioning.discardThrows = true
        rig.session.leave()
        rig.barrier()
        rig.provisioning.discardThrows = false
        rig.session.shutdown()
        rig.barrier()
        assertEquals(0, rig.writer.pending)
        assertFalse(rig.session.cleanupSucceeded())
    }
}
