package local.yajarvis.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class ClarifyGateTest {
    /** Holds tasks until the test runs them, so the test controls the order of the worker and the main thread. */
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(task: Runnable) {
            tasks.addLast(task)
        }
        fun runNext() = tasks.removeFirst().run()
    }

    private val calls = mutableListOf<String>()
    private val worker = Queue()
    private val main = Queue()
    private val gate = ClarifyGate({ calls += it; CommandResult.Reply("? $it") }, worker, main)
    private var changes = 0
    private val watch = gate.watch { changes++ }

    /** Runs the worker task and then the completion that it posted to the main thread. */
    private fun finish() {
        worker.runNext()
        main.runNext()
    }

    @Test fun deliversTheAnswerOfTheCurrentRequest() {
        assertTrue(gate.ask("поставь таймер"))
        assertTrue(gate.busy)
        assertTrue(gate.asking)
        assertNull(gate.answer)
        finish()
        assertEquals(listOf("поставь таймер"), calls)
        assertEquals(CommandResult.Reply("? поставь таймер"), gate.answer)
        assertFalse(gate.busy)
        assertFalse(gate.asking)
        assertEquals(2, changes)
    }

    @Test fun onlyOneRequestIsOutstanding() {
        assertTrue(gate.ask("a"))
        assertFalse(gate.ask("b"))
        assertEquals(1, worker.tasks.size)
        gate.forget()
        assertFalse(gate.ask("c"))
        assertEquals(1, worker.tasks.size)
        finish()
        assertTrue(worker.tasks.isEmpty())
        assertTrue(main.tasks.isEmpty())
        assertEquals(listOf("a"), calls)
        assertTrue(gate.ask("d"))
        finish()
        assertEquals(listOf("a", "d"), calls)
    }

    /** The Activity calls forget for an edit, a focus loss, a pause and the move to the audio screen. */
    @Test fun aStaleResultIsDroppedAndHoldsTheGateUntilTheCallReturns() {
        gate.ask("a")
        gate.forget()
        assertTrue(gate.busy)
        assertFalse(gate.asking)
        worker.runNext()
        assertTrue(gate.busy)
        main.runNext()
        assertNull(gate.answer)
        assertFalse(gate.busy)
        assertFalse(gate.asking)
    }

    @Test fun aStaleResultDoesNotReplaceANewerAnswer() {
        gate.ask("a")
        finish()
        gate.forget()
        assertNull(gate.answer)
        gate.ask("b")
        gate.forget()
        finish()
        assertNull(gate.answer)
    }

    @Test fun forgetClearsAnAnswerWithoutAnyRequest() {
        gate.ask("a")
        finish()
        gate.forget()
        assertNull(gate.answer)
        assertFalse(gate.busy)
        assertTrue(worker.tasks.isEmpty())
    }

    @Test fun aFailedCallReleasesTheGate() {
        val failing = ClarifyGate({ throw IllegalStateException("core") }, worker, main)
        failing.ask("a")
        try {
            worker.runNext()
        } catch (_: IllegalStateException) {
        }
        main.runNext()
        assertFalse(failing.busy)
        assertFalse(failing.asking)
        assertNull(failing.answer)
        assertTrue(failing.ask("b"))
    }

    @Test fun aRejectedTaskReleasesTheGate() {
        val rejecting = ClarifyGate({ CommandResult.Unsupported }, { throw RejectedExecutionException() }, main)
        try {
            rejecting.ask("a")
        } catch (_: RejectedExecutionException) {
        }
        assertFalse(rejecting.busy)
        assertFalse(rejecting.asking)
    }

    @Test fun aClosedWatchGetsNoChanges() {
        watch.close()
        gate.ask("a")
        finish()
        assertEquals(0, changes)
    }
}
