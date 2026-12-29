package local.yajarvis.session

import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.WakeFormat
import local.yajarvis.speech.WakeOutcome
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * YJ-150: the foreground wake check. Deterministic fakes: a scripted device and port ([WakeTestDevice],
 * [WakeTestPort]) on a real serial worker, a main queue that the test drains by hand, and watchdog alarms that the
 * test fires by hand ([Alarm]). The clock is the device clock; it moves only with the scripted steps.
 */
class ForegroundWakeTest {
    private val device = WakeTestDevice().apply { step = 100 }
    private val port = WakeTestPort(device)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = LinkedBlockingQueue<Runnable>()
    private val gate = ReleaseGate()
    private val alarms: MutableList<Alarm> = Collections.synchronizedList(mutableListOf())
    @Volatile private var terminated = 0
    private val seen = mutableListOf<ForegroundWakeState>()

    private fun wakeRunner(recognition: WakeTestPort? = port, device: ProbeDevice = this.device, strict: Boolean = true) =
        WakeRunner(device, recognition, worker, { main.add(it) }, gate, pollMillis = 1, strict = strict)

    private fun controller(runner: WakeRunner? = wakeRunner()) = ForegroundWake(
        gate, runner, { device.clock }, { millis, task -> Alarm(millis, task).also { alarms += it } }, { terminated++ }
    ).also { it.watch { state -> seen += state } }

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    /** Runs the main tasks until the check is idle or unreleased. */
    private fun ForegroundWake.drain(): ForegroundWakeState {
        while (state.active && state.stage != ForegroundWakeStage.UNRELEASED) {
            val task = main.poll(5, TimeUnit.SECONDS)
            assertNotNull("no report", task)
            task!!.run()
        }
        return state
    }

