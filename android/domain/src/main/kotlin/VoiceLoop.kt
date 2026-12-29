package local.yajarvis.voice

import local.yajarvis.command.CommandCoordinator
import local.yajarvis.command.MonotonicClock
import local.yajarvis.session.Result
import local.yajarvis.session.State

/** The visible phase of the foreground voice loop. */
enum class VoicePhase {
    /** No interaction. Only a fresh Speak tap can start one. */
    IDLE,
    /** One admitted command run: capture, release, decode, clarification, on the shared `Session` path. */
    COMMAND,
    /** One admitted reply plays. The microphone stays closed, and action taps are refused. */
    SPEAKING,
    /** The reply released. The microphone stays closed. Only a fresh tap with [VoiceView.followUp] starts a capture. */
    FOLLOW_UP,
    /** Stop or an interruption ended the interaction; the last operation has not yet reported its release. */
    STOPPING,
    /** An operation could not confirm its release. Nothing starts again in this instance. */
    BLOCKED
}

enum class CaptureOrigin { MANUAL, FOLLOW_UP }

enum class VoiceRefusal {
    CLOSED,
    /** The command screen is not in the foreground. */
    INACTIVE,
    BLOCKED,
    /** A capture or a reply of this loop is admitted, or `Session` is not idle. Nothing is queued. */
    BUSY,
    /** No microphone permission. The permission result starts nothing; a new tap is necessary. */
    PERMISSION,
    /** No follow-up ticket with this id waits in this interaction. */
    STALE,
    /** The follow-up ticket is older than [VoiceLoop.FOLLOW_UP_MILLIS], or the clock went back. */
    EXPIRED
}

/** The answer to one tap. */
sealed interface VoiceStart {
    /**
     * One bounded capture is authorized, once. Dispatch `Event.Speech` to `Session` at once, in the same main-thread
     * call; the next render binds the run to [capture].
     */
    data class Admitted(val capture: Long, val generation: Long, val origin: CaptureOrigin) : VoiceStart

    /** Nothing starts. */
    data class Refused(val reason: VoiceRefusal) : VoiceStart
}

/** The single terminal report of one reply playback. */
enum class ReplyEnd {
    /** The engine reported the end of the reply. This is not proof that the owner heard it. */
    COMPLETED,
    /** Another operation owned the shared gate. Not queued, not retried. */
    BUSY,
    /** The engine failed or timed out, or no callback came within the budget. */
    FAILED,
    /** A cancellation, a focus loss or an interruption stopped the reply. */
    STOPPED
}

/** One reply to play, bound to its [id] and [generation]. [toString] hides the payload values. */
class ReplyRequest(val id: Long, val generation: Long, val payload: ReplyPayload) {
    override fun toString() = "ReplyRequest(id=$id, generation=$generation, $payload)"
}

/** What the app binding does after a call. Each effect comes once. */
sealed interface VoiceEffect {
    data object None : VoiceEffect

    /** Stop the command run: dispatch `Event.Interrupt(Stop.USER)` to `Session`, unless the caller already did. */
    data object CancelCommand : VoiceEffect

    /** Cancel the reply playback with this id. Its release report still goes to [VoiceLoop.replyDone]. */
    data class CancelReply(val id: Long) : VoiceEffect

    /** Start the playback of [request] under a new admission of the shared gate. Report it to [VoiceLoop.replyDone]. */
    class Play(val request: ReplyRequest) : VoiceEffect {
        override fun toString() = "Play($request)"
    }
}

/** A single-use follow-up ticket. [expiresAt] is on the [MonotonicClock]. */
data class FollowUp(val ticket: Long, val expiresAt: Long)

/** The state of the loop at one clock read. */
data class VoiceView(
    val active: Boolean,
    val phase: VoicePhase,
    /** The current interaction. Stop, an interruption and a fresh Speak tap change it. */
    val generation: Long,
    /** The reply opt-in of this foreground session. Off at the start and after each departure from the screen. */
    val replies: Boolean,
    val followUp: FollowUp?,
    /** The end of the last reply of the current interaction, or null. */
    val reply: ReplyEnd?
)

