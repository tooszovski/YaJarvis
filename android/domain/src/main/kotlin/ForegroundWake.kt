package local.yajarvis.session

/**
 * Stages of the foreground wake check. A diagnostic only: one explicit tap on a visible, focused screen gives one
 * bounded try to detect the one fixed word. It is not an assistant, not a background mode and not the background
 * wake test of [BackgroundMicProbe]; it uses no service, no notification and no evidence gate of that probe.
 */
enum class ForegroundWakeStage {
    /** Nothing runs. [ForegroundWakeState.result] holds the last result. */
    IDLE,
    /** The run holds the gate. The worker checks the model and opens the recognizer; the microphone is closed. */
    PREPARING,
    /** The first healthy poll after the recorder start admitted the reads. The microphone is open. */
    LISTENING,
    /** A stop came. The worker still stops and releases the recorder and the recognizer. */
    RELEASING,
    /**
     * Every release step ran, but at least one was not confirmed. Nothing new starts. The watchdog ends the
     * process; an explicit stop ends it at once. Only the end of the process leaves this stage.
     */
    UNRELEASED
}

/** The visible outcome of one foreground wake check. Never contains audio or text. */
enum class ForegroundWakeResult {
    READY,
    /** The word was detected once, then the recorder, the recognizer and the model were released with confirmation. */
    DETECTED,
    /** The 30 s deadline, which includes the preparation, ended without a detection. */
    NOT_DETECTED,
    /** The owner tapped Stop. */
    STOPPED,
    /** The owner pressed Back. */
    BACK,
    /** The screen was left: pause, stop, window focus loss, navigation or destroy. */
    LEFT_SCREEN,
    MIC_PERMISSION,
    MUTED,
    SILENCED,
    ROUTE_CHANGED,
    SCREEN_OFF,
    /** The strict recorder reported an unknown route or recording configuration, or a late first health. */
    UNKNOWN_STATE,
    /** A nonempty chunk held only zeros. The cause is unknown. */
    ZERO_PCM,
    NO_FRAMES,
    /** The worker did not end by itself within [ForegroundWake.OVERRUN_MILLIS] after the deadline. Never a success. */
    OVERRUN,
    /** Another audio operation of the process holds the shared gate. Nothing was queued. */
    BUSY,
    /** No wake port, or the model, native or recognizer check failed, or the recognizer reported a failure. */
    UNAVAILABLE,
    ERROR,
    /** A release was not confirmed. Only the end of the process clears it. */
    RELEASE_FAILED
}

/** Why the owner side stops a run. Each one discards a detection that is not yet published. */
enum class ForegroundWakeStop(internal val result: ForegroundWakeResult) {
    USER(ForegroundWakeResult.STOPPED),
    BACK(ForegroundWakeResult.BACK),
    LEFT_SCREEN(ForegroundWakeResult.LEFT_SCREEN)
}

/** Transient status. No content, no record outside the current process. */
data class ForegroundWakeState(
    val stage: ForegroundWakeStage = ForegroundWakeStage.IDLE,
    val generation: Long = 0,
    val result: ForegroundWakeResult = ForegroundWakeResult.READY,
    /** The monotonic deadline of the current run, or 0. The worker enforces it itself. */
    val deadline: Long = 0,
    /** The last run confirmed every release step. */
    val released: Boolean = false,
    /** A run in this process could not confirm release, or the shared gate is closed. Only the process end clears it. */
    val blocked: Boolean = false
) {
    val active get() = stage != ForegroundWakeStage.IDLE
}

/**
 * The process-wide owner of the foreground wake check. Create exactly one per process with the process-wide
 * [ReleaseGate] and the serial worker of the other audio operations, so MIC, TONE, SPEECH, TEXT, TTS, the
 * background probe, its wake test and this check exclude each other without a queue.
 *
 * Call the public methods on the main thread. The watchdog alarms run on their own thread; the state is guarded
 * by one lock. Listeners run on the calling thread after each change, so they can run on the watchdog thread.
 *
 * Order of one run:
 * 1. [start] from an explicit tap. The caller passes whether its screen is resumed and has window focus, and the
 *    RECORD_AUDIO state. Nothing else starts a run: no permission result, no navigation, no launch, no recreation.
 * 2. [start] takes the gate admission and starts [runner] (it must be [WakeRunner.strict]) with one monotonic
 *    deadline of [wakeMillis] that includes the preparation. The stage is [ForegroundWakeStage.PREPARING].
 * 3. The runner signals the first healthy poll after the recorder start: [ForegroundWakeStage.LISTENING].
 * 4. The runner reports once after every release step. A detection is published only if no stop came before the
 *    publication, the release is confirmed, and the deadline has not passed.
 * There is no re-arm and no command after a detection.
 *
 * [stop] (Stop, Back, pause, stop, focus loss, navigation, destroy) cancels the run and arms the watchdog: if the
 * release is not confirmed after [WATCHDOG_MILLIS], [terminate] ends this process. Independent of any stop, two
 * alarms are armed at the start: at the deadline plus [OVERRUN_MILLIS] a worker that did not end by itself is
 * stopped with [ForegroundWakeResult.OVERRUN], and at the deadline plus [OVERRUN_MILLIS] plus [WATCHDOG_MILLIS] a
 * release that is still not confirmed ends the process. So a native or platform call that never returns cannot
 * keep the microphone past that bound in a living process. The watchdog is not a hard real-time guarantee.
 */