    /** Waits until the worker settled the run and queued [count] main tasks, without running them. */
    private fun awaitQueued(count: Int) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (main.size < count || gate.busy) {
            assertTrue("worker did not settle", System.nanoTime() < until)
            Thread.sleep(1)
        }
    }

    private fun pending() = alarms.filter { !it.closed }

    private fun assertWiped() {
        for (buffer in device.buffers + port.borrowed) {
            assertTrue("chunk above 1024 samples", buffer.size <= WakeFormat.MAX_CHUNK)
            assertTrue("chunk not wiped", buffer.all { it == 0.toShort() })
        }
    }

    // ---- Explicit admission ----------------------------------------------------------------------------------

    @Test fun nothingStartsWithoutAnExplicitVisibleTap() {
        val wake = controller()
        // Creation alone (launch, recreation, permission result) opens nothing and arms nothing.
        assertEquals(ForegroundWakeState(), wake.state)
        assertTrue(main.isEmpty())
        assertTrue(alarms.isEmpty())
        // A tap from a screen that is not resumed and focused is refused without a trace.
        assertFalse(wake.start(visible = false, micPermitted = true))
        assertEquals(ForegroundWakeState(), wake.state)
        assertEquals(0, port.opens)
        assertTrue(device.log.isEmpty())
        assertFalse(gate.busy)
        assertTrue(alarms.isEmpty())
    }

    @Test fun missingPermissionOpensNothingAndNeedsANewTap() {
        val wake = controller()
        assertFalse(wake.start(visible = true, micPermitted = false))
        assertEquals(ForegroundWakeResult.MIC_PERMISSION, wake.state.result)
        assertFalse(wake.state.active)
        assertEquals(0, port.opens)
        assertFalse(gate.busy)
        assertTrue(main.isEmpty())
    }

    @Test fun anotherAudioOperationMakesItBusyWithoutAQueue() {
        val wake = controller()
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        assertFalse(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeResult.BUSY, wake.state.result)
        assertEquals(0, port.opens)
        assertTrue(main.isEmpty())
        gate.withdraw()
    }

    @Test fun missingPortIsUnavailable() {
        val wake = controller(wakeRunner(recognition = null))
        assertFalse(wake.available)
        assertFalse(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeResult.UNAVAILABLE, wake.state.result)
        assertFalse(gate.busy)
        assertTrue(device.log.isEmpty())
    }

    @Test fun theLenientBackgroundRunnerIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { controller(wakeRunner(strict = false)) }
    }

    @Test fun aSecondTapWhileActiveIsIgnored() {
        val hold = WakeStep()
        port.openHold = hold
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        hold.awaitEntered()
        assertFalse(wake.start(visible = true, micPermitted = true))
        wake.stop(ForegroundWakeStop.USER)
        hold.open()
        assertEquals(ForegroundWakeResult.STOPPED, wake.drain().result)
        assertEquals(1, port.opens)
    }

    // ---- One bounded run ---------------------------------------------------------------------------------------

    @Test fun detectionIsPublishedOnlyAfterTheConfirmedReleaseAndNeverRearms() {
        port.outcome = { if (it == 3) WakeOutcome.WAKE else WakeOutcome.NO_MATCH }
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeStage.PREPARING, wake.state.stage)
        assertEquals(ForegroundWake.WAKE_MILLIS, wake.state.deadline)
        val done = wake.drain()
        assertEquals(ForegroundWakeResult.DETECTED, done.result)
        assertEquals(ForegroundWakeStage.IDLE, done.stage)
        assertTrue(done.released)
        assertFalse(done.blocked)
        // The recognizer opens before the microphone; release before the result.
        assertEquals(
            listOf("wake-open", "wake-mic", "start") + List(3) { listOf("read", "accept") }.flatten() +
                listOf("stop", "release", "wake-release"),
            device.log.toList()
        )
        // The visible status went through the preparation and the listening.
        val stages = seen.map { it.stage }.distinct()
        assertEquals(listOf(ForegroundWakeStage.IDLE, ForegroundWakeStage.PREPARING, ForegroundWakeStage.LISTENING), stages.take(3))
        assertFalse(gate.busy)
        assertFalse(gate.closed)
        assertTrue("alarms not closed", pending().isEmpty())
        assertEquals(0, terminated)
        // No re-arm: nothing new runs or waits.
        assertTrue(main.isEmpty())
        assertEquals(1, port.opens)
        assertWiped()
    }

    @Test fun noDetectionEndsAtTheDeadline() {
        device.step = 1_000
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        val done = wake.drain()
        assertEquals(ForegroundWakeResult.NOT_DETECTED, done.result)
        assertTrue(done.released)
        assertTrue(device.clock >= ForegroundWake.WAKE_MILLIS)
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
        assertEquals(1, port.opens)
        assertWiped()
    }

    @Test fun aDetectionPublishedAfterTheDeadlineIsNotADetection() {
        port.outcome = { WakeOutcome.WAKE }
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        // Listening signal and report are queued; the publication comes late.
        awaitQueued(2)
        device.clock = ForegroundWake.WAKE_MILLIS
        assertEquals(ForegroundWakeResult.NOT_DETECTED, wake.drain().result)
    }

    // ---- Cancel on every owner path ------------------------------------------------------------------------------

    @Test fun everyStopDuringListeningReleasesAndDropsTheDetection() {
        port.outcome = { WakeOutcome.WAKE }
        for (reason in ForegroundWakeStop.entries) {
            device.log.clear()
            val hold = WakeStep()
            port.acceptHold = hold
            val wake = controller()
            assertTrue(wake.start(visible = true, micPermitted = true))
            hold.awaitEntered()
            wake.stop(reason)
            assertEquals(reason.name, ForegroundWakeStage.RELEASING, wake.state.stage)
            assertEquals(reason.result, wake.state.result)
            assertTrue("watchdog armed", pending().any { it.millis == ForegroundWake.WATCHDOG_MILLIS })
            hold.open()
            val done = wake.drain()
            assertEquals(reason.name, reason.result, done.result)
            assertTrue(done.released)
            assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
            assertFalse(gate.busy)
            assertTrue(pending().isEmpty())
            alarms.clear()
        }
        assertEquals(0, terminated)
        assertWiped()
    }

    @Test fun everyStopDuringThePreparationOpensNoMicrophone() {
        for (reason in ForegroundWakeStop.entries) {
            device.log.clear()
            val hold = WakeStep()
            port.openHold = hold
            val wake = controller()
            assertTrue(wake.start(visible = true, micPermitted = true))
            hold.awaitEntered()
            wake.stop(reason)
            hold.open()
            val done = wake.drain()
            assertEquals(reason.name, reason.result, done.result)
            assertTrue(done.released)
            assertEquals(listOf("wake-open"), device.log.toList())
            port.openHold = null
            alarms.clear()
        }
    }

    @Test fun aStopAfterTheWorkerSettledDropsTheQueuedDetection() {
        port.outcome = { WakeOutcome.WAKE }
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        awaitQueued(2)
        // The worker released and queued WAKE_DETECTED; the owner leaves before the publication.
        wake.stop(ForegroundWakeStop.LEFT_SCREEN)
        val done = wake.drain()
        assertEquals(ForegroundWakeResult.LEFT_SCREEN, done.result)
        assertTrue(done.released)
    }

    @Test fun stopWhileIdleDoesNothing() {
        val wake = controller()
        for (reason in ForegroundWakeStop.entries) wake.stop(reason)
        assertEquals(ForegroundWakeState(), wake.state)
        assertEquals(0, terminated)
        assertTrue(alarms.isEmpty())
    }

    // ---- Strict health: no decoder input from ambiguous health ---------------------------------------------------

    @Test fun anUnknownFirstHealthEndsBeforeAnyRead() {
        device.unknownCalls = 1
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        val done = wake.drain()
        assertEquals(ForegroundWakeResult.UNKNOWN_STATE, done.result)
        assertTrue(done.released)
        assertFalse(device.log.contains("read"))
        assertTrue(port.counts.isEmpty())
        // The listening status was never shown.
        assertFalse(seen.any { it.stage == ForegroundWakeStage.LISTENING })
    }

    @Test fun aLateFirstHealthEndsBeforeAnyRead() {
        // Each health call takes longer than the first-health window of 500 ms.
        device.issueStep = AudioRunner.FIRST_HEALTH_MILLIS + 100
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeResult.UNKNOWN_STATE, wake.drain().result)
        assertFalse(device.log.contains("read"))
        assertTrue(port.counts.isEmpty())
    }

    @Test fun aHealthIssueAfterAReadKeepsThatChunkFromTheRecognizer() {
        val expected = mapOf(
            RecordingIssue.MUTED to ForegroundWakeResult.MUTED,
            RecordingIssue.SILENCED to ForegroundWakeResult.SILENCED,
            RecordingIssue.ROUTE_CHANGED to ForegroundWakeResult.ROUTE_CHANGED,
            RecordingIssue.SCREEN_OFF to ForegroundWakeResult.SCREEN_OFF,
            RecordingIssue.UNKNOWN to ForegroundWakeResult.UNKNOWN_STATE
        )
        for ((issue, result) in expected) {
            device.log.clear()
            device.reads = 0
            port.counts.clear()
            // Healthy before and after read 1; the poll after read 2 finds the issue.
            device.issue = { reads -> if (reads >= 2) issue else null }
            val wake = controller()
            assertTrue(wake.start(visible = true, micPermitted = true))
            val done = wake.drain()
            assertEquals(issue.name, result, done.result)
            assertTrue(done.released)
            assertEquals(issue.name, 1, port.counts.size)
            assertEquals(2, device.log.count { it == "read" })
            alarms.clear()
        }
        assertWiped()
    }

    @Test fun cancellationDuringPostReadPermissionCheckDoesNotCallDecoder() {
        val hold = WakeStep()
        val delayed = object : ProbeDevice by device {
            override fun permitted(): Boolean {
                if (device.reads == 1) hold.pass()
                return true
            }
        }
        val wake = controller(wakeRunner(device = delayed))
        assertTrue(wake.start(visible = true, micPermitted = true))
        hold.awaitEntered()
        wake.stop(ForegroundWakeStop.LEFT_SCREEN)
        hold.open()
        assertEquals(ForegroundWakeResult.LEFT_SCREEN, wake.drain().result)
        assertTrue(port.counts.isEmpty())
        assertWiped()
    }

    @Test fun preparingCanOutlastRecorderStartAndListeningDelivery() {
        val hold = WakeStep()
        device.issue = { reads ->
            if (reads == 0) hold.pass()
            null
        }
        port.outcome = { WakeOutcome.WAKE }
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        hold.awaitEntered()
        assertTrue(device.log.contains("start"))
        assertEquals(ForegroundWakeStage.PREPARING, wake.state.stage)
        hold.open()
        awaitQueued(2)
        assertEquals(ForegroundWakeStage.PREPARING, wake.state.stage)
        assertEquals(ForegroundWakeResult.DETECTED, wake.drain().result)
    }

    @Test fun aPermissionLossDuringAReadKeepsThatChunkFromTheRecognizer() {
        device.chunk = { n ->
            if (n == 2) device.permitted = false
            ShortArray(WakeFormat.MAX_CHUNK) { 1 }
        }
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeResult.MIC_PERMISSION, wake.drain().result)
        assertEquals(1, port.counts.size)
        assertWiped()
    }

    @Test fun aMuteDuringTheRecorderCreationStartsNoRecording() {
        val muting = object : ProbeDevice by device {
            override fun wakeMicrophone(): ProbeMicrophone? = device.wakeMicrophone().also {
                device.preflight = RecordingIssue.MUTED
            }
        }
        val wake = controller(wakeRunner(device = muting))
        assertTrue(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeResult.MUTED, wake.drain().result)
        assertEquals(listOf("wake-open", "wake-mic", "release", "wake-release"), device.log.toList())
    }

    @Test fun preflightIssuesEndBeforeTheRecognizerOpens() {
        device.preflight = RecordingIssue.SCREEN_OFF
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeResult.SCREEN_OFF, wake.drain().result)
        assertTrue(device.log.isEmpty())
    }

    @Test fun zerosEndWithAnUnknownCauseAndReachNoRecognizer() {
        device.chunk = { ShortArray(WakeFormat.MAX_CHUNK) }
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        assertEquals(ForegroundWakeResult.ZERO_PCM, wake.drain().result)
        assertTrue(port.counts.isEmpty())
        assertFalse(port.zeroFed)
    }

    @Test fun theLenientBackgroundRunnerStillSettlesAnUnknownFirstHealth() {
        // Regression guard: strict mode is opt-in, the background probe keeps its bounded settle wait.
        device.unknownCalls = 2
        port.outcome = { if (it == 1) WakeOutcome.WAKE else WakeOutcome.NO_MATCH }
        val lenient = wakeRunner(strict = false)
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        val reports = mutableListOf<ProbeCompletion>()
        lenient.start(ForegroundWake.WAKE_MILLIS) { reports += it }
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull(task)
        task!!.run()
        assertEquals(ProbeResult.WAKE_DETECTED, reports.single().result)
    }

    // ---- Deadline, watchdog and release --------------------------------------------------------------------------

    @Test fun theStartArmsTheOverrunAndTheReleaseWatchdog() {
        val hold = WakeStep()
        port.openHold = hold
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        assertEquals(
            listOf(
                ForegroundWake.WAKE_MILLIS + ForegroundWake.OVERRUN_MILLIS,
                ForegroundWake.WAKE_MILLIS + ForegroundWake.OVERRUN_MILLIS + ForegroundWake.WATCHDOG_MILLIS
            ),
            alarms.map { it.millis }
        )
        hold.awaitEntered()
        // A worker that does not end by itself is stopped with OVERRUN, never a success.
        alarms[0].fire()
        assertEquals(ForegroundWakeStage.RELEASING, wake.state.stage)
        assertEquals(ForegroundWakeResult.OVERRUN, wake.state.result)
        hold.open()
        val done = wake.drain()
        assertEquals(ForegroundWakeResult.OVERRUN, done.result)
        assertTrue(done.released)
        // The confirmed release closed every alarm: the late watchdog does nothing.
        alarms.forEach { it.fire() }
        assertEquals(0, terminated)
    }

    @Test fun aHungNativeCallEndsTheProcessAfterTheOverrun() {
        val hold = WakeStep()
        port.openHold = hold
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        hold.awaitEntered()
        alarms[0].fire()
        val release = pending().single { it.millis == ForegroundWake.WATCHDOG_MILLIS }
        release.fire()
        assertEquals(1, terminated)
        // The independent bound from the start also ends it.
        alarms[1].fire()
        assertEquals(2, terminated)
        hold.open()
    }

    @Test fun aHungNativeCallAfterAnOwnerStopEndsTheProcess() {
        val hold = WakeStep()
        port.openHold = hold
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        hold.awaitEntered()
        wake.stop(ForegroundWakeStop.LEFT_SCREEN)
        pending().single { it.millis == ForegroundWake.WATCHDOG_MILLIS }.fire()
        assertEquals(1, terminated)
        hold.open()
    }

    @Test fun anUnconfirmedReleaseBlocksTheProcessAndEndsIt() {
        port.outcome = { WakeOutcome.WAKE }
        port.release = SpeechRelease.FAILED
        val wake = controller()
        assertTrue(wake.start(visible = true, micPermitted = true))
        val done = wake.drain()
        // A detection with a failed release is never shown.
        assertEquals(ForegroundWakeResult.RELEASE_FAILED, done.result)
        assertEquals(ForegroundWakeStage.UNRELEASED, done.stage)
        assertFalse(done.released)
        assertTrue(done.blocked)
        assertTrue(gate.closed)
        // A lifecycle stop leaves it to the watchdog; an explicit stop ends the process at once.
        wake.stop(ForegroundWakeStop.LEFT_SCREEN)
        assertEquals(0, terminated)
        wake.stop(ForegroundWakeStop.USER)
        assertEquals(1, terminated)
        pending().filter { it.millis == ForegroundWake.WATCHDOG_MILLIS }.forEach { it.fire() }
        assertTrue(terminated >= 2)
        // Nothing new starts in this process.
        assertFalse(wake.start(visible = true, micPermitted = true))
        val fresh = controller()
        assertTrue(fresh.state.blocked)
        assertEquals(ForegroundWakeResult.RELEASE_FAILED, fresh.state.result)
        assertFalse(fresh.start(visible = true, micPermitted = true))
        assertEquals(1, port.opens)
    }

    @Test fun mappingNeverTurnsAnUnexpectedResultIntoADetection() {
        for (result in ProbeResult.entries) {
            val mapped = ForegroundWake.map(result)
            if (result != ProbeResult.WAKE_DETECTED) assertNotEquals(result.name, ForegroundWakeResult.DETECTED, mapped)
        }
        assertEquals(ForegroundWakeResult.DETECTED, ForegroundWake.map(ProbeResult.WAKE_DETECTED))
    }
}