/**
 * The finite foreground voice loop (YJ-110 slice 1): one interaction generation, the reply consent, the phase, the
 * follow-up ticket and the cancellation. A domain state machine only: it opens no microphone and plays nothing
 * itself. The caller performs each returned [VoiceEffect]. Not thread-safe; call it on the main thread.
 *
 * Rules:
 * 1. Only a fresh tap admits a capture: [speak], or [followUp] with a valid ticket. Each admission authorizes one
 *    capture once. A duplicate tap, a permission result, [enter], a render or a reply end admits nothing.
 * 2. The reply consent ([replies]) is off at the start. The loop reads it at the tap and again when the command
 *    settles; both must be on. A withdrawal (on to off) ends the interaction at once, also without a reply: a
 *    capture in progress and a waiting ticket lose their consent for good, and a later opt-in needs a fresh tap.
 *    Only a capture of this loop can give a reply. Typed commands stay silent.
 * 3. A command that settles with [Result.ANSWER] gives at most one [VoiceEffect.Play], for the
 *    [CommandCoordinator.outcome] of that run only. The payload comes from [ReplyPlanner]; never from text.
 * 4. From the Play until its release report, [CommandCoordinator.holdActions] refuses the action taps. The proposal
 *    keeps its token and its original expiry, also after an ordinary reply failure with a confirmed release. An
 *    unconfirmed release keeps the hold, blocks the loop and calls [CommandCoordinator.releaseFailed].
 * 5. A completed and released reply opens a follow-up ticket for [FOLLOW_UP_MILLIS] on the monotonic clock. No
 *    capture starts automatically. The follow-up is a new complete command; it has no context.
 * 6. Stop, an edit, a new command, a departure, a consent withdrawal and a failed release first change the
 *    generation and drop the ticket, then return the cancellation. A late report of the earlier generation releases
 *    its resources but advances nothing. A capture that this loop cancelled leaves no content: if its answer still
 *    settles, the loop calls [CommandCoordinator.clear].
 * 7. [stop] also clears the transient content of the command screen ([CommandCoordinator.clear]): the proposal, the
 *    notice and the clarification. The action hold of a cancelled reply stays until its release report. A running
 *    timer continues. [edit] and a withdrawal keep the shown content.
 * 8. A `Session` state that removes the answer of the last settled capture of this loop (a Stop, Clear, permission
 *    result or idle interruption that reached only `Session`) ends the interaction like [edit].
 *
 * Integration (slice 5, app module):
 * 1. Create one loop per command screen, after its [CommandCoordinator] and before its `Session`.
 * 2. In the `render` callback of `Session`, call [CommandCoordinator.observe] first, then [observe], and perform
 *    the returned effect.
 * 3. Call [enter] and [leave] where the coordinator calls them. Call [leave] before [close].
 * 4. Call [stop] at the Stop button. Call [edit] at an edit of the typed text and before a typed submit.
 * 5. Show [view]: the phase, the countdown of [VoiceView.followUp], the consent scope and Stop.
 * 6. A reply runner that cannot confirm its release must also close the shared release gate, so that `Session`
 *    gets `Event.Unreleased`. [replyDone] alone blocks only this loop and its coordinator.
 */
