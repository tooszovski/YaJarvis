package local.yajarvis.session

/**
 * Stages of the timed background microphone probe. A diagnostic only: it shows whether the platform
 * delivers microphone frames to a visible microphone foreground service. It is not a background mode.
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
    /** The capture was stopped. The worker still releases the recorder. */
    RELEASING
}

enum class ProbeResult {
    READY,
    /** The capture reached its deadline. Each chunk held a nonzero sample. */
    COMPLETED,
    STOPPED,
    BACK,
    TASK_REMOVED,
    SCREEN_OFF,
    /** The dry stage reached its deadline without a confirmation. */
    DEADLINE,
    /** A ticket or a consent was not used in time. */
    EXPIRED,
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
    /** No frame for [BackgroundMicRunner.NO_FRAMES_MILLIS]. */
    NO_FRAMES,
    /** Another operation of the process owns the shared gate. Nothing was queued. */
    BUSY,
    ERROR,
    /** A release was not confirmed. Only the end of the process clears it. */
    RELEASE_FAILED
}

enum class ProbeKind { DRY, CAPTURE }

/** A snapshot of the platform conditions that the service checks on each tick. */
class ProbeConditions(
    val screenOn: Boolean,
    val micPermitted: Boolean,
    /** Notification permission, enabled notifications and an enabled channel. */
    val notificationsAllowed: Boolean,
    /** The ongoing notification with Stop is in the active notifications of the app. */
    val indicatorPosted: Boolean
)

/** Transient probe status. No content, no consent record outside the current process. */
data class ProbeState(
    val stage: ProbeStage = ProbeStage.IDLE,
    val generation: Long = 0,
    val result: ProbeResult = ProbeResult.READY,
    /** The monotonic deadline of the current stage, or 0. */
    val deadline: Long = 0,
    /** The Activity left the screen during [ProbeStage.DRY] of [generation]. */
    val left: Boolean = false,
    val counters: ProbeCounters = ProbeCounters(),
    /** A probe in this process could not confirm release. Only the end of the process clears it. */
    val blocked: Boolean = false
) {
    val active get() = stage != ProbeStage.IDLE

    /** True for stages that the foreground service owns and shows. */
    val serviced get() = stage == ProbeStage.DRY_STARTING || stage == ProbeStage.DRY ||
        stage == ProbeStage.CAPTURE_STARTING || stage == ProbeStage.CAPTURE || stage == ProbeStage.RELEASING
}

/**
 * The process-wide owner of the background probe. Create exactly one per process, with the process-wide
 * [ReleaseGate] that [AudioRunner] also uses, so MIC, TONE, SPEECH, TEXT and the probe exclude each other
 * without a queue.
 *
 * Call the public methods on the main thread. Listeners run on the calling thread after each change.
 *
 * Start sequence:
 * 1. [requestDry] from a visible tap. It takes the gate admission and returns a fresh generation.
 * 2. The service calls [claim] once for that generation, shows the notification, then calls [shown].
 * 3. After [left] (Home) and the return, [confirm] from a visible tap ends the dry stage and keeps a
 *    one-shot consent in memory for [CONSENT_MILLIS].
 * 4. [requestCapture] from a separate visible tap uses the consent, takes the admission and returns a new generation.
 * 5. The service claims it, promotes itself to the foreground, confirms the notification, then calls [shown].
 *    Only then the worker opens the microphone.
 *
 * Each stop is bound to a generation, so a stale Stop of an old notification cannot stop a new run.
 * A capture stop arms an independent watchdog: if the release is not confirmed after [WATCHDOG_MILLIS],
 * [terminate] ends this process. Nothing restarts it. The watchdog is not a hard real-time guarantee.
 */
