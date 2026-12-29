package local.yajarvis.command

import java.time.Duration
import local.yajarvis.session.Answer
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Result
import local.yajarvis.session.State

/**
 * Turns the settled answer of one command attempt into a visible outcome, and runs local actions only after an
 * explicit owner tap. Offline: no network, no scenario, no sound, no notification, no persistence.
 *
 * Precedence, for each new settled [State]:
 * 1. A run in progress, a release in progress, a closed release gate, or any result except [Result.ANSWER]
 *    shows no command outcome. [State.answer] exists only after a confirmed release (see [local.yajarvis.session.Completion]).
 * 2. [CommandResult.Reply]: the question is shown. The text is not parsed, and nothing runs.
 * 3. [CommandResult.Error], [CommandResult.Failed], [CommandResult.Unavailable], [CommandResult.Malformed]:
 *    "Команда не выполнена". Nothing runs, also when the text matches the grammar.
 * 4. [CommandResult.Unsupported]: [IntentParser] checks the accepted text only if [Answer.localEligible] is true.
 *    The shared raw path of `AudioRunner` sets that flag before normalization; an answer without it (any other
 *    origin) is [CommandNotice.NotSupported]. Unsupported alone permits nothing: without a full intent the outcome
 *    is [CommandNotice.NotSupported].
 * 5. A [AssistantIntent.Query] shows its local result at once. An [AssistantIntent.Action] becomes a [Proposal];
 *    it runs only through [confirm] with the proposal token, once, within [proposalMillis], while the screen is active.
 *
 * Admission: the coordinator keeps the last observed `Session` state. [confirm] and [cancelTimer] run an action only
 * while that state has no operation, no release in progress and no failed release, and while the screen is active.
 * A state with a lower [State.id] than an earlier one is a stale render and changes nothing. A state with
 * [State.blocked] (a failed release) at once drops a waiting proposal and stops a running timer with
 * [TimerStop.RELEASE_FAILED]; that is not an owner action and shows no notice. [leave] and [close] stay independent
 * of admission.
 *
 * Integration (app module, main thread only; the class is not thread-safe):
 * 1. Create one coordinator per command screen instance, before its `Session`. Keep it out of saved state:
 *    `CommandCoordinator(WallClock { ZonedDateTime.now() }, MonotonicClock { SystemClock.elapsedRealtime() })`.
 * 2. Call [enter] when the command screen is shown, the Activity is resumed and its window has focus.
 * 3. Call [leave] at `onPause`, at `onStop`, at a window focus loss, at Back, and at navigation to another screen.
 *    It cancels a running timer with [TimerStop.LEFT_SCREEN] and drops a waiting proposal. Call [close] at
 *    `onDestroy`, also for a recreation. No state is restored; a new instance starts idle.
 * 4. In the `render` callback of `Session`, call [observe] with each `State`, then show [view].
 * 5. The proposal card shows [CommandText.title], [CommandText.SCOPE] for a timer, and one button
 *    [CommandText.button] that calls [confirm] with [Proposal.token]. A dismiss control calls [dismiss].
 * 6. The timer card shows [CommandText.timer], [CommandText.SCOPE] and one button [CommandText.CANCEL_TIMER]
 *    that calls [cancelTimer].
 * 7. While [CommandView.timer] is running or [CommandView.proposal] is present, read [view] again at least every
 *    250 ms from a main-thread loop of the visible composition. Never count down a separate value.
 * 8. Do not log, copy, persist or send [Answer.text], the view or the notices.
 */
