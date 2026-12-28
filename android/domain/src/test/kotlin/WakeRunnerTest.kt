package local.yajarvis.session

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.WakeFormat
import local.yajarvis.speech.WakeOpening
import local.yajarvis.speech.WakeOutcome
import local.yajarvis.speech.WakeRefusal
import local.yajarvis.speech.WakeSession
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class WakeRunnerTest {
    private val device = WakeTestDevice().apply { step = 100 }
    private val port = WakeTestPort(device)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = LinkedBlockingQueue<Runnable>()
    private val gate = ReleaseGate()
    private val reports = mutableListOf<ProbeCompletion>()

    private fun runner(recognition: WakeTestPort? = port, settleMillis: Long = 500) =
        WakeRunner(device, recognition, worker, { main.add(it) }, gate, pollMillis = 1, settleMillis = settleMillis)

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    private fun begin(deadline: Long = 30_000, runner: WakeRunner = runner()): BackgroundMicRunner.Handle {
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        return runner.start(deadline) { reports += it }
    }

    private fun deliver(): ProbeCompletion {
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", task)
        task!!.run()
        return reports.last()
    }

    private fun assertWiped() {
        for (buffer in device.buffers + port.borrowed) {
            assertTrue("chunk above 1024 samples", buffer.size <= WakeFormat.MAX_CHUNK)
            assertTrue("chunk not wiped", buffer.all { it == 0.toShort() })
        }
        assertTrue("chunk count out of range", port.counts.all { it in 1..WakeFormat.MAX_CHUNK })
    }

    @Test fun wakeIsReportedOnlyAfterTheRecorderAndTheRecognizerAreReleased() {
        port.outcome = { if (it == 3) WakeOutcome.WAKE else WakeOutcome.NO_MATCH }
        val handle = begin()
        val done = deliver()
        assertEquals(ProbeResult.WAKE_DETECTED, done.result)
        assertTrue(done.released)
        assertEquals(ProbeCounters(), done.counters)
        assertEquals(
            listOf("wake-open", "wake-mic", "start") + List(3) { listOf("read", "accept") }.flatten() +
                listOf("stop", "release", "wake-release"),
            device.log.toList()
        )
        assertTrue(handle.releaseConfirmed)
        assertFalse(gate.busy)
        assertFalse(gate.closed)
        assertEquals(1, port.releases)
        assertWiped()
    }

    @Test fun refusedRecognizerOpensNoMicrophone() {
        for (reason in WakeRefusal.entries) {
            device.log.clear()
            port.refusal = WakeOpening.Refused(reason, SpeechRelease.CONFIRMED)
            begin()
            val done = deliver()
            assertEquals(reason.name, ProbeResult.WAKE_UNAVAILABLE, done.result)
            assertTrue(done.released)
            assertEquals(listOf("wake-open"), device.log.toList())
            assertFalse(gate.busy)
        }
    }

    @Test fun refusalWithAnUnconfirmedReleaseClosesTheGate() {
        for (release in listOf(SpeechRelease.FAILED, SpeechRelease.BLOCKED)) {
            val gate = ReleaseGate()
            val runner = WakeRunner(device, port, worker, { main.add(it) }, gate, pollMillis = 1)
            port.refusal = WakeOpening.Refused(WakeRefusal.UNAVAILABLE, release)
            assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
            runner.start(30_000) { reports += it }
            val done = deliver()
            assertEquals(release.name, ProbeResult.RELEASE_FAILED, done.result)
            assertFalse(done.released)
            assertTrue(gate.closed)
        }
        assertFalse(device.log.contains("wake-mic"))
    }

    @Test fun missingPortIsUnavailableWithoutAnyResource() {
        val runner = runner(recognition = null)
        assertFalse(runner.available)
        begin(runner = runner)
        assertEquals(ProbeResult.WAKE_UNAVAILABLE, deliver().result)
        assertTrue(device.log.isEmpty())
        assertFalse(gate.busy)
    }

    @Test fun preflightEndsBeforeTheRecognizerOpens() {
        for (issue in listOf(RecordingIssue.SCREEN_OFF, RecordingIssue.MUTED)) {
            device.preflight = issue
            begin()
            assertEquals(issue.result, deliver().result)
            assertTrue(device.log.isEmpty())
        }
        device.preflight = null
        device.permitted = false
        begin()
        assertEquals(ProbeResult.MIC_PERMISSION, deliver().result)
        assertTrue(device.log.isEmpty())
    }

    @Test fun preparationCountsInsideTheDeadline() {
        port.openStep = 31_000
        begin(deadline = 30_000)
        val done = deliver()
        assertEquals(ProbeResult.WAKE_TIMEOUT, done.result)
        assertEquals("no microphone after a slow preparation", listOf("wake-open"), device.log.toList())
    }

    @Test fun deadlineWithoutWakeIsATimeoutAndReleasesEverything() {
        begin(deadline = 1000)
        val done = deliver()
        assertEquals(ProbeResult.WAKE_TIMEOUT, done.result)
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
        assertEquals(10, device.reads)
        assertWiped()
    }

    @Test fun wakeThatReturnsAfterTheDeadlineIsNotADetection() {
        port.outcome = { WakeOutcome.WAKE }
        port.acceptStep = 40_000
        begin(deadline = 30_000)
        assertEquals(ProbeResult.WAKE_TIMEOUT, deliver().result)
    }

    /** YJ-045: the deadline is checked again after the release; cancel and release failure keep their precedence. */
    @Test fun wakeWhoseReleaseEndsAfterTheDeadlineIsATimeout() {
        port.outcome = { WakeOutcome.WAKE }
        val slow = WakeStep()
        port.releaseHold = slow
        val handle = begin(deadline = 30_000)
        slow.awaitEntered()
        assertTrue("the candidate was before the deadline", device.clock < 30_000)
        device.clock = 30_000
        slow.open()
        val done = deliver()
        assertEquals(ProbeResult.WAKE_TIMEOUT, done.result)
        assertTrue(done.released)
        assertTrue(handle.releaseConfirmed)
        assertFalse(gate.busy)
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))

        // A cancel during the slow release still names the result.
        device.clock = 0
        val cancelled = WakeStep()
        port.releaseHold = cancelled
        val stopped = begin(deadline = 30_000)
        cancelled.awaitEntered()
        stopped.cancel(ProbeResult.BACK)
        device.clock = 30_000
        cancelled.open()
        assertEquals(ProbeResult.BACK, deliver().result)

        // A release failure past the deadline stays a release failure.
        device.clock = 0
        val failing = WakeStep()
        port.releaseHold = failing
        port.release = SpeechRelease.FAILED
        begin(deadline = 30_000)
        failing.awaitEntered()
        device.clock = 30_000
        failing.open()
        val failed = deliver()
        assertEquals(ProbeResult.RELEASE_FAILED, failed.result)
        assertFalse(failed.released)
        assertTrue(gate.closed)
    }

    @Test fun lateWakeDuringACancelIsDropped() {
        val accept = WakeStep()
        port.acceptHold = accept
        port.outcome = { WakeOutcome.WAKE }
        val handle = begin()
        accept.awaitEntered()
        handle.cancel(ProbeResult.STOPPED)
        accept.open()
        val done = deliver()
        assertEquals(ProbeResult.STOPPED, done.result)
        assertTrue(done.released)
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
    }

    @Test fun cancelDuringTheReleaseOfAWakeIsDropped() {
        val release = WakeStep()
        port.releaseHold = release
        port.outcome = { WakeOutcome.WAKE }
        val handle = begin()
        release.awaitEntered()
        handle.cancel(ProbeResult.SCREEN_OFF)
        release.open()
        assertEquals(ProbeResult.SCREEN_OFF, deliver().result)
    }

    @Test fun cancelDuringThePreparationOpensNoMicrophone() {
        val open = WakeStep()
        port.openHold = open
        val handle = begin()
        open.awaitEntered()
        handle.cancel(ProbeResult.BACK)
        open.open()
        assertEquals(ProbeResult.BACK, deliver().result)
        assertEquals(listOf("wake-open"), device.log.toList())
    }

    @Test fun recognizerReleaseFailureIsNeverADetection() {
        port.outcome = { WakeOutcome.WAKE }
        port.release = SpeechRelease.FAILED
        val handle = begin()
        val done = deliver()
        assertEquals(ProbeResult.RELEASE_FAILED, done.result)
        assertFalse(done.released)
        assertFalse(handle.releaseConfirmed)
        assertTrue(gate.closed)
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
    }

    @Test fun recorderReleaseFailureStillReleasesTheRecognizer() {
        port.outcome = { WakeOutcome.WAKE }
        device.failRelease = true
        val done = begin().let { deliver() }
        assertEquals(ProbeResult.RELEASE_FAILED, done.result)
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
        assertTrue(gate.closed)
    }

    @Test fun unknownHealthBeyondTheSettleTimeIsUnknownState() {
        device.issue = { RecordingIssue.UNKNOWN }
        device.issueStep = 100
        begin()
        val done = deliver()
        assertEquals(ProbeResult.UNKNOWN_STATE, done.result)
        assertEquals(0, device.reads)
        assertTrue(port.counts.isEmpty())
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
    }

    @Test fun unknownHealthAfterAHealthyCheckEnds() {
        device.issue = { if (it >= 2) RecordingIssue.UNKNOWN else null }
        begin()
        assertEquals(ProbeResult.UNKNOWN_STATE, deliver().result)
        assertEquals(2, device.reads)
    }

    @Test fun healthThatBecomesKnownWithinTheSettleTimeIsAccepted() {
        device.unknownCalls = 3
        device.issueStep = 10
        port.outcome = { WakeOutcome.WAKE }
        begin()
        assertEquals(ProbeResult.WAKE_DETECTED, deliver().result)
    }

    @Test fun eachStopConditionEndsWithoutADetection() {
        port.outcome = { if (it >= 2) WakeOutcome.WAKE else WakeOutcome.NO_MATCH }
        for (issue in listOf(RecordingIssue.MUTED, RecordingIssue.SILENCED, RecordingIssue.ROUTE_CHANGED, RecordingIssue.SCREEN_OFF)) {
            device.reads = 0
            port.counts.clear()
            device.issue = { if (it >= 1) issue else null }
            begin()
            assertEquals(issue.name, issue.result, deliver().result)
        }
        device.issue = { null }
        device.reads = 0
        port.counts.clear()
        device.chunk = {
            device.permitted = false
            ShortArray(WakeFormat.MAX_CHUNK) { 1 }
        }
        begin()
        assertEquals(ProbeResult.MIC_PERMISSION, deliver().result)
    }

    @Test fun recognizerFailureIsUnavailable() {
        port.outcome = { WakeOutcome.FAILURE }
        begin()
        assertEquals(ProbeResult.WAKE_UNAVAILABLE, deliver().result)
        assertEquals(1, port.counts.size)
    }

    @Test fun zeroChunkIsNeverFedToTheRecognizer() {
        device.chunk = { ShortArray(WakeFormat.MAX_CHUNK) }
        begin()
        assertEquals(ProbeResult.ZERO_PCM_UNKNOWN, deliver().result)
        assertTrue(port.counts.isEmpty())
        assertFalse(port.zeroFed)
        assertWiped()
    }

    @Test fun noFramesForOneSecondEnds() {
        device.chunk = { null }
        begin()
        assertEquals(ProbeResult.NO_FRAMES, deliver().result)
        assertTrue(port.counts.isEmpty())
    }

    @Test fun missingWakeRecorderIsUnavailableAfterTheRecognizerRelease() {
        device.wakeRecorder = false
        begin()
        assertEquals(ProbeResult.WAKE_UNAVAILABLE, deliver().result)
        assertEquals(listOf("wake-open", "wake-release"), device.log.toList())
    }

    @Test fun closedGateRefusesWithoutAnyResource() {
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        gate.fail()
        runner().start(30_000) { reports += it }
        assertEquals(ProbeResult.RELEASE_FAILED, deliver().result)
        assertTrue(device.log.isEmpty())
    }

    @Test fun refusedWorkerReturnsTheAdmission() {
        val refusing = WakeRunner(device, port, { throw RejectedExecutionException() }, { main.add(it) }, gate)
        begin(runner = refusing)
        assertEquals(ProbeResult.ERROR, deliver().result)
        assertFalse(gate.busy)
        assertTrue(device.log.isEmpty())
    }

    /** One gate for every operation: while a wake test owns it, a foreground run is refused, not queued. */
    @Test fun wakeTestExcludesForegroundOperations() {
        val open = WakeStep()
        port.openHold = open
        val foreground = mutableListOf<Result>()
        val audio = object : AudioDevice {
            override fun permitted() = true
            override fun focus(lost: () -> Unit): Release? = Release {}
            override fun microphone(): Microphone? = null
            override fun beeper(): Beeper = error("no tone in this test")
            override fun now() = 0L
        }
        val activity = AudioRunner(audio, worker, { main.add(it) }, gate)
        val handle = begin()
        open.awaitEntered()
        activity.start(Request(Operation.MIC), {}) { foreground += it.result }
        main.poll(5, TimeUnit.SECONDS)!!.run()
        assertEquals(listOf(Result.BUSY), foreground)
        handle.cancel(ProbeResult.STOPPED)
        open.open()
        assertEquals(ProbeResult.STOPPED, deliver().result)
        assertFalse(gate.busy)
    }

    @Test fun wakePathHasNoTranscriptPlaybackOrCommandPath() {
        val types = WakeRunner::class.java.constructors.flatMap { it.parameterTypes.toList() }
        for (forbidden in listOf(SpeechRecognizer::class.java, Clarifier::class.java, AudioDevice::class.java,
            Beeper::class.java, TtsPlatform::class.java)) {
            assertFalse(forbidden.name, forbidden in types)
        }
        assertEquals(setOf("accept", "release"), WakeSession::class.java.declaredMethods.map { it.name }.toSet())
        assertEquals(setOf("NO_MATCH", "WAKE", "FAILURE"), WakeOutcome.entries.map { it.name }.toSet())
    }
}
