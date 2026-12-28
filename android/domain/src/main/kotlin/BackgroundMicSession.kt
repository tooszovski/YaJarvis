package local.yajarvis.session

/**
 * Stages of the timed background microphone probe and of the bounded wake test. Diagnostics only: the probe
 * shows whether the platform delivers microphone frames to a visible microphone foreground service, and the
 * wake test shows whether one fixed word is detected once. Neither is a background mode.
 */
enum class ProbeStage {
    /** No probe. [ProbeState.result] holds the last result. */
    IDLE,
    /** A visible tap issued a one-shot dry ticket. The service did not yet show its notification. */
    DRY_STARTING,
    /** The service is in the foreground with the notification. The microphone stays closed. */
    DRY,
    /** The user confirmed the notification and its Stop after Home. Only a separate visible tap starts capture. */
    CONFIRMED,
    /** A visible tap issued a one-shot capture ticket. The service did not yet confirm its notification. */
    CAPTURE_STARTING,
    /** The worker reads the microphone, at most [BackgroundMicProbe.CAPTURE_MILLIS]. */
    CAPTURE,
    /** A visible tap used the wake admission and issued a one-shot wake ticket. Nothing is open yet. */
    WAKE_STARTING,
    /** The worker prepares the recognizer, then reads the microphone, at most [BackgroundMicProbe.WAKE_MILLIS] in total. */
    WAKE,
    /** The capture or the wake test was stopped. The worker still releases the recorder and the recognizer. */
    RELEASING,
    /**
     * The worker ran every release step, but at least one was not confirmed: the recorder or the recognizer may
     * still be open. The service keeps its notification with Stop until the watchdog ends the process. Every stop
     * ends the process at once. Nothing new starts. Only the end of the process leaves this stage.
     */
    UNRELEASED
}

enum class ProbeResult {
    READY,
    /**
     * The worker itself reached the deadline with at least one chunk, and each chunk held a nonzero sample.
     * Alone it does not show a background capture: see [ProbeState.backgroundEvidence].
     */
    COMPLETED,
    STOPPED,
    BACK,
    TASK_REMOVED,
    SCREEN_OFF,
    /** The dry stage reached its deadline without a confirmation. */
    DEADLINE,
    /** A ticket or a consent was not used in time. */
    EXPIRED,
    /** The Activity lost the screen or its focus before the service confirmed its notification. No microphone opened. */
    LEFT_EARLY,
    MIC_PERMISSION,
    /** The notification permission, the channel or the posted notification is gone. */
    NOTIFICATION,
    /** The notification could not be shown or confirmed before the start. */
    NOT_VISIBLE,
    /** The platform refused the microphone foreground service. */
    FOREGROUND_REFUSED,
    MUTED,
    SILENCED,
    ROUTE_CHANGED,
    /** A nonempty chunk held only zeros. The cause is unknown; it is not a proof of a mute. */
    ZERO_PCM_UNKNOWN,
    /** No frame for [BackgroundMicRunner.NO_FRAMES_MILLIS], or no frame at all before the deadline. */
    NO_FRAMES,
    /**
     * The worker did not end by itself within [BackgroundMicProbe.OVERRUN_MILLIS] after the deadline,
     * or the recorder opened too late. It is never a success.
     */
    OVERRUN,
    /** Another operation of the process owns the shared gate. Nothing was queued. */
    BUSY,
    ERROR,
    /** A release was not confirmed. Only the end of the process clears it. */
    RELEASE_FAILED,
    /**
     * The wake test detected the fixed word once, then released the recorder, the recognizer and the model with
     * confirmation, before its deadline and without a stop. It says nothing about accuracy or false accepts.
     */
    WAKE_DETECTED,
    /** The wake deadline, which includes the preparation, ended without a detection. */
    WAKE_TIMEOUT,
    /** No wake port, a model, native or recognizer check failed, or the recognizer reported a failure. */
    WAKE_UNAVAILABLE,
    /** The strict wake recorder found an unknown route or recording configuration. */
    UNKNOWN_STATE
}

