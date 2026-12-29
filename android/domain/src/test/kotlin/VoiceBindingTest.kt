package local.yajarvis.voice

import java.util.Collections
import java.util.concurrent.Executor
import local.yajarvis.command.CommandNotice
import local.yajarvis.command.Confirmation
import local.yajarvis.command.ManualClocks
import local.yajarvis.command.trusted
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Completion
import local.yajarvis.session.Event
import local.yajarvis.session.ForegroundAudio
import local.yajarvis.session.Operation
import local.yajarvis.session.Phase
import local.yajarvis.session.ReleaseGate
import local.yajarvis.session.Request
import local.yajarvis.session.Result
import local.yajarvis.session.Session
import local.yajarvis.session.State
import local.yajarvis.session.Stop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-164: the app binding against the real [Session], [local.yajarvis.command.CommandCoordinator], [VoiceLoop] and
 * [ReplyAudioRunner]. The capture runs and the reply runs share one [ReleaseGate], as on the device. The worker and
 * the main thread are manual queues, so every order here is deterministic. The reply source and the player are the
 * scripted fakes of [ReplyAudioRunnerTest]. No real audio, timing or bank asset is involved: audible playback, the
 * bank PCM and the platform focus are device gates.
 */
class VoiceBindingTest {
    /**
     * The capture side on the shared gate. A run is admitted and entered at [start]; [finish] exits the gate first, as
     * `AudioRunner` does, then reports. A closed gate reaches `Session` through [watch] on the main queue.
     */
    private class GateAudio(private val gate: ReleaseGate, private val main: ArrayDeque<Runnable>) : ForegroundAudio {
        override val unreleased: Boolean get() = gate.closed
        override val busy = false
        val requests = ArrayList<Request>()
        var cancels = 0
        private var report: ((Completion) -> Unit)? = null

        override fun start(request: Request, progress: (Phase) -> Unit, report: (Completion) -> Unit) {
            requests += request
            when (gate.admit()) {
                ReleaseGate.Admission.ADMITTED -> {
                    assertTrue(gate.enter())
                    this.report = report
                }
                ReleaseGate.Admission.BUSY -> main.addLast(Runnable { report(Completion(Result.BUSY, true)) })
                ReleaseGate.Admission.CLOSED -> main.addLast(Runnable { report(Completion(Result.RELEASE_FAILED, false)) })
            }
        }

        /** Ends the admitted run: the gate first, then [before], then the single report. */
        fun finish(completion: Completion, before: () -> Unit = {}) {
            val pending = requireNotNull(report) { "no admitted run" }
            report = null
            gate.exit(completion.released)
            before()
            pending(completion)
        }

        override fun cancel() {
            cancels++
        }

        override fun watch(listener: () -> Unit): AutoCloseable = gate.watch { main.addLast(Runnable { listener() }) }

        override fun settled(listener: () -> Unit) = AutoCloseable {}
    }

    private val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val source = FakeReplySource(log)
    private val device = FakeReplyDevice(log)
    private val alarms = ReplyAlarms()
    private val gate = ReleaseGate()
    private val main = ArrayDeque<Runnable>()
    private val work = ArrayDeque<Runnable>()
    private val clocks = ManualClocks()
    private val commands = clocks.coordinator()
    private val loop = VoiceLoop(commands, clocks.monotonic)
    private val runner = ReplyAudioRunner(
        device, source, Executor { work.addLast(it) }, Executor { main.addLast(it) }, gate, alarms, pollMillis = 1
    )
    private val audio = GateAudio(gate, main)
    private var speeches = 0
    private var permissions = 0
    private val interrupts = ArrayList<Stop>()
    private var unreleased = 0
    private var changes = 0
    private var last = State()
    private lateinit var session: Session

    private val binding = VoiceBinding(
        loop, runner,
        speech = {
            speeches++
            session.dispatch(Event.Speech(true))
        },
        permission = { permissions++ },
        interrupt = {
            interrupts += it
            session.dispatch(Event.Interrupt(it))
        },
        unreleased = {
            unreleased++
            session.dispatch(Event.Unreleased)
        },
        changed = { changes++ }
    )

    init {
        // As in MainActivity: the coordinator first, then the binding, in every render.
        session = Session(audio, { true }, {}) { state ->
            last = state
            commands.observe(state)
            binding.observe(state)
        }
        binding.enter()
    }

