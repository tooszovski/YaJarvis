package local.yajarvis.session

import java.util.concurrent.Executor
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.WakeFormat
import local.yajarvis.speech.WakeOpening
import local.yajarvis.speech.WakeOutcome
import local.yajarvis.speech.WakeRecognition
import local.yajarvis.speech.WakeRefusal

/**
 * Runs one bounded wake test on the shared, serial [worker] of the process, under the shared [gate].
 * The caller holds the admission of [gate] before [start]. A diagnostic only: it shows whether the one
 * fixed word is detected once. It never re-arms, plays sound, runs a command or keeps a transcript.
 *
 * Order of one run, all before the deadline that the caller gives (it includes the preparation):
 * 1. Permission and [ProbeDevice.preflight] (screen, system mute). No resource yet.
 * 2. [WakeRecognition.open]: the model check and the constrained recognizer. The microphone stays closed.
 * 3. The strict recorder of [ProbeDevice.wakeMicrophone]. An unknown route or recording configuration is
 *    allowed only for [settleMillis] after the start; after that, or after one healthy check, it ends the run
 *    with [ProbeResult.UNKNOWN_STATE].
 * 4. Non-blocking reads of at most [WakeFormat.MAX_CHUNK] samples into one scratch buffer. Each chunk goes
 *    to [local.yajarvis.speech.WakeSession.accept] synchronously; the scratch is zero-filled after each call
 *    and on every exit path. Only an enum leaves the port.
 * 5. At the first [WakeOutcome.WAKE] the run stops reading. It checks the deadline, the permission, the
 *    recording health and the cancel again, then releases the recorder and the recognizer. Only a run with a
 *    confirmed release, no cancel and a release that ended before the deadline reports [ProbeResult.WAKE_DETECTED].
 *
 * Every release step runs on the worker, also after a failed step: the recorder stop, the recorder release,
 * then the recognizer and the model. An unconfirmed release closes [gate]. A cancel never touches a resource
 * and never blocks; a native call in progress is not interrupted. The caller owns the watchdog.
 *
 * [strict] (the foreground wake check of [ForegroundWake] only; false for the background probe, whose behavior
 * does not change): no chunk reaches the recognizer unless a known, good health poll came before its read and
 * another one after it.
 * - After the recorder exists, the permission and [ProbeDevice.preflight] run again, immediately before the start.
 * - There is no settle wait: the first [ProbeMicrophone.issue] after the start must report a known, good health
 *   ([RecordingIssue.UNKNOWN] ends the run with [ProbeResult.UNKNOWN_STATE]) and must return before
 *   [firstHealthMillis] after the start call. Otherwise the run ends before any read.
 * - After each nonempty read, the run polls the health, the permission, the cancel and the deadline again. Only
 *   then the chunk goes to the recognizer. Any doubt ends the run and the scratch is zero-filled.
 */