enum class ProbeKind { DRY, CAPTURE, WAKE }

/**
 * The evidence gate of the wake test. RAM of the current process only; each stage is bound to the generations
 * of the runs that produced it. Only [OWNER_VERIFIED] lets one separate visible tap start one wake test.
 */
enum class WakeGate {
    LOCKED,
    /** The owner confirmed the dry stage after a user exit: notification and Stop visible, microphone indicator off. */
    DRY_VERIFIED,
    /** The capture of that consent has [ProbeState.backgroundEvidence] with a confirmed release. Waits for the owner checks. */
    CAPTURE_VERIFIED,
    /** The owner confirmed every check for the same capture generation. One wake tap within [BackgroundMicProbe.WAKE_CONSENT_MILLIS]. */
    OWNER_VERIFIED
}

/**
 * Explicit owner checks after the evidence capture. Each one starts false in the UI and needs its own tap.
 * The app cannot verify them; they record what the owner saw.
 */
data class OwnerAttestation(
    /** The platform microphone indicator was on during the capture and went off after it. */
    val indicator: Boolean,
    /** A separate probe run with the physical mute stopped the capture, and nothing resumed after the unmute. */
    val physicalMute: Boolean,
    /** Alice worked during the controlled probe and after the release. */
    val alice: Boolean
) {
    val complete get() = indicator && physicalMute && alice
}

/** A snapshot of the platform conditions that the service checks on each tick. */
class ProbeConditions(
    val screenOn: Boolean,
    val micPermitted: Boolean,
    /** Notification permission, enabled notifications and an enabled channel. */
    val notificationsAllowed: Boolean,
    /** The ongoing notification with Stop is in the active notifications of the app. */
    val indicatorPosted: Boolean
)

/**
 * Decides from Activity signals whether the owner left the app with a user gesture such as Home.
 * onStop alone is not evidence: a recreation, a finish and a screen off also stop the Activity.
 */
object LeaveEvidence {
    /**
     * @param userLeaveHint the platform called onUserLeaveHint after the last resume: a user gesture moved the task back.
     * @param changingConfigurations the Activity stops for a recreation (night mode, font, locale, rotation).
     * @param finishing the Activity stops because it finishes.
     * @param interactive the screen is on when the Activity stops.
     */
    fun userExit(userLeaveHint: Boolean, changingConfigurations: Boolean, finishing: Boolean, interactive: Boolean) =
        userLeaveHint && !changingConfigurations && !finishing && interactive
}

/** Transient probe status. No content, no consent record outside the current process. */
data class ProbeState(
    val stage: ProbeStage = ProbeStage.IDLE,
    val generation: Long = 0,
    val result: ProbeResult = ProbeResult.READY,
    /** The monotonic deadline of the current stage, or 0. For a capture or a wake test, the worker enforces it itself. */
    val deadline: Long = 0,
    /** The owner left with a user gesture ([LeaveEvidence]) during [ProbeStage.DRY] of [generation]. */
    val left: Boolean = false,
    /** The owner left with a user gesture during [ProbeStage.CAPTURE] of [generation]. Kept with the result. */
    val backgrounded: Boolean = false,
    /**
     * The last run confirmed every release step. Kept with the result. A run that the closed gate refused opened
     * nothing, so it is released; its result is still [ProbeResult.RELEASE_FAILED].
     */
    val released: Boolean = false,
    val counters: ProbeCounters = ProbeCounters(),
    /** A probe in this process could not confirm release. Only the end of the process clears it. */
    val blocked: Boolean = false,
    /** The stage of the wake evidence gate. A copy of the private record of the probe; changing it here grants nothing. */
    val wake: WakeGate = WakeGate.LOCKED,
    /** The monotonic expiry of [WakeGate.CAPTURE_VERIFIED] or [WakeGate.OWNER_VERIFIED], or 0. */
    val gateDeadline: Long = 0
) {
    val active get() = stage != ProbeStage.IDLE

    /** True for stages that the foreground service owns and shows. */
    val serviced get() = stage == ProbeStage.DRY_STARTING || stage == ProbeStage.DRY ||
        stage == ProbeStage.CAPTURE_STARTING || stage == ProbeStage.CAPTURE ||
        stage == ProbeStage.WAKE_STARTING || stage == ProbeStage.WAKE || stage == ProbeStage.RELEASING ||
        stage == ProbeStage.UNRELEASED

    /**
     * The only answer to the background question: a finished capture that the worker completed by itself, with a
     * confirmed release, after a user exit, with at least [BackgroundMicProbe.BACKGROUND_EVIDENCE_MILLIS] and
     * [BackgroundMicProbe.BACKGROUND_EVIDENCE_SAMPLES] in the background. A device run must still confirm it;
     * JVM tests do not. Alone it does not open the wake test: see [WakeGate].
     */
    val backgroundEvidence: Boolean
        get() = stage == ProbeStage.IDLE && result == ProbeResult.COMPLETED && released && backgrounded &&
            counters.backgroundMillis >= BackgroundMicProbe.BACKGROUND_EVIDENCE_MILLIS &&
            counters.backgroundSamples >= BackgroundMicProbe.BACKGROUND_EVIDENCE_SAMPLES
}

