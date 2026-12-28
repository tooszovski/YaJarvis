package local.yajarvis.session

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class BackgroundMicSessionTest {
    private val device = FakeProbe()
    /** Process-wide objects: one worker, one gate, shared by the probe and the foreground runner. */
    private val worker = Executors.newSingleThreadExecutor()
    private val main = LinkedBlockingQueue<Runnable>()
    private val gate = ReleaseGate()
    private val alarms = mutableListOf<Alarm>()
    private var terminated = 0
    private val runner = BackgroundMicRunner(device, worker, { main.add(it) }, gate, pollMillis = 1)

    private fun probe(captureMillis: Long = 1000) = BackgroundMicProbe(
        gate, runner, clock = { device.clock },
        watchdog = { millis, task -> Alarm(millis, task).also { alarms += it } },
        terminate = { terminated++ },
        captureMillis = captureMillis
    )

    private val probe = probe()
    private val rendered = mutableListOf<ProbeState>()
    private val watch = probe.watch { rendered += it }

    @After fun stopWorker() {
        watch.close()
        worker.shutdownNow()
    }

    private val state get() = probe.state

    private fun conditions(
        screenOn: Boolean = true, mic: Boolean = true, allowed: Boolean = true, posted: Boolean = true
    ) = ProbeConditions(screenOn, mic, allowed, posted)

    private fun dry(probe: BackgroundMicProbe = this.probe): Long {
        val generation = requireNotNull(probe.requestDry(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.DRY, generation))
        assertTrue(probe.shown(generation, posted = true))
        return generation
    }

    private fun confirmed(probe: BackgroundMicProbe = this.probe): Long {
        val generation = dry(probe)
        probe.left(generation, userExit = true)
        assertTrue(probe.confirm(generation, visible = true))
        return generation
    }

    private fun capture(probe: BackgroundMicProbe = this.probe): Long {
        confirmed(probe)
        return startCapture(probe)
    }

    /** The separate capture tap after a confirmation. */
    private fun startCapture(probe: BackgroundMicProbe = this.probe): Long {
        val generation = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.CAPTURE, generation))
        assertTrue(probe.shown(generation, posted = true))
        return generation
    }

    /** Waits for the end of the capture and runs its report on this thread, as the main looper would. */
    private fun finish() {
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", task)
        task!!.run()
        assertEquals(ProbeStage.IDLE, state.stage)
    }

    @Test fun dryStageNeedsVisibleTapAndOpensNoMicrophone() {
        assertNull(probe.requestDry(visible = false, micPermitted = true))
        assertFalse(gate.busy)
        assertNull(probe.requestDry(visible = true, micPermitted = false))
        assertEquals(ProbeResult.MIC_PERMISSION, state.result)
        assertFalse(gate.busy)
        val generation = dry()
        assertEquals(ProbeStage.DRY, state.stage)
        assertEquals(generation, state.generation)
        assertEquals(device.clock + BackgroundMicProbe.DRY_MILLIS, state.deadline)
        assertTrue("the dry stage holds the shared admission", gate.busy)
        assertTrue(device.log.isEmpty())
        assertNull("one probe at a time", probe.requestDry(visible = true, micPermitted = true))
        assertEquals(generation, state.generation)
    }

    @Test fun ticketIsOneShotAndBoundToKindAndGeneration() {
        val generation = requireNotNull(probe.requestDry(visible = true, micPermitted = true))
        assertFalse(probe.claim(ProbeKind.CAPTURE, generation))
        assertFalse(probe.claim(ProbeKind.DRY, generation + 1))
        assertFalse("shown before claim", probe.shown(generation, posted = true))
        assertTrue(probe.claim(ProbeKind.DRY, generation))
        assertFalse("replay", probe.claim(ProbeKind.DRY, generation))
        assertTrue(probe.shown(generation, posted = true))
        assertFalse("second shown", probe.shown(generation, posted = true))
    }

    @Test fun ticketExpiresAndReturnsTheAdmission() {
        val claimedLate = requireNotNull(probe.requestDry(visible = true, micPermitted = true))
        device.clock += BackgroundMicProbe.TICKET_MILLIS
        assertFalse(probe.claim(ProbeKind.DRY, claimedLate))
        assertEquals(ProbeResult.EXPIRED, state.result)
        assertEquals(ProbeStage.IDLE, state.stage)
        assertFalse(gate.busy)
        val neverClaimed = requireNotNull(probe.requestDry(visible = true, micPermitted = true))
        assertNotEquals(claimedLate, neverClaimed)
        device.clock += BackgroundMicProbe.TICKET_MILLIS
        probe.tick()
        assertEquals(ProbeResult.EXPIRED, state.result)
        assertFalse(gate.busy)
        assertFalse(probe.claim(ProbeKind.DRY, neverClaimed))
    }

    @Test fun missingIndicatorEndsBeforeTheMicrophoneOpens() {
        confirmed()
        val generation = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.CAPTURE, generation))
        assertFalse(probe.shown(generation, posted = false))
        assertEquals(ProbeResult.NOT_VISIBLE, state.result)
        assertEquals(ProbeStage.IDLE, state.stage)
        assertFalse(gate.busy)
        assertTrue(device.log.isEmpty())
    }

    @Test fun confirmationNeedsHomeAndVisibleTap() {
        val generation = dry()
        assertFalse("no Home yet", probe.confirm(generation, visible = true))
        probe.left(generation + 1, userExit = true)
        assertFalse(state.left)
        probe.left(generation, userExit = true)
        assertTrue(state.left)
        assertFalse(probe.confirm(generation, visible = false))
        assertFalse(probe.confirm(generation + 1, visible = true))
        assertTrue(probe.confirm(generation, visible = true))
        assertEquals(ProbeStage.CONFIRMED, state.stage)
        assertFalse("the dry stage returned its admission", gate.busy)
        assertTrue(device.log.isEmpty())
    }

    @Test fun captureNeedsSeparateVisibleTapAndConsentIsUsedOnce() {
        assertNull(probe.requestCapture(visible = true, micPermitted = true))
        confirmed()
        assertTrue(device.log.isEmpty())
        assertNull(probe.requestCapture(visible = false, micPermitted = true))
        assertEquals("an invisible tap keeps the consent", ProbeStage.CONFIRMED, state.stage)
        val generation = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.CAPTURE, generation))
        assertTrue(probe.shown(generation, posted = true))
        assertEquals(ProbeStage.CAPTURE, state.stage)
        finish()
        assertEquals(ProbeResult.COMPLETED, state.result)
        assertEquals(ProbeCounters(chunks = 10, samples = 20), state.counters)
        assertNull("consent is one-shot", probe.requestCapture(visible = true, micPermitted = true))
        assertNull(probe.requestDry(visible = false, micPermitted = true))
    }

    @Test fun consentExpiresAndIsNotKeptByANewProcess() {
        confirmed()
        device.clock += BackgroundMicProbe.CONSENT_MILLIS
        assertNull(probe.requestCapture(visible = true, micPermitted = true))
        assertEquals(ProbeResult.EXPIRED, state.result)
        assertEquals(ProbeStage.IDLE, state.stage)
        confirmed()
        // A new process has a new probe; nothing of the consent survives.
        val fresh = probe()
        assertEquals(ProbeStage.IDLE, fresh.state.stage)
        assertNull(fresh.requestCapture(visible = true, micPermitted = true))
    }

    @Test fun staleStopCannotCancelANewRun() {
        val hold = Hold()
        device.readHold = hold
        val dryGeneration = confirmed()
        val generation = startCapture()
        assertNotEquals(dryGeneration, generation)
        hold.awaitEntered()
        probe.stop(dryGeneration, ProbeResult.STOPPED)
        probe.stop(0, ProbeResult.STOPPED)
        assertEquals(ProbeStage.CAPTURE, state.stage)
        probe.stop(generation, ProbeResult.STOPPED)
        assertEquals(ProbeStage.RELEASING, state.stage)
        hold.open()
        finish()
        assertEquals(ProbeResult.STOPPED, state.result)
        assertEquals(1, device.reads)
    }

    @Test fun capturePromotionComesBeforeTheOpenAndTheLimitIsThirtySeconds() {
        assertThrows(IllegalArgumentException::class.java) { probe(captureMillis = BackgroundMicProbe.CAPTURE_MILLIS + 1) }
        val hold = Hold()
        device.readHold = hold
        val full = probe(captureMillis = BackgroundMicProbe.CAPTURE_MILLIS)
        confirmed(full)
        val generation = requireNotNull(full.requestCapture(visible = true, micPermitted = true))
        assertTrue(full.claim(ProbeKind.CAPTURE, generation))
        assertTrue("no open before shown", device.log.isEmpty())
        val start = device.clock
        assertTrue(full.shown(generation, posted = true))
        assertEquals(start + 30_000, full.state.deadline)
        hold.awaitEntered()
        device.clock = start + 30_000
        full.tick()
        assertEquals("the worker ends the capture at the deadline itself", ProbeStage.CAPTURE, full.state.stage)
        hold.open()
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull(task)
        task!!.run()
        assertEquals(ProbeResult.COMPLETED, full.state.result)
        assertEquals(ProbeStage.IDLE, full.state.stage)
        assertEquals("no read after the deadline", 1, device.reads)
    }

    /** M4: the deadline backstop of the main thread is a failure, never a completion. */
    @Test fun deadlineBackstopIsNeverASuccess() {
        val open = Hold()
        device.openHold = open
        val generation = capture()
        open.awaitEntered()
        device.clock = state.deadline
        probe.tick()
        assertEquals(ProbeStage.CAPTURE, state.stage)
        device.clock = state.deadline + BackgroundMicProbe.OVERRUN_MILLIS
        probe.check(generation, conditions())
        assertEquals(ProbeStage.RELEASING, state.stage)
        assertEquals(ProbeResult.OVERRUN, state.result)
        open.open()
        finish()
        assertEquals(ProbeResult.OVERRUN, state.result)
        assertEquals(ProbeCounters(), state.counters)
        assertTrue(state.released)
        assertFalse(state.backgroundEvidence)
        assertEquals(listOf("open", "release"), device.log.toList())
    }

    /** M4: a stop or a backstop after the worker ended by itself does not replace its result. */
    @Test fun lateStopKeepsTheResultOfARunThatEndedByItself() {
        val generation = capture()
        val report = main.poll(5, TimeUnit.SECONDS)
        assertNotNull(report)
        probe.stop(generation, ProbeResult.STOPPED)
        device.clock += BackgroundMicProbe.CAPTURE_MILLIS
        probe.tick()
        assertEquals(ProbeStage.CAPTURE, state.stage)
        report!!.run()
        assertEquals(ProbeResult.COMPLETED, state.result)
        assertTrue(state.released)
    }

    /** M4: a silenced client found near the deadline is not turned into a completion. */
    @Test fun silencingNearTheDeadlineStaysSilenced() {
        device.chunk = {
            if (it == 9) device.issue = RecordingIssue.SILENCED
            shortArrayOf(6)
        }
        capture()
        val report = main.poll(5, TimeUnit.SECONDS)
        assertNotNull(report)
        device.clock += BackgroundMicProbe.CAPTURE_MILLIS
        probe.tick()
        report!!.run()
        assertEquals(ProbeResult.SILENCED, state.result)
        assertEquals(ProbeStage.IDLE, state.stage)
    }

    @Test fun backstopAlarmEndsTheProcessForAWorkerThatNeverReturns() {
        val hold = Hold()
        device.readHold = hold
        val generation = capture()
        hold.awaitEntered()
        val backstop = alarms.single()
        assertEquals(1000 + BackgroundMicProbe.OVERRUN_MILLIS + BackgroundMicProbe.WATCHDOG_MILLIS, backstop.millis)
        backstop.fire()
        assertEquals(1, terminated)
        probe.stop(generation, ProbeResult.STOPPED)
        hold.open()
        finish()
        assertEquals(ProbeResult.STOPPED, state.result)
    }

    /** M1: a stop without a user gesture is not Home. */
    @Test fun leaveEvidenceNeedsAUserGestureWithTheScreenOn() {
        assertTrue("Home", LeaveEvidence.userExit(true, changingConfigurations = false, finishing = false, interactive = true))
        assertFalse("recreation", LeaveEvidence.userExit(false, changingConfigurations = true, finishing = false, interactive = true))
        assertFalse("recreation after a hint", LeaveEvidence.userExit(true, changingConfigurations = true, finishing = false, interactive = true))
        assertFalse("screen off", LeaveEvidence.userExit(false, changingConfigurations = false, finishing = false, interactive = false))
        assertFalse("screen off after a hint", LeaveEvidence.userExit(true, changingConfigurations = false, finishing = false, interactive = false))
        assertFalse("finish", LeaveEvidence.userExit(true, changingConfigurations = false, finishing = true, interactive = true))
        assertFalse("stop without a hint", LeaveEvidence.userExit(false, changingConfigurations = false, finishing = false, interactive = true))
    }

    @Test fun stopWithoutUserExitDoesNotCompleteTheHandshake() {
        val generation = dry()
        probe.left(generation, userExit = false)
        assertFalse(state.left)
        assertFalse(probe.confirm(generation, visible = true))
        assertEquals(ProbeStage.DRY, state.stage)
        probe.left(generation, userExit = true)
        assertTrue(probe.confirm(generation, visible = true))
    }

    /** M2: an exit before the handshake ends the start, and the late shown opens nothing. */
    @Test fun leavingBeforeTheHandshakeCancelsTheStartAndOpensNothing() {
        val dryGeneration = requireNotNull(probe.requestDry(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.DRY, dryGeneration))
        probe.leaving()
        assertEquals(ProbeResult.LEFT_EARLY, state.result)
        assertFalse(probe.shown(dryGeneration, posted = true))
        assertFalse(gate.busy)

        confirmed()
        val generation = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.CAPTURE, generation))
        probe.leaving()
        assertEquals(ProbeStage.IDLE, state.stage)
        assertEquals(ProbeResult.LEFT_EARLY, state.result)
        assertFalse(probe.shown(generation, posted = true))
        assertFalse(gate.busy)
        assertTrue("no microphone after the exit", device.log.isEmpty())
        assertNull("the consent was used", probe.requestCapture(visible = true, micPermitted = true))

        // An exit before the service claims the ticket: the claim fails.
        confirmed()
        val unclaimed = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        probe.leaving()
        assertFalse(probe.claim(ProbeKind.CAPTURE, unclaimed))
        assertTrue(device.log.isEmpty())
    }

    @Test fun leavingDoesNotEndTheDryStageOrACapture() {
        dry()
        probe.leaving()
        assertEquals(ProbeStage.DRY, state.stage)
        probe.stopActive(ProbeResult.STOPPED)
        val hold = Hold()
        device.readHold = hold
        capture()
        hold.awaitEntered()
        probe.leaving()
        assertEquals(ProbeStage.CAPTURE, state.stage)
        hold.open()
        finish()
        assertEquals(ProbeResult.COMPLETED, state.result)
    }

    /** M5: a completion without a user exit is not an answer about the background. */
    @Test fun completedWithoutUserExitIsNotBackgroundEvidence() {
        capture()
        finish()
        assertEquals(ProbeResult.COMPLETED, state.result)
        assertTrue(state.released)
        assertFalse(state.backgrounded)
        assertEquals(0L, state.counters.backgroundSamples)
        assertFalse(state.backgroundEvidence)
    }

    /** M5: a user exit early in a long capture gives bounded background counters and the evidence. */
    @Test fun userExitDuringCaptureGivesBackgroundEvidence() {
        device.readStep = 64
        device.chunk = { ShortArray(1024) { 1 } }
        val hold = Hold()
        device.readHold = hold
        val long = probe(captureMillis = 10_000)
        val generation = capture(long)
        hold.awaitEntered()
        long.left(generation, userExit = true)
        hold.open()
        val report = main.poll(5, TimeUnit.SECONDS)
        assertNotNull(report)
        report!!.run()
        val done = long.state
        assertEquals(ProbeResult.COMPLETED, done.result)
        assertTrue(done.backgrounded)
        assertTrue(done.released)
        assertTrue(done.counters.backgroundMillis >= BackgroundMicProbe.BACKGROUND_EVIDENCE_MILLIS)
        assertTrue(done.counters.backgroundSamples >= BackgroundMicProbe.BACKGROUND_EVIDENCE_SAMPLES)
        assertTrue(done.counters.backgroundSamples <= done.counters.samples)
        assertTrue(done.backgroundEvidence)
    }

    @Test fun shortBackgroundIsNotEvidence() {
        device.readStep = 64
        val back = Hold()
        device.chunk = {
            if (it == 40) back.pass()
            ShortArray(1024) { 1 }
        }
        val hold = Hold()
        device.readHold = hold
        val long = probe(captureMillis = 10_000)
        val generation = capture(long)
        hold.awaitEntered()
        long.left(generation, userExit = true)
        hold.open()
        back.awaitEntered()
        long.returned(generation)
        back.open()
        main.poll(5, TimeUnit.SECONDS)!!.run()
        val done = long.state
        assertEquals(ProbeResult.COMPLETED, done.result)
        assertTrue(done.backgrounded)
        assertTrue(done.counters.backgroundMillis in 1 until BackgroundMicProbe.BACKGROUND_EVIDENCE_MILLIS)
        assertTrue(done.counters.backgroundSamples in 1 until BackgroundMicProbe.BACKGROUND_EVIDENCE_SAMPLES)
        assertFalse(done.backgroundEvidence)
    }

    @Test fun fewSamplesInTheBackgroundAreNotEvidence() {
        val hold = Hold()
        device.readHold = hold
        val long = probe(captureMillis = 10_000)
        val generation = capture(long)
        hold.awaitEntered()
        long.left(generation, userExit = true)
        hold.open()
        main.poll(5, TimeUnit.SECONDS)!!.run()
        val done = long.state
        assertEquals(ProbeResult.COMPLETED, done.result)
        assertTrue(done.counters.backgroundMillis >= BackgroundMicProbe.BACKGROUND_EVIDENCE_MILLIS)
        assertTrue(done.counters.backgroundSamples < BackgroundMicProbe.BACKGROUND_EVIDENCE_SAMPLES)
        assertFalse(done.backgroundEvidence)
    }

    @Test fun stopWithoutUserExitDuringCaptureIsNotABackgroundTransition() {
        val hold = Hold()
        device.readHold = hold
        val generation = capture()
        hold.awaitEntered()
        probe.left(generation, userExit = false)
        probe.left(generation + 1, userExit = true)
        hold.open()
        finish()
        assertFalse(state.backgrounded)
        assertEquals(0L, state.counters.backgroundSamples)
        assertEquals(0L, state.counters.backgroundMillis)
    }

    @Test fun stopAfterUserExitKeepsTheStopReasonAndTheFlag() {
        val hold = Hold()
        device.readHold = hold
        val generation = capture()
        hold.awaitEntered()
        probe.left(generation, userExit = true)
        probe.stop(generation, ProbeResult.STOPPED)
        hold.open()
        finish()
        assertEquals(ProbeResult.STOPPED, state.result)
        assertTrue(state.backgrounded)
        assertTrue(state.released)
        assertFalse(state.backgroundEvidence)
    }

    @Test fun newErrorClearsTheCountersOfTheLastCapture() {
        val generation = capture()
        probe.left(generation, userExit = true)
        finish()
        assertTrue(state.counters.chunks > 0)
        assertTrue(state.released)
        assertNull(probe.requestDry(visible = true, micPermitted = false))
        assertEquals(ProbeResult.MIC_PERMISSION, state.result)
        assertEquals(ProbeCounters(), state.counters)
        assertFalse(state.backgrounded)
        assertFalse(state.released)
    }

    @Test fun staleStopOfAnEndedRunDoesNotCancelANewStart() {
        val old = dry()
        probe.stop(old, ProbeResult.STOPPED)
        val generation = requireNotNull(probe.requestDry(visible = true, micPermitted = true))
        probe.stop(old, ProbeResult.STOPPED)
        assertEquals(ProbeStage.DRY_STARTING, state.stage)
        assertTrue(probe.claim(ProbeKind.DRY, generation))
        probe.stop(old, ProbeResult.STOPPED)
        assertTrue(probe.shown(generation, posted = true))
        assertEquals(ProbeStage.DRY, state.stage)
    }

    @Test fun dryDeadlineEnds() {
        dry()
        device.clock += BackgroundMicProbe.DRY_MILLIS - 1
        probe.tick()
        assertEquals(ProbeStage.DRY, state.stage)
        device.clock += 1
        probe.tick()
        assertEquals(ProbeResult.DEADLINE, state.result)
        assertFalse(gate.busy)
    }

    @Test fun lostConditionsStopTheDryStage() {
        val cases = listOf(
            conditions(screenOn = false) to ProbeResult.SCREEN_OFF,
            conditions(mic = false) to ProbeResult.MIC_PERMISSION,
            conditions(allowed = false) to ProbeResult.NOTIFICATION,
            conditions(posted = false) to ProbeResult.NOTIFICATION
        )
        for ((lost, result) in cases) {
            val generation = dry()
            probe.check(generation, conditions())
            assertEquals(ProbeStage.DRY, state.stage)
            probe.check(generation + 1, lost)
            assertEquals("stale check", ProbeStage.DRY, state.stage)
            probe.check(generation, lost)
            assertEquals(result, state.result)
            assertEquals(ProbeStage.IDLE, state.stage)
            assertFalse(gate.busy)
        }
    }

    @Test fun lostConditionStopsTheCaptureAndReleases() {
        val hold = Hold()
        device.readHold = hold
        val generation = capture()
        hold.awaitEntered()
        probe.check(generation, conditions(screenOn = false))
        assertEquals(ProbeStage.RELEASING, state.stage)
        hold.open()
        finish()
        assertEquals(ProbeResult.SCREEN_OFF, state.result)
        assertEquals(listOf("stop", "release"), device.log.takeLast(2))
        assertFalse(gate.busy)
    }

    @Test fun backAndTaskRemovalStopWhateverRuns() {
        dry()
        probe.stopActive(ProbeResult.BACK)
        assertEquals(ProbeResult.BACK, state.result)
        confirmed()
        probe.stopActive(ProbeResult.TASK_REMOVED)
        assertEquals(ProbeResult.TASK_REMOVED, state.result)
        assertNull(probe.requestCapture(visible = true, micPermitted = true))
        assertFalse(gate.busy)
    }

    @Test fun watchdogEndsTheProcessOnlyWhenTheReleaseIsNotConfirmed() {
        val hold = Hold()
        device.readHold = hold
        val generation = capture()
        hold.awaitEntered()
        probe.stop(generation, ProbeResult.STOPPED)
        val watchdog = alarms.last()
        assertEquals(BackgroundMicProbe.WATCHDOG_MILLIS, watchdog.millis)
        // The worker is still inside the platform read: the release is not confirmed after the delay.
        watchdog.fire()
        assertEquals(1, terminated)
        hold.open()
        finish()
    }

    @Test fun confirmedReleaseDisarmsTheWatchdog() {
        val hold = Hold()
        device.readHold = hold
        val generation = capture()
        hold.awaitEntered()
        probe.stop(generation, ProbeResult.STOPPED)
        hold.open()
        finish()
        assertTrue(alarms.isNotEmpty())
        assertTrue(alarms.all { it.closed })
        alarms.forEach { it.fire() }
        assertEquals(0, terminated)
    }

    /**
     * YJ-045: an unconfirmed release keeps the serviced stage, so the service keeps its notification and Stop until
     * the process ends. No capture result is shown. New runs are blocked.
     */
    @Test fun releaseFailureBlocksTheProcessAndArmsTermination() {
        device.fail = setOf("release")
        val generation = capture()
        val report = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", report)
        report!!.run()
        assertEquals(ProbeStage.UNRELEASED, state.stage)
        assertTrue("the service keeps the notification", state.serviced)
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
        assertFalse(state.released)
        assertFalse(state.backgroundEvidence)
        assertTrue(state.blocked)
        assertTrue(gate.closed)
        assertEquals("the service observer sees the stage", ProbeStage.UNRELEASED, rendered.last().stage)
        assertEquals(0, terminated)
        device.clock += BackgroundMicProbe.CAPTURE_MILLIS * 10
        probe.tick()
        probe.check(generation, conditions(screenOn = false))
        assertEquals(ProbeStage.UNRELEASED, state.stage)
        assertNull(probe.requestDry(visible = true, micPermitted = true))
        assertEquals(ProbeStage.UNRELEASED, state.stage)
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
        assertEquals(0, terminated)
        val armed = alarms.filter { !it.closed }
        assertTrue(armed.any { it.millis == BackgroundMicProbe.WATCHDOG_MILLIS })
        armed.forEach { it.fire() }
        assertTrue(terminated >= 1)
        // A reachable Stop ends the process at once; a stale Stop does nothing.
        val before = terminated
        probe.stop(generation + 1, ProbeResult.STOPPED)
        assertEquals(before, terminated)
        probe.stop(generation, ProbeResult.STOPPED)
        assertEquals(before + 1, terminated)
        probe.stopActive(ProbeResult.TASK_REMOVED)
        assertEquals(before + 2, terminated)
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
    }

    /** YJ-045: a stop after a capture settled keeps the capture result; only a wake detection is dropped. */
    @Test fun lateStopOfASettledCaptureKeepsItsResult() {
        val generation = capture()
        val report = main.poll(5, TimeUnit.SECONDS)
        assertNotNull(report)
        probe.stopActive(ProbeResult.BACK)
        probe.stop(generation, ProbeResult.STOPPED)
        assertEquals(ProbeStage.CAPTURE, state.stage)
        report!!.run()
        assertEquals(ProbeStage.IDLE, state.stage)
        assertEquals(ProbeResult.COMPLETED, state.result)
        assertTrue(state.released)
    }

    /** The probe and the foreground runner share one gate and one worker: either refuses the other, nothing queues. */
    @Test fun sharedGateExcludesForegroundOperationsWithoutQueue() {
        val foreground = mutableListOf<Result>()
        val focus = Hold()
        val audio = object : AudioDevice {
            override fun permitted() = true
            override fun focus(lost: () -> Unit): Release? {
                focus.pass()
                return Release {}
            }
            override fun microphone(): Microphone? = null
            override fun beeper(): Beeper = error("no tone in this test")
            override fun now() = 0L
        }
        val activity = AudioRunner(audio, worker, { main.add(it) }, gate)
        val generation = dry()
        for (operation in listOf(Operation.MIC, Operation.TONE, Operation.TEXT)) {
            val request = if (operation == Operation.TEXT) Request(operation, "поставь таймер") else Request(operation)
            activity.start(request, {}) { foreground += it.result }
            main.poll(5, TimeUnit.SECONDS)!!.run()
            activity.cancel()
        }
        assertEquals(listOf(Result.BUSY, Result.BUSY, Result.BUSY), foreground)
        probe.stop(generation, ProbeResult.STOPPED)
        assertFalse(gate.busy)
        // A foreground run owns the gate: the probe is refused and is not started later.
        activity.start(Request(Operation.MIC), {}) { foreground += it.result }
        focus.awaitEntered()
        assertNull(probe.requestDry(visible = true, micPermitted = true))
        assertEquals(ProbeResult.BUSY, state.result)
        focus.open()
        main.poll(5, TimeUnit.SECONDS)!!.run()
        assertEquals(Result.ERROR, foreground.last())
        assertFalse(gate.closed)
        assertEquals("a refused probe does not start later", ProbeStage.IDLE, state.stage)
        assertFalse(gate.busy)
        // The existing foreground behaviour is unchanged after a probe: the next run is admitted, not BUSY.
        activity.cancel()
        dry()
        probe.stopActive(ProbeResult.STOPPED)
        activity.start(Request(Operation.MIC), {}) { foreground += it.result }
        main.poll(5, TimeUnit.SECONDS)!!.run()
        assertEquals(Result.ERROR, foreground.last())
        assertEquals(2, foreground.count { it == Result.ERROR })
        assertTrue(device.log.isEmpty())
    }

    @Test fun listenerTeardownIsScopedToItsOwner() {
        val old = mutableListOf<ProbeState>()
        val oldWatch = probe.watch { old += it }
        val generation = dry()
        val seen = old.size
        // An old Activity is destroyed: only its listener goes; the probe and other listeners stay.
        oldWatch.close()
        assertEquals(ProbeStage.DRY, state.stage)
        probe.stop(generation, ProbeResult.STOPPED)
        assertEquals(seen, old.size)
        assertEquals(ProbeResult.STOPPED, rendered.last().result)
    }
}
