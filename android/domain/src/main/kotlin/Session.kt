package local.yajarvis.session

/**
 * MIC and TONE are the manual probes. SPEECH is one manual capture, decode and clarification, under the strict
 * recording health of [AudioRunner]. TEXT clarifies typed text.
 * TTS_CHECK reads the declared voices of the default engine without sound. TTS_PLAY checks again and speaks one fixed phrase.
 */
enum class Operation { MIC, TONE, SPEECH, TEXT, TTS_CHECK, TTS_PLAY }

/** The phase of a SPEECH or TEXT run. Probes report no phase. */
enum class Phase { PREPARING, CAPTURING, DECODING, CLARIFYING, RELEASING }

enum class Stop { USER, BACK, PAUSE, BACKGROUND, WINDOW, FOCUS, PERMISSION, DESTROY }
enum class Result {
    READY, DENIED, STOPPED, SIGNAL,
    /** Every captured sample was zero. Zeros alone are not a proof of a mute; only a platform report names one. */
    ZERO_PCM,
    NO_DATA, TONE_END, NO_FOCUS,
    /**
     * A platform or recorder failure. For SPEECH also a refusal by the strict recording health: screen off, system
     * mute, silenced client, route change, or a health that is not known ([RecordingIssue]). That capture never resumes.
     */
    ERROR,
    RELEASE_FAILED,
    /** The Rust core answered. [State.answer] holds the accepted text and the [CommandResult]. */
    ANSWER,
    /** The decoder found no speech. Typed input stays available. */
    NO_SPEECH,
    /** Model preparation or the decoder failed, and the release is confirmed. Typed input stays available. */
    SPEECH_UNAVAILABLE,
    /** The text is blank, longer than [Clarifier.LIMIT] or malformed. The core did not receive it. */
    INVALID_INPUT,
    /** Another run of this process still owns the operation gate. The request was not queued. */
    BUSY,
    /** No TTS engine, an engine that could not be created, or an init failure. */
    TTS_INIT_FAILED,
    /**
     * No usable voice: none declared as installed Russian without network, or only under a duplicate name. Or
     * `setVoice` failed, or the client voice that `getVoice` then described was not the chosen eligible voice.
     */
    TTS_NO_VOICE,
    /** The check found an eligible voice. This is declared capability, not proof of offline synthesis. */
    TTS_ELIGIBLE,
    /** The engine reported the end of the fixed phrase. This is not proof that the user heard it. */
    TTS_COMPLETED,
    /** The engine did not initialize or finish the phrase within its budget. */
    TTS_TIMEOUT
}

/**
 * Visible content of one clarification: the accepted text and the result of the Rust core.
 * Keep it in transient memory only. [toString] hides the text so that it cannot reach logs by accident.
 *
 * [localEligible] is true only when the shared raw path of [AudioRunner] found the text as typed or recognized
 * eligible for local commands ([LocalInput.eligible]), before normalization. Any other origin keeps the default
 * false, and a local command coordinator then runs no grammar check on [text].
 */
class Answer(val text: String, val result: CommandResult, val localEligible: Boolean = false) {
    override fun toString() = "Answer(length=${text.length}, ${result::class.simpleName}, local=$localEligible)"
}

/** One operation request. Only [Operation.TEXT] carries [text]. [toString] hides the text. */
class Request(val operation: Operation, val text: String? = null) {
    init { require((operation == Operation.TEXT) == (text != null)) }
    override fun toString() = "Request($operation)"
}

/**
 * The single report of one run, after every release attempt. [answer] is present only for
 * [Result.ANSWER] with a confirmed release. [tts] holds the bounded diagnostic fields of a TTS run.
 */
class Completion(val result: Result, val released: Boolean, val answer: Answer? = null, val tts: TtsReport? = null) {
    init { require(answer == null || (released && result == Result.ANSWER)) }
    override fun toString() = "Completion($result, released=$released, answer=${answer != null}, tts=$tts)"
}