class VoiceLoop(
    private val commands: CommandCoordinator,
    private val monotonic: MonotonicClock,
    private val followUpMillis: Long = FOLLOW_UP_MILLIS
) : AutoCloseable {
    init {
        require(followUpMillis > 0)
    }

    /** One admitted capture. [base] is the last observed `Session` id at the tap, [outcome] the coordinator outcome. */
    private class Capture(val id: Long, val generation: Long, val base: Long, val outcome: Long, val reply: Boolean) {
        /** The `Session` run id, bound at the first render after the tap. */
        var run: Long? = null
    }

    private class Reply(val id: Long, val generation: Long, val hold: AutoCloseable)

    private class Ticket(val id: Long, val generation: Long, val createdAt: Long)

    private val planner = ReplyPlanner()
    private var active = false
    private var closed = false
    private var blocked = false
    private var replies = false
    private var generation = 0L
    /** The source of capture, reply and ticket ids. Ids never repeat in one instance. */
    private var serial = 0L
    /** The highest observed `Session` id. A lower id is a stale render. */
    private var latest = Long.MIN_VALUE
    /** The last observed `Session` state was idle. False before the first [observe]: fail closed. */
    private var idle = false
    private var capture: Capture? = null
    private var reply: Reply? = null
    private var ticket: Ticket? = null
    private var ended: ReplyEnd? = null
    /** The `Session` id of the last capture of this interaction that settled with an answer, or null. */
    private var shown: Long? = null

    /** The command screen is in the foreground. Starts nothing. No effect after [close]. */
    fun enter() {
        if (!closed) active = true
    }

    /** The command screen left the foreground. Ends the interaction and turns the reply consent off. */
    fun leave(): VoiceEffect {
        active = false
        replies = false
        return interrupt()
    }

    /**
     * Terminal. Ends the interaction like [leave], but drops its effect: call [leave] first. A reply hold that has
     * no release report stays closed.
     */
    override fun close() {
        if (closed) return
        leave()
        closed = true
    }

    /**
     * The Stop button: ends the current interaction and clears the transient content of the command screen. A
     * cancelled reply keeps the action hold until its release report. A running timer continues.
     */
    fun stop(): VoiceEffect {
        if (closed) return VoiceEffect.None
        val effect = interrupt()
        commands.clear()
        return effect
    }

    /** An edit of the typed text or a typed submit: ends the current interaction, keeps the shown content. */
    fun edit(): VoiceEffect = interrupt()

    /**
     * The foreground reply opt-in. A withdrawal (on to off) ends the current interaction, also without a reply, and
     * drops the ticket. The consent of the captures before it is used up. A repeated off or any on changes nothing else.
     */
    fun replies(enabled: Boolean): VoiceEffect {
        if (closed) return VoiceEffect.None
        val withdrawn = replies && !enabled
        replies = enabled
        return if (withdrawn) interrupt() else VoiceEffect.None
    }

    /** A fresh tap on Speak. [allowed] is the current microphone permission. Starts a new interaction. */
    fun speak(allowed: Boolean): VoiceStart {
        refusal()?.let { return VoiceStart.Refused(it) }
        ticket = null
        if (!allowed) return VoiceStart.Refused(VoiceRefusal.PERMISSION)
        generation++
        ended = null
        return admit(CaptureOrigin.MANUAL)
    }

    /** A fresh tap on the follow-up control. Uses the [ticket] up, also when the tap is refused for its age or permission. */
    fun followUp(ticket: Long, allowed: Boolean): VoiceStart {
        refusal()?.let { return VoiceStart.Refused(it) }
        val held = this.ticket
        if (held == null || held.id != ticket || held.generation != generation) {
            return VoiceStart.Refused(VoiceRefusal.STALE)
        }
        this.ticket = null
        if (!fresh(held, monotonic.millis())) return VoiceStart.Refused(VoiceRefusal.EXPIRED)
        if (!allowed) return VoiceStart.Refused(VoiceRefusal.PERMISSION)
        return admit(CaptureOrigin.FOLLOW_UP)
    }

    /**
     * Takes each `Session` [State], after [CommandCoordinator.observe]. Binds an admitted capture to its run, and
     * plans the reply when that run settles. A new run that this loop did not admit (a typed command, a probe) ends
     * the interaction. So does a same-id state that removed the answer of the last settled capture. A failed release
     * blocks the loop, also in a stale render.
     */
    fun observe(state: State): VoiceEffect {
        if (closed) return VoiceEffect.None
        if (state.blocked) return block()
        if (state.id < latest) return VoiceEffect.None
        val newer = state.id > latest
        latest = state.id
        idle = state.idle
        val held = capture
        if (held == null) {
            // A new run that this loop did not admit, or the shown answer removed through `Session`.
            return if (newer || (state.id == shown && state.answer == null)) interrupt() else VoiceEffect.None
        }
        val run = held.run
        if (run == null) {
            // `Session` did not start a run for the tap (it was not idle): the admission ends unused.
            if (state.id <= held.base) {
                capture = null
                return VoiceEffect.None
            }
            held.run = state.id
        } else if (state.id != run) {
            capture = null
            return interrupt()
        }
        if (state.operation != null || state.releasing) return VoiceEffect.None
        capture = null
        return settle(held, state)
    }

    /**
     * The single terminal report of reply [id], after every release step. A duplicate or unknown report changes
     * nothing. [released] false blocks the loop and keeps the action hold.
     */
    fun replyDone(id: Long, end: ReplyEnd, released: Boolean) {
        if (closed) return
        val held = reply
        if (held == null || held.id != id) return
        reply = null
        if (!released) {
            block()
            return
        }
        held.hold.close()
        if (held.generation != generation || !active) return
        ended = end
        if (end == ReplyEnd.COMPLETED) ticket = Ticket(++serial, generation, monotonic.millis())
    }

    /** The state at a new clock read. Drops an expired ticket first. Plans and starts nothing. */
    fun view(): VoiceView {
        val held = ticket
        if (held != null && !fresh(held, monotonic.millis())) ticket = null
        val shown = ticket?.let { FollowUp(it.id, it.createdAt + followUpMillis) }
        val pendingCapture = capture
        val pendingReply = reply
        val phase = when {
            closed -> VoicePhase.IDLE
            blocked -> VoicePhase.BLOCKED
            pendingCapture != null && pendingCapture.generation != generation -> VoicePhase.STOPPING
            pendingReply != null && pendingReply.generation != generation -> VoicePhase.STOPPING
            pendingCapture != null -> VoicePhase.COMMAND
            pendingReply != null -> VoicePhase.SPEAKING
            shown != null -> VoicePhase.FOLLOW_UP
            else -> VoicePhase.IDLE
        }
        return VoiceView(active && !closed, phase, generation, replies && !closed, shown, ended)
    }

    private fun refusal(): VoiceRefusal? = when {
        closed -> VoiceRefusal.CLOSED
        blocked -> VoiceRefusal.BLOCKED
        !active -> VoiceRefusal.INACTIVE
        capture != null || reply != null || !idle -> VoiceRefusal.BUSY
        else -> null
    }

    private fun admit(origin: CaptureOrigin): VoiceStart {
        val admitted = Capture(++serial, generation, latest, commands.outcome, replies)
        capture = admitted
        return VoiceStart.Admitted(admitted.id, generation, origin)
    }

    private fun settle(held: Capture, state: State): VoiceEffect {
        if (held.generation != generation) {
            // This loop asked to cancel the capture. A late answer that still settled leaves no content.
            commands.clear()
            return VoiceEffect.None
        }
        if (!active || state.result != Result.ANSWER || state.answer == null) return VoiceEffect.None
        shown = state.id
        if (!held.reply || !replies) return VoiceEffect.None
        val view = commands.view()
        val outcome = commands.outcome
        // Only the outcome of this run: an earlier outcome (a typed command) is never spoken.
        if (outcome <= held.outcome) return VoiceEffect.None
        val payload = planner.plan(outcome, view) ?: return VoiceEffect.None
        val request = ReplyRequest(++serial, generation, payload)
        reply = Reply(request.id, generation, commands.holdActions())
        return VoiceEffect.Play(request)
    }

    /** Ends the current interaction: changes the generation, drops the ticket, and names the live operation. */
    private fun interrupt(): VoiceEffect {
        if (closed) return VoiceEffect.None
        val liveCapture = capture?.takeIf { it.generation == generation }
        val liveReply = reply?.takeIf { it.generation == generation }
        val effect = when {
            liveCapture != null -> VoiceEffect.CancelCommand
            liveReply != null -> VoiceEffect.CancelReply(liveReply.id)
            else -> VoiceEffect.None
        }
        generation++
        ticket = null
        ended = null
        shown = null
        return effect
    }

    /** A failed release: ends the interaction and fails closed in the coordinator too. A reply hold stays open. */
    private fun block(): VoiceEffect {
        val effect = interrupt()
        blocked = true
        // `Session` ends a blocked run itself; its report advances nothing here.
        capture = null
        commands.releaseFailed()
        return effect
    }

    /** A ticket is fresh from its creation until [followUpMillis] later. A clock that went back fails closed. */
    private fun fresh(held: Ticket, now: Long): Boolean {
        val age = now - held.createdAt
        return age >= 0 && age < followUpMillis
    }

    companion object {
        /** The life of one follow-up ticket from the reply release to the tap. */
        const val FOLLOW_UP_MILLIS = 30_000L
    }
}
