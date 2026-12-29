package local.yajarvis.voice

import local.yajarvis.session.Release

/**
 * The bounded PCM contract of a local voice reply (YJ-138). It is independent of the backend: a verified phrase bank
 * and a future source-built native engine fill the same [ReplyPcmSink] from the same closed [ReplyPayload].
 *
 * The numbers are proposed design limits, not measured platform values: PCM signed 16-bit, mono, 24 000 Hz; at most
 * [MAX_MILLIS] per reply; at most [CHUNK_SAMPLES] per player write. One reply at a time, no queue.
 */
object ReplyAudio {
    const val SAMPLE_RATE = 24_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val MAX_MILLIS = 12_000

    /** 12 seconds at 24 kHz mono: 288 000 samples. */
    const val MAX_SAMPLES = SAMPLE_RATE / 1000 * MAX_MILLIS

    /** 576 000 bytes of PCM16. */
    const val MAX_BYTES = MAX_SAMPLES * (BITS_PER_SAMPLE / 8)

    /** 100 ms. A full reply is exactly 120 chunks. */
    const val CHUNK_SAMPLES = 2_400

    /** The play time of [samples] mono frames, rounded up to the next millisecond. */
    fun millis(samples: Int): Long = (samples.toLong() * 1000 + SAMPLE_RATE - 1) / SAMPLE_RATE
}

/** A PCM layout that a renderer declares. Only [REPLY] is accepted; the runner never converts or relabels PCM. */
data class PcmFormat(val sampleRate: Int, val channels: Int, val bitsPerSample: Int) {
    companion object {
        val REPLY = PcmFormat(ReplyAudio.SAMPLE_RATE, ReplyAudio.CHANNELS, ReplyAudio.BITS_PER_SAMPLE)
    }
}

/** The answer of one [ReplyRenderer.render] call. */
enum class RenderStatus {
    /** The sink holds the complete reply. The runner still validates it. */
    RENDERED,
    /** The backend has no verified audio for this payload, for example a missing phrase segment. Nothing plays. */
    UNSUPPORTED,
    FAILED,
    /** The render saw the cancellation flag. Valid only after a cancellation of the run. */
    CANCELLED
}

/**
 * The PCM buffer of one reply. The runner owns it: it creates one per run, gives it to the renderer only for the
 * duration of [ReplyRenderer.render], and zero-fills it on every exit. A renderer must not keep it.
 *
 * Bounds: a write that does not fit in the remaining capacity, or that has an invalid range, refuses the whole
 * reply. Nothing is truncated: after a refusal every later write is refused too, and the reply never plays. After
 * the render call returns the sink is sealed, so a late write from a kept reference is refused.
 *
 * Thread-safe. [toString] shows no samples.
 */
class ReplyPcmSink internal constructor(private val capacity: Int = ReplyAudio.MAX_SAMPLES) {
    init {
        require(capacity in 1..ReplyAudio.MAX_SAMPLES)
    }

    private val lock = Any()
    private val pcm = ShortArray(capacity)
    private var size = 0
    private var refused = false
    private var sealed = false

    /**
     * Appends [count] samples of [samples] from [offset]. Returns false and copies nothing if the sink is sealed, the
     * reply is already refused, the range is invalid, or the samples do not fit. Each false refuses the whole reply.
     */
    fun write(samples: ShortArray, offset: Int = 0, count: Int = samples.size - offset): Boolean {
        synchronized(lock) {
            if (sealed || refused) return false
            if (offset < 0 || count < 0 || offset > samples.size - count || count > capacity - size) {
                refused = true
                return false
            }
            samples.copyInto(pcm, size, offset, offset + count)
            size += count
            return true
        }
    }

    /** Ends the render: every later write is refused. */
    internal fun seal() {
        synchronized(lock) { sealed = true }
    }

    /** The frame count of a sealed, accepted, non-empty reply with at least one non-zero sample, or null. */
    internal fun frames(): Int? {
        synchronized(lock) {
            if (!sealed || refused || size == 0) return null
            for (i in 0 until size) if (pcm[i].toInt() != 0) return size
            return null
        }
    }