/**
 * The process-wide owner of the background probe and of the wake test. Create exactly one per process, with
 * the process-wide [ReleaseGate] that [AudioRunner] also uses, so MIC, TONE, SPEECH, TEXT, TTS, the probe and
 * the wake test exclude each other without a queue. There is one microphone foreground service for all of them.
 *
 * Call the public methods on the main thread. Listeners run on the calling thread after each change.
 *
 * Probe sequence:
 * 1. [requestDry] from a visible tap. It takes the gate admission and returns a fresh generation.
 * 2. The service calls [claim] once for that generation, shows the notification, then calls [shown].
 * 3. After [left] with a user exit (Home) and the return, [confirm] from a visible tap ends the dry stage
 *    and keeps a one-shot consent in memory for [CONSENT_MILLIS]. The wake gate is [WakeGate.DRY_VERIFIED].
 * 4. [requestCapture] from a separate visible tap uses the consent, takes the admission and returns a new generation.
 * 5. The service claims it, promotes itself to the foreground, confirms the notification, then calls [shown].
 *    Only then the worker opens the microphone.
 *
 * Wake sequence, only after the probe sequence of the same process:
 * 6. A capture of that consent that has [ProbeState.backgroundEvidence] moves the gate to
 *    [WakeGate.CAPTURE_VERIFIED] for [ATTEST_MILLIS]. Any other end of the capture locks the gate.
 * 7. [attest] from a visible tap with every [OwnerAttestation] check, for the same capture generation, moves
 *    the gate to [WakeGate.OWNER_VERIFIED] for [WAKE_CONSENT_MILLIS].
 * 8. [requestWake] from a separate visible tap uses the gate once, also when the start then fails, and issues
 *    a one-shot wake ticket for [TICKET_MILLIS]. The wake deadline of [WAKE_MILLIS] starts at [claim].
 * 9. The service promotes itself, confirms the notification, then calls [shown]. Only then the worker opens
 *    the recognizer, then the microphone.
 * A stop, an expiry, a failure, a new dry stage or the end of the process locks the gate. Nothing re-arms it.
 *
 * [leaving] (pause, stop, focus loss) before [shown] ends a start: nothing opens after the owner left.
 * Each stop is bound to a generation, so a stale Stop of an old notification cannot stop a new run.
 * The worker ends a capture or a wake test at its deadline by itself. If it does not, the probe stops it with
 * [ProbeResult.OVERRUN] after [OVERRUN_MILLIS]. A stop arms an independent watchdog: if the release is not
 * confirmed after [WATCHDOG_MILLIS], [terminate] ends this process. Nothing restarts it.
 * A run that reports an unconfirmed release goes to [ProbeStage.UNRELEASED], not to idle: the service keeps its
 * notification and Stop until the watchdog ends the process, and any stop ends it at once.
 * A wake detection is published only when no stop arrived before the publication and the claimed wake deadline
 * has not passed, also when the worker had already released.
 * The watchdog is not a hard real-time guarantee.
 */
