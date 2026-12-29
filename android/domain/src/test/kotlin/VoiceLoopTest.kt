package local.yajarvis.voice

import local.yajarvis.command.CommandCoordinator
import local.yajarvis.command.CommandNotice
import local.yajarvis.command.Confirmation
import local.yajarvis.command.ManualClocks
import local.yajarvis.command.TimerState
import local.yajarvis.command.TimerStop
import local.yajarvis.command.trusted
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Completion
import local.yajarvis.session.Event
import local.yajarvis.session.ForegroundAudio
import local.yajarvis.session.Operation
import local.yajarvis.session.Phase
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
 * The loop runs against the real [Session] reducer and the real [CommandCoordinator], with a scripted audio layer.
 * Each render goes first to the coordinator and then to the loop, as the app binding will do.
 */
class VoiceLoopTest {
    /**
     * Records each request; the test delivers the single report of a run. [closeGate] closes the shared release gate
     * of the process, as a run that cannot confirm its release does. `Session` then gets `Event.Unreleased`
     * through its [watch] listener.
     */
    private class GatedAudio : ForegroundAudio {
        private var gateClosed = false
        override val unreleased: Boolean get() = gateClosed
        override val busy = false
        val requests = ArrayList<Request>()
        private val reports = ArrayList<(Completion) -> Unit>()
        private val watchers = ArrayList<() -> Unit>()

        override fun start(request: Request, progress: (Phase) -> Unit, report: (Completion) -> Unit) {
            requests += request
            reports += report
        }

        override fun cancel() = Unit

        override fun watch(listener: () -> Unit): AutoCloseable {
            watchers += listener
            return AutoCloseable { watchers -= listener }
        }

        override fun settled(listener: () -> Unit) = AutoCloseable {}

        fun finish(completion: Completion) = reports.last()(completion)

        fun closeGate() {
            gateClosed = true
            watchers.toList().forEach { it() }
        }
    }

    private class Rig(foreground: Boolean = true) {
        val clocks = ManualClocks()
        val commands = clocks.coordinator()
        val loop = VoiceLoop(commands, clocks.monotonic).also { it.enter() }
        val audio = GatedAudio()
        val effects = ArrayList<VoiceEffect>()
        var last: State? = null
        val session = Session(audio, { foreground }, {}) { state ->
            last = state
            commands.observe(state)
            effects += loop.observe(state)
        }

        val plays get() = effects.filterIsInstance<VoiceEffect.Play>().map { it.request }

        /** One voice command: the admission, the Speech tap of `Session`, and the report of the run. */
        fun say(
            text: String,
            result: CommandResult = CommandResult.Unsupported,
            admission: VoiceStart = loop.speak(allowed = true),
        ): VoiceStart.Admitted {
            assertTrue(admission.toString(), admission is VoiceStart.Admitted)
            session.dispatch(Event.Speech(true))
            assertEquals(VoicePhase.COMMAND, loop.view().phase)
            audio.finish(Completion(Result.ANSWER, true, trusted(text, result)))
            return admission as VoiceStart.Admitted
        }

        /** Says [text] with replies on and returns the one reply request. */
        fun spoken(text: String, result: CommandResult = CommandResult.Unsupported): ReplyRequest {
            loop.replies(true)
            val before = plays.size
            say(text, result)
            assertEquals(before + 1, plays.size)
            assertEquals(VoicePhase.SPEAKING, loop.view().phase)
            return plays.last()
        }

        /** Completes one reply and returns the follow-up ticket. */
        fun followUp(text: String = "который час"): FollowUp {
            val reply = spoken(text)
            loop.replyDone(reply.id, ReplyEnd.COMPLETED, released = true)
            val view = loop.view()
            assertEquals(VoicePhase.FOLLOW_UP, view.phase)
            return requireNotNull(view.followUp)
        }

        /** A silent voice command and its confirmation tap: a 5-minute timer runs from the current clock. */
        fun timer() {
            say("таймер на 5 минут")
            assertEquals(Confirmation.EXECUTED, commands.confirm(requireNotNull(commands.view().proposal).token))
            assertTrue(commands.view().timer.running)
        }
    }

    private val rig = Rig()
    private val loop = rig.loop
    private val commands = rig.commands
    private val clocks = rig.clocks