    private val fullPlayback = listOf(
        "open", "render", "releaseRenderer", "focus", "player:${FakeReplySource.DEFAULT_SAMPLES}", "play",
        "write", "write", "write", "finish", "stop", "releasePlayer", "abandon"
    )

    /** Runs the worker and the main queue until both are empty, as the audio thread and the main looper would. */
    private fun drain() {
        while (work.isNotEmpty() || main.isNotEmpty()) {
            while (work.isNotEmpty()) work.removeFirst().run()
            while (main.isNotEmpty()) main.removeFirst().run()
        }
    }

    /** One tap on Speak and the answer of its capture. [before] runs after the capture left the gate. */
    private fun say(
        text: String,
        result: CommandResult = CommandResult.Unsupported,
        before: () -> Unit = {}
    ): VoiceStart.Admitted {
        val start = binding.speak(allowed = true)
        assertTrue(start.toString(), start is VoiceStart.Admitted)
        assertEquals(Operation.SPEECH, audio.requests.last().operation)
        audio.finish(Completion(Result.ANSWER, true, trusted(text, result)), before)
        return start as VoiceStart.Admitted
    }

    @Test fun repliesAreOffByDefaultAndTheAnswerStaysText() {
        assertFalse(binding.view().replies)
        say("который час")
        drain()
        assertTrue(log.isEmpty())
        assertTrue(source.payloads.isEmpty())
        assertEquals(VoicePhase.IDLE, binding.view().phase)
        assertNull(binding.view().followUp)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), commands.view().notice)
    }

    @Test fun theClockAnswerPlaysOneLocalReplyThenOffersAManualFollowUp() {
        binding.replies(true)
        say("который час")
        assertEquals(VoicePhase.SPEAKING, binding.view().phase)
        assertTrue(binding.held)
        assertTrue(commands.actionsHeld)
        // The run holds the shared gate: no other tap starts, nothing is queued.
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), binding.speak(allowed = true))
        assertEquals(1, speeches)
        drain()
        assertEquals(listOf<ReplyPayload>(ReplyPayload.CurrentTime(14, 5)), source.payloads.toList())
        assertEquals(fullPlayback, log.toList())
        val view = binding.view()
        assertEquals(VoicePhase.FOLLOW_UP, view.phase)
        assertEquals(ReplyEnd.COMPLETED, view.reply)
        assertNotNull(view.followUp)
        assertFalse(binding.held)
        assertFalse(commands.actionsHeld)
        assertFalse(gate.busy)
        assertEquals(1, changes)
        // No capture starts by itself after the reply.
        assertEquals(1, audio.requests.size)
        assertEquals(1, speeches)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), commands.view().notice)
    }

    @Test fun theFollowUpNeedsAFreshTap() {
        binding.replies(true)
        say("который час")
        drain()
        val ticket = requireNotNull(binding.view().followUp)
        val again = binding.followUp(ticket.ticket, allowed = true)
        assertTrue(again.toString(), again is VoiceStart.Admitted)
        assertEquals(CaptureOrigin.FOLLOW_UP, (again as VoiceStart.Admitted).origin)
        assertEquals(2, speeches)
        assertEquals(2, audio.requests.size)
        // The ticket is single-use.
        audio.finish(Completion(Result.ANSWER, true, trusted("сколько осталось")))
        drain()
        assertTrue(binding.followUp(ticket.ticket, allowed = true) is VoiceStart.Refused)
        assertEquals(2, speeches)
    }

    @Test fun anExpiredFollowUpStartsNothing() {
        binding.replies(true)
        say("который час")
        drain()
        val ticket = requireNotNull(binding.view().followUp)
        clocks.mono += VoiceLoop.FOLLOW_UP_MILLIS
        assertTrue(binding.followUp(ticket.ticket, allowed = true) is VoiceStart.Refused)
        assertNull(binding.view().followUp)
        assertEquals(1, speeches)
        assertEquals(1, audio.requests.size)
    }

    @Test fun aMissingPermissionUsesTheExistingRequestAndStartsNothing() {
        assertEquals(VoiceStart.Refused(VoiceRefusal.PERMISSION), binding.speak(allowed = false))
        assertEquals(1, permissions)
        assertEquals(0, speeches)
        assertTrue(audio.requests.isEmpty())
        // The permission result starts nothing either; only a new tap does.
        session.dispatch(Event.Permission(true))
        assertTrue(audio.requests.isEmpty())
        assertEquals(VoicePhase.IDLE, binding.view().phase)
    }

    @Test fun stopDuringTheReplyCancelsItSilentlyWithoutAFollowUp() {
        binding.replies(true)
        say("который час")
        binding.stop()
        assertEquals(VoicePhase.STOPPING, binding.view().phase)
        assertTrue(binding.held)
        drain()
        assertFalse(log.contains("open"))
        assertFalse(log.contains("play"))
        val view = binding.view()
        assertEquals(VoicePhase.IDLE, view.phase)
        assertNull(view.followUp)
        assertNull(view.reply)
        assertFalse(binding.held)
        assertFalse(commands.actionsHeld)
        assertFalse(gate.busy)
        assertFalse(gate.closed)
        assertTrue(interrupts.isEmpty())
        assertEquals(0, unreleased)
        // Stop clears the transient content of the command screen.
        assertNull(commands.view().notice)
    }

    @Test fun backDuringReplyAndReleaseKeepsTheGateUntilReleased() {
        binding.replies(true)
        say("который час")
        assertEquals(VoicePhase.SPEAKING, binding.view().phase)
        assertTrue(binding.held)
        assertNotNull(last.answer)
        binding.leave(Stop.BACK)
        session.dispatch(Event.Interrupt(Stop.BACK))
        assertNull(last.answer)
        assertEquals(VoicePhase.STOPPING, binding.view().phase)
        assertTrue(binding.held)
        binding.leave(Stop.BACK)
        session.dispatch(Event.Interrupt(Stop.BACK))
        assertNull(last.answer)
        drain()
        assertNull(last.answer)
        assertFalse(binding.held)
        assertNull(binding.view().followUp)
        assertFalse(binding.view().replies)
    }

    @Test fun stopReplyAndInterruptClearsSessionAnswer() {
        binding.replies(true)
        say("который час")
        assertNotNull(last.answer)
        assertNull(last.operation)
        binding.stop()
        session.dispatch(Event.Interrupt(Stop.USER))
        assertNull(last.answer)
        assertTrue(binding.held)
        drain()
        assertNull(last.answer)
        assertFalse(binding.held)
    }

    @Test fun withdrawingTheOptInDuringTheReplyCancelsIt() {
        binding.replies(true)
        say("который час")
        binding.replies(false)
        drain()
        assertFalse(log.contains("open"))
        assertNull(binding.view().followUp)
        assertFalse(binding.view().replies)
        assertFalse(binding.held)
    }

    @Test fun leavingTheScreenCancelsTheReplyAndTurnsTheOptInOff() {
        binding.replies(true)
        say("который час")
        binding.leave(Stop.PAUSE)
        assertFalse(binding.view().replies)
        drain()
        assertFalse(log.contains("open"))
        assertNull(binding.view().followUp)
        assertFalse(binding.held)
        assertTrue(interrupts.isEmpty())
        // Back on the screen the opt-in stays off: the next voice command is silent.
        binding.enter()
        say("который час")
        drain()
        assertTrue(source.payloads.isEmpty())
    }

    @Test fun leavingDuringTheCaptureStopsTheRunWithTheLifecycleReason() {
        binding.replies(true)
        assertTrue(binding.speak(allowed = true) is VoiceStart.Admitted)
        binding.leave(Stop.WINDOW)
        assertEquals(listOf(Stop.WINDOW), interrupts)
        assertEquals(1, audio.cancels)
        assertTrue(last.releasing)
        assertEquals(Result.STOPPED, last.result)
        assertTrue(binding.held)
        // The cancelled capture releases; nothing plays and nothing restarts.
        audio.finish(Completion(Result.STOPPED, true))
        drain()
        assertTrue(log.isEmpty())
        assertFalse(binding.held)
        assertEquals(1, audio.requests.size)
    }

    @Test fun aBusySharedGateRefusesTheReplyAndKeepsTheText() {
        binding.replies(true)
        // Another audio run of the process takes the gate between the capture release and the reply.
        say("который час") { assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit()) }
        drain()
        assertTrue(log.isEmpty())
        val view = binding.view()
        assertEquals(ReplyEnd.BUSY, view.reply)
        assertEquals(VoicePhase.IDLE, view.phase)
        assertNull(view.followUp)
        assertFalse(binding.held)
        assertFalse(commands.actionsHeld)
        assertEquals(0, unreleased)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), commands.view().notice)
        gate.withdraw()
    }

    @Test fun anUnavailableBankKeepsTheTextAndOffersNoFollowUp() {
        source.available = false
        binding.replies(true)
        say("который час")
        drain()
        assertEquals(listOf("open"), log.toList())
        val view = binding.view()
        assertEquals(ReplyEnd.FAILED, view.reply)
        assertNull(view.followUp)
        assertFalse(binding.held)
        assertFalse(gate.closed)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), commands.view().notice)
    }

    @Test fun anUnconfirmedReplyReleaseClosesTheGateAndBlocksEveryStart() {
        device.fail = setOf("releasePlayer")
        binding.replies(true)
        say("таймер на 10 секунд")
        drain()
        assertEquals(listOf<ReplyPayload>(ReplyPayload.TimerProposal(10)), source.payloads.toList())
        assertTrue(gate.closed)
        assertEquals(1, unreleased)
        assertTrue(last.blocked)
        assertEquals(VoicePhase.BLOCKED, binding.view().phase)
        assertTrue(binding.held)
        // Fail closed in the coordinator too: the proposal is gone and no tap runs.
        assertNull(commands.view().proposal)
        assertEquals(VoiceStart.Refused(VoiceRefusal.BLOCKED), binding.speak(allowed = true))
        assertEquals(1, speeches)
        assertEquals(1, audio.requests.size)
    }

    @Test fun aTimerCommandSpeaksOnlyTheProposalAndStartsNothingUntilTheTap() {
        binding.replies(true)
        say("таймер на 10 секунд")
        val token = requireNotNull(commands.view().proposal).token
        // The reply holds the actions; the proposal keeps its token.
        assertEquals(Confirmation.INACTIVE, commands.confirm(token))
        drain()
        assertEquals(listOf<ReplyPayload>(ReplyPayload.TimerProposal(10)), source.payloads.toList())
        assertFalse(commands.view().timer.running)
        assertEquals(Confirmation.EXECUTED, commands.confirm(token))
        assertTrue(commands.view().timer.running)
        // The confirmation tap is not a capture of the loop: it is not spoken.
        drain()
        assertEquals(1, source.payloads.size)
    }

    @Test fun aCoreClarificationIsSpokenOnlyAsTheFixedRepeatRequest() {
        binding.replies(true)
        say("поставь таймер", CommandResult.Reply("Повтори команду целиком и укажи, когда или через сколько."))
        drain()
        assertEquals(listOf<ReplyPayload>(ReplyPayload.RepeatCommand), source.payloads.toList())
    }

    @Test fun aTypedCommandIsNeverSpoken() {
        binding.replies(true)
        // MainActivity calls edit before each typed submit.
        binding.edit()
        session.dispatch(Event.Text("который час"))
        audio.finish(Completion(Result.ANSWER, true, trusted("который час")))
        drain()
        assertTrue(source.payloads.isEmpty())
        assertTrue(log.isEmpty())
        assertEquals(0, speeches)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), commands.view().notice)
    }

    @Test fun aDuplicatePlayReleasesTheActionHoldWithNothingAcquired() {
        // A stale request with a higher id used up the ids of this runner. It acquires nothing.
        val stale = VoiceEffect.Play(ReplyRequest(1_000, 99, ReplyPayload.NoTimer))
        assertEquals(ReplyStart.REFUSED, runner.play(stale, 0) {})
        drain()
        binding.replies(true)
        say("который час")
        assertFalse(binding.held)
        assertFalse(commands.actionsHeld)
        assertEquals(ReplyEnd.FAILED, binding.view().reply)
        drain()
        assertTrue(log.isEmpty())
        assertFalse(gate.busy)
    }

    @Test fun closeLeavesFirstAndALateReportChangesNothing() {
        binding.replies(true)
        say("который час")
        binding.close()
        drain()
        assertEquals(0, changes)
        assertEquals(0, unreleased)
        assertFalse(gate.busy)
        assertFalse(gate.closed)
        assertFalse(log.contains("open"))
        assertEquals(VoiceStart.Refused(VoiceRefusal.CLOSED), binding.speak(allowed = true))
        assertEquals(1, speeches)
    }
}
