package local.yajarvis.connected.transport

import java.io.IOException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteHost
import org.junit.Assert.*
import org.junit.Test

/*
 * Fakes only: no DNS, connection, thread or sleep. Each rig is one attempt; rigs that share a DiagnosticLock stand
 * for later attempts in the same process.
 */
class HandshakeDiagnosticTest {
    @Test fun readyOnlyAfterWatchStopCloseReleaseAndDrain() {
        val rig = DiagRig()
        val watchStoppedAtClose = mutableListOf<Int>()
        rig.channel.onClose = { watchStoppedAtClose += rig.watch.stopped }
        assertEquals(HandshakeResult.READY, rig.run())
        assertEquals(listOf("open", "RESOLVE", "CONNECT", "HANDSHAKE", "close", "release", "close"), rig.log)
        // Both closes (worker close, then the close inside release) come after the watch stopped.
        assertEquals(listOf(1, 1), watchStoppedAtClose)
        assertEquals(1, rig.opens)
        rig.assertNoApplicationBytes()
        assertEquals(1, rig.watch.started)
        assertEquals(1, rig.watch.stopped)
        // The lock is free again: a later attempt runs.
        assertEquals(HandshakeResult.READY, DiagRig(rig.lock).run())
    }

    @Test fun rejectsBadFacts() {
        val bad = listOf(
            TlsFacts("TLSv1", null, 1, true) to HandshakeResult.PROTOCOL_REJECTED,
            TlsFacts("TLSv1.3", "h2", 1, true) to HandshakeResult.ALPN_REJECTED,
            TlsFacts("TLSv1.3", null, 0, true) to HandshakeResult.PEER_REJECTED,
            TlsFacts("TLSv1.3", null, 1, false) to HandshakeResult.HOSTNAME_REJECTED
        )
        for ((facts, expected) in bad) {
            val rig = DiagRig()
            rig.fake.facts = facts
            assertEquals(expected, rig.run())
            assertEquals(1, rig.opens)
            rig.assertNoApplicationBytes()
        }
    }

    @Test fun stopsOnDeadlineOrCancelWithoutRetry() {
        for (cancelled in listOf(false, true)) {
            val rig = DiagRig()
            rig.fake.hook = { if (cancelled) rig.cancel.cancel() else rig.clock.now += 1000 }
            assertEquals(if (cancelled) HandshakeResult.CANCELLED else HandshakeResult.TIMEOUT, rig.run())
            assertFalse(rig.log.contains("CONNECT"))
            assertEquals(1, rig.opens)
            rig.assertNoApplicationBytes()
        }
        for (failAt in listOf(Step.RESOLVE, Step.CONNECT, Step.HANDSHAKE)) {
            val rig = DiagRig()
            rig.fake.failAt = failAt
            assertEquals(HandshakeResult.CONNECT_FAILED, rig.run())
            assertEquals(1, rig.opens)
            assertEquals(1, rig.log.count { it == failAt.name })
        }
    }

    @Test fun watchdogClosesBlockedHandshakeOnCancel() {
        val rig = DiagRig()
        rig.fake.blocking = setOf(Step.HANDSHAKE)
        rig.fake.hook = { if (it == Step.HANDSHAKE) rig.cancel.cancel() }
        assertEquals(HandshakeResult.CANCELLED, rig.run())
        assertEquals(1, rig.watch.aborts)
        assertEquals(1, rig.opens)
        rig.assertNoApplicationBytes()
    }

    @Test fun cancelOrDeadlineDuringReleaseIsNeverReady() {
        for (cancelled in listOf(false, true)) {
            val rig = DiagRig()
            rig.channel.onRelease = { if (cancelled) rig.cancel.cancel() else rig.clock.now += 1000 }
            assertEquals(if (cancelled) HandshakeResult.CANCELLED else HandshakeResult.TIMEOUT, rig.run())
            assertEquals(1, rig.channel.releases)
            // A clean stop is no lockout.
            assertEquals(HandshakeResult.READY, DiagRig(rig.lock).run())
        }
    }

