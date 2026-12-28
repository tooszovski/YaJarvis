package local.yajarvis.session

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.WakeOutcome
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * The wake evidence gate of [BackgroundMicProbe]: every stage, in order, in this process, bound to its
 * generations. Any skipped stage, fake completion, expiry, replay, stop or failure keeps or makes it locked.
 */
class WakeGateTest {
    private class TestAlarm(val millis: Long, private val task: Runnable) : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
        fun fire() {
            if (!closed) task.run()
        }
    }

    private val device = WakeTestDevice()
    private val port = WakeTestPort(device).apply { outcome = { if (it == 3) WakeOutcome.WAKE else WakeOutcome.NO_MATCH } }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = LinkedBlockingQueue<Runnable>()
    private val gate = ReleaseGate()
    private val alarms = mutableListOf<TestAlarm>()
    private var terminated = 0
    private val capture = BackgroundMicRunner(device, worker, { main.add(it) }, gate, pollMillis = 1)
    private val wake = WakeRunner(device, port, worker, { main.add(it) }, gate, pollMillis = 1)

    private fun probe(wake: WakeRunner? = this.wake) = BackgroundMicProbe(
        gate, capture, clock = { device.clock },
        watchdog = { millis, task -> TestAlarm(millis, task).also { alarms += it } },
        terminate = { terminated++ },
        captureMillis = 10_000,
        wake = wake
    )

    private val probe = probe()
    private val state get() = probe.state
    private val all = OwnerAttestation(indicator = true, physicalMute = true, alice = true)

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    private fun finish(probe: BackgroundMicProbe = this.probe, stage: ProbeStage = ProbeStage.IDLE) {
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", task)
        task!!.run()
        assertEquals(stage, probe.state.stage)
    }

    private fun verifiedDry(probe: BackgroundMicProbe = this.probe): Long {
        val dry = requireNotNull(probe.requestDry(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.DRY, dry))
        assertTrue(probe.shown(dry, posted = true))
        probe.left(dry, userExit = true)
        assertTrue(probe.confirm(dry, visible = true))
        assertEquals(WakeGate.DRY_VERIFIED, probe.state.wake)
        return dry
    }

    /** A capture of the verified dry stage. [away] makes the owner leave with a user gesture before the first read. */
    private fun captured(
        probe: BackgroundMicProbe = this.probe, away: Boolean = true, stage: ProbeStage = ProbeStage.IDLE
    ): Long {
        verifiedDry(probe)
        val hold = WakeStep()
        device.readHold = hold
        val generation = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.CAPTURE, generation))
        assertTrue(probe.shown(generation, posted = true))
        hold.awaitEntered()
        if (away) probe.left(generation, userExit = true)
        hold.open()
        finish(probe, stage)
        return generation
    }

    private fun evidence(probe: BackgroundMicProbe = this.probe): Long {
        val generation = captured(probe)
        assertTrue(probe.state.backgroundEvidence)
        assertEquals(WakeGate.CAPTURE_VERIFIED, probe.state.wake)
        return generation
    }

    private fun ownerVerified(probe: BackgroundMicProbe = this.probe): Long {
        val generation = evidence(probe)
        assertTrue(probe.attest(generation, all, visible = true))
        assertEquals(WakeGate.OWNER_VERIFIED, probe.state.wake)
        return generation
    }

    private fun startWake(probe: BackgroundMicProbe = this.probe): Long {
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.WAKE, generation))
        assertTrue(probe.shown(generation, posted = true))
        return generation
    }

    @Test fun fullChainOpensExactlyOneWakeTest() {
        ownerVerified()
        assertTrue("nothing opened before the wake tap", port.opens == 0)
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        assertEquals(ProbeStage.WAKE_STARTING, state.stage)
        assertEquals("the tap used the gate", WakeGate.LOCKED, state.wake)
        assertTrue(probe.claim(ProbeKind.WAKE, generation))
        assertEquals("nothing opens before shown", 0, port.opens)
        assertTrue(probe.shown(generation, posted = true))
        assertEquals(ProbeStage.WAKE, state.stage)
        finish()
        assertEquals(ProbeResult.WAKE_DETECTED, state.result)
        assertTrue(state.released)
        assertEquals(1, port.opens)
        assertEquals(WakeGate.LOCKED, state.wake)
        assertNull("one-shot: no second wake without a new chain", probe.requestWake(visible = true, micPermitted = true))
        assertEquals(1, port.opens)
        assertFalse(gate.busy)
        assertEquals(listOf("stop", "release", "wake-release"), device.log.takeLast(3))
    }

    @Test fun skippedStagesKeepTheGateLocked() {
        assertFalse(probe.attest(0, all, visible = true))
        assertNull(probe.requestWake(visible = true, micPermitted = true))
        assertEquals(WakeGate.LOCKED, state.wake)
        val dry = verifiedDry()
        assertFalse("attest before the capture", probe.attest(dry, all, visible = true))
        assertNull("wake after only the dry stage", probe.requestWake(visible = true, micPermitted = true))
        probe.stopActive(ProbeResult.STOPPED)
        assertEquals(WakeGate.LOCKED, state.wake)
        val generation = evidence()
        assertNull("wake without the owner checks", probe.requestWake(visible = true, micPermitted = true))
        assertEquals(WakeGate.CAPTURE_VERIFIED, state.wake)
        for (partial in listOf(all.copy(indicator = false), all.copy(physicalMute = false), all.copy(alice = false))) {
            assertFalse("$partial", probe.attest(generation, partial, visible = true))
        }
        assertFalse("invisible tap", probe.attest(generation, all, visible = false))
        assertFalse("other generation", probe.attest(generation + 100, all, visible = true))
        assertEquals(WakeGate.CAPTURE_VERIFIED, state.wake)
        assertTrue(probe.attest(generation, all, visible = true))
        assertNull("invisible wake tap", probe.requestWake(visible = false, micPermitted = true))
        assertEquals(WakeGate.OWNER_VERIFIED, state.wake)
        assertEquals(0, port.opens)
    }

    @Test fun foregroundOnlyCaptureDoesNotOpenTheGate() {
        captured(away = false)
        assertEquals(ProbeResult.COMPLETED, state.result)
        assertFalse(state.backgroundEvidence)
        assertEquals(WakeGate.LOCKED, state.wake)
        assertFalse(probe.attest(state.generation, all, visible = true))
    }

    @Test fun stoppedOrShortCaptureIsNotEvidence() {
        verifiedDry()
        val hold = WakeStep()
        device.readHold = hold
        val generation = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.CAPTURE, generation))
        assertTrue(probe.shown(generation, posted = true))
        hold.awaitEntered()
        probe.left(generation, userExit = true)
        probe.stop(generation, ProbeResult.STOPPED)
        hold.open()
        finish()
        assertEquals(ProbeResult.STOPPED, state.result)
        assertEquals(WakeGate.LOCKED, state.wake)

        // Back after 2 s: below the 5 s evidence limit.
        verifiedDry()
        val back = WakeStep()
        device.chunk = {
            if (it == 30) back.pass()
            ShortArray(1024) { 1 }
        }
        val again = requireNotNull(probe.requestCapture(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.CAPTURE, again))
        assertTrue(probe.shown(again, posted = true))
        probe.left(again, userExit = true)
        back.awaitEntered()
        probe.returned(again)
        back.open()
        finish()
        assertEquals(ProbeResult.COMPLETED, state.result)
        assertFalse(state.backgroundEvidence)
        assertEquals(WakeGate.LOCKED, state.wake)
    }

    @Test fun captureReleaseFailureLocksTheGateAndBlocks() {
        device.failRelease = true
        captured(stage = ProbeStage.UNRELEASED)
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
        assertTrue(state.blocked)
        assertTrue(state.serviced)
        assertFalse(state.released)
        assertFalse(state.backgroundEvidence)
        assertEquals(WakeGate.LOCKED, state.wake)
        assertNull(probe.requestWake(visible = true, micPermitted = true))
    }

    @Test fun expiredWakeTicketOpensNothingAndUsesTheGate() {
        ownerVerified()
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        device.clock += BackgroundMicProbe.TICKET_MILLIS
        assertFalse(probe.claim(ProbeKind.WAKE, generation))
        assertEquals(ProbeResult.EXPIRED, state.result)
        assertEquals(WakeGate.LOCKED, state.wake)
        assertFalse(gate.busy)
        assertNull(probe.requestWake(visible = true, micPermitted = true))
        assertEquals(0, port.opens)
    }

    @Test fun replayedOrWrongKindTicketIsRefused() {
        ownerVerified()
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        assertFalse(probe.claim(ProbeKind.CAPTURE, generation))
        assertFalse(probe.claim(ProbeKind.DRY, generation))
        assertTrue(probe.claim(ProbeKind.WAKE, generation))
        assertFalse("replay", probe.claim(ProbeKind.WAKE, generation))
        assertTrue(probe.shown(generation, posted = true))
        assertFalse("second shown", probe.shown(generation, posted = true))
        finish()
        assertEquals(1, port.opens)
    }

    @Test fun gateStagesExpire() {
        val generation = evidence()
        device.clock += BackgroundMicProbe.ATTEST_MILLIS
        assertFalse(probe.attest(generation, all, visible = true))
        assertEquals(WakeGate.LOCKED, state.wake)

        ownerVerified()
        device.clock += BackgroundMicProbe.WAKE_CONSENT_MILLIS
        probe.tick()
        assertEquals(WakeGate.LOCKED, state.wake)
        assertNull(probe.requestWake(visible = true, micPermitted = true))
        assertEquals(0, port.opens)
    }

    @Test fun stopLockOrNewDryStageLocksTheGate() {
        ownerVerified()
        probe.stopActive(ProbeResult.BACK)
        assertEquals(WakeGate.LOCKED, state.wake)
        ownerVerified()
        probe.lockWake()
        assertEquals(WakeGate.LOCKED, state.wake)
        ownerVerified()
        assertNotNull(probe.requestDry(visible = true, micPermitted = true))
        assertEquals(WakeGate.LOCKED, state.wake)
        probe.stopActive(ProbeResult.STOPPED)
        assertNull(probe.requestWake(visible = true, micPermitted = true))
    }

    @Test fun newProcessHasNoEvidence() {
        ownerVerified()
        val fresh = probe()
        assertEquals(WakeGate.LOCKED, fresh.state.wake)
        assertNull(fresh.requestWake(visible = true, micPermitted = true))
    }

    @Test fun leavingBeforeTheWakeHandshakeOpensNothing() {
        ownerVerified()
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.WAKE, generation))
        probe.leaving()
        assertEquals(ProbeResult.LEFT_EARLY, state.result)
        assertFalse(probe.shown(generation, posted = true))
        assertFalse(gate.busy)
        assertEquals(0, port.opens)
        assertNull(probe.requestWake(visible = true, micPermitted = true))
    }

    @Test fun missingNotificationOpensNothing() {
        ownerVerified()
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.WAKE, generation))
        assertFalse(probe.shown(generation, posted = false))
        assertEquals(ProbeResult.NOT_VISIBLE, state.result)
        assertEquals(0, port.opens)
        assertFalse(gate.busy)
    }

    @Test fun missingPermissionUsesTheGateWithoutAStart() {
        ownerVerified()
        assertNull(probe.requestWake(visible = true, micPermitted = false))
        assertEquals(ProbeResult.MIC_PERMISSION, state.result)
        assertEquals(WakeGate.LOCKED, state.wake)
        assertFalse(gate.busy)
    }

    @Test fun stopDuringTheWakeTestHidesALateWake() {
        val accept = WakeStep()
        port.acceptHold = accept
        port.outcome = { WakeOutcome.WAKE }
        ownerVerified()
        val generation = startWake()
        accept.awaitEntered()
        probe.stop(generation, ProbeResult.STOPPED)
        assertEquals(ProbeStage.RELEASING, state.stage)
        accept.open()
        finish()
        assertEquals(ProbeResult.STOPPED, state.result)
        assertTrue(state.released)
    }

    @Test fun lostConditionStopsTheWakeTest() {
        val accept = WakeStep()
        port.acceptHold = accept
        ownerVerified()
        val generation = startWake()
        accept.awaitEntered()
        probe.check(generation + 1, ProbeConditions(screenOn = false, micPermitted = true, notificationsAllowed = true, indicatorPosted = true))
        assertEquals("stale check", ProbeStage.WAKE, state.stage)
        probe.check(generation, ProbeConditions(screenOn = true, micPermitted = true, notificationsAllowed = true, indicatorPosted = false))
        assertEquals(ProbeStage.RELEASING, state.stage)
        accept.open()
        finish()
        assertEquals(ProbeResult.NOTIFICATION, state.result)
    }

    @Test fun wakeDeadlineStartsAtTheClaimAndIncludesThePreparation() {
        ownerVerified()
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        device.clock += 1_000
        val claimed = device.clock
        assertTrue(probe.claim(ProbeKind.WAKE, generation))
        device.clock += 500
        val open = WakeStep()
        port.openHold = open
        assertTrue(probe.shown(generation, posted = true))
        assertEquals(claimed + BackgroundMicProbe.WAKE_MILLIS, state.deadline)
        assertEquals(
            BackgroundMicProbe.WAKE_MILLIS - 500 + BackgroundMicProbe.OVERRUN_MILLIS + BackgroundMicProbe.WATCHDOG_MILLIS,
            alarms.last().millis
        )
        open.awaitEntered()
        device.clock = state.deadline + BackgroundMicProbe.OVERRUN_MILLIS
        probe.tick()
        assertEquals(ProbeResult.OVERRUN, state.result)
        assertEquals(ProbeStage.RELEASING, state.stage)
        assertEquals(BackgroundMicProbe.WATCHDOG_MILLIS, alarms.last().millis)
        open.open()
        finish()
        assertEquals("the backstop is never a success", ProbeResult.OVERRUN, state.result)
        assertFalse(device.log.contains("wake-mic"))
    }

    @Test fun watchdogEndsTheProcessWhenTheWakeReleaseIsNotConfirmed() {
        val open = WakeStep()
        port.openHold = open
        ownerVerified()
        val generation = startWake()
        open.awaitEntered()
        probe.stop(generation, ProbeResult.STOPPED)
        alarms.last().fire()
        assertEquals(1, terminated)
        open.open()
        finish()
    }

    /**
     * YJ-045: an unconfirmed wake release stays serviced until the process ends. It shows no detection, blocks new
     * runs, keeps a reachable Stop that ends the process, and only the watchdog or a stop ends it.
     */
    @Test fun wakeReleaseFailureBlocksTheProcess() {
        port.release = SpeechRelease.FAILED
        ownerVerified()
        val generation = startWake()
        finish(stage = ProbeStage.UNRELEASED)
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
        assertTrue("the service keeps the notification", state.serviced)
        assertTrue(state.active)
        assertFalse(state.released)
        assertTrue(state.blocked)
        assertTrue(gate.closed)
        assertEquals(WakeGate.LOCKED, state.wake)
        assertEquals(0, terminated)
        // Ticks, checks and a stale stop do not leave the stage.
        device.clock += BackgroundMicProbe.WAKE_MILLIS * 10
        probe.tick()
        probe.check(generation, ProbeConditions(screenOn = false, micPermitted = false, notificationsAllowed = false, indicatorPosted = false))
        probe.stop(generation + 1, ProbeResult.STOPPED)
        probe.leaving()
        assertEquals(ProbeStage.UNRELEASED, state.stage)
        assertEquals(0, terminated)
        assertNull(probe.requestDry(visible = true, micPermitted = true))
        assertNull(probe.requestWake(visible = true, micPermitted = true))
        assertFalse(probe.attest(generation, all, visible = true))
        assertEquals(ProbeStage.UNRELEASED, state.stage)
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
        // The watchdog of the failed release ends the process.
        val armed = alarms.filter { !it.closed }
        assertTrue(armed.any { it.millis == BackgroundMicProbe.WATCHDOG_MILLIS })
        armed.forEach { it.fire() }
        assertTrue(terminated >= 1)
        // The Stop of the notification or the screen ends the process at once.
        val before = terminated
        probe.stop(generation, ProbeResult.STOPPED)
        assertEquals(before + 1, terminated)
        assertEquals(ProbeStage.UNRELEASED, state.stage)
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
    }

    /** YJ-045: a closed gate refuses the wake run before any open. The release is confirmed, so the service may leave. */
    @Test fun gateRefusalWithAConfirmedReleaseIsIdleAndBlocked() {
        ownerVerified()
        val generation = requireNotNull(probe.requestWake(visible = true, micPermitted = true))
        assertTrue(probe.claim(ProbeKind.WAKE, generation))
        gate.fail()
        assertTrue(probe.shown(generation, posted = true))
        finish()
        assertEquals(ProbeResult.RELEASE_FAILED, state.result)
        assertFalse(state.serviced)
        assertTrue("nothing opened, so nothing is held", state.released)
        assertTrue(state.blocked)
        assertEquals(0, port.opens)
        alarms.forEach { it.fire() }
        assertEquals("no termination for a confirmed release", 0, terminated)
        assertNull(probe.requestDry(visible = true, micPermitted = true))
    }

    /** YJ-045: the worker settled and its report is queued; a Stop before the publication drops the detection. */
    @Test fun stopAfterTheSettledWakeDropsTheQueuedDetection() {
        // The count of accepted chunks continues across runs: every chunk is a wake here.
        port.outcome = { WakeOutcome.WAKE }
        ownerVerified()
        val generation = startWake()
        val report = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", report)
        assertEquals(ProbeStage.WAKE, state.stage)
        probe.stop(generation, ProbeResult.STOPPED)
        assertEquals("the release already ended", ProbeStage.WAKE, state.stage)
        report!!.run()
        assertEquals(ProbeStage.IDLE, state.stage)
        assertEquals(ProbeResult.STOPPED, state.result)
        assertTrue(state.released)
        assertEquals(WakeGate.LOCKED, state.wake)
        assertEquals(0, terminated)

        // Back and a lost condition behave the same.
        ownerVerified()
        startWake()
        val queued = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", queued)
        probe.stopActive(ProbeResult.BACK)
        queued!!.run()
        assertEquals(ProbeResult.BACK, state.result)
    }

    /** YJ-045: a detection published at or after the claimed deadline is a timeout. A stop still has precedence. */
    @Test fun wakePublishedAfterTheDeadlineIsATimeout() {
        port.outcome = { WakeOutcome.WAKE }
        ownerVerified()
        startWake()
        val report = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", report)
        device.clock = state.deadline
        report!!.run()
        assertEquals(ProbeStage.IDLE, state.stage)
        assertEquals(ProbeResult.WAKE_TIMEOUT, state.result)
        assertTrue(state.released)

        ownerVerified()
        val generation = startWake()
        val stopped = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", stopped)
        probe.stop(generation, ProbeResult.STOPPED)
        device.clock = state.deadline
        stopped!!.run()
        assertEquals(ProbeResult.STOPPED, state.result)
    }

    /** YJ-045: a release that ends after the deadline gives a timeout through the runner and the probe together. */
    @Test fun wakeWithADelayedReleasePastTheDeadlineIsATimeout() {
        port.outcome = { WakeOutcome.WAKE }
        val slow = WakeStep()
        port.releaseHold = slow
        ownerVerified()
        startWake()
        slow.awaitEntered()
        device.clock = state.deadline
        slow.open()
        finish()
        assertEquals(ProbeResult.WAKE_TIMEOUT, state.result)
        assertTrue(state.released)
        assertFalse(gate.busy)
    }

    /** YJ-045: Back from the audio screen revokes the idle owner checks and the wake admission. */
    @Test fun backFromTheAudioScreenRevokesTheIdleGate() {
        val generation = evidence()
        probe.revokeIdleGate()
        assertEquals(WakeGate.LOCKED, state.wake)
        assertFalse(probe.attest(generation, all, visible = true))

        ownerVerified()
        probe.revokeIdleGate()
        assertEquals(WakeGate.LOCKED, state.wake)
        assertEquals(0L, state.gateDeadline)
        assertNull(probe.requestWake(visible = true, micPermitted = true))
        assertEquals(0, port.opens)
        assertFalse(gate.busy)

        // A running stage is not changed here: the probe Back handler stops it instead.
        val dry = verifiedDry()
        probe.revokeIdleGate()
        assertEquals(ProbeStage.CONFIRMED, state.stage)
        assertEquals(WakeGate.DRY_VERIFIED, state.wake)
        assertEquals(dry, state.generation)
    }

    /** The wake test and every other operation share one gate: either refuses the other, nothing queues. */
    @Test fun wakeAdmissionIsExclusive() {
        val foreground = mutableListOf<Result>()
        val focus = WakeStep()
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
        ownerVerified()
        activity.start(Request(Operation.MIC), {}) { foreground += it.result }
        focus.awaitEntered()
        assertNull(probe.requestWake(visible = true, micPermitted = true))
        assertEquals(ProbeResult.BUSY, state.result)
        assertEquals("a refused start used the gate", WakeGate.LOCKED, state.wake)
        focus.open()
        main.poll(5, TimeUnit.SECONDS)!!.run()
        activity.cancel()
        assertEquals(0, port.opens)

        val open = WakeStep()
        port.openHold = open
        ownerVerified()
        val generation = startWake()
        open.awaitEntered()
        activity.start(Request(Operation.TEXT, "поставь таймер"), {}) { foreground += it.result }
        main.poll(5, TimeUnit.SECONDS)!!.run()
        assertEquals(Result.BUSY, foreground.last())
        assertNull("one probe or wake at a time", probe.requestDry(visible = true, micPermitted = true))
        probe.stop(generation, ProbeResult.STOPPED)
        open.open()
        finish()
        assertFalse(gate.busy)
    }

    @Test fun missingWakeRunnerOrPortIsUnavailable() {
        val without = probe(wake = null)
        ownerVerified(without)
        assertNull(without.requestWake(visible = true, micPermitted = true))
        assertEquals(ProbeResult.WAKE_UNAVAILABLE, without.state.result)
        assertEquals(WakeGate.LOCKED, without.state.wake)

        val noPort = probe(wake = WakeRunner(device, null, worker, { main.add(it) }, gate, pollMillis = 1))
        ownerVerified(noPort)
        assertNull(noPort.requestWake(visible = true, micPermitted = true))
        assertEquals(ProbeResult.WAKE_UNAVAILABLE, noPort.state.result)
        assertFalse(gate.busy)
        assertEquals(0, port.opens)
    }
}