    /** Copies [count] accepted samples from [from] to the start of [into]. */
    internal fun copy(into: ShortArray, from: Int, count: Int) {
        synchronized(lock) {
            require(sealed && !refused && from >= 0 && count >= 0 && from <= size - count && count <= into.size)
            pcm.copyInto(into, 0, from, from + count)
        }
    }

    /** Seals the sink and zero-fills every sample. */
    internal fun clear() {
        synchronized(lock) {
            sealed = true
            size = 0
            pcm.fill(0)
        }
    }

    /** Test support: true when every sample is zero. */
    internal fun zeroed(): Boolean = synchronized(lock) { pcm.all { it.toInt() == 0 } }

    override fun toString() = "ReplyPcmSink"
}

/**
 * The backend port: a phrase bank, or later a source-built engine. [ReplyAudioRunner] calls it only on the shared
 * audio worker, under the process-wide release gate. It takes no text, only a closed [ReplyPayload].
 */
interface ReplyAudioBackend {
    /**
     * Creates one renderer for one run. Returns null if the backend is not available and the adapter confirmed that
     * no part of an instance remains. Throws if the adapter cannot confirm that; the run then closes the release gate
     * for the process. Must not download, install or open a settings screen.
     */
    fun open(): ReplyRenderer?
}

/** One renderer instance. Valid between a successful [ReplyAudioBackend.open] and [release]. Every call may block. */
interface ReplyRenderer {
    /** The format of the PCM that [render] writes. Anything other than [PcmFormat.REPLY] is refused before render. */
    val format: PcmFormat

    /**
     * Writes the complete reply for [payload] into [sink], then returns. The sink is borrowed for this call only.
     * [cancelled] turns true when the run is cancelled; a long render should read it and return [RenderStatus.CANCELLED].
     * Must not throw: a throw leaves the native state unknown and closes the release gate.
     */
    fun render(payload: ReplyPayload, sink: ReplyPcmSink, cancelled: () -> Boolean): RenderStatus

    /**
     * Ends this instance. Throws if the release is not confirmed. A return after the release budget
     * ([ReplyAudioRunner.RELEASE_MILLIS] from the start of the release) is not a confirmed release either: the run
     * plays nothing and closes the release gate.
     */
    fun release()
}

/**
 * Player callbacks. They may run on any thread, early, late, more than once or never. The runner creates a new
 * object for each player, so a callback of an earlier player never reaches a later run.
 *
 * Terminal order: the first terminal event of a run wins, and only one wins. The terminal events are a Stop, a focus
 * loss, the watchdog and a counted [completed]. A completion after a Stop or a focus loss never gives
 * [ReplyAudioResult.COMPLETED].
 */
interface ReplyPlayerEvents {
    /**
     * The player played the last frame: on Android, the notification marker at the end of the data. [frames] is the
     * playback head position at that moment. Counts only after [ReplyPlayer.finish] was called and only with the
     * exact frame count of the reply. It is a success only if the worker sees it before the playback deadline; a
     * completion that the worker sees at or after the deadline is [ReplyAudioResult.TIMEOUT], also inside the
     * watchdog grace.
     */
    fun completed(frames: Int)

    /** The player or its route failed. Counts at any time. */
    fun failed()
}

/** One PCM player for one reply, in [PcmFormat.REPLY]. Every call may block; only the audio worker calls it. */
interface ReplyPlayer {
    /** Starts the playback of streamed data. Returns false if the player did not start. */
    fun play(): Boolean

    /**
     * Writes at most [count] samples of [chunk] from [offset]. Returns the accepted count, which may be smaller
     * (0 is no progress), or a negative error. Must not keep [chunk] after it returns. An accepted sample is not a
     * played sample.
     */
    fun write(chunk: ShortArray, offset: Int, count: Int): Int

    /** No more data follows. The player then reports [ReplyPlayerEvents.completed] after the last frame plays. */
    fun finish(): Boolean

    fun finish(cancelled: () -> Boolean): Boolean = finish()

    fun poll() {}