class BackgroundMicProbe(
    private val gate: ReleaseGate,
    private val runner: BackgroundMicRunner,
    private val clock: () -> Long,
    /** Runs the task once after the delay on a thread that is not the main thread and not the worker. */
    private val watchdog: (Long, Runnable) -> AutoCloseable,
    private val terminate: () -> Unit,
    private val generations: () -> Long = sequentialGenerations(),
    private val captureMillis: Long = CAPTURE_MILLIS,
    /** The wake test. Null: the gate can still open, but a wake start ends with [ProbeResult.WAKE_UNAVAILABLE]. */
    private val wake: WakeRunner? = null,
    private val wakeMillis: Long = WAKE_MILLIS
) {
    private class Ticket(val kind: ProbeKind, val generation: Long, val expires: Long)

    /** The private wake evidence. [dry] and [capture] are the generations that produced it. */
    private class Evidence(val stage: WakeGate, val dry: Long, val capture: Long = 0, val expires: Long = 0)

    private val lock = Any()
    private var current = ProbeState(
        result = if (gate.closed) ProbeResult.RELEASE_FAILED else ProbeResult.READY,
        blocked = gate.closed
    )
    private var ticket: Ticket? = null
    /** The generation of the dry stage that the user confirmed, and its expiry. RAM only. */
    private var consent: Ticket? = null
    /** The wake evidence of this process. RAM only. */
    private var evidence: Evidence? = null
    /** The monotonic deadline of the claimed wake ticket. It includes the preparation. */
    private var wakeDeadline = 0L
    /** True while this probe holds a gate admission that no worker run has taken. */
    private var admitted = false
    private var handle: BackgroundMicRunner.Handle? = null
    private val alarms = mutableListOf<AutoCloseable>()
    private val listeners = LinkedHashSet<(ProbeState) -> Unit>()

    init {
        require(captureMillis in 1..CAPTURE_MILLIS)
        require(wakeMillis in 1..WAKE_MILLIS)
    }

    val state: ProbeState get() = synchronized(lock) { current }

    /** Calls [listener] now and after each change. Closing removes only this listener. */
    fun watch(listener: (ProbeState) -> Unit): AutoCloseable {
        val now = synchronized(lock) {
            listeners += listener
            current
        }
        listener(now)
        return AutoCloseable { synchronized(lock) { listeners -= listener } }
    }

    /** A dry stage from an explicit tap in a resumed, focused Activity. Returns the generation, or null. Locks the wake gate. */
    fun requestDry(visible: Boolean, micPermitted: Boolean): Long? = update {
        expire()
        if (!visible || current.stage != ProbeStage.IDLE) return@update null
        // A new evidence chain starts here; nothing of an earlier one stays.
        evidence = null
        if (!micPermitted) {
            end(ProbeResult.MIC_PERMISSION)
            return@update null
        }
        if (!admit()) return@update null
        issue(ProbeKind.DRY, ProbeStage.DRY_STARTING)
    }

    /** The service takes the ticket of [generation]. Succeeds at most once, before the ticket expires. */
    fun claim(kind: ProbeKind, generation: Long): Boolean = update {
        val held = ticket
        if (held == null || held.kind != kind || held.generation != generation || current.generation != generation) {
            return@update false
        }
        ticket = null
        val now = clock()
        if (now >= held.expires) {
            end(ProbeResult.EXPIRED)
            return@update false
        }
        // The single wake deadline starts when the service accepts the start, and includes the preparation.
        if (kind == ProbeKind.WAKE) wakeDeadline = now + wakeMillis
        true
    }

    /**
     * The service is in the foreground and checked its notification. For a capture or a wake test, [posted] true
     * starts the worker. Returns false if the service must stop.
     */
    fun shown(generation: Long, posted: Boolean): Boolean = update {
        val stage = current.stage
        if (generation != current.generation || ticket != null ||
            (stage != ProbeStage.DRY_STARTING && stage != ProbeStage.CAPTURE_STARTING && stage != ProbeStage.WAKE_STARTING)
        ) return@update false
        if (!posted) {
            end(ProbeResult.NOT_VISIBLE)
            return@update false
        }
        when (stage) {
            ProbeStage.DRY_STARTING -> {
                current = current.copy(stage = ProbeStage.DRY, deadline = clock() + DRY_MILLIS)
                true
            }
            ProbeStage.CAPTURE_STARTING -> {
                val deadline = clock() + captureMillis
                current = current.copy(stage = ProbeStage.CAPTURE, deadline = deadline)
                // The run takes over the admission: it enters the gate on the worker and exits it after release.
                admitted = false
                val run = runner.start(deadline) { finished(generation, it) }
                handle = run
                // Backstop for a worker that never returns from a platform call: the release gets the full watchdog
                // delay after the overrun stop.
                arm(captureMillis + OVERRUN_MILLIS + WATCHDOG_MILLIS, run)
                true
            }
            else -> {
                val test = wake
                if (test == null) {
                    end(ProbeResult.WAKE_UNAVAILABLE)
                    return@update false
                }
                val deadline = wakeDeadline
                current = current.copy(stage = ProbeStage.WAKE, deadline = deadline)
                admitted = false
                val run = test.start(deadline) { finished(generation, it) }
                handle = run
                arm((deadline - clock()).coerceIn(0L, wakeMillis) + OVERRUN_MILLIS + WATCHDOG_MILLIS, run)
                true
            }
        }
    }

    /**
     * The owner Activity paused, stopped or lost its window focus. A start that the service did not yet
     * confirm ends with [ProbeResult.LEFT_EARLY], so nothing opens after the owner left.
     * Other stages do not change: the dry stage needs Home, and a capture or a wake test may continue in the background.
     */
    fun leaving(): Unit = update {
        val stage = current.stage
        if (stage == ProbeStage.DRY_STARTING || stage == ProbeStage.CAPTURE_STARTING || stage == ProbeStage.WAKE_STARTING) {
            halt(ProbeResult.LEFT_EARLY)
        }
    }

    /**
     * The owner Activity stopped. Only a [userExit] from [LeaveEvidence] counts. During [ProbeStage.DRY] it
     * completes the Home part of the handshake. During [ProbeStage.CAPTURE] it marks the run as backgrounded,
     * and the worker counts the frames from this moment until [returned]. Other stages do not change.
     */
    fun left(generation: Long, userExit: Boolean): Unit = update {
        if (!userExit || current.generation != generation) return@update
        when (current.stage) {
            ProbeStage.DRY -> current = current.copy(left = true)
            ProbeStage.CAPTURE -> {
                handle?.background(true)
                current = current.copy(backgrounded = true)
            }
            else -> Unit
        }
    }

    /** The owner Activity is visible again. The worker stops the background count of [generation]. */
    fun returned(generation: Long): Unit = update {
        if (current.generation == generation) handle?.background(false)
    }

    /**
     * The user confirms, with a visible tap after Home, that the notification and its Stop were visible and the
     * microphone indicator was off. Ends the dry stage and moves the wake gate to [WakeGate.DRY_VERIFIED].
     */
    fun confirm(generation: Long, visible: Boolean): Boolean = update {
        expire()
        if (!visible || current.stage != ProbeStage.DRY || current.generation != generation || !current.left) {
            return@update false
        }
        withdraw()
        val expires = clock() + CONSENT_MILLIS
        consent = Ticket(ProbeKind.CAPTURE, generation, expires)
        evidence = Evidence(WakeGate.DRY_VERIFIED, dry = generation)
        current = current.copy(stage = ProbeStage.CONFIRMED, deadline = expires, left = false)
        true
    }

    /** A capture from a separate visible tap after [confirm]. Uses the consent once. Returns the generation, or null. */
    fun requestCapture(visible: Boolean, micPermitted: Boolean): Long? = update {
        expire()
        val held = consent
        if (!visible || current.stage != ProbeStage.CONFIRMED || held == null || held.generation != current.generation) {
            return@update null
        }
        consent = null
        if (!micPermitted) {
            end(ProbeResult.MIC_PERMISSION)
            return@update null
        }
        if (!admit()) return@update null
        val dry = evidence?.takeIf { it.stage == WakeGate.DRY_VERIFIED && it.dry == held.generation }
        val generation = issue(ProbeKind.CAPTURE, ProbeStage.CAPTURE_STARTING)
        // Only the capture of the verified dry stage can produce wake evidence.
        evidence = dry?.let { Evidence(WakeGate.DRY_VERIFIED, it.dry, capture = generation) }
        generation
    }

    /**
     * The owner confirms every check of [attestation] for the capture [generation], with a visible tap.
     * Needs [WakeGate.CAPTURE_VERIFIED] of exactly that capture. Moves the gate to [WakeGate.OWNER_VERIFIED].
     */
    fun attest(generation: Long, attestation: OwnerAttestation, visible: Boolean): Boolean = update {
        expire()
        val held = evidence
        if (!visible || !attestation.complete || current.stage != ProbeStage.IDLE || held == null ||
            held.stage != WakeGate.CAPTURE_VERIFIED || held.capture != generation || current.generation != generation
        ) return@update false
        evidence = Evidence(WakeGate.OWNER_VERIFIED, held.dry, held.capture, clock() + WAKE_CONSENT_MILLIS)
        true
    }

    /**
     * One wake test from a separate visible tap after [attest]. Uses the gate once, also when the start fails.
     * Returns the generation, or null.
     */
    fun requestWake(visible: Boolean, micPermitted: Boolean): Long? = update {
        expire()
        val held = evidence
        if (!visible || current.stage != ProbeStage.IDLE || held == null || held.stage != WakeGate.OWNER_VERIFIED ||
            held.capture != current.generation
        ) return@update null
        evidence = null
        if (wake == null || !wake.available) {
            end(ProbeResult.WAKE_UNAVAILABLE)
            return@update null
        }
        if (!micPermitted) {
            end(ProbeResult.MIC_PERMISSION)
            return@update null
        }
        if (!admit()) return@update null
        issue(ProbeKind.WAKE, ProbeStage.WAKE_STARTING)
    }

    /** Stops the run of [generation]. A stop for another generation is stale and does nothing. */
    fun stop(generation: Long, reason: ProbeResult): Unit = update {
        if (generation == current.generation) halt(reason)
    }

    /** Stops whatever runs now: Back, task removal, a finishing owner. Also locks the wake gate. */
    fun stopActive(reason: ProbeResult): Unit = update { halt(reason) }

    /** Locks the wake gate without a stop, for example when the owner Activity finishes. A run continues. */
    fun lockWake(): Unit = update { evidence = null }

    /**
     * The owner leaves the audio screen (Back) while no probe runs. Revokes [WakeGate.CAPTURE_VERIFIED] and
     * [WakeGate.OWNER_VERIFIED], so a return needs a new evidence chain. A running stage does not change here.
     */
    fun revokeIdleGate(): Unit = update {
        val held = evidence?.stage
        if (current.stage == ProbeStage.IDLE && (held == WakeGate.CAPTURE_VERIFIED || held == WakeGate.OWNER_VERIFIED)) {
            evidence = null
        }
    }

    /** Ends stages and gate stages whose deadline passed. Safe to call often. */
    fun tick(): Unit = update { expire() }

    /** The periodic check of the service for [generation]. Any lost condition stops the run. */
    fun check(generation: Long, conditions: ProbeConditions): Unit = update {
        val stage = current.stage
        if (generation == current.generation &&
            (stage == ProbeStage.DRY || stage == ProbeStage.CAPTURE || stage == ProbeStage.WAKE)
        ) {
            when {
                !conditions.screenOn -> halt(ProbeResult.SCREEN_OFF)
                !conditions.micPermitted -> halt(ProbeResult.MIC_PERMISSION)
                !conditions.notificationsAllowed || !conditions.indicatorPosted -> halt(ProbeResult.NOTIFICATION)
            }
        }
        expire()
    }

    private fun finished(generation: Long, completion: ProbeCompletion): Unit = update {
        if (generation != current.generation) return@update
        // A stop that came after the worker settled, while this report was queued (see [halt]).
        val lateStop = handle?.stopped
        handle = null
        // Unconfirmed: the recorder or the recognizer may still be open. A refusal of the closed gate opened nothing.
        val unreleased = !completion.released
        val failed = unreleased || completion.result == ProbeResult.RELEASE_FAILED
        // A stop reason given before the end stays, unless the release failed. Only a run that ended by
        // itself reports its own result, so the deadline can never turn a stop into a success, and a late
        // wake detection during a stop is never shown.
        val result = when {
            failed -> ProbeResult.RELEASE_FAILED
            current.stage == ProbeStage.RELEASING -> current.result
            // The worker had settled when the stop came, and its report was queued: the stop drops the wake.
            completion.result == ProbeResult.WAKE_DETECTED && lateStop != null -> lateStop
            // The original wake deadline is checked again at the publication.
            completion.result == ProbeResult.WAKE_DETECTED && clock() >= wakeDeadline -> ProbeResult.WAKE_TIMEOUT
            else -> completion.result
        }
        wakeDeadline = 0
        current = current.copy(
            stage = if (unreleased) ProbeStage.UNRELEASED else ProbeStage.IDLE, result = result, deadline = 0,
            left = false, released = completion.released, counters = completion.counters,
            blocked = current.blocked || failed
        )
        // Only the capture of the verified dry stage, with background evidence, opens the owner checks.
        val held = evidence
        evidence = if (!failed && current.backgroundEvidence && held != null && held.stage == WakeGate.DRY_VERIFIED &&
            held.capture == generation
        ) Evidence(WakeGate.CAPTURE_VERIFIED, held.dry, generation, clock() + ATTEST_MILLIS) else null
        if (!completion.released) {
            // The recorder or the recognizer may still be open. Give the platform the watchdog delay, then end the process.
            alarms += watchdog(WATCHDOG_MILLIS, Runnable { terminate() })
        } else {
            alarms.forEach { runCatching { it.close() } }
            alarms.clear()
        }
    }

    private fun halt(reason: ProbeResult) {
        when (current.stage) {
            // A stop while idle locks the wake gate. A stop during a release only waits for it.
            ProbeStage.IDLE -> evidence = null
            ProbeStage.RELEASING -> Unit
            // The release was not confirmed. The end of the process is the only recovery, so a stop ends it now.
            ProbeStage.UNRELEASED -> terminate()
            ProbeStage.CAPTURE, ProbeStage.WAKE -> {
                evidence = null
                val run = handle ?: return end(ProbeResult.ERROR)
                // The worker already ended by itself and released; its report is on the way. A capture keeps its
                // own result. For a wake test the stop is recorded, so [finished] drops a queued detection.
                if (run.settled) {
                    if (current.stage == ProbeStage.WAKE) run.cancel(reason)
                    return
                }
                run.cancel(reason)
                current = current.copy(stage = ProbeStage.RELEASING, result = reason, deadline = 0)
                arm(WATCHDOG_MILLIS, run)
            }
            else -> end(reason)
        }
    }

    private fun expire() {
        val now = clock()
        evidence?.let { if (it.expires > 0 && now >= it.expires) evidence = null }
        val stage = current.stage
        if (stage == ProbeStage.IDLE || stage == ProbeStage.RELEASING || stage == ProbeStage.UNRELEASED) return
        when (stage) {
            // The worker enforces these deadlines. This is only the backstop for a worker that did not end.
            ProbeStage.CAPTURE, ProbeStage.WAKE -> if (now >= current.deadline + OVERRUN_MILLIS) halt(ProbeResult.OVERRUN)
            ProbeStage.DRY -> if (now >= current.deadline) halt(ProbeResult.DEADLINE)
            else -> if (now >= current.deadline) halt(ProbeResult.EXPIRED)
        }
    }

    private fun arm(millis: Long, run: BackgroundMicRunner.Handle) {
        alarms += watchdog(millis, Runnable { if (!run.releaseConfirmed) terminate() })
    }

    private fun admit(): Boolean = when (gate.admit()) {
        ReleaseGate.Admission.ADMITTED -> {
            admitted = true
            true
        }
        ReleaseGate.Admission.BUSY -> {
            end(ProbeResult.BUSY)
            false
        }
        ReleaseGate.Admission.CLOSED -> {
            end(ProbeResult.RELEASE_FAILED)
            current = current.copy(blocked = true)
            false
        }
    }

    private fun withdraw() {
        if (!admitted) return
        admitted = false
        gate.withdraw()
    }

    private fun issue(kind: ProbeKind, stage: ProbeStage): Long {
        var generation: Long
        do {
            generation = generations()
        } while (generation == 0L || generation == current.generation)
        val expires = clock() + TICKET_MILLIS
        ticket = Ticket(kind, generation, expires)
        wakeDeadline = 0
        current = ProbeState(stage, generation, ProbeResult.READY, expires, blocked = current.blocked)
        return generation
    }

    /**
     * Ends a stage that holds no recorder. Releases the admission if this probe still holds it.
     * Clears the evidence of an earlier capture, so a new result never shows old counters, and locks the wake gate.
     */
    private fun end(result: ProbeResult) {
        ticket = null
        consent = null
        evidence = null
        wakeDeadline = 0
        withdraw()
        current = current.copy(
            stage = ProbeStage.IDLE, result = result, deadline = 0, left = false,
            backgrounded = false, released = false, counters = ProbeCounters()
        )
    }

    private inline fun <T> update(block: () -> T): T {
        val value: T
        val snapshot: ProbeState
        val notify: List<(ProbeState) -> Unit>
        synchronized(lock) {
            val before = current
            value = block()
            // The visible gate is only a copy of the private evidence.
            val held = evidence
            current = current.copy(wake = held?.stage ?: WakeGate.LOCKED, gateDeadline = held?.expires ?: 0)
            snapshot = current
            notify = if (snapshot != before) listeners.toList() else emptyList()
        }
        notify.forEach { it(snapshot) }
        return value
    }

    companion object {
        /** A ticket must reach the service within this time. */
        const val TICKET_MILLIS = 5_000L
        /** The dry stage waits this long for Home, return and confirmation. */
        const val DRY_MILLIS = 60_000L
        /** A confirmation allows one capture tap within this time. */
        const val CONSENT_MILLIS = 60_000L
        /** The hard upper limit of one capture. The worker stops reading at this deadline. */
        const val CAPTURE_MILLIS = 30_000L
        /** After the capture or wake deadline, the probe waits this long for the worker to end by itself. */
        const val OVERRUN_MILLIS = 1_000L
        /** The delay between a stop and the check of the release. */
        const val WATCHDOG_MILLIS = 2_000L
        /** The minimum time in the background, after a user exit, for [ProbeState.backgroundEvidence]. */
        const val BACKGROUND_EVIDENCE_MILLIS = 5_000L
        /** The minimum samples read in the background (4 s at 16 kHz) for [ProbeState.backgroundEvidence]. */
        const val BACKGROUND_EVIDENCE_SAMPLES = 64_000L
        /** After an evidence capture, the owner has this long for the checks (Alice after the release takes time). */
        const val ATTEST_MILLIS = 180_000L
        /** After the owner checks, one wake tap is allowed within this time. */
        const val WAKE_CONSENT_MILLIS = 60_000L
        /** The single deadline of one wake test from the accepted start, including the preparation. */
        const val WAKE_MILLIS = 30_000L

        /** Sequential generations for tests. The app gives random generations, so a PendingIntent of an older process never matches. */
        fun sequentialGenerations(): () -> Long {
            var next = 0L
            return { ++next }
        }
    }
}