    @Test fun lateCloseReleaseOrWatchFailureFailsClosedAndLocksOut() {
        val setups: List<(DiagRig) -> Unit> = listOf(
            { it.channel.closeFailures = 1 },
            { it.channel.releaseThrows = true },
            { it.watchCloseThrows = true },
            { r ->
                // Only the watchdog close fails; the worker close and release later succeed.
                r.fake.blocking = setOf(Step.HANDSHAKE)
                r.fake.hook = { if (it == Step.HANDSHAKE) { r.channel.closeFailures = 1; r.cancel.cancel() } }
            }
        )
        for (setup in setups) {
            val rig = DiagRig()
            setup(rig)
            assertEquals(HandshakeResult.CLEANUP_FAILED, rig.run())
            assertEquals(1, rig.channel.releases)
            rig.assertNoApplicationBytes()
            val later = DiagRig(rig.lock)
            assertEquals(HandshakeResult.LOCKED_OUT, later.run())
            assertEquals(0, later.opens)
            assertTrue(later.log.isEmpty())
        }
    }

    @Test fun runningResolverBlocksTheNextAttemptUntilItDrained() {
        val first = DiagRig()
        first.channel.resolverRunning = true
        first.fake.timeoutAt = Step.RESOLVE
        assertEquals(HandshakeResult.TIMEOUT, first.run())
        assertTrue(first.fake.closed)
        // The task cancel and close happened, but the resolver call still runs: no new attempt.
        val second = DiagRig(first.lock)
        assertEquals(HandshakeResult.BUSY, second.run())
        assertEquals(0, second.opens)
        first.channel.resolverRunning = false
        assertEquals(HandshakeResult.READY, DiagRig(first.lock).run())
    }

    @Test fun handshakePassedButResolverStillRunsIsNotReady() {
        val rig = DiagRig()
        rig.channel.resolverRunning = true
        assertEquals(HandshakeResult.CLEANUP_FAILED, rig.run())
        assertEquals(HandshakeResult.BUSY, DiagRig(rig.lock).run())
        rig.channel.resolverRunning = false
        assertEquals(HandshakeResult.READY, DiagRig(rig.lock).run())
    }

    @Test fun unknownOrFailingDrainLocksOutForTheProcess() {
        val unknown = DiagRig(drainPort = false)
        assertEquals(HandshakeResult.CLEANUP_FAILED, unknown.run())
        assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(unknown.lock).run())

