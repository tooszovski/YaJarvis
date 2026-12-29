package local.yajarvis.credential.vault.platform

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.MonotonicClock
import org.junit.Assert.*
import org.junit.Test

class LocalReadinessTest {
    private class Clock : MonotonicClock {
        var time = 0L
        var fail = false
        override fun nowMillis(): Long {
            if (fail) throw IllegalStateException()
            return time
        }
    }

    private class Port : ReadinessPort {
        val calls = mutableListOf<String>()
        var keyOk = true
        var filesOk = true
        var cleanOk = true
        var keyAction: () -> Unit = {}
        var cleanAction: () -> Unit = {}
        override fun checkKey(gate: ReadinessGate): Boolean {
            gate.admit { calls += "key"; keyAction() }
            return keyOk
        }
        override fun checkFiles(gate: ReadinessGate): Boolean {
            gate.admit { calls += "files" }
            return filesOk
        }
        override fun cleanup(): Boolean { calls += "cleanup"; cleanAction(); return cleanOk }
    }

    private fun run(lifecycle: ReadinessLifecycle, port: Port, clock: Clock = Clock(), cancel: CancelSignal = CancelSignal(), budget: Long = 100): LocalReadinessResult =
        lifecycle.run(clock, cancel, budget) { port }

    @Test fun successAndFailuresNeverSkipCleanupOrReportFalseReady() {
        for ((key, files, expected, calls) in listOf(
            Quad(true, true, LocalReadinessResult.READY, listOf("key", "files", "cleanup")),
            Quad(false, true, LocalReadinessResult.FAILED, listOf("key", "cleanup")),
            Quad(true, false, LocalReadinessResult.FAILED, listOf("key", "files", "cleanup"))
        )) {
            val port = Port().apply { keyOk = key; filesOk = files }
            assertEquals(expected, run(ReadinessLifecycle(), port))
            assertEquals(calls, port.calls)
        }
        val port = Port().apply { keyAction = { throw IllegalStateException() } }
        assertEquals(LocalReadinessResult.FAILED, run(ReadinessLifecycle(), port))
        assertEquals(listOf("key", "cleanup"), port.calls)
    }

    private data class Quad(val key: Boolean, val files: Boolean, val result: LocalReadinessResult, val calls: List<String>)

    @Test fun cancellationAndDeadlinePreventTheNextStage() {
        for (cancelled in listOf(true, false)) {
            val clock = Clock()
            val signal = CancelSignal()
            val port = Port().apply { keyAction = { if (cancelled) signal.cancel() else clock.time = 100 } }
            assertEquals(if (cancelled) LocalReadinessResult.CANCELLED else LocalReadinessResult.TIMEOUT,
                run(ReadinessLifecycle(), port, clock, signal))
            assertEquals(listOf("key", "cleanup"), port.calls)
        }
    }

    @Test fun gateStopsBeforeTheNextOperationAndKeepsTheFirstReason() {
        for (cancelled in listOf(true, false)) {
            val clock = Clock()
            val signal = CancelSignal()
            val gate = ReadinessGate(clock, signal, 100)
            val calls = mutableListOf<String>()
            gate.admit { calls += "first" }
            if (cancelled) signal.cancel() else clock.time = 100
            try {
                gate.admit { calls += "second" }
                fail("operation admitted after stop")
            } catch (_: ReadinessStop) { }
            if (!cancelled) signal.cancel()
            assertEquals(if (cancelled) LocalReadinessResult.CANCELLED else LocalReadinessResult.TIMEOUT, gate.poll())
            assertEquals(listOf("first"), calls)
        }
    }

    @Test fun stopBeforeOpenDoesNotStartAnyOperation() {
        val signal = CancelSignal().apply { cancel() }
        var opened = false
        assertEquals(LocalReadinessResult.CANCELLED, ReadinessLifecycle().run(Clock(), signal, 100) { opened = true; Port() })
        assertFalse(opened)
    }