data class State(
    val operation: Operation? = null,
    val result: Result = Result.READY,
    val id: Long = 0,
    /** The audio layer has not yet confirmed that run [id] released its resources. */
    val releasing: Boolean = false,
    /** A run in this process could not confirm release. Only the end of the process clears it. */
    val blocked: Boolean = false,
    /** The reported phase of the current SPEECH or TEXT run. */
    val phase: Phase? = null,
    /** The content of the last [Result.ANSWER]. Interruptions and [Event.Clear] remove it. */
    val answer: Answer? = null,
    /**
     * With [releasing]: a run of an earlier Activity of this process still holds or releases resources.
     * Only [Event.Settled] ends this state; a [Event.Done] of this session cannot.
     */
    val inherited: Boolean = false,
    /** The diagnostic fields of the last finished TTS run. No phrase and no text. */
    val tts: TtsReport? = null
) {
    val idle get() = operation == null && !releasing && !blocked

    /** True if the last finished TTS run found an eligible voice. TTS_PLAY still checks again in its own run. */
    val ttsEligible get() = (tts?.eligible ?: 0) > 0

    /** The copied diagnostic status. [version] is the version name of the installed app. */
    fun summary(version: String): String {
        val base = "YJ $version · ${operation?.name ?: if (releasing) "RELEASING" else result.name}"
        val report = tts?.takeIf { operation == null && !releasing } ?: return base
        return "$base · ${report.summary()}"
    }
}

sealed interface Event {
    data class Mic(val allowed: Boolean) : Event
    data object Tone : Event
    /** A manual tap on the speech button. [allowed] is the current microphone permission. */
    data class Speech(val allowed: Boolean) : Event
    /** A manual submit of typed text. [toString] hides the text. */
    class Text(val text: String) : Event {
        override fun toString() = "Text(length=${text.length})"
    }
    /** A manual tap on the silent TTS check. */
    data object TtsCheck : Event
    /** A manual tap on the test phrase. Ignored unless the last TTS run found an eligible voice. */
    data object TtsPlay : Event
    /** Run [id] entered [phase]. */
    data class Progress(val id: Long, val phase: Phase) : Event
    /** Removes the shown result and answer while idle. */
    data object Clear : Event
    data class Permission(val allowed: Boolean) : Event
    data class Interrupt(val reason: Stop) : Event
    /** Run [id] ended. [released] is false if a release step failed. */
    data class Done(
        val id: Long,
        val result: Result,
        val released: Boolean = true,
        val answer: Answer? = null,
        val tts: TtsReport? = null
    ) : Event
    /** The process-wide release gate closed. A run of any session could not confirm release. */
    data object Unreleased : Event
    /** No run of the process is admitted now. Ends an [State.inherited] release. */
    data object Settled : Event
}

enum class Effect { NONE, REQUEST, CAPTURE, TONE, SPEECH, TEXT, TTS, CLOSE }
data class Step(val state: State, val effect: Effect = Effect.NONE)

fun reduce(state: State, event: Event): Step {
    fun start(op: Operation, effect: Effect) = Step(State(op, id = state.id + 1), effect)
    fun settle(done: Event.Done, result: Result, answer: Answer?, tts: TtsReport? = null): State {
        val failed = state.blocked || !done.released || done.result == Result.RELEASE_FAILED
        // An answer exists only with a confirmed release; a stopped run keeps its stop result and no content.
        val shown = answer?.takeIf { !failed && result == Result.ANSWER }
        val final = when {
            failed -> Result.RELEASE_FAILED
            result == Result.ANSWER && shown == null -> Result.ERROR
            else -> result
        }
        return State(result = final, id = state.id, blocked = failed, answer = shown, tts = tts)
    }
    if (event is Event.Unreleased) return if (state.operation != null) Step(
        State(result = Result.RELEASE_FAILED, id = state.id, releasing = true, blocked = true), Effect.CLOSE
    ) else Step(state.copy(result = Result.RELEASE_FAILED, blocked = true, phase = null, answer = null, tts = null))
    if (state.operation != null) return when {
        event is Event.Done && event.id == state.id ->
            Step(settle(event, event.result, event.answer, event.tts), Effect.CLOSE)
        event is Event.Progress && event.id == state.id -> Step(state.copy(phase = event.phase))
        event is Event.Interrupt -> Step(State(
            result = when (event.reason) {
                Stop.PERMISSION -> Result.DENIED
                Stop.FOCUS -> Result.NO_FOCUS
                else -> Result.STOPPED
            },
            id = state.id,
            releasing = true
        ), Effect.CLOSE)
        else -> Step(state)
    }
    if (state.releasing) return when {
        event is Event.Settled && state.inherited -> Step(state.copy(releasing = false, inherited = false))
        event is Event.Done && event.id == state.id && !state.inherited -> Step(settle(event, state.result, null))
        else -> Step(state)
    }
    if (state.blocked) return Step(state)
    return when (event) {
        is Event.Mic -> if (event.allowed) start(Operation.MIC, Effect.CAPTURE)
            else Step(state, Effect.REQUEST)
        Event.Tone -> start(Operation.TONE, Effect.TONE)
        is Event.Speech -> if (event.allowed) start(Operation.SPEECH, Effect.SPEECH)
            else Step(state.copy(answer = null), Effect.REQUEST)
        is Event.Text -> start(Operation.TEXT, Effect.TEXT)
        Event.TtsCheck -> start(Operation.TTS_CHECK, Effect.TTS)
        // The test phrase needs a positive earlier check. The run itself checks the voice again.
        Event.TtsPlay -> if (state.ttsEligible) start(Operation.TTS_PLAY, Effect.TTS) else Step(state)
        // Approval updates the permission status only. It never starts capture and keeps no content.
        is Event.Permission -> Step(
            state.copy(result = if (event.allowed) Result.READY else Result.DENIED, answer = null, tts = null)
        )
        Event.Clear -> Step(state.copy(result = Result.READY, answer = null, tts = null))
        // An interruption while idle removes the shown content.
        is Event.Interrupt -> Step(state.copy(answer = null))
        else -> Step(state)
    }
}

