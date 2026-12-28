package local.yajarvis.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A platform condition that ends a background capture at once. There is no resume after it. */
enum class RecordingIssue(val result: ProbeResult) {
    /** The platform reports the microphone as muted. */
    MUTED(ProbeResult.MUTED),
    /** The platform silences this client: it delivers zeros or nothing. */
    SILENCED(ProbeResult.SILENCED),
    /** The input route changed during the capture. Checked only when the platform reports a route. */
    ROUTE_CHANGED(ProbeResult.ROUTE_CHANGED),
    SCREEN_OFF(ProbeResult.SCREEN_OFF),
    /**
     * Only the strict recorder of the wake test reports it: the platform gives no routed device or no active
     * recording configuration, so the health is not known. The probe recorder never reports it.
     */
    UNKNOWN(ProbeResult.UNKNOWN_STATE)
}

/** One recorder of the probe: MIC source, mono, PCM16, 16 kHz. Every call may block; only the worker calls it. */
interface ProbeMicrophone {
    val ready: Boolean
    fun start(): Boolean
    /** Non-blocking read into [buffer]. Returns the sample count, 0 if no frame is ready, or a negative error. */
    fun read(buffer: ShortArray): Int
    /** Null while the recording is healthy. Called before every read. */
    fun issue(): RecordingIssue?
    fun stop()
    fun release()
}

/** Platform calls of the probe. There is intentionally no audio focus, playback, speech or network here. */
interface ProbeDevice {
    fun permitted(): Boolean
    /** A platform condition that forbids a capture now (screen off, system mute), or null. Checked before the open. */
    fun preflight(): RecordingIssue?
    /** Returns null if the platform reports no usable buffer size. */
    fun microphone(): ProbeMicrophone?
    /**
     * The strict recorder of the wake test, with the same format as [microphone]. Its [ProbeMicrophone.issue]
     * reports [RecordingIssue.UNKNOWN] for an unknown route or recording configuration. Null: no wake test.
     */
    fun wakeMicrophone(): ProbeMicrophone? = null
    /** Monotonic milliseconds. */
    fun now(): Long
}

/**
 * Aggregate counters of one capture. Bounded, no content, no time series.
 * [backgroundSamples] and [backgroundMillis] count only the reads after a user exit and before the return.
 */
data class ProbeCounters(
    val chunks: Int = 0,
    val samples: Long = 0,
    val emptyReads: Int = 0,
    val backgroundSamples: Long = 0,
    val backgroundMillis: Long = 0
)

/** The single report of one capture after every release attempt. */
class ProbeCompletion(val result: ProbeResult, val released: Boolean, val counters: ProbeCounters) {
    override fun toString() = "ProbeCompletion($result, released=$released, $counters)"
}

/**
 * Runs the capture stage of the background probe on the shared, serial [worker] of the process,
 * under the shared [gate]. The caller holds the admission of [gate] before [start].
 *
 * The run reads at most [SCRATCH_SAMPLES] samples per call into one scratch buffer. It keeps
 * only [ProbeCounters]. The scratch is zero-filled after each chunk and on every exit path. PCM never
 * leaves the worker. The run ends at the first nonempty all-zero chunk ([ProbeResult.ZERO_PCM_UNKNOWN]:
 * the cause is unknown, it is not a proof of a physical mute), after [noFramesMillis] without frames,
 * at the first [RecordingIssue], at a permission loss, at a cancel, or at the deadline. Only the run itself
 * reports [ProbeResult.COMPLETED]: it reached the deadline with at least one chunk. A cancel names the result
 * only when the run ended because of it. [preflight][ProbeDevice.preflight] runs before the recorder opens.
 *
 * Every release step runs on the worker, also after a failed step. An unconfirmed release closes [gate].
 */