        val failing = DiagRig()
        failing.channel.drainThrows = true
        assertEquals(HandshakeResult.CLEANUP_FAILED, failing.run())
        assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(failing.lock).run())

        // A pending drain whose later check fails also locks out.
        val pending = DiagRig()
        pending.channel.resolverRunning = true
        pending.fake.timeoutAt = Step.RESOLVE
        assertEquals(HandshakeResult.TIMEOUT, pending.run())
        pending.channel.drainThrows = true
        assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(pending.lock).run())
        pending.channel.drainThrows = false
        pending.channel.resolverRunning = false
        assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(pending.lock).run())
    }

    @Test fun unknownDrainWithoutResolveIsNoLockout() {
        val rig = DiagRig(drainPort = false)
        rig.watchStartHook = { rig.cancel.cancel() }
        assertEquals(HandshakeResult.CANCELLED, rig.run())
        assertFalse(rig.log.contains("RESOLVE"))
        assertEquals(HandshakeResult.READY, DiagRig(rig.lock).run())
    }

    @Test fun throwingClockFailsClosedWithoutException() {
        val atStart = DiagRig()
        atStart.clock.failing = true
        assertEquals(HandshakeResult.TIMEOUT, atStart.run())
        assertEquals(0, atStart.opens)

        val inStep = DiagRig()
        inStep.fake.hook = { if (it == Step.HANDSHAKE) inStep.clock.failing = true }
        assertEquals(HandshakeResult.TIMEOUT, inStep.run())
        assertEquals(1, inStep.channel.releases)

        val inWatchdog = DiagRig()
        inWatchdog.fake.blocking = setOf(Step.CONNECT)
        inWatchdog.fake.hook = { if (it == Step.CONNECT) inWatchdog.clock.failing = true }
        assertEquals(HandshakeResult.TIMEOUT, inWatchdog.run())
        assertEquals(1, inWatchdog.watch.aborts)

        val inFinalCheck = DiagRig()
        inFinalCheck.channel.onRelease = { inFinalCheck.clock.failing = true }
        assertEquals(HandshakeResult.TIMEOUT, inFinalCheck.run())

        for (rig in listOf(atStart, inStep, inWatchdog, inFinalCheck)) {
            rig.assertNoApplicationBytes()
            rig.clock.failing = false
            assertEquals(HandshakeResult.READY, DiagRig(rig.lock).run())
        }
    }

    @Test fun swallowedPlatformCloseFailureLocksOut() {
        val rig = DiagRig()
        val socket = object : Socket() {
            override fun close() { throw IOException() }
        }
        rig.channel.onRelease = { rig.channel.confirmed = closeAndConfirm(socket) }
        assertEquals(HandshakeResult.CLEANUP_FAILED, rig.run())
        assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(rig.lock).run())
        rig.assertNoApplicationBytes()
    }

    @Test fun singleClockFailureInWatchAfterHandshakeIsLatched() {
        val rig = DiagRig()
        rig.watchStopHook = { guard ->
            rig.clock.throwOnce = true
            assertTrue(guard.shouldAbort())
            guard.abort()
        }
        assertEquals(HandshakeResult.TIMEOUT, rig.run())
        assertEquals(1, rig.channel.releases)
        rig.assertNoApplicationBytes()
    }

    @Test fun secondAttemptWhileOneRunsIsBusy() {
        val first = DiagRig()
        val second = DiagRig(first.lock)
        var nested: HandshakeResult? = null
        first.fake.hook = { if (it == Step.HANDSHAKE) nested = second.run() }
        assertEquals(HandshakeResult.READY, first.run())
        assertEquals(HandshakeResult.BUSY, nested)
        assertEquals(0, second.opens)
    }

    @Test fun errorInsideTheAttemptReleasesAndLocksOut() {
        val rig = DiagRig()
        rig.fake.hook = { if (it == Step.CONNECT) throw DiagError() }
        assertThrows(DiagError::class.java) { rig.run() }
        assertEquals(1, rig.channel.releases)
        assertEquals(1, rig.watch.stopped)
        assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(rig.lock).run())
    }

    @Test fun enteredPollWithLateClockFailureLocksOut() = barrierCase(false)

    @Test fun enteredAbortWithLateCloseFailureLocksOut() = barrierCase(true)

    @Test fun suppressedCloseFailureBeforeCallbackExitLocksOut() {
        for (initialConfirmation in listOf(true, false)) {
            for (cancelled in listOf(true, false)) {
                val entered = CountDownLatch(1)
                val checked = CountDownLatch(1)
                val recorded = CountDownLatch(1)
                val failed = AtomicBoolean(false)
                val checks = AtomicInteger()
                val lock = DiagnosticLock()
                val fake = FakeChannel(ManualWatchdog(), mutableListOf())
                val channel = DrainChannel(fake, mutableListOf())
                channel.onClose = {
                    if (Thread.currentThread().name == "suppressed-close-callback") {
                        entered.countDown()
                        check(checked.await(5, TimeUnit.SECONDS))
                        failed.set(!closeAndConfirm(object : Socket() {
                            override fun close() { throw IOException() }
                        }))
                        recorded.countDown()
                    }
                }
                channel.confirmation = {
                    if (checks.incrementAndGet() == 1) {
                        checked.countDown()
                        initialConfirmation
                    } else !failed.get()
                }
                val watchdog = Watchdog { guard ->
                    Thread({ guard.abort() }, "suppressed-close-callback").start()
                    check(entered.await(5, TimeUnit.SECONDS))
                    AutoCloseable { }
                }
                val cancel = CancelSignal()
                if (cancelled) channel.onRelease = { cancel.cancel() }
                val diagnostic = HandshakeDiagnostic(
                    MonotonicClock { System.nanoTime() / 1_000_000 },
                    SecureChannelFactory { channel }, watchdog, lock
                )
                assertEquals(HandshakeResult.CLEANUP_FAILED,
                    diagnostic.run(RemoteHost.values().first(), cancel, 5000))
                assertEquals(0L, recorded.count)
                assertTrue(checks.get() >= 2)
                assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(lock).run())
            }
        }
    }

    private fun barrierCase(abort: Boolean) {
        val lock = DiagnosticLock()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workerCleaned = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        val callbackDone = CountDownLatch(1)
        val manual = ManualWatchdog()
        val log = mutableListOf<String>()
        val fake = FakeChannel(manual, log)
        val channel = DrainChannel(fake, log)
        val clock = MonotonicClock {
            if (!abort && Thread.currentThread().name == "diagnostic-test-callback") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw IllegalStateException()
            }
            System.nanoTime() / 1_000_000
        }
        channel.onClose = {
            if (abort && Thread.currentThread().name == "diagnostic-test-callback") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw IllegalStateException()
            }
        }
        channel.onRelease = {
            workerCleaned.countDown()
            check(allowCleanup.await(5, TimeUnit.SECONDS))
        }
        val watchdog = Watchdog { guard ->
            Thread({
                try { if (abort) guard.abort() else guard.shouldAbort() }
                finally { callbackDone.countDown() }
            }, "diagnostic-test-callback").start()
            check(entered.await(5, TimeUnit.SECONDS))
            AutoCloseable { }
        }
        val diagnostic = HandshakeDiagnostic(clock, SecureChannelFactory { channel }, watchdog, lock)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<HandshakeResult> {
                diagnostic.run(RemoteHost.values().first(), CancelSignal(), 300)
            }
            assertTrue(workerCleaned.await(5, TimeUnit.SECONDS))
            assertEquals(HandshakeResult.BUSY, DiagRig(lock).run())
            allowCleanup.countDown()
            assertEquals(HandshakeResult.CLEANUP_FAILED, result.get(5, TimeUnit.SECONDS))
            assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(lock).run())
            release.countDown()
            assertTrue(callbackDone.await(5, TimeUnit.SECONDS))
            assertEquals(HandshakeResult.LOCKED_OUT, DiagRig(lock).run())
            assertEquals(0, fake.writes)
            assertEquals(0, fake.served)
            assertTrue(fake.readTimeouts.isEmpty())
        } finally {
            allowCleanup.countDown()
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun invalidInputOpensNothing() {
        for (timeout in listOf(0L, -1L, HandshakeDiagnostic.MAX_TIMEOUT_MILLIS + 1)) {
            val rig = DiagRig()
            assertEquals(HandshakeResult.TIMEOUT, rig.run(timeout))
            assertEquals(0, rig.opens)
        }
        val rig = DiagRig()
        rig.cancel.cancel()
        assertEquals(HandshakeResult.CANCELLED, rig.run())
        assertEquals(0, rig.opens)
    }
}