class ForegroundWake(
    private val gate: ReleaseGate,
    private val runner: WakeRunner?,
    private val clock: () -> Long,
    /** Runs the task once after the delay on a thread that is not the main thread and not the worker. */
    private val watchdog: (Long, Runnable) -> AutoCloseable,
    private val terminate: () -> Unit,
    private val wakeMillis: Long = WAKE_MILLIS
) {
    private val lock = Any()
    private var current = ForegroundWakeState(
        result = if (gate.closed) ForegroundWakeResult.RELEASE_FAILED else ForegroundWakeResult.READY,
        blocked = gate.closed
    )
    private var handle: BackgroundMicRunner.Handle? = null
    /** The first owner stop of the current run. It names the result and drops a detection. */
    private var stopReason: ForegroundWakeResult? = null
    private var nextGeneration = 0L
    private val alarms = mutableListOf<AutoCloseable>()
    private val listeners = LinkedHashSet<(ForegroundWakeState) -> Unit>()

    init {
        require(wakeMillis in 1..WAKE_MILLIS)
        // The foreground check never runs the lenient settle path of the background probe.
        require(runner == null || runner.strict) { "the foreground wake check needs a strict runner" }
    }

    val state: ForegroundWakeState get() = synchronized(lock) { current }

    /** True if a wake port exists. Without it every tap ends with [ForegroundWakeResult.UNAVAILABLE]. */
    val available: Boolean get() = runner?.available == true

    /** Calls [listener] now and after each change. Closing removes only this listener. */
    fun watch(listener: (ForegroundWakeState) -> Unit): AutoCloseable {
        val now = synchronized(lock) {
            listeners += listener
            current
        }
        listener(now)
        return AutoCloseable { synchronized(lock) { listeners -= listener } }
    }

    /**
     * One run from an explicit tap. [visible]: the screen is resumed and has window focus now. Returns true if
     * the run started. A refusal sets the result and opens nothing.
     */
    fun start(visible: Boolean, micPermitted: Boolean): Boolean = update {
        if (!visible || current.stage != ForegroundWakeStage.IDLE) return@update false
        if (gate.closed) {
            end(ForegroundWakeResult.RELEASE_FAILED, blocked = true)
            return@update false
        }
        val test = runner
        if (test == null || !test.available) {
            end(ForegroundWakeResult.UNAVAILABLE)
            return@update false
        }
        if (!micPermitted) {
            end(ForegroundWakeResult.MIC_PERMISSION)
            return@update false
        }
        when (gate.admit()) {
            ReleaseGate.Admission.ADMITTED -> Unit
            ReleaseGate.Admission.BUSY -> {
                end(ForegroundWakeResult.BUSY)
                return@update false
            }
            ReleaseGate.Admission.CLOSED -> {
                end(ForegroundWakeResult.RELEASE_FAILED, blocked = true)
                return@update false
            }
        }
        val generation = ++nextGeneration
        val deadline = clock() + wakeMillis
        stopReason = null
        current = ForegroundWakeState(
            ForegroundWakeStage.PREPARING, generation, ForegroundWakeResult.READY, deadline, blocked = current.blocked
        )
        // The run takes over the admission: it enters the gate on the worker and exits it after the release.
        val run = test.start(deadline, listening = { listening(generation) }) { finished(generation, it) }
        handle = run
        alarms += watchdog(wakeMillis + OVERRUN_MILLIS, Runnable { overrun(generation) })
        arm(wakeMillis + OVERRUN_MILLIS + WATCHDOG_MILLIS, run)
        true
    }

    /**
     * The owner side stops the current run. During [ForegroundWakeStage.RELEASING] it only waits. During
     * [ForegroundWakeStage.UNRELEASED] an explicit Stop or Back ends the process at once; a lifecycle stop leaves
     * it to the watchdog, which is already armed.
     */
    fun stop(reason: ForegroundWakeStop): Unit = update { halt(reason.result, explicit = reason != ForegroundWakeStop.LEFT_SCREEN) }

    private fun listening(generation: Long): Unit = update {
        if (generation == current.generation && current.stage == ForegroundWakeStage.PREPARING && stopReason == null) {
            current = current.copy(stage = ForegroundWakeStage.LISTENING)
        }
    }

    private fun overrun(generation: Long): Unit = update {
        val stage = current.stage
        if (generation == current.generation &&
            (stage == ForegroundWakeStage.PREPARING || stage == ForegroundWakeStage.LISTENING)
        ) halt(ForegroundWakeResult.OVERRUN, explicit = false)
    }

    private fun halt(reason: ForegroundWakeResult, explicit: Boolean) {
        when (current.stage) {
            ForegroundWakeStage.IDLE, ForegroundWakeStage.RELEASING -> Unit
            ForegroundWakeStage.UNRELEASED -> if (explicit) terminate()
            ForegroundWakeStage.PREPARING, ForegroundWakeStage.LISTENING -> {
                if (stopReason == null) stopReason = reason
                val run = handle ?: return end(ForegroundWakeResult.ERROR)
                run.cancel(ProbeResult.STOPPED)
                // The worker already ended by itself and released; its report is on the way. The stop is recorded,
                // so [finished] drops a queued detection.
                if (run.settled) return
                current = current.copy(stage = ForegroundWakeStage.RELEASING, result = reason, deadline = 0)
                arm(WATCHDOG_MILLIS, run)
            }
        }
    }

    private fun finished(generation: Long, completion: ProbeCompletion): Unit = update {
        if (generation != current.generation) return@update
        handle = null
        val unreleased = !completion.released
        val failed = unreleased || completion.result == ProbeResult.RELEASE_FAILED
        val stop = stopReason
        stopReason = null
        val result = when {
            failed -> ForegroundWakeResult.RELEASE_FAILED
            // An owner stop or the overrun names the result, so a late detection is never shown.
            stop != null -> stop
            // The deadline is checked again at the publication.
            completion.result == ProbeResult.WAKE_DETECTED && !beforeDeadline() -> ForegroundWakeResult.NOT_DETECTED
            else -> map(completion.result)
        }
        current = current.copy(
            stage = if (unreleased) ForegroundWakeStage.UNRELEASED else ForegroundWakeStage.IDLE,
            result = result, deadline = 0, released = completion.released,
            blocked = current.blocked || failed
        )
        if (unreleased) {
            // The recorder or the recognizer may still be open. Give the platform the watchdog delay, then end the process.
            alarms += watchdog(WATCHDOG_MILLIS, Runnable { terminate() })
        } else {
            alarms.forEach { runCatching { it.close() } }
            alarms.clear()
        }
    }

    /** False also when the clock fails, so a doubt is never a detection. */
    private fun beforeDeadline(): Boolean = try {
        clock() < current.deadline
    } catch (_: RuntimeException) {
        false
    }

    private fun arm(millis: Long, run: BackgroundMicRunner.Handle) {
        alarms += watchdog(millis, Runnable { if (!run.releaseConfirmed) terminate() })
    }

    /** Ends without any resource. This controller holds no admission outside a running worker task. */
    private fun end(result: ForegroundWakeResult, blocked: Boolean = false) {
        current = current.copy(
            stage = ForegroundWakeStage.IDLE, result = result, deadline = 0, released = false,
            blocked = current.blocked || blocked
        )
    }

    private inline fun <T> update(block: () -> T): T {
        val value: T
        val snapshot: ForegroundWakeState
        val notify: List<(ForegroundWakeState) -> Unit>
        synchronized(lock) {
            val before = current
            value = block()
            snapshot = current
            notify = if (snapshot != before) listeners.toList() else emptyList()
        }
        notify.forEach { it(snapshot) }
        return value
    }

    companion object {
        /** The single deadline of one check from the accepted tap, including the model check and the preparation. */
        const val WAKE_MILLIS = 30_000L
        /** After the deadline, the controller waits this long for the worker to end by itself. */
        const val OVERRUN_MILLIS = BackgroundMicProbe.OVERRUN_MILLIS
        /** The delay between a stop and the check of the release. */
        const val WATCHDOG_MILLIS = BackgroundMicProbe.WATCHDOG_MILLIS

        /** The runner result as the visible result. Anything unexpected is an error, never a detection. */
        internal fun map(result: ProbeResult): ForegroundWakeResult = when (result) {
            ProbeResult.WAKE_DETECTED -> ForegroundWakeResult.DETECTED
            ProbeResult.WAKE_TIMEOUT -> ForegroundWakeResult.NOT_DETECTED
            ProbeResult.STOPPED -> ForegroundWakeResult.STOPPED
            ProbeResult.MIC_PERMISSION -> ForegroundWakeResult.MIC_PERMISSION
            ProbeResult.MUTED -> ForegroundWakeResult.MUTED
            ProbeResult.SILENCED -> ForegroundWakeResult.SILENCED
            ProbeResult.ROUTE_CHANGED -> ForegroundWakeResult.ROUTE_CHANGED
            ProbeResult.SCREEN_OFF -> ForegroundWakeResult.SCREEN_OFF
            ProbeResult.UNKNOWN_STATE -> ForegroundWakeResult.UNKNOWN_STATE
            ProbeResult.ZERO_PCM_UNKNOWN -> ForegroundWakeResult.ZERO_PCM
            ProbeResult.NO_FRAMES -> ForegroundWakeResult.NO_FRAMES
            ProbeResult.OVERRUN -> ForegroundWakeResult.OVERRUN
            ProbeResult.BUSY -> ForegroundWakeResult.BUSY
            ProbeResult.WAKE_UNAVAILABLE -> ForegroundWakeResult.UNAVAILABLE
            ProbeResult.RELEASE_FAILED -> ForegroundWakeResult.RELEASE_FAILED
            else -> ForegroundWakeResult.ERROR
        }
    }
}