class CommandCoordinator(
    private val wall: WallClock,
    private val monotonic: MonotonicClock,
    private val proposalMillis: Long = PROPOSAL_MILLIS
) : AutoCloseable {
    init {
        require(proposalMillis > 0)
    }

    private class Pending(val proposal: Proposal, val createdAt: Long)

    private val timer = LocalTimer(monotonic)
    private var active = false
    private var closed = false
    /** The last observed `Session` state admits an action. False until the first [observe]: fail closed. */
    private var admitted = false
    /** The highest [State.id] observed. A lower id is a stale render of an earlier run. */
    private var latest = Long.MIN_VALUE
    /**
     * The [State.id] of the last settled answer this coordinator took, or null (YJ-095). Only the id is kept, never
     * the [Answer]: after [leave] and [close] no reference to the answer text stays here. `Session` settles at most
     * one answer per run id (`Event.Done` is taken once, for the current id), so within one `Session` the id
     * identifies the answer as the earlier identity check did: a repeated or late render of the same answer, also
     * after [leave] and [enter], is not evaluated again.
     */
    private var taken: Long? = null
    private var reply: String? = null
    private var pending: Pending? = null
    private var notice: CommandNotice? = null
    private var tokens = 0L

    /** The command screen is in the foreground. No effect after [close]. */
    fun enter() {
        if (!closed) active = true
    }

    /**
     * The command screen left the foreground. Cancels a running timer and clears every outcome, also the
     * clarification text. Keeps only the id of the last taken answer, so that answer does not show again. Idempotent.
     */
    fun leave() {
        active = false
        clearOutcome()
        timer.cancel(TimerStop.LEFT_SCREEN)
    }

    /** Terminal. Cancels a running timer with [TimerStop.CLOSED]; every later call is refused or ignored. */
    override fun close() {
        if (closed) return
        active = false
        clearOutcome()
        timer.close()
        closed = true
    }

    /**
     * Takes each [State] that `Session` renders. Evaluates a settled answer once; a repeated render of the same
     * answer changes nothing. An answer that arrives while the screen is not active is dropped and never evaluated
     * later. A state without a settled answer (a new run, Clear, an interruption, an error) clears the outcome.
     * A state with a lower [State.id] than an earlier state is stale and changes nothing else. A failed release
     * ([State.blocked]) also stops a running timer; this applies to every state, also a stale one.
     */
    fun observe(state: State) {
        if (closed) return
        if (state.blocked) {
            admitted = false
            clearOutcome()
            timer.cancel(TimerStop.RELEASE_FAILED)
        }
        if (state.id < latest) return
        latest = state.id
        admitted = state.operation == null && !state.releasing && !state.blocked
        val answer = state.answer
        val settled = state.operation == null && !state.releasing && !state.blocked && state.result == Result.ANSWER
        if (!settled || answer == null) return clearOutcome()
        if (state.id == taken) return
        taken = state.id
        clearOutcome()
        if (active) evaluate(answer)
    }

    /** Runs the action of the waiting proposal with this [token]. A second tap with the same token is [Confirmation.STALE]. */
    fun confirm(token: Long): Confirmation {
        if (closed || !active) return Confirmation.INACTIVE
        val held = pending
        if (held == null || held.proposal.token != token) return Confirmation.STALE
        pending = null
        if (!admitted) return Confirmation.INACTIVE
        if (!fresh(held, monotonic.millis())) {
            notice = CommandNotice.ProposalExpired
            return Confirmation.EXPIRED
        }
        return when (val action = held.proposal.action) {
            is AssistantIntent.StartTimer -> start(action.seconds)
            AssistantIntent.CancelTimer -> cancel()
        }
    }

    /** Drops the waiting proposal with this [token]. Returns false if no such proposal waits. */
    fun dismiss(token: Long): Boolean {
        if (pending?.proposal?.token != token) return false
        pending = null
        return true
    }

    /**
     * The explicit tap on the timer card. Also drops a waiting proposal, so a later confirmation finds nothing.
     * Refused with [Confirmation.INACTIVE] unless the last `Session` state admits an action (see the class comment).
     */
    fun cancelTimer(): Confirmation {
        if (closed || !active || !admitted) return Confirmation.INACTIVE
        pending = null
        return cancel()
    }

    /** The state at a new clock read. Resolves timer expiry and proposal expiry first. */
    fun view(): CommandView {
        val timerView = timer.view()
        val held = pending
        if (held != null && !fresh(held, monotonic.millis())) {
            pending = null
            notice = CommandNotice.ProposalExpired
        }
        val endsAt = if (timerView.running) wall.now().plus(Duration.ofMillis(timerView.remainingMillis)) else null
        return CommandView(active && !closed, reply, pending?.proposal, notice, timerView, endsAt)
    }

    private fun evaluate(answer: Answer) {
        when (val result = answer.result) {
            is CommandResult.Reply -> reply = result.text
            // Fail closed: without the raw-path flag the text is never parsed.
            CommandResult.Unsupported -> handle(if (answer.localEligible) IntentParser.parse(answer.text) else null)
            is CommandResult.Failed, CommandResult.Malformed, CommandResult.Unavailable, CommandResult.Error ->
                notice = CommandNotice.NotExecuted
        }
    }

    private fun handle(intent: AssistantIntent?) {
        when (intent) {
            null -> notice = CommandNotice.NotSupported
            AssistantIntent.CurrentTime -> notice = CommandNotice.CurrentTime(wall.now())
            AssistantIntent.TimerStatus -> notice = CommandNotice.TimerStatus(timer.view())
            is AssistantIntent.StartTimer ->
                if (timer.view().running) notice = CommandNotice.TimerBusy else propose(intent)
            AssistantIntent.CancelTimer -> when (timer.view().state) {
                is TimerState.Running -> propose(AssistantIntent.CancelTimer)
                is TimerState.Expired -> notice = CommandNotice.TimerAlreadyExpired
                else -> notice = CommandNotice.NoTimer
            }
        }
    }

    private fun propose(action: AssistantIntent.Action) {
        val now = monotonic.millis()
        pending = Pending(Proposal(++tokens, action, now + proposalMillis), now)
    }

    /** A proposal is fresh from its creation until [proposalMillis] later. A clock that went back fails closed. */
    private fun fresh(held: Pending, now: Long): Boolean {
        val age = now - held.createdAt
        return age >= 0 && age < proposalMillis
    }

    private fun start(seconds: Int): Confirmation = when (timer.start(seconds)) {
        is TimerStart.Started -> {
            notice = CommandNotice.TimerStarted(seconds)
            Confirmation.EXECUTED
        }
        TimerStart.Busy -> {
            notice = CommandNotice.TimerBusy
            Confirmation.REFUSED
        }
        TimerStart.ClockFault, TimerStart.Closed -> {
            notice = CommandNotice.NotExecuted
            Confirmation.REFUSED
        }
    }

    private fun cancel(): Confirmation = when (timer.cancel(TimerStop.USER)) {
        is TimerCancel.Cancelled -> {
            notice = CommandNotice.TimerCancelled
            Confirmation.EXECUTED
        }
        TimerCancel.AlreadyExpired -> {
            notice = CommandNotice.TimerAlreadyExpired
            Confirmation.REFUSED
        }
        TimerCancel.NotRunning -> {
            notice = CommandNotice.NoTimer
            Confirmation.REFUSED
        }
        TimerCancel.ClockFault -> {
            notice = CommandNotice.NotExecuted
            Confirmation.REFUSED
        }
    }

    private fun clearOutcome() {
        reply = null
        pending = null
        notice = null
    }

    companion object {
        /** The life of one proposal from its creation to the confirmation tap. */
        const val PROPOSAL_MILLIS = 30_000L
    }
}