class BackgroundMicProbe(
    private val gate: ReleaseGate,
    private val runner: BackgroundMicRunner,
    private val clock: () -> Long,
    /** Runs the task once after the delay on a thread that is not the main thread and not the worker. */
    private val watchdog: (Long, Runnable) -> AutoCloseable,
    private val terminate: () -> Unit,
    private val generations: () -> Long = sequentialGenerations(),
    private val captureMillis: Long = CAPTURE_MILLIS
) {
    private class Ticket(val kind: ProbeKind, val generation: Long, val expires: Long)

    private val lock = Any()
    private var current = ProbeState(
        result = if (gate.closed) ProbeResult.RELEASE_FAILED else ProbeResult.READY,
        blocked = gate.closed
    )
    private var ticket: Ticket? = null
    /** The generation of the dry stage that the user confirmed, and its expiry. RAM only. */
    private var consent: Ticket? = null
    /** True while this probe holds a gate admission that no worker run has taken. */
    private var admitted = false
    private var handle: BackgroundMicRunner.Handle? = null
    private val alarms = mutableListOf<AutoCloseable>()
    private val listeners = LinkedHashSet<(ProbeState) -> Unit>()

    init {
        require(captureMillis in 1..CAPTURE_MILLIS)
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

    /** A dry stage from an explicit tap in a resumed, focused Activity. Returns the generation, or null. */
    fun requestDry(visible: Boolean, micPermitted: Boolean): Long? = update {
        expire()
        if (!visible || current.stage != ProbeStage.IDLE) return@update null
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
        if (clock() >= held.expires) {
            end(ProbeResult.EXPIRED)
            return@update false
        }
        true
    }

    /**
     * The service is in the foreground and checked its notification. For a capture, [posted] true starts the worker.
     * Returns false if the service must stop.
     */
    fun shown(generation: Long, posted: Boolean): Boolean = update {
        val stage = current.stage
        if (generation != current.generation || ticket != null ||
            (stage != ProbeStage.DRY_STARTING && stage != ProbeStage.CAPTURE_STARTING)) return@update false
        if (!posted) {
            end(ProbeResult.NOT_VISIBLE)
            return@update false
        }
        if (stage == ProbeStage.DRY_STARTING) {
            current = current.copy(stage = ProbeStage.DRY, deadline = clock() + DRY_MILLIS)
            return@update true
        }
        val deadline = clock() + captureMillis
        current = current.copy(stage = ProbeStage.CAPTURE, deadline = deadline)
        // The run takes over the admission: it enters the gate on the worker and exits it after release.
        admitted = false
        val run = runner.start(deadline) { finished(generation, it) }
        handle = run
        // Backstop for a worker that never returns from a platform call.
        arm(captureMillis + WATCHDOG_MILLIS, run)
        true
    }

    /** The Activity left the screen. During [ProbeStage.DRY] it completes the Home part of the handshake. */
    fun left(generation: Long): Unit = update {
        if (current.stage == ProbeStage.DRY && current.generation == generation) {
            current = current.copy(left = true)
        }
    }

    /** The user confirms the notification and its Stop after Home, with a visible tap. Ends the dry stage. */
    fun confirm(generation: Long, visible: Boolean): Boolean = update {
        expire()
        if (!visible || current.stage != ProbeStage.DRY || current.generation != generation || !current.left) {
            return@update false
        }
        withdraw()
        val expires = clock() + CONSENT_MILLIS
        consent = Ticket(ProbeKind.CAPTURE, generation, expires)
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
        issue(ProbeKind.CAPTURE, ProbeStage.CAPTURE_STARTING)
    }

    /** Stops the run of [generation]. A stop for another generation is stale and does nothing. */
    fun stop(generation: Long, reason: ProbeResult): Unit = update {
        if (generation == current.generation) halt(reason)
    }

    /** Stops whatever runs now: Back, task removal, a finishing owner. */
    fun stopActive(reason: ProbeResult): Unit = update { halt(reason) }

    /** Ends stages whose deadline passed. Safe to call often. */
    fun tick(): Unit = update { expire() }

    /** The periodic check of the service for [generation]. Any lost condition stops the run. */
    fun check(generation: Long, conditions: ProbeConditions): Unit = update {
        val stage = current.stage
        if (generation == current.generation && (stage == ProbeStage.DRY || stage == ProbeStage.CAPTURE)) {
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
        handle = null
        val failed = !completion.released || completion.result == ProbeResult.RELEASE_FAILED
        // A stop reason given before the end stays, unless the release failed.
        val result = when {
            failed -> ProbeResult.RELEASE_FAILED
            current.stage == ProbeStage.RELEASING -> current.result
            else -> completion.result
        }
        current = current.copy(
            stage = ProbeStage.IDLE, result = result, deadline = 0, left = false,
            counters = completion.counters, blocked = current.blocked || failed
        )
        if (!completion.released) {
            // The recorder may still be open. Give the platform the watchdog delay, then end the process.
            alarms += watchdog(WATCHDOG_MILLIS, Runnable { terminate() })
        } else {
            alarms.forEach { runCatching { it.close() } }
            alarms.clear()
        }
    }

    private fun halt(reason: ProbeResult) {
        when (current.stage) {
            ProbeStage.IDLE, ProbeStage.RELEASING -> Unit
            ProbeStage.CAPTURE -> {
                val run = handle ?: return end(ProbeResult.ERROR)
                run.cancel(reason)
                current = current.copy(stage = ProbeStage.RELEASING, result = reason, deadline = 0)
                arm(WATCHDOG_MILLIS, run)
            }
            else -> end(reason)
        }
    }

    private fun expire() {
        val stage = current.stage
        if (stage == ProbeStage.IDLE || stage == ProbeStage.RELEASING || clock() < current.deadline) return
        when (stage) {
            ProbeStage.DRY -> halt(ProbeResult.DEADLINE)
            ProbeStage.CAPTURE -> halt(ProbeResult.COMPLETED)
            else -> halt(ProbeResult.EXPIRED)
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
        current = ProbeState(stage, generation, ProbeResult.READY, expires, blocked = current.blocked)
        return generation
    }

    /** Ends a stage that holds no recorder. Releases the admission if this probe still holds it. */
    private fun end(result: ProbeResult) {
        ticket = null
        consent = null
        withdraw()
        current = current.copy(stage = ProbeStage.IDLE, result = result, deadline = 0, left = false)
    }

    private inline fun <T> update(block: () -> T): T {
        val value: T
        val snapshot: ProbeState
        val notify: List<(ProbeState) -> Unit>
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
        /** A ticket must reach the service within this time. */
        const val TICKET_MILLIS = 5_000L
        /** The dry stage waits this long for Home, return and confirmation. */
        const val DRY_MILLIS = 60_000L
        /** A confirmation allows one capture tap within this time. */
        const val CONSENT_MILLIS = 60_000L
        /** The hard upper limit of one capture. */
        const val CAPTURE_MILLIS = 30_000L
        /** The delay between a stop and the check of the release. */
        const val WATCHDOG_MILLIS = 2_000L

        /** Sequential generations for tests. The app gives random generations, so a PendingIntent of an older process never matches. */
        fun sequentialGenerations(): () -> Long {
            var next = 0L
            return { ++next }
        }
    }
}