private class DiagError : Error()

private class DiagClock : MonotonicClock {
    var now = 50_000L
    var failing = false
    var throwOnce = false

    override fun nowMillis(): Long {
        if (throwOnce) { throwOnce = false; throw IllegalStateException() }
        if (failing) throw IllegalStateException()
        return now
    }
}

/** [FakeChannel] with the drain port and scripted close and release failures. */
private class DrainChannel(private val inner: FakeChannel, private val log: MutableList<String>) :
    SecureChannel by inner, ResolverDrain, CleanupConfirmation {
    var confirmed = true
    var confirmation: () -> Boolean = { confirmed }
    override fun cleanupConfirmed() = confirmation()
    var resolverRunning = false
    var drainThrows = false
    /** The next [closeFailures] closes throw (after the inner close ran). */
    var closeFailures = 0
    var releaseThrows = false
    var releases = 0
    var onClose: () -> Unit = {}
    var onRelease: () -> Unit = {}

    override fun resolverDrained(): Boolean {
        if (drainThrows) throw IllegalStateException()
        return !resolverRunning
    }

    override fun close() {
        inner.close()
        onClose()
        if (closeFailures > 0) {
            closeFailures--
            throw IllegalStateException()
        }
    }

    override fun release() {
        releases++
        log += "release"
        onRelease()
        close()
        if (releaseThrows) throw IllegalStateException()
    }
}

/** One diagnostic attempt with fakes. */
private class DiagRig(val lock: DiagnosticLock = DiagnosticLock(), drainPort: Boolean = true) {
    val log = mutableListOf<String>()
    val clock = DiagClock()
    val watch = ManualWatchdog()
    val fake = FakeChannel(watch, log)
    val channel = DrainChannel(fake, log)
    val cancel = CancelSignal()
    var opens = 0
    var watchCloseThrows = false
    var watchStartHook: () -> Unit = {}
    var watchStopHook: (WatchGuard) -> Unit = {}

    private val factory = SecureChannelFactory {
        opens++
        log += "open"
        if (drainPort) channel else fake
    }

    private val watchdog = Watchdog { guard ->
        val handle = watch.start(guard)
        watchStartHook()
        AutoCloseable {
            watchStopHook(guard)
            handle.close()
            if (watchCloseThrows) throw IllegalStateException()
        }
    }

    fun run(timeout: Long = 1000): HandshakeResult =
        HandshakeDiagnostic(clock, factory, watchdog, lock).run(RemoteHost.values().first(), cancel, timeout)

    fun assertNoApplicationBytes() {
        assertEquals(0, fake.writes)
        assertEquals(0, fake.served)
        assertTrue(fake.readTimeouts.isEmpty())
        assertFalse(log.contains("WRITE"))
        assertFalse(log.contains("READ"))
    }
}