class WakeRunner(
    private val device: ProbeDevice,
    private val recognition: WakeRecognition?,
    private val worker: Executor,
    private val deliver: Executor,
    private val gate: ReleaseGate,
    private val pollMillis: Long = 15,
    private val noFramesMillis: Long = BackgroundMicRunner.NO_FRAMES_MILLIS,
    private val settleMillis: Long = HEALTH_SETTLE_MILLIS,
    /** See the class comment. The default keeps the behavior of the background probe. */
    val strict: Boolean = false,
    /** [strict] only: the first health answer must return before this time after the start call. */
    private val firstHealthMillis: Long = AudioRunner.FIRST_HEALTH_MILLIS
) {
    private class Cancelled : RuntimeException()

    /** The commitment check of this runner. It throws its own [Cancelled], so the run maps it to the stop reason. */
    private fun BackgroundMicRunner.Handle.active() {
        if (stopped != null) throw Cancelled()
    }

    /** True if a recognition port exists. Without it every run reports [ProbeResult.WAKE_UNAVAILABLE]. */
    val available: Boolean get() = recognition != null

    /**
     * Starts one wake test that ends no later than the monotonic [deadline]. [report] runs once on [deliver].
     * [listening], if given, runs at most once on [deliver] when the first healthy poll after the recorder start
     * admits the first read, and only if no cancel arrived before. It is a status signal only and carries no audio.
     */
    fun start(
        deadline: Long,
        listening: (() -> Unit)? = null,
        report: (ProbeCompletion) -> Unit
    ): BackgroundMicRunner.Handle {
        val handle = BackgroundMicRunner.Handle()
        try {
            worker.execute { execute(handle, deadline, listening, report) }
        } catch (_: Throwable) {
            // A worker that refuses the task must not keep the admission.
            gate.withdraw()
            handle.settle(true)
            deliver.execute { report(ProbeCompletion(ProbeResult.ERROR, true, ProbeCounters())) }
        }
        return handle
    }

    private fun execute(
        handle: BackgroundMicRunner.Handle,
        deadline: Long,
        listening: (() -> Unit)?,
        report: (ProbeCompletion) -> Unit
    ) {
        if (!gate.enter()) {
            gate.withdraw()
            handle.settle(true)
            val refused = if (gate.closed) ProbeResult.RELEASE_FAILED else ProbeResult.BUSY
            deliver.execute { report(ProbeCompletion(refused, true, ProbeCounters())) }
            return
        }
        val owned = Owned()
        var result = ProbeResult.ERROR
        var cancelled = false
        try {
            result = try {
                listen(handle, owned, deadline, listening)
            } catch (_: Cancelled) {
                cancelled = true
                ProbeResult.STOPPED
            } catch (_: SecurityException) {
                ProbeResult.MIC_PERMISSION
            } catch (_: RuntimeException) {
                ProbeResult.ERROR
            }
        } finally {
            // The recorder and the recognizer are released before any result exists for the caller.
            owned.releaseTo(0)
            // The watchdog reads this value; set it before the gate opens.
            handle.settle(owned.released)
            gate.exit(owned.released)
            val stopped = handle.stopped
            val final = when {
                !owned.released -> ProbeResult.RELEASE_FAILED
                cancelled -> stopped ?: ProbeResult.STOPPED
                // A wake candidate that met a cancel before or during the release is dropped.
                result == ProbeResult.WAKE_DETECTED && stopped != null -> stopped
                // A slow release can pass the original deadline: then the candidate is a timeout.
                result == ProbeResult.WAKE_DETECTED && !beforeDeadline(deadline) -> ProbeResult.WAKE_TIMEOUT
                else -> result
            }
            // No PCM, no text and no counters leave the run.
            deliver.execute { report(ProbeCompletion(final, owned.released, ProbeCounters())) }
        }
    }

    /** False also when the clock fails, so a doubt is never a detection. */
    private fun beforeDeadline(deadline: Long): Boolean = try {
        device.now() < deadline
    } catch (_: RuntimeException) {
        false
    }

    private fun listen(
        handle: BackgroundMicRunner.Handle,
        owned: Owned,
        deadline: Long,
        listening: (() -> Unit)?
    ): ProbeResult {
        val port = recognition ?: return ProbeResult.WAKE_UNAVAILABLE
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        device.preflight()?.let { return it.result }
        handle.active()
        if (device.now() >= deadline) return ProbeResult.WAKE_TIMEOUT
        // The recognizer opens before the microphone. A deadline inside the preparation counts as a cancel.
        val session = when (val opening = port.open { handle.stopped != null || device.now() >= deadline }) {
            is WakeOpening.Refused -> {
                if (opening.release != SpeechRelease.CONFIRMED) owned.released = false
                handle.active()
                return if (opening.reason == WakeRefusal.CANCELLED && device.now() >= deadline) {
                    ProbeResult.WAKE_TIMEOUT
                } else {
                    ProbeResult.WAKE_UNAVAILABLE
                }
            }
            is WakeOpening.Ready -> opening.session.also { session ->
                // Released last: after the recorder stop and the recorder release.
                owned.add(Release { check(session.release() == SpeechRelease.CONFIRMED) })
            }
        }
        handle.active()
        if (device.now() >= deadline) return ProbeResult.WAKE_TIMEOUT
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        device.preflight()?.let { return it.result }
        handle.active()
        val input = device.wakeMicrophone() ?: return ProbeResult.WAKE_UNAVAILABLE
        owned.add(Release(input::release))
        if (!input.ready) return ProbeResult.WAKE_UNAVAILABLE
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        // Strict: the recorder creation can block. A mute or a screen off during it starts no recording.
        if (strict) device.preflight()?.let { return it.result }
        handle.active()
        // A slow open must not start a recording after the deadline.
        if (device.now() >= deadline) return ProbeResult.WAKE_TIMEOUT
        owned.add(Release(input::stop))
        // Strict: the first-health window starts before the start call, so a slow start uses it up.
        val begin = device.now()
        if (!input.start()) return ProbeResult.WAKE_UNAVAILABLE
        handle.active()
        val admitted = if (strict) firstHealth(handle, input, deadline, begin) else settle(handle, input, deadline)
        admitted?.let { return it }
        if (listening != null) deliver.execute { if (handle.stopped == null) listening() }
        val scratch = ShortArray(WakeFormat.MAX_CHUNK)
        var lastFrame = device.now()
        try {
            while (true) {
                if (device.now() >= deadline) return ProbeResult.WAKE_TIMEOUT
                if (!device.permitted()) return ProbeResult.MIC_PERMISSION
                input.issue()?.let { return it.result }
                handle.active()
                val read = input.read(scratch)
                if (read < 0 || read > scratch.size) return ProbeResult.ERROR
                if (read == 0) {
                    if (device.now() - lastFrame >= noFramesMillis) return ProbeResult.NO_FRAMES
                } else {
                    lastFrame = device.now()
                    var signal = false
                    for (i in 0 until read) {
                        if (scratch[i] != 0.toShort()) {
                            signal = true
                            break
                        }
                    }
                    if (!signal) {
                        scratch.fill(0)
                        // Zeros alone never name a cause. Only a platform report names a mute or a silenced client.
                        return input.issue()?.result ?: ProbeResult.ZERO_PCM_UNKNOWN
                    }
                    // Strict: a healthy poll after the read confirms the chunk before the recognizer sees it.
                    // The finally block below clears the scratch on each of these exits.
                    if (strict) confirmChunk(handle, input, deadline)?.let { return it }
                    handle.active()
                    val outcome = try {
                        session.accept(scratch, read)
                    } finally {
                        // The port borrowed the chunk until it returned.
                        scratch.fill(0)
                    }
                    when (outcome) {
                        WakeOutcome.NO_MATCH -> Unit
                        WakeOutcome.FAILURE -> return ProbeResult.WAKE_UNAVAILABLE
                        WakeOutcome.WAKE -> return candidate(handle, input, deadline)
                    }
                }
                if (!handle.pause(pollMillis)) throw Cancelled()
            }
        } finally {
            scratch.fill(0)
        }
    }

    /**
     * Waits at most [settleMillis] for a recording health that is fully known. Reads no PCM. Returns null when
     * the health is known and good, or the result that ends the run.
     */
    private fun settle(handle: BackgroundMicRunner.Handle, input: ProbeMicrophone, deadline: Long): ProbeResult? {
        val until = device.now() + settleMillis
        while (true) {
            val issue = input.issue() ?: return null
            if (issue != RecordingIssue.UNKNOWN || device.now() >= until) return issue.result
            if (device.now() >= deadline) return ProbeResult.WAKE_TIMEOUT
            if (!handle.pause(pollMillis)) throw Cancelled()
        }
    }

    /**
     * [strict] only. One health poll immediately after the start: it must be known and good, and it must return
     * before [firstHealthMillis] after [begin]. Reads no PCM and never waits. Returns null to admit the first read.
     */
    private fun firstHealth(
        handle: BackgroundMicRunner.Handle,
        input: ProbeMicrophone,
        deadline: Long,
        begin: Long
    ): ProbeResult? {
        val firstBy = begin + firstHealthMillis
        if (device.now() >= firstBy) return ProbeResult.UNKNOWN_STATE
        val issue = input.issue()
        handle.active()
        // A permission loss counts first, also when the health call found an issue.
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        // Also the first UNKNOWN: no wait for a later healthy answer.
        if (issue != null) return issue.result
        val now = device.now()
        // A late healthy answer admits no read.
        if (now >= firstBy) return ProbeResult.UNKNOWN_STATE
        if (now >= deadline) return ProbeResult.WAKE_TIMEOUT
        return null
    }

    /** [strict] only. The poll after a read. Returns null only if the chunk may go to the recognizer. */
    private fun confirmChunk(handle: BackgroundMicRunner.Handle, input: ProbeMicrophone, deadline: Long): ProbeResult? {
        val issue = input.issue()
        handle.active()
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        if (issue != null) return issue.result
        if (device.now() >= deadline) return ProbeResult.WAKE_TIMEOUT
        return null
    }

    /** A wake candidate. Every stop condition is checked again before the release; the caller checks the cancel after it. */
    private fun candidate(handle: BackgroundMicRunner.Handle, input: ProbeMicrophone, deadline: Long): ProbeResult {
        if (device.now() >= deadline) return ProbeResult.WAKE_TIMEOUT
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        input.issue()?.let { return it.result }
        handle.active()
        return ProbeResult.WAKE_DETECTED
    }

    companion object {
        /** The longest time after the recorder start in which an unknown route or configuration is not yet a failure. */
        const val HEALTH_SETTLE_MILLIS = 500L
    }
}