    @Test fun blockedAdmittedCallKeepsLifecycleBusyUntilCleanup() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val signal = CancelSignal()
        val lifecycle = ReadinessLifecycle()
        val port = Port().apply { keyAction = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        val result = AtomicReference<LocalReadinessResult>()
        val worker = Thread { result.set(run(lifecycle, port, cancel = signal)) }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            signal.cancel()
            assertEquals(LocalReadinessResult.BUSY, run(lifecycle, Port()))
        } finally { release.countDown(); worker.join(5000) }
        assertFalse(worker.isAlive)
        assertEquals(LocalReadinessResult.CANCELLED, result.get())
        assertEquals(listOf("key", "cleanup"), port.calls)
    }

    @Test fun cleanupFailureLocksOutEvenAfterLateTimeout() {
        for (late in listOf(false, true)) {
            val lifecycle = ReadinessLifecycle()
            val clock = Clock()
            val port = Port().apply { cleanOk = false; cleanAction = { if (late) clock.time = 100 } }
            assertEquals(LocalReadinessResult.CLEANUP_FAILED, run(lifecycle, port, clock))
            var opened = false
            assertEquals(LocalReadinessResult.CLEANUP_FAILED, lifecycle.run(clock, CancelSignal(), 100) { opened = true; Port() })
            assertFalse(opened)
        }
    }

    @Test fun timeoutDuringSuccessfulCleanupCannotReturnReady() {
        val clock = Clock()
        val port = Port().apply { cleanAction = { clock.time = 100 } }
        assertEquals(LocalReadinessResult.TIMEOUT, run(ReadinessLifecycle(), port, clock))
    }

    @Test fun throwingClockFailsClosedAndStillCleans() {
        val clock = Clock()
        val port = Port().apply { keyAction = { clock.fail = true } }
        assertEquals(LocalReadinessResult.FAILED, run(ReadinessLifecycle(), port, clock))
        assertEquals(listOf("key", "cleanup"), port.calls)
        val initial = Clock().apply { fail = true }
        var opened = false
        assertEquals(LocalReadinessResult.FAILED, ReadinessLifecycle().run(initial, CancelSignal(), 100) { opened = true; Port() })
        assertFalse(opened)
    }

    @Test fun invalidBudgetDoesNotOpenOrReadClock() {
        for (budget in listOf(Long.MIN_VALUE, 0L, 15_001L, Long.MAX_VALUE)) {
            var opened = false
            assertEquals(LocalReadinessResult.TIMEOUT, ReadinessLifecycle().run(Clock().apply { fail = true }, CancelSignal(), budget) { opened = true; Port() })
            assertFalse(opened)
        }
    }

    @Test fun deadlineDuringOpenCleansWithoutStartingKey() {
        val clock = Clock()
        val port = Port()
        assertEquals(LocalReadinessResult.TIMEOUT, ReadinessLifecycle().run(clock, CancelSignal(), 100) {
            clock.time = 100
            port
        })
        assertEquals(listOf("cleanup"), port.calls)
    }

    @Test fun blockedCleanupRemainsBusyAndCancellationIsObserved() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val signal = CancelSignal()
        val lifecycle = ReadinessLifecycle()
        val port = Port().apply { cleanAction = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        val result = AtomicReference<LocalReadinessResult>()
        val worker = Thread { result.set(run(lifecycle, port, cancel = signal)) }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            signal.cancel()
            assertEquals(LocalReadinessResult.BUSY, run(lifecycle, Port()))
        } finally { release.countDown(); worker.join(5000) }
        assertFalse(worker.isAlive)
        assertEquals(LocalReadinessResult.CANCELLED, result.get())
    }

    @Test fun cleanupExceptionPermanentlyLocksLifecycle() {
        val lifecycle = ReadinessLifecycle()
        val port = Port().apply { cleanAction = { throw IllegalStateException() } }
        assertEquals(LocalReadinessResult.CLEANUP_FAILED, run(lifecycle, port))
        assertEquals(LocalReadinessResult.CLEANUP_FAILED, run(lifecycle, Port()))
    }

    @Test fun admittedTransactionDrainsBeforeStopAndCleanup() {
        val signal = CancelSignal()
        val calls = mutableListOf<String>()
        val port = object : ReadinessPort {
            override fun checkKey(gate: ReadinessGate) = true
            override fun checkFiles(gate: ReadinessGate): Boolean {
                gate.admit { calls += "replace start"; signal.cancel(); calls += "replace end" }
                gate.admit { calls += "read" }
                return true
            }
            override fun cleanup(): Boolean { calls += "cleanup"; return true }
        }
        assertEquals(LocalReadinessResult.CANCELLED, ReadinessLifecycle().run(Clock(), signal, 100) { port })
        assertEquals(listOf("replace start", "replace end", "cleanup"), calls)
    }

    @Test fun exactCleanupStopsOnOperationErrorAndRejectsNonDirectory() {
        val calls = mutableListOf<String>()
        val steps = object : ReadinessCleanupSteps {
            var state = ExactReadinessCleanup.DIRECTORY
            var fail = false
            override fun directoryState(directory: java.io.File) = state
            override fun unlink(file: java.io.File) { calls += file.name; if (fail) throw IllegalStateException() }
            override fun rmdir(directory: java.io.File) { calls += "rmdir"; state = ExactReadinessCleanup.ABSENT }
            override fun sync(parent: java.io.File): Boolean { calls += "sync"; return true }
        }
        val dir = java.io.File("/owned/isolated")
        steps.state = -1
        assertFalse(ExactReadinessCleanup.remove(dir, "vault.ready", steps))
        assertTrue(calls.isEmpty())
        steps.state = ExactReadinessCleanup.DIRECTORY
        steps.fail = true
        try { ExactReadinessCleanup.remove(dir, "vault.ready", steps); fail("expected failure") } catch (_: IllegalStateException) { }
        assertEquals(listOf("vault.ready"), calls)
        calls.clear()
        steps.fail = false
        assertTrue(ExactReadinessCleanup.remove(dir, "vault.ready", steps))
        assertEquals(listOf("vault.ready", "vault.ready.tmp", "rmdir", "sync"), calls)
    }
}