interface ForegroundAudio {
    /** True after a run in this process could not confirm release. Only the end of the process clears it. */
    val unreleased: Boolean

    /** True while a run of this process, of any Activity, is admitted: from its start until its release ends. */
    val busy: Boolean

    /**
     * Calls [report] exactly once, on the dispatch thread, after the run attempted every release step.
     * If [unreleased] is true, or becomes true before the run begins, the run touches no resource and
     * reports [Result.RELEASE_FAILED]. If another run of the process is admitted, it reports [Result.BUSY]
     * and queues nothing. [progress] runs on the dispatch thread before [report], only while the run is not cancelled.
     */
    fun start(request: Request, progress: (Phase) -> Unit, report: (Completion) -> Unit)

    /** Cancels the current run. Does not block and does not release resources itself. */
    fun cancel()

    /** Calls [listener] on the dispatch thread when [unreleased] becomes true, or soon if it is true now. */
    fun watch(listener: () -> Unit): AutoCloseable

    /**
     * Calls [listener] on the dispatch thread each time [busy] becomes false, or soon if it is false now.
     * After a failed release it runs after the [watch] listener.
     */
    fun settled(listener: () -> Unit): AutoCloseable
}

class Meter {
    var result = Result.NO_DATA
        private set

    fun accept(samples: ShortArray, count: Int) {
        if (count > 0 && result == Result.NO_DATA) result = Result.ZERO_PCM
        for (i in 0 until count) {
            if (samples[i] != 0.toShort()) {
                result = Result.SIGNAL
                break
            }
        }
    }
}

/**
 * One per Activity. Reads the process-wide release state at creation, so recreation never clears it.
 * If a run of an earlier Activity still releases, the new session shows [State.releasing] and starts nothing
 * until [ForegroundAudio.settled] reports the end of that run.
 */
class Session(
    private val audio: ForegroundAudio,
    private val foreground: () -> Boolean,
    private val request: () -> Unit,
    private val render: (State) -> Unit
) : AutoCloseable {
    private var state = audio.busy.let { busy ->
        State(
            result = if (audio.unreleased) Result.RELEASE_FAILED else Result.READY,
            blocked = audio.unreleased,
            releasing = busy,
            inherited = busy
        )
    }
    private val watch = audio.watch { dispatch(Event.Unreleased) }
    // Registered after the read of busy: a run that ended in between is reported here.
    private val settled = audio.settled { dispatch(Event.Settled) }

    init {
        render(state)
    }

    fun dispatch(event: Event) {
        val step = reduce(state, event)
        state = step.state
        when (step.effect) {
            Effect.REQUEST -> if (foreground()) request()
            Effect.CAPTURE, Effect.TONE, Effect.SPEECH, Effect.TEXT, Effect.TTS -> {
                val id = state.id
                if (!foreground()) return dispatch(Event.Done(id, Result.STOPPED))
                val request = Request(requireNotNull(state.operation), (event as? Event.Text)?.text)
                audio.start(request, { dispatch(Event.Progress(id, it)) }) {
                    dispatch(Event.Done(id, it.result, it.released, it.answer, it.tts))
                }
            }
            Effect.CLOSE -> audio.cancel()
            Effect.NONE -> Unit
        }
        render(state)
    }

    /** Stops the current run and stops the watches of the release gate. */
    override fun close() {
        dispatch(Event.Interrupt(Stop.DESTROY))
        watch.close()
        settled.close()
    }
}