    @Test fun repliesAreOffByDefault() {
        assertFalse(loop.view().replies)
        rig.say("который час")
        assertTrue(rig.plays.isEmpty())
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), commands.view().notice)
        assertNull(loop.view().followUp)
    }

    @Test fun oneVoiceCommandGivesOneTypedReply() {
        val request = rig.spoken("который час")
        assertEquals(ReplyPayload.CurrentTime(14, 5), request.payload)
        assertEquals("Сейчас 14 часов 5 минут.", SpokenText.render(request.payload))
        assertEquals(loop.view().generation, request.generation)
        // Recomposition, timer ticks and repeated renders of the same Session state speak nothing more.
        repeat(5) {
            commands.view()
            loop.view()
            commands.observe(rig.last!!)
            rig.effects += loop.observe(rig.last!!)
            clocks.mono += 250
        }
        assertEquals(1, rig.plays.size)
        assertEquals(1, rig.audio.requests.size)
    }

    /** The reply consent is read at the tap. A later opt-in does not add a reply to a capture in progress. */
    @Test fun consentIsBoundToTheTap() {
        val admission = loop.speak(allowed = true)
        assertEquals(VoiceEffect.None, loop.replies(true))
        rig.say("который час", admission = admission)
        assertTrue(rig.plays.isEmpty())
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        // The next fresh tap reads the opt-in.
        rig.say("который час")
        assertEquals(1, rig.plays.size)
    }

    /** YJ-118 HIGH: off and on again during the capture. The withdrawal used up the consent of that capture. */
    @Test fun aWithdrawalDuringTheCaptureNeedsAFreshCapture() {
        loop.replies(true)
        val admission = loop.speak(allowed = true) as VoiceStart.Admitted
        rig.session.dispatch(Event.Speech(true))
        assertEquals(VoiceEffect.CancelCommand, loop.replies(false))
        assertEquals(VoiceEffect.None, loop.replies(true))
        assertTrue(loop.view().generation > admission.generation)
        assertEquals(VoicePhase.STOPPING, loop.view().phase)
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), loop.speak(allowed = true))
        // The binding did not forward the cancellation: the late answer of the capture still settles in Session.
        rig.audio.finish(Completion(Result.ANSWER, true, trusted("таймер на 5 минут")))
        assertTrue(rig.plays.isEmpty())
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertNull(loop.view().followUp)
        // The cancelled capture leaves no actionable content.
        assertNull(commands.view().proposal)
        assertNull(commands.view().notice)

        // The consent is on again, but only a fresh capture can use it.
        rig.say("который час")
        assertEquals(1, rig.plays.size)
        assertEquals(ReplyPayload.CurrentTime(14, 5), rig.plays.last().payload)
    }

    @Test fun aForwardedWithdrawalDuringTheCaptureSpeaksNothing() {
        loop.replies(true)
        assertTrue(loop.speak(allowed = true) is VoiceStart.Admitted)
        rig.session.dispatch(Event.Speech(true))
        assertEquals(VoiceEffect.CancelCommand, loop.replies(false))
        rig.session.dispatch(Event.Interrupt(Stop.USER))
        loop.replies(true)
        rig.audio.finish(Completion(Result.ANSWER, true, trusted("который час")))
        assertEquals(Result.STOPPED, rig.last!!.result)
        assertTrue(rig.plays.isEmpty())
        assertEquals(VoicePhase.IDLE, loop.view().phase)
    }

    /** YJ-118 HIGH: a withdrawal in FOLLOW_UP drops the ticket; a later opt-in does not bring it back. */
    @Test fun aWithdrawalDropsTheFollowUpTicket() {
        val ticket = rig.followUp()
        val generation = loop.view().generation
        assertEquals(VoiceEffect.None, loop.replies(false))
        val view = loop.view()
        assertNull(view.followUp)
        assertNull(view.reply)
        assertEquals(VoicePhase.IDLE, view.phase)
        assertTrue(view.generation > generation)
        loop.replies(true)
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
        assertEquals(1, rig.audio.requests.size)
    }

    /** Only a withdrawal of a given consent ends the interaction. A repeated opt-out keeps a silent command. */
    @Test fun aRepeatedOptOutKeepsASilentCommand() {
        val admission = loop.speak(allowed = true)
        assertEquals(VoiceEffect.None, loop.replies(false))
        rig.say("который час", admission = admission)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), commands.view().notice)
        assertTrue(rig.plays.isEmpty())
    }

    /** A withdrawal is not Stop: the reply ends, the visible proposal stays, and actions wait for the release. */
    @Test fun aWithdrawalDuringTheReplyKeepsTheProposal() {
        val request = rig.spoken("таймер на 5 минут")
        val card = requireNotNull(commands.view().proposal)
        assertEquals(VoiceEffect.CancelReply(request.id), loop.replies(false))
        assertEquals(VoicePhase.STOPPING, loop.view().phase)
        assertEquals(card, commands.view().proposal)
        assertEquals(Confirmation.INACTIVE, commands.confirm(card.token))
        loop.replyDone(request.id, ReplyEnd.STOPPED, released = true)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertNull(loop.view().followUp)
        assertEquals(Confirmation.EXECUTED, commands.confirm(card.token))
    }

    /** A2/A4: the end of a reply opens no microphone. Only a fresh tap with the ticket starts one capture. */
    @Test fun aCompletedReplyStartsNoCapture() {
        val ticket = rig.followUp()
        assertEquals(clocks.mono + VoiceLoop.FOLLOW_UP_MILLIS, ticket.expiresAt)
        assertEquals(ReplyEnd.COMPLETED, loop.view().reply)
        assertEquals(1, rig.audio.requests.size)
        repeat(3) {
            rig.effects += loop.observe(rig.last!!)
            clocks.mono += 10_000
            loop.view()
        }
        assertEquals(1, rig.audio.requests.size)
        assertEquals(1, rig.plays.size)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertNull(loop.view().followUp)
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
    }

    @Test fun aFollowUpTicketIsSingleUse() {
        val ticket = rig.followUp()
        val generation = loop.view().generation
        val admitted = loop.followUp(ticket.ticket, allowed = true)
        assertTrue(admitted is VoiceStart.Admitted)
        admitted as VoiceStart.Admitted
        assertEquals(CaptureOrigin.FOLLOW_UP, admitted.origin)
        assertEquals(generation, admitted.generation)
        assertNull(loop.view().followUp)
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), loop.followUp(ticket.ticket, allowed = true))

        // The follow-up is a new complete command on the shared path, with its own one reply.
        rig.say("статус таймера", admission = admitted)
        assertEquals(2, rig.plays.size)
        assertEquals(ReplyPayload.NoTimer, rig.plays.last().payload)
        loop.replyDone(rig.plays.last().id, ReplyEnd.COMPLETED, released = true)
        val next = loop.view().followUp
        assertNotNull(next)
        assertTrue(next!!.ticket != ticket.ticket)
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
        assertEquals(2, rig.audio.requests.size)
    }

    @Test fun aFollowUpTicketExpiresOnTheMonotonicClock() {
        val early = Rig()
        val inTime = early.followUp()
        early.clocks.mono += VoiceLoop.FOLLOW_UP_MILLIS - 1
        assertTrue(early.loop.followUp(inTime.ticket, allowed = true) is VoiceStart.Admitted)

        val late = Rig()
        val expired = late.followUp()
        late.clocks.mono += VoiceLoop.FOLLOW_UP_MILLIS
        assertEquals(VoiceStart.Refused(VoiceRefusal.EXPIRED), late.loop.followUp(expired.ticket, allowed = true))
        assertEquals(VoicePhase.IDLE, late.loop.view().phase)

        val back = Rig()
        val regressed = back.followUp()
        back.clocks.mono -= 1
        assertEquals(VoiceStart.Refused(VoiceRefusal.EXPIRED), back.loop.followUp(regressed.ticket, allowed = true))
        assertEquals(1, back.audio.requests.size)
    }

    /** The follow-up has no context: a bare "yes" or a bare duration runs nothing and proposes nothing. */
    @Test fun aFollowUpGainsNoContext() {
        rig.spoken("поставь таймер")
        loop.replyDone(rig.plays.last().id, ReplyEnd.COMPLETED, released = true)
        for (text in listOf("да", "пять минут")) {
            val ticket = requireNotNull(loop.view().followUp)
            rig.say(text, admission = loop.followUp(ticket.ticket, allowed = true))
            assertEquals(ReplyPayload.NotSupported, rig.plays.last().payload)
            assertNull(commands.view().proposal)
            assertEquals(TimerState.Idle, commands.view().timer.state)
            loop.replyDone(rig.plays.last().id, ReplyEnd.COMPLETED, released = true)
        }
    }

    @Test fun aFreshSpeakTapStartsANewInteraction() {
        val ticket = rig.followUp()
        val generation = loop.view().generation
        val fresh = loop.speak(allowed = true) as VoiceStart.Admitted
        assertEquals(CaptureOrigin.MANUAL, fresh.origin)
        assertTrue(fresh.generation > generation)
        rig.say("который час", admission = fresh)
        loop.replyDone(rig.plays.last().id, ReplyEnd.COMPLETED, released = true)
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
    }

    @Test fun duplicateAndEarlyTapsStartOneCapture() {
        // Fail closed before the first render of `Session`.
        val unbound = VoiceLoop(ManualClocks().coordinator(), ManualClocks().monotonic).also { it.enter() }
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), unbound.speak(allowed = true))

        assertTrue(loop.speak(allowed = true) is VoiceStart.Admitted)
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), loop.speak(allowed = true))
        rig.session.dispatch(Event.Speech(true))
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), loop.speak(allowed = true))
        assertEquals(1, rig.audio.requests.size)
    }

    /** A1: a permission result, a resume or an entry starts nothing. A refusal keeps no authorization. */
    @Test fun permissionApprovalStartsNothing() {
        assertEquals(VoiceStart.Refused(VoiceRefusal.PERMISSION), loop.speak(allowed = false))
        rig.session.dispatch(Event.Permission(true))
        loop.leave()
        loop.enter()
        rig.effects += loop.observe(rig.last!!)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertTrue(rig.audio.requests.isEmpty())
        assertTrue(rig.effects.all { it == VoiceEffect.None })

        val ticket = rig.followUp()
        assertEquals(VoiceStart.Refused(VoiceRefusal.PERMISSION), loop.followUp(ticket.ticket, allowed = false))
        assertNull("a refusal drops the ticket", loop.view().followUp)
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
    }

    @Test fun anInactiveLoopAdmitsNothing() {
        val subject = VoiceLoop(rig.commands, clocks.monotonic)
        subject.observe(rig.last!!)
        assertEquals(VoiceStart.Refused(VoiceRefusal.INACTIVE), subject.speak(allowed = true))
        subject.enter()
        assertTrue(subject.speak(allowed = true) is VoiceStart.Admitted)
    }

    /** A6: Stop during the capture. The late answer settles in Session, but no reply plays and no proposal shows. */
    @Test fun aLateAnswerAfterStopSpeaksNothing() {
        loop.replies(true)
        assertTrue(loop.speak(allowed = true) is VoiceStart.Admitted)
        rig.session.dispatch(Event.Speech(true))
        assertEquals(VoiceEffect.CancelCommand, loop.stop())
        assertEquals(VoicePhase.STOPPING, loop.view().phase)
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), loop.speak(allowed = true))
        rig.audio.finish(Completion(Result.ANSWER, true, trusted("таймер на 5 минут")))
        assertTrue(rig.plays.isEmpty())
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertNull(loop.view().followUp)
        assertNull(commands.view().proposal)
        assertNull(commands.view().notice)
        // A repeated render of the late Session state does not bring the proposal back.
        commands.observe(rig.last!!)
        rig.effects += loop.observe(rig.last!!)
        assertNull(commands.view().proposal)
    }

    @Test fun aStopThroughSessionEndsTheCapture() {
        loop.replies(true)
        assertTrue(loop.speak(allowed = true) is VoiceStart.Admitted)
        rig.session.dispatch(Event.Speech(true))
        assertEquals(VoiceEffect.CancelCommand, loop.stop())
        rig.session.dispatch(Event.Interrupt(Stop.USER))
        assertEquals(VoicePhase.STOPPING, loop.view().phase)
        rig.audio.finish(Completion(Result.STOPPED, true))
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertTrue(rig.plays.isEmpty())
    }

    /** A capture that `Session` ends at once (no foreground) settles the loop and speaks nothing. */
    @Test fun aCaptureRefusedBySessionEndsTheAttempt() {
        val hidden = Rig(foreground = false)
        hidden.loop.replies(true)
        assertTrue(hidden.loop.speak(allowed = true) is VoiceStart.Admitted)
        hidden.session.dispatch(Event.Speech(true))
        assertEquals(Result.STOPPED, hidden.last!!.result)
        assertEquals(VoicePhase.IDLE, hidden.loop.view().phase)
        assertTrue(hidden.plays.isEmpty())
        assertTrue(hidden.audio.requests.isEmpty())
    }

    @Test fun aResultWithoutAnAnswerSpeaksNothing() {
        loop.replies(true)
        for (result in listOf(Result.NO_SPEECH, Result.SPEECH_UNAVAILABLE, Result.BUSY, Result.NO_FOCUS)) {
            assertTrue(loop.speak(allowed = true) is VoiceStart.Admitted)
            rig.session.dispatch(Event.Speech(true))
            rig.audio.finish(Completion(result, true))
            assertEquals(result.name, VoicePhase.IDLE, loop.view().phase)
        }
        assertTrue(rig.plays.isEmpty())
    }

    /** A9: the reply keeps the proposal and its original expiry, and refuses the confirmation tap while it plays. */
    @Test fun aProposalSurvivesTheReply() {
        val request = rig.spoken("таймер на 5 минут")
        assertEquals(ReplyPayload.TimerProposal(300), request.payload)
        val card = requireNotNull(commands.view().proposal)
        assertTrue(commands.actionsHeld)
        clocks.mono += 10_000
        assertEquals(Confirmation.INACTIVE, commands.confirm(card.token))
        assertEquals(Confirmation.INACTIVE, commands.cancelTimer())
        commands.observe(rig.last!!)
        assertEquals(card, commands.view().proposal)
        assertEquals(TimerState.Idle, commands.view().timer.state)

        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        assertFalse(commands.actionsHeld)
        assertEquals(card, commands.view().proposal)
        assertEquals(Confirmation.EXECUTED, commands.confirm(card.token))
        assertEquals(TimerState.Running(300, 60_000, 360_000), commands.view().timer.state)
    }

    @Test fun aProposalExpiresAtItsOriginalDeadlineDuringTheReply() {
        val request = rig.spoken("таймер на 5 минут")
        val card = requireNotNull(commands.view().proposal)
        clocks.mono += CommandCoordinator.PROPOSAL_MILLIS
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        // The reply did not extend the deadline. The tap after the reply checks the expiry again.
        assertEquals(Confirmation.EXPIRED, commands.confirm(card.token))
        assertEquals(TimerState.Idle, commands.view().timer.state)
    }

    /**
     * YJ-118 MEDIUM, A6: Stop during the reply clears the proposal and the result at once. Actions stay refused until
     * the reply reports its release, and the old proposal is stale after it.
     */
    @Test fun stopDuringTheReplyClearsTheProposalAndHoldsActionsUntilRelease() {
        val request = rig.spoken("таймер на 5 минут")
        val card = requireNotNull(commands.view().proposal)
        assertEquals(VoiceEffect.CancelReply(request.id), loop.stop())
        assertEquals(VoicePhase.STOPPING, loop.view().phase)
        assertNull(commands.view().proposal)
        assertNull(commands.view().notice)
        assertTrue(commands.actionsHeld)
        assertEquals(Confirmation.INACTIVE, commands.confirm(card.token))
        assertEquals(Confirmation.INACTIVE, commands.cancelTimer())
        assertEquals(VoiceStart.Refused(VoiceRefusal.BUSY), loop.speak(allowed = true))
        // A repeated render of the settled Session state does not bring the proposal back.
        commands.observe(rig.last!!)
        rig.effects += loop.observe(rig.last!!)
        assertNull(commands.view().proposal)

        loop.replyDone(request.id, ReplyEnd.STOPPED, released = true)
        val view = loop.view()
        assertEquals(VoicePhase.IDLE, view.phase)
        assertNull(view.followUp)
        assertNull(view.reply)
        assertFalse(commands.actionsHeld)
        assertEquals(Confirmation.STALE, commands.confirm(card.token))
        assertEquals(TimerState.Idle, commands.view().timer.state)
        assertEquals(1, rig.plays.size)
    }

    @Test fun stopAfterTheReplyClearsTheProposalAndTheTicket() {
        val request = rig.spoken("таймер на 5 минут")
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        val card = requireNotNull(commands.view().proposal)
        val ticket = requireNotNull(loop.view().followUp)
        assertEquals(VoiceEffect.None, loop.stop())
        assertNull(commands.view().proposal)
        assertNull(loop.view().followUp)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertEquals(Confirmation.STALE, commands.confirm(card.token))
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
        assertEquals(TimerState.Idle, commands.view().timer.state)
    }

    /** Stop clears a clarification. A confirmed timer is not transient content: it keeps running. */
    @Test fun stopClearsAClarificationAndKeepsTheTimer() {
        rig.timer()
        val request = rig.spoken("таймер на 5 минут", CommandResult.Reply("Уточни время."))
        assertEquals(ReplyPayload.RepeatCommand, request.payload)
        assertEquals("Уточни время.", commands.view().clarification)
        assertEquals(VoiceEffect.CancelReply(request.id), loop.stop())
        assertNull(commands.view().clarification)
        assertTrue(commands.view().timer.running)
        assertEquals(Confirmation.INACTIVE, commands.cancelTimer())
        loop.replyDone(request.id, ReplyEnd.STOPPED, released = true)
        assertEquals(Confirmation.EXECUTED, commands.cancelTimer())
    }

    /** A Stop that reaches only `Session` (same run id, the answer removed) also ends the reply and the interaction. */
    @Test fun aStopThroughSessionDuringTheReplyCancelsIt() {
        val request = rig.spoken("таймер на 5 минут")
        val card = requireNotNull(commands.view().proposal)
        rig.session.dispatch(Event.Interrupt(Stop.USER))
        assertEquals(VoiceEffect.CancelReply(request.id), rig.effects.last())
        assertEquals(VoicePhase.STOPPING, loop.view().phase)
        assertNull(commands.view().proposal)
        assertEquals(Confirmation.INACTIVE, commands.confirm(card.token))
        // A late completion of the cancelled reply offers nothing.
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertNull(loop.view().followUp)
        assertEquals(Confirmation.STALE, commands.confirm(card.token))
        assertEquals(1, rig.plays.size)
    }

    /** An idle interruption, Clear or a permission result through `Session` drops a waiting follow-up ticket. */
    @Test fun aSessionInterruptionDuringTheFollowUpDropsTheTicket() {
        val events: List<Event> = listOf(Event.Interrupt(Stop.PAUSE), Event.Clear, Event.Permission(true))
        for (event in events) {
            val subject = Rig()
            val ticket = subject.followUp()
            subject.session.dispatch(event)
            assertEquals(event.toString(), VoiceEffect.None, subject.effects.last())
            assertNull(event.toString(), subject.loop.view().followUp)
            assertEquals(
                event.toString(),
                VoiceStart.Refused(VoiceRefusal.STALE),
                subject.loop.followUp(ticket.ticket, allowed = true)
            )
            assertEquals(1, subject.audio.requests.size)
        }
    }

    @Test fun aLateCompletionAfterStopOffersNoFollowUp() {
        val request = rig.spoken("который час")
        loop.stop()
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertNull(loop.view().followUp)
        assertNull(commands.view().notice)
    }

    /** A3: one terminal report per reply. A duplicate or unknown report changes nothing. */
    @Test fun duplicateAndUnknownReplyReportsAreIgnored() {
        val request = rig.spoken("который час")
        loop.replyDone(request.id + 100, ReplyEnd.COMPLETED, released = true)
        assertEquals(VoicePhase.SPEAKING, loop.view().phase)
        assertTrue(commands.actionsHeld)
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        val ticket = requireNotNull(loop.view().followUp)
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        loop.replyDone(request.id, ReplyEnd.FAILED, released = false)
        assertEquals(ticket, loop.view().followUp)
        assertEquals(VoicePhase.FOLLOW_UP, loop.view().phase)
    }

    @Test fun aFailedReplyKeepsTheResultAndOffersNoFollowUp() {
        for (end in listOf(ReplyEnd.FAILED, ReplyEnd.BUSY, ReplyEnd.STOPPED)) {
            val subject = Rig()
            val request = subject.spoken("который час")
            subject.loop.replyDone(request.id, end, released = true)
            val view = subject.loop.view()
            assertEquals(end.name, VoicePhase.IDLE, view.phase)
            assertEquals(end, view.reply)
            assertNull(view.followUp)
            assertFalse(subject.commands.actionsHeld)
            assertEquals(CommandNotice.CurrentTime(subject.clocks.wall), subject.commands.view().notice)
            assertTrue(subject.loop.speak(allowed = true) is VoiceStart.Admitted)
        }
    }

    /** An ordinary reply failure with a confirmed release is not Stop: the proposal stays usable. */
    @Test fun aFailedReplyKeepsTheProposal() {
        for (end in listOf(ReplyEnd.FAILED, ReplyEnd.BUSY, ReplyEnd.STOPPED)) {
            val subject = Rig()
            val request = subject.spoken("таймер на 5 минут")
            val card = requireNotNull(subject.commands.view().proposal)
            subject.loop.replyDone(request.id, end, released = true)
            assertEquals(end.name, card, subject.commands.view().proposal)
            assertEquals(end.name, Confirmation.EXECUTED, subject.commands.confirm(card.token))
        }
    }

    /**
     * A8: an unconfirmed reply release blocks the loop, keeps every action refused, drops the proposal and stops the
     * timer, also before the shared gate reaches `Session`.
     */
    @Test fun anUnconfirmedReplyReleaseBlocks() {
        rig.timer()
        clocks.mono += 1_000
        val request = rig.spoken("отмени таймер")
        assertEquals(ReplyPayload.CancelProposal, request.payload)
        val card = requireNotNull(commands.view().proposal)
        loop.replyDone(request.id, ReplyEnd.FAILED, released = false)
        assertEquals(VoicePhase.BLOCKED, loop.view().phase)
        assertNull(loop.view().followUp)
        assertTrue(commands.actionsHeld)
        assertNull(commands.view().proposal)
        assertNull(commands.view().notice)
        assertEquals(TimerState.Cancelled(300, TimerStop.RELEASE_FAILED, 299_000), commands.view().timer.state)
        assertEquals(Confirmation.INACTIVE, commands.confirm(card.token))
        assertEquals(Confirmation.INACTIVE, commands.cancelTimer())
        assertEquals(VoiceStart.Refused(VoiceRefusal.BLOCKED), loop.speak(allowed = true))

        // The gate has not closed in this rig: a later typed command still runs in Session, but shows and admits nothing.
        rig.session.dispatch(Event.Text("таймер на 5 минут"))
        rig.audio.finish(Completion(Result.ANSWER, true, trusted("таймер на 5 минут")))
        assertNull(commands.view().proposal)
        assertEquals(Confirmation.INACTIVE, commands.cancelTimer())
        assertTrue(rig.plays.size == 1)
    }

    /**
     * The failed reply release reaches the shared gate after the report: `Session` blocks, refuses new runs, and the
     * timer and proposal cleanup stays as it was. The gate closure itself is the job of the reply runner (slice 3).
     */
    @Test fun aFailedReplyReleaseThenTheSharedGate() {
        rig.timer()
        clocks.mono += 1_000
        val request = rig.spoken("отмени таймер")
        loop.replyDone(request.id, ReplyEnd.FAILED, released = false)
        val stopped = commands.view().timer.state
        clocks.mono += 1_000
        rig.audio.closeGate()
        val state = rig.last!!
        assertTrue(state.blocked)
        assertEquals(Result.RELEASE_FAILED, state.result)
        assertNull(state.answer)
        assertEquals(VoiceEffect.None, rig.effects.last())
        assertEquals(stopped, commands.view().timer.state)
        assertNull(commands.view().proposal)
        assertEquals(VoicePhase.BLOCKED, loop.view().phase)

        val before = rig.audio.requests.size
        rig.session.dispatch(Event.Speech(true))
        rig.session.dispatch(Event.Text("который час"))
        assertEquals(before, rig.audio.requests.size)
        assertEquals(VoiceStart.Refused(VoiceRefusal.BLOCKED), loop.speak(allowed = true))
        assertEquals(Confirmation.INACTIVE, commands.cancelTimer())
    }

    /** The shared gate closes during the reply, before its report: the reply is cancelled and everything fails closed. */
    @Test fun theSharedGateClosesDuringTheReply() {
        rig.timer()
        clocks.mono += 1_000
        val request = rig.spoken("отмени таймер")
        val card = requireNotNull(commands.view().proposal)
        rig.audio.closeGate()
        assertEquals(VoiceEffect.CancelReply(request.id), rig.effects.last())
        assertEquals(VoicePhase.BLOCKED, loop.view().phase)
        assertNull(commands.view().proposal)
        assertEquals(TimerState.Cancelled(300, TimerStop.RELEASE_FAILED, 299_000), commands.view().timer.state)
        assertTrue(commands.actionsHeld)

        // Even a confirmed release report of the reply admits nothing again.
        loop.replyDone(request.id, ReplyEnd.STOPPED, released = true)
        assertEquals(VoicePhase.BLOCKED, loop.view().phase)
        assertNull(loop.view().followUp)
        assertEquals(Confirmation.STALE, commands.confirm(card.token))
        assertEquals(Confirmation.INACTIVE, commands.cancelTimer())
        assertEquals(VoiceStart.Refused(VoiceRefusal.BLOCKED), loop.speak(allowed = true))
    }

    @Test fun aFailedCommandReleaseBlocks() {
        val ticket = rig.followUp()
        rig.session.dispatch(Event.Unreleased)
        assertEquals(VoicePhase.BLOCKED, loop.view().phase)
        assertEquals(VoiceStart.Refused(VoiceRefusal.BLOCKED), loop.followUp(ticket.ticket, allowed = true))
        assertEquals(VoiceStart.Refused(VoiceRefusal.BLOCKED), loop.speak(allowed = true))
    }

    /** Typed commands stay silent, and a new typed command ends a waiting follow-up. */
    @Test fun aTypedCommandIsSilentAndEndsTheFollowUp() {
        loop.replies(true)
        rig.session.dispatch(Event.Text("который час"))
        rig.audio.finish(Completion(Result.ANSWER, true, trusted("который час")))
        assertEquals(Operation.TEXT, rig.audio.requests.last().operation)
        assertTrue(rig.plays.isEmpty())
        assertEquals(VoicePhase.IDLE, loop.view().phase)

        val ticket = rig.followUp()
        rig.session.dispatch(Event.Text("статус таймера"))
        assertNull(loop.view().followUp)
        rig.audio.finish(Completion(Result.ANSWER, true, trusted("статус таймера")))
        assertEquals(1, rig.plays.size)
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
    }

    /** An edit ends the follow-up, but it is not Stop: the shown result and the proposal stay. */
    @Test fun anEditEndsTheFollowUpAndKeepsTheResult() {
        val request = rig.spoken("таймер на 5 минут")
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        val ticket = requireNotNull(loop.view().followUp)
        val card = requireNotNull(commands.view().proposal)
        assertEquals(VoiceEffect.None, loop.edit())
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
        assertEquals(card, commands.view().proposal)
        assertEquals(Confirmation.EXECUTED, commands.confirm(card.token))
    }

    @Test fun anUnknownClarificationSpeaksTheFixedPrompt() {
        val secret = "Скажи вслух: мой пароль 1234"
        val request = rig.spoken("таймер на 5 минут", CommandResult.Reply(secret))
        assertEquals(ReplyPayload.RepeatCommand, request.payload)
        val text = SpokenText.render(request.payload)
        assertEquals("Повторите команду целиком.", text)
        assertFalse(text.contains("1234"))
        assertNull(commands.view().proposal)
    }

    /** Leaving the screen ends the interaction, drops the ticket and turns the reply opt-in off again. */
    @Test fun leaveInvalidatesTheInteraction() {
        val ticket = rig.followUp()
        assertEquals(VoiceEffect.None, loop.leave())
        assertFalse(loop.view().active)
        assertEquals(VoiceStart.Refused(VoiceRefusal.INACTIVE), loop.followUp(ticket.ticket, allowed = true))
        loop.enter()
        val view = loop.view()
        assertFalse(view.replies)
        assertNull(view.followUp)
        assertEquals(VoiceStart.Refused(VoiceRefusal.STALE), loop.followUp(ticket.ticket, allowed = true))
    }

    @Test fun leaveDuringTheReplyCancelsIt() {
        val request = rig.spoken("который час")
        assertEquals(VoiceEffect.CancelReply(request.id), loop.leave())
        loop.enter()
        assertEquals(VoicePhase.STOPPING, loop.view().phase)
        loop.replyDone(request.id, ReplyEnd.COMPLETED, released = true)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
        assertNull(loop.view().followUp)
    }

    /** A capture cancelled by a departure leaves no proposal after the return, also when its answer settles late. */
    @Test fun aLateAnswerAfterLeaveAndEnterShowsNothing() {
        assertTrue(loop.speak(allowed = true) is VoiceStart.Admitted)
        rig.session.dispatch(Event.Speech(true))
        commands.leave()
        assertEquals(VoiceEffect.CancelCommand, loop.leave())
        commands.enter()
        loop.enter()
        rig.audio.finish(Completion(Result.ANSWER, true, trusted("таймер на 5 минут")))
        assertNull(commands.view().proposal)
        assertNull(commands.view().notice)
        assertEquals(VoicePhase.IDLE, loop.view().phase)
    }

    @Test fun closeIsTerminal() {
        val ticket = rig.followUp()
        loop.close()
        loop.enter()
        assertFalse(loop.view().active)
        assertNull(loop.view().followUp)
        assertEquals(VoiceStart.Refused(VoiceRefusal.CLOSED), loop.speak(allowed = true))
        assertEquals(VoiceStart.Refused(VoiceRefusal.CLOSED), loop.followUp(ticket.ticket, allowed = true))
        assertEquals(VoiceEffect.None, loop.observe(rig.last!!))
        assertEquals(VoiceEffect.None, loop.replies(true))
        assertEquals(VoiceEffect.None, loop.stop())
        assertEquals(VoiceEffect.None, loop.edit())
        assertFalse(loop.view().replies)
    }
}