class BackgroundMicRunner(
    private val device: ProbeDevice,
    private val worker: Executor,
    private val deliver: Executor,
    private val gate: ReleaseGate,
    private val pollMillis: Long = 15,
    private val noFramesMillis: Long = NO_FRAMES_MILLIS
) {
    /** The control of one capture. [cancel] never blocks and never touches a resource. */
    class Handle internal constructor() {
        private val stop = AtomicReference<ProbeResult?>(null)
        private val wake = CountDownLatch(1)
        private val outcome = AtomicReference<Boolean?>(null)
        private val away = AtomicBoolean(false)

        /** The reason of the first cancel, or null. */
        val stopped: ProbeResult? get() = stop.get()

        /** True only after every release step ran and each one succeeded. Safe to read on any thread. */
        val releaseConfirmed: Boolean get() = outcome.get() == true

        /** True after every release step ran, with or without success. The report follows. */
        val settled: Boolean get() = outcome.get() != null

        fun cancel(reason: ProbeResult) {
            if (stop.compareAndSet(null, reason)) wake.countDown()
        }

        /** The owner is away after a user exit ([away] true) or visible again. Never blocks. */
        fun background(away: Boolean) = this.away.set(away)

        internal val inBackground: Boolean get() = away.get()

        internal fun pause(millis: Long) = !wake.await(millis, TimeUnit.MILLISECONDS)

        internal fun settle(released: Boolean) = outcome.set(released)

        internal fun ensureActive() {
            if (stop.get() != null) throw Cancelled()
        }
    }

    private class Cancelled : RuntimeException()

    private class Counter {
        var chunks = 0
        var samples = 0L
        var empty = 0
        var backgroundSamples = 0L
        var backgroundMillis = 0L
        /** The start of the current background interval, or null in the foreground. */
        private var since: Long? = null

        fun chunk(count: Int, background: Boolean) {
            if (chunks < Int.MAX_VALUE) chunks++
            samples = add(samples, count.toLong())
            if (background) backgroundSamples = add(backgroundSamples, count.toLong())
        }

        fun empty() {
            if (empty < Int.MAX_VALUE) empty++
        }

        /** Opens or closes the background interval at the monotonic [now]. */
        fun mark(now: Long, background: Boolean) {
            val start = since
            if (background && start == null) {
                since = now
            } else if (!background && start != null) {
                backgroundMillis = add(backgroundMillis, (now - start).coerceAtLeast(0))
                since = null
            }
        }

        fun snapshot() = ProbeCounters(chunks, samples, empty, backgroundSamples, backgroundMillis)

        private fun add(total: Long, value: Long) = if (total <= Long.MAX_VALUE - value) total + value else Long.MAX_VALUE
    }

    /** Starts one capture that ends no later than the monotonic [deadline]. [report] runs once on [deliver]. */
    fun start(deadline: Long, report: (ProbeCompletion) -> Unit): Handle {
        val handle = Handle()
        try {
            worker.execute { execute(handle, deadline, report) }
        } catch (_: Throwable) {
            // A worker that refuses the task must not keep the admission.
            gate.withdraw()
            handle.settle(true)
            deliver.execute { report(ProbeCompletion(ProbeResult.ERROR, true, ProbeCounters())) }
        }
        return handle
    }

    private fun execute(handle: Handle, deadline: Long, report: (ProbeCompletion) -> Unit) {
        if (!gate.enter()) {
            gate.withdraw()
            handle.settle(true)
            val refused = if (gate.closed) ProbeResult.RELEASE_FAILED else ProbeResult.BUSY
            deliver.execute { report(ProbeCompletion(refused, true, ProbeCounters())) }
            return
        }
        val owned = Owned()
        val counter = Counter()
        var result = ProbeResult.ERROR
        var cancelled = false
        try {
            result = try {
                capture(handle, owned, deadline, counter)
            } catch (_: Cancelled) {
                cancelled = true
                ProbeResult.STOPPED
            } catch (_: SecurityException) {
                ProbeResult.MIC_PERMISSION
            } catch (_: RuntimeException) {
                ProbeResult.ERROR
            }
        } finally {
            owned.releaseTo(0)
            // The watchdog reads this value; set it before the gate opens.
            handle.settle(owned.released)
            gate.exit(owned.released)
            // A cancel names the result only when the run ended because of it. A run that ended by itself
            // keeps its own result, also when a cancel arrived late.
            val final = if (cancelled) handle.stopped ?: ProbeResult.STOPPED else result
            val completion = ProbeCompletion(final, owned.released, counter.snapshot())
            deliver.execute { report(completion) }
        }
    }

    private fun capture(handle: Handle, owned: Owned, deadline: Long, counter: Counter): ProbeResult {
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        // A screen off or a system mute ends the run before any recorder exists.
        device.preflight()?.let { return it.result }
        handle.ensureActive()
        if (device.now() >= deadline) return ProbeResult.OVERRUN
        val input = device.microphone() ?: return ProbeResult.ERROR
        owned.add(Release(input::release))
        if (!input.ready) return ProbeResult.ERROR
        if (!device.permitted()) return ProbeResult.MIC_PERMISSION
        handle.ensureActive()
        // A slow open must not start a recording after the deadline.
        if (device.now() >= deadline) return ProbeResult.OVERRUN
        owned.add(Release(input::stop))
        if (!input.start()) return ProbeResult.ERROR
        handle.ensureActive()
        val scratch = ShortArray(SCRATCH_SAMPLES)
        var lastFrame = device.now()
        try {
            while (true) {
                val now = device.now()
                // One snapshot per pass: a chunk counts as background only if the owner was away before the read.
                val background = handle.inBackground
                counter.mark(now, background)
                // Only the worker reports a completion, and only with frames.
                if (now >= deadline) return if (counter.chunks > 0) ProbeResult.COMPLETED else ProbeResult.NO_FRAMES
                if (!device.permitted()) return ProbeResult.MIC_PERMISSION
                input.issue()?.let { return it.result }
                handle.ensureActive()
                val read = input.read(scratch)
                if (read < 0 || read > scratch.size) return ProbeResult.ERROR
                if (read == 0) {
                    counter.empty()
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
                    counter.chunk(read, background)
                    scratch.fill(0)
                    // Zeros alone never name a cause. Only a platform report names a mute or a silenced client.
                    if (!signal) return input.issue()?.result ?: ProbeResult.ZERO_PCM_UNKNOWN
                }
                if (!handle.pause(pollMillis)) throw Cancelled()
            }
        } finally {
            counter.mark(device.now(), false)
            scratch.fill(0)
        }
    }

    companion object {
        /** The maximum samples of one read. */
        const val SCRATCH_SAMPLES = 1024

        /** A capture without any frame for this time ends with [ProbeResult.NO_FRAMES]. */
        const val NO_FRAMES_MILLIS = 1000L

        /** The fixed platform buffer of the probe recorder, in bytes: 128 ms of PCM16 mono at 16 kHz. */
        const val PLATFORM_BUFFER_BYTES = 4096

        /**
         * The platform buffer size for the probe recorder. It is never larger than max([minimum], 4096), and
         * it is not the one-second buffer of the foreground recorder.
         */
        fun platformBufferBytes(minimum: Int): Int {
            require(minimum > 0)
            return maxOf(minimum, PLATFORM_BUFFER_BYTES)
        }
    }
}
