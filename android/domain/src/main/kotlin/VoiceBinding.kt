package local.yajarvis.voice

import local.yajarvis.session.State
import local.yajarvis.session.Stop

/**
 * The app binding of one [VoiceLoop] and its one [ReplyAudioRunner] (YJ-164, slice 5 of YJ-110). It performs each
 * [VoiceEffect] of the loop exactly once and maps the taps of the command screen to `Session` events. It holds no
 * content: no answer text, no transcript and no payload outside the loop effect that it passes on.
 *
 * Rules:
 * 1. Only [speak] and [followUp] can start a capture, and only for a [VoiceStart.Admitted] answer: then [speech]
 *    dispatches `Event.Speech(true)` in the same call. A [VoiceRefusal.PERMISSION] answer calls [permission] (the
 *    existing permission request) and starts nothing; the owner taps again. No other path calls [speech].
 * 2. [VoiceEffect.CancelCommand] calls [interrupt] with the reason of the caller. [VoiceEffect.CancelReply] cancels
 *    that reply in the runner. [VoiceEffect.Play] goes to [ReplyAudioRunner.play] with the current generation of the
 *    loop. The runner reports a refusal once, later, with its own release verdict; only [ReplyStart.DUPLICATE] has no
 *    report, so it closes the reply here with nothing acquired.
 * 3. Each runner report goes to [VoiceLoop.replyDone] with its `released` value unchanged. An unconfirmed release also
 *    calls [unreleased] (`Event.Unreleased`): the runner already closed the process gate, and nothing opens it again.
 * 4. [leave] performs the effect of [VoiceLoop.leave] and cancels the active reply. [close] calls [leave] first, then
 *    closes the loop. A report after [close] changes nothing.
 * 5. The payload of a reply comes only from the loop ([ReplyPlanner] over the closed offline outcomes). This class
 *    never builds a [ReplyRequest] or a [ReplyPayload].
 *
 * Main thread only, like the loop, the runner and `Session`.
 */
class VoiceBinding(
    private val loop: VoiceLoop,
    private val replies: ReplyAudioRunner,
    /** Dispatches `Event.Speech(true)` to `Session`. */
    private val speech: () -> Unit,
    /** Requests the microphone permission through the existing launcher, if the screen is in the foreground. */
    private val permission: () -> Unit,
    /** Dispatches `Event.Interrupt(reason)` to `Session`. */
    private val interrupt: (Stop) -> Unit,
    /** Dispatches `Event.Unreleased` to `Session`. */
    private val unreleased: () -> Unit,
    /** The shown state changed outside a `Session` render (a reply report). */
    private val changed: () -> Unit
) : AutoCloseable {
    private var closed = false

    /**
     * True while a capture or a reply of the loop is admitted, a cancelled one has not reported its release, or the
     * loop is blocked. Every other command, typed, navigation and diagnostic admission refuses while it is true, also
     * when the `Session` state is idle.
     */
    val held: Boolean
        get() = when (loop.view().phase) {
            VoicePhase.IDLE, VoicePhase.FOLLOW_UP -> false
            VoicePhase.COMMAND, VoicePhase.SPEAKING, VoicePhase.STOPPING, VoicePhase.BLOCKED -> true
        }

    fun view(): VoiceView = loop.view()

    /** The command screen is in the foreground. Starts nothing. */
    fun enter() = loop.enter()

    /** Each `Session` state, after `CommandCoordinator.observe`. */
    fun observe(state: State) = perform(loop.observe(state), Stop.USER)

    /** A fresh tap on Speak. [allowed] is the current microphone permission. */
    fun speak(allowed: Boolean): VoiceStart = start(loop.speak(allowed))

    /** A fresh tap on the follow-up control for [ticket]. */
    fun followUp(ticket: Long, allowed: Boolean): VoiceStart = start(loop.followUp(ticket, allowed))

    /** The Stop button of the command screen. */
    fun stop() = perform(loop.stop(), Stop.USER)

    /** An edit of the typed text, and a typed submit before its dispatch. */
    fun edit() = perform(loop.edit(), Stop.USER)

    /** The visible reply opt-in of this foreground session. */
    fun replies(enabled: Boolean) = perform(loop.replies(enabled), Stop.USER)

    /** The command screen left the foreground for [reason]: ends the interaction and cancels the reply. */
    fun leave(reason: Stop) {
        perform(loop.leave(), reason)
        replies.cancel()
    }

    /** Terminal: [leave] with its effect performed, then the loop closes. */
    override fun close() {
        if (closed) return
        leave(Stop.DESTROY)
        loop.close()
        closed = true
    }

    private fun start(answer: VoiceStart): VoiceStart {
        when (answer) {
            is VoiceStart.Admitted -> speech()
            is VoiceStart.Refused -> if (answer.reason == VoiceRefusal.PERMISSION) permission()
        }
        return answer
    }

    private fun perform(effect: VoiceEffect, reason: Stop) {
        when (effect) {
            VoiceEffect.None -> Unit
            VoiceEffect.CancelCommand -> interrupt(reason)
            is VoiceEffect.CancelReply -> replies.cancel(effect.id)
            is VoiceEffect.Play -> play(effect)
        }
    }

    private fun play(effect: VoiceEffect.Play) {
        val id = effect.request.id
        // STARTED and REFUSED both report once, later, on the main thread. DUPLICATE never reports: nothing ran.
        if (replies.play(effect, loop.view().generation, ::finished) == ReplyStart.DUPLICATE) {
            loop.replyDone(id, ReplyEnd.FAILED, released = true)
        }
    }

    private fun finished(completion: ReplyAudioCompletion) {
        if (closed) return
        loop.replyDone(completion.id, completion.end, completion.released)
        if (!completion.released) unreleased()
        changed()
    }
}