    /** Stops the playback at once and drops queued data. Throws if the stop is not confirmed. */
    fun stop()

    /** Ends this player. Throws if the release is not confirmed. */
    fun release()
}

/** The platform calls of reply playback. Every call may block; only the audio worker calls them. */
interface ReplyAudioDevice {
    /**
     * Requests transient focus for speech. Returns null if denied and the adapter confirmed that no part of the request
     * remains (no held focus, no registered listener). Throws if the adapter cannot confirm that, for example after a
     * partial acquisition. A throw makes the ownership uncertain: the run reports an unconfirmed release and closes
     * the release gate for the process. [lost] may run on any thread, also after a throw.
     */
    fun focus(lost: () -> Unit): Release?

    /**
     * Creates one player for [frames] mono frames in [PcmFormat.REPLY], with [events] for its callbacks. Returns null
     * if creation failed and no part remains. Throws if that is not confirmed; the run then closes the release gate.
     */
    fun player(frames: Int, events: ReplyPlayerEvents): ReplyPlayer?

    /** A monotonic clock in milliseconds. */
    fun now(): Long
}

/** The single result of one reply request. [end] is the value for [VoiceLoop.replyDone]. */
enum class ReplyAudioResult(val end: ReplyEnd) {
    /** The player reported the end of the last frame. This is not proof that the owner heard it. */
    COMPLETED(ReplyEnd.COMPLETED),
    /** Another audio run of the process owns the shared gate, for example a capture that did not release yet. */
    BUSY(ReplyEnd.BUSY),
    /** The request belongs to an earlier interaction generation. Nothing ran. */
    STALE(ReplyEnd.STOPPED),
    /** The gate is closed: an earlier run of the process could not confirm its release. Nothing ran. */
    BLOCKED(ReplyEnd.FAILED),
    /** No backend, no renderer, no verified audio for the payload, or no player. */
    UNAVAILABLE(ReplyEnd.FAILED),
    /** The renderer gave another format, or empty, silent, oversized or broken PCM. Nothing played. */
    INVALID(ReplyEnd.FAILED),
    NO_FOCUS(ReplyEnd.STOPPED),
    /** A stage passed its budget, or the worker saw no completion before the playback deadline. */
    TIMEOUT(ReplyEnd.FAILED),
    FAILED(ReplyEnd.FAILED),
    /** A cancellation stopped the reply. */
    STOPPED(ReplyEnd.STOPPED),
    /**
     * The worker returned, but the release is not verified: a release step threw or returned after its budget, or an
     * acquisition threw and left the ownership uncertain. Every release step ran and the PCM is zero-filled. The gate
     * is closed for the process.
     */
    RELEASE_FAILED(ReplyEnd.FAILED),
    /**
     * The watchdog ended the run: a platform call did not return before its limit. The worker still blocks, so no
     * release step is known to have run. The runner-owned PCM sink is zero-filled and sealed; the current player
     * chunk (at most [ReplyAudio.CHUNK_SAMPLES]) stays with the blocked call and is zero-filled only if it returns.
     * The gate is closed for the process and stays owned until the worker returns.
     */
    HUNG(ReplyEnd.FAILED)
}

/**
 * The single report of one reply request, after every release step. [released] is false when this run could not
 * confirm its release, and also for [ReplyAudioResult.BLOCKED], because the process then holds an unconfirmed
 * resource. Pass `released` to [VoiceLoop.replyDone] unchanged. No payload, text or PCM.
 */
class ReplyAudioCompletion(val id: Long, val generation: Long, val result: ReplyAudioResult, val released: Boolean) {
    val end: ReplyEnd get() = result.end

    override fun toString() = "ReplyAudioCompletion(id=$id, generation=$generation, $result, released=$released)"
}

/** The synchronous answer of [ReplyAudioRunner.play]. */
enum class ReplyStart {
    /** The run is admitted and queued on the worker. One report follows. */
    STARTED,
    /** Refused at once (stale, busy, blocked or worker refusal). One report follows. */
    REFUSED,
    /** This effect, or an older one, was already used. Nothing runs and no report follows. */
    DUPLICATE
}
