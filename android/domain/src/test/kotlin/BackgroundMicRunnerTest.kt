package local.yajarvis.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import local.yajarvis.speech.SpeechRecognizer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class BackgroundMicRunnerTest {
    private val device = FakeProbe()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = LinkedBlockingQueue<Runnable>()
    private val gate = ReleaseGate()
    private val reports = mutableListOf<ProbeCompletion>()

    private fun runner(pollMillis: Long = 1) = BackgroundMicRunner(device, worker, { main.add(it) }, gate, pollMillis)

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    private fun begin(deadline: Long = 1000, runner: BackgroundMicRunner = runner()): BackgroundMicRunner.Handle {
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        return runner.start(deadline) { reports += it }
    }

    private fun deliver(): ProbeCompletion {
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", task)
        task!!.run()
        return reports.last()
    }

    private fun assertScratchWiped() {
        assertTrue(device.buffers.isNotEmpty())
        for (buffer in device.buffers) {
            assertTrue("scratch above 1024 samples", buffer.size <= BackgroundMicRunner.SCRATCH_SAMPLES)
            assertTrue("scratch not wiped", buffer.all { it == 0.toShort() })
        }
    }

    @Test fun signalUntilDeadlineCompletesAndReleasesInReverseOrder() {
        val handle = begin(deadline = 1000)
        val done = deliver()
        assertEquals(ProbeResult.COMPLETED, done.result)
        assertTrue(done.released)
        assertEquals(ProbeCounters(chunks = 10, samples = 20, emptyReads = 0), done.counters)
        assertEquals(listOf("open", "start") + List(10) { "read" } + listOf("stop", "release"), device.log.toList())
        assertTrue(handle.releaseConfirmed)
        assertFalse(gate.busy)
        assertFalse(gate.closed)
        assertScratchWiped()
    }

    @Test fun firstNonEmptyAllZeroChunkStopsWithUnknownCause() {
        device.chunk = { if (it == 3) shortArrayOf(0, 0, 0) else shortArrayOf(1) }
        val done = begin(deadline = 30_000).let { deliver() }
        assertEquals(ProbeResult.ZERO_PCM_UNKNOWN, done.result)
        assertEquals(3, device.reads)
        assertEquals(ProbeCounters(chunks = 3, samples = 5, emptyReads = 0), done.counters)
        assertEquals(listOf("stop", "release"), device.log.takeLast(2))
        assertScratchWiped()
    }

    @Test fun zerosNameAMuteOnlyWhenThePlatformReportsIt() {
        device.chunk = {
            device.issue = RecordingIssue.MUTED
            shortArrayOf(0, 0)
        }
        begin(deadline = 30_000)
        assertEquals(ProbeResult.MUTED, deliver().result)
        assertEquals(1, device.reads)
        assertScratchWiped()
    }

    @Test fun noFramesForOneSecondStops() {
        device.chunk = { if (it <= 2) shortArrayOf(7) else null }
        begin(deadline = 30_000)
        val done = deliver()
        assertEquals(ProbeResult.NO_FRAMES, done.result)
        // The last frame came at 200 ms; empty reads end at 1200 ms.
        assertEquals(12, device.reads)
        assertEquals(ProbeCounters(chunks = 2, samples = 2, emptyReads = 10), done.counters)
        assertTrue(done.released)
    }

    @Test fun eachPlatformIssueStopsBeforeTheNextReadWithoutResume() {
        for (issue in RecordingIssue.entries) {
            device.log.clear()
            device.reads = 0
            device.issue = issue
            begin(deadline = 30_000)
            val done = deliver()
            assertEquals(issue.name, issue.result, done.result)
            assertEquals(issue.name, 0, device.reads)
            assertEquals(issue.name, listOf("open", "start", "stop", "release"), device.log.toList())
        }
    }

    @Test fun permissionLossStops() {
        device.chunk = {
            if (it == 2) device.permitted = false
            shortArrayOf(3)
        }
        begin(deadline = 30_000)
        assertEquals(ProbeResult.MIC_PERMISSION, deliver().result)
        assertEquals(2, device.reads)
        assertScratchWiped()
    }

    @Test fun readErrorWipesScratchAndReleases() {
        device.errorAfterCopy = true
        device.chunk = { shortArrayOf(9, 9, 9) }
        begin()
        val done = deliver()
        assertEquals(ProbeResult.ERROR, done.result)
        assertTrue(done.released)
        assertScratchWiped()
    }

    @Test fun cancelDuringReadStopsWithoutAnotherRead() {
        val hold = Hold()
        device.readHold = hold
        val handle = begin(deadline = 30_000)
        hold.awaitEntered()
        handle.cancel(ProbeResult.STOPPED)
        assertFalse("cancel must not release", handle.releaseConfirmed)
        hold.open()
        val done = deliver()
        assertEquals(ProbeResult.STOPPED, done.result)
        assertEquals(1, device.reads)
        assertEquals(listOf("stop", "release"), device.log.takeLast(2))
        assertTrue(handle.releaseConfirmed)
        assertScratchWiped()
    }

    @Test fun cancelWakesTheRunImmediatelyFromItsPause() {
        val first = CountDownLatch(1)
        device.chunk = {
            first.countDown()
            shortArrayOf(1)
        }
        // A one-minute poll: only the cancel can end the wait within the test timeout.
        val handle = begin(deadline = 600_000, runner = runner(pollMillis = 60_000))
        assertTrue(first.await(5, TimeUnit.SECONDS))
        handle.cancel(ProbeResult.SCREEN_OFF)
        assertEquals(ProbeResult.SCREEN_OFF, deliver().result)
        assertScratchWiped()
    }

    @Test fun everyReleaseStepRunsAndFailureClosesTheGate() {
        device.fail = setOf("stop")
        val handle = begin()
        val done = deliver()
        assertFalse(done.released)
        assertEquals(listOf("stop", "release"), device.log.takeLast(2))
        assertFalse(handle.releaseConfirmed)
        assertTrue(gate.closed)
        assertFalse(gate.busy)
    }

    @Test fun refusedWorkerReturnsTheAdmission() {
        val refusing = BackgroundMicRunner(device, { throw RejectedExecutionException() }, { main.add(it) }, gate)
        begin(runner = refusing)
        assertEquals(ProbeResult.ERROR, deliver().result)
        assertFalse(gate.busy)
        assertTrue(device.log.isEmpty())
    }

    @Test fun probeHasNoRecognitionFocusOrPlaybackPath() {
        val types = BackgroundMicRunner::class.java.constructors.flatMap { it.parameterTypes.toList() } +
            BackgroundMicProbe::class.java.constructors.flatMap { it.parameterTypes.toList() }
        for (forbidden in listOf(SpeechRecognizer::class.java, Clarifier::class.java, AudioDevice::class.java,
            Beeper::class.java)) {
            assertFalse(forbidden.name, forbidden in types)
        }
        assertTrue(ProbeDevice::class.java.methods.none { it.name in setOf("focus", "beeper", "decode", "clarify") })
        begin()
        deliver()
        assertTrue(device.log.toSet().all { it in setOf("open", "start", "read", "stop", "release") })
    }
}
