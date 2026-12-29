package local.yajarvis.voice

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import local.yajarvis.session.Release

/**
 * The narrow platform boundary under [ReplyTrackDevice] (YJ-156): one transient speech focus request and one streamed
 * PCM16 mono track at [ReplyAudio.SAMPLE_RATE]. On Android, `AndroidReplyAudio.kt` in `:audio` implements it with
 * AudioManager and AudioTrack. Host tests use a fake; no host test plays audio.
 *
 * Threads: only the serial audio worker calls the methods of this port, of [ReplyFocusRequest] and of [ReplyTrack].
 * The platform delivers the focus listener and [ReplyTrackCallbacks] on its own callback thread (Android: the main
 * looper), never on the worker and never inline in a worker call. [post] queues a task on that same callback thread.
 */
interface ReplyTrackPlatform {
    /** A monotonic clock in milliseconds. */
    fun now(): Long

    /** Sleeps the calling worker thread. Never called on the callback thread. */
    fun sleep(millis: Long)

    /** Queues [task] on the callback thread. Never runs it inline. */
    fun post(task: Runnable)

    /**
     * Builds one transient speech focus request. Nothing is sent yet. The platform calls [lost] on the callback thread
     * for every loss, transient loss or duck of this request.
     */
    fun focusRequest(lost: () -> Unit): ReplyFocusRequest

    /** The platform minimum buffer of the reply format in frames, or a value <= 0 if the format is not supported. */
    fun minBufferFrames(): Int

    /**
     * Creates one stream track with a buffer of [bufferFrames]. Returns null only if the platform refused the
     * parameters before any native track existed. Throws if that is not certain. Registers no listener yet.
     */
    fun track(bufferFrames: Int, callbacks: ReplyTrackCallbacks): ReplyTrack?
}

/** One focus request. Only the worker calls it. */
interface ReplyFocusRequest {
    /** Sends the request. True only for an immediate grant. A delayed grant is not accepted. */
    fun request(): Boolean

    /** Withdraws the request and its listener. True only when the platform confirmed the withdrawal. */
    fun abandon(): Boolean
}

/** Track events. The platform calls them on the callback thread, at any time, also after the release. */
interface ReplyTrackCallbacks {
    /** The notification marker position was reached. */
    fun marker()

    /** The platform reports a routing change of the track. */
    fun routing()
}

/** One platform stream track (Android: AudioTrack in MODE_STREAM). Only the worker calls it. */
interface ReplyTrack {
    val initialized: Boolean

    /** The real buffer capacity that the platform gave, in frames. */
    val capacityFrames: Int

    /** Registers the marker and routing listeners. They deliver to [ReplyTrackCallbacks] on the callback thread. */
    fun listen()

    /** Sets the notification marker at [frames]. True only if the platform accepted it. */
    fun mark(frames: Int): Boolean

    fun play()
    val playing: Boolean

    /** A non-blocking write. Returns the accepted count (0 is no room), or a negative platform error. */
    fun write(samples: ShortArray, offset: Int, count: Int): Int

    /** The playback head position in frames. */
    fun head(): Int

    /** The id of the routed output device, or null while the track has no route. */
    fun route(): Int?

    fun pause()
    fun flush()
    fun stop()
    val stopped: Boolean

    /** Removes the listeners of [listen]. */
    fun detach()
    fun release()
    val released: Boolean
}

/**
 * The [ReplyAudioDevice] of a real stream track (YJ-156), above the narrow [ReplyTrackPlatform]. [ReplyAudioRunner]
 * calls it only on the shared audio worker; this class adds no thread and no queue.
 *
 * Focus: one transient request per run. A loss, transient loss or duck calls `lost` once the platform reports it, and
 * never after the release started or after a failed request. A denied request is withdrawn before null is returned,
 * because a platform can keep a denied request and its listener registered: only a confirmed withdrawal proves that
 * no part remains. A request that throws, or a withdrawal that is not confirmed, throws, so the runner fails closed.
 *
 * Player: one stream track per reply, with a bounded buffer of at least [BUFFER_FRAMES] and at most
 * [MAX_BUFFER_FRAMES] of platform minimum. The notification marker sits at the exact frame count of the reply. Writes
 * are non-blocking and partial; the player never accepts more than the declared frames.
 *
 * [ReplyPlayer.finish] writes a bounded pad of silence (one buffer capacity) after the reply and does not stop the
 * track. Reason: a stream track keeps a short reply below its start threshold, and the last mixer period of any reply,
 * in its buffer until more data or a stop comes. A stop of a PCM stream track pauses the platform callback thread and
 * resets the reported head to zero, so after a stop no marker and no head would prove the end. The pad is silence
 * after the last reply frame; it never counts as reply audio.
 *
 * Completion: only the marker callback, after [ReplyPlayer.finish], with a head read in the same guarded step, gives
 * [ReplyPlayerEvents.completed]. A head of at least the reply frame count (and at most the frames plus the pad that
 * the track accepted) proves that the last reply frame was consumed and reports the exact reply frame count. A smaller
 * head is reported as it is, so the runner refuses it; an impossible head or a failed read reports a failure. Accepted
 * samples never give a completion. A marker before [ReplyPlayer.finish] waits for it.
 *
 * Route: the first known output device is the reference. A later change to another device or to no device reports
 * [ReplyPlayerEvents.failed] once and makes every later write fail: a reply never moves to another output, for example
 * from a headset to the loudspeaker. A track that has no route yet is not a change.
 *
 * Callback safety: callbacks only record events. The worker inspects the route and marker during writes, padding,
 * and runner polling. After stop or release no callback can report completion or touch the track.
 *
 * Stop drops queued data: pause, flush, stop, and the stop must be confirmed. Release detaches the listeners, releases
 * the track and must be confirmed. Every step runs, also after a failed step; a failed or unconfirmed step throws.
 *
 * The buffer limits and the pad bound are proposed values, not measured. Real start latency, the drain of the tail,
 * the marker timing against the acoustic end and the route callbacks of a real device are device gates.
 */
class ReplyTrackDevice(private val platform: ReplyTrackPlatform) : ReplyAudioDevice {

    override fun now(): Long = platform.now()

    override fun focus(lost: () -> Unit): Release? {
        val active = AtomicBoolean(true)
        val request = platform.focusRequest { if (active.get()) lost() }
        val granted = try {
            request.request()
        } catch (failure: Throwable) {
            // A partial request: no proof that the platform holds nothing. Try to withdraw it, then fail closed.
            active.set(false)
            try {
                request.abandon()
            } catch (second: Throwable) {
                failure.addSuppressed(second)
            }
            throw failure
        }
        if (!granted) {
            active.set(false)
            // A denied request can stay registered with its listener. Only a confirmed withdrawal proves that none remains.
            check(request.abandon()) { "denied focus request not withdrawn" }
            return null
        }
        return Release {
            // No loss reaches the run after its release started.
            active.set(false)
            check(request.abandon()) { "focus not abandoned" }
        }
    }

    override fun player(frames: Int, events: ReplyPlayerEvents): ReplyPlayer? {
        require(frames in 1..ReplyAudio.MAX_SAMPLES)
        val minimum = platform.minBufferFrames()
        if (minimum <= 0 || minimum > MAX_BUFFER_FRAMES) return null
        val player = TrackPlayer(platform, frames, events)
        val track = platform.track(maxOf(minimum, BUFFER_FRAMES), player) ?: return null
        // From here a track exists. Only a confirmed release proves that no part of it remains.
        val ready = try {
            player.attach(track)
        } catch (failure: Throwable) {
            if (failure !is RuntimeException) {
                try {
                    player.release()
                } catch (second: Throwable) {
                    failure.addSuppressed(second)
                }
                throw failure
            }
            false
        }
        if (ready) return player
        // Throws if the release is not confirmed; the runner then fails closed.
        player.release()
        return null
    }

    private class TrackPlayer(
        private val platform: ReplyTrackPlatform,
        private val frames: Int,
        private val events: ReplyPlayerEvents
    ) : ReplyPlayer, ReplyTrackCallbacks {
        private val lock = ReentrantLock()

        // Guarded by lock.
        private var track: ReplyTrack? = null
        private var capacity = 0
        private var written = 0
        private var padded = 0
        private var route: Int? = null
        /** A completion or a failure went out, or a stop or release began. No later event goes out. */
        private var ended = false

        // Written under lock; read without it by afterCall.
        @Volatile private var finished = false
        @Volatile private var released = false
        @Volatile private var routeBroken = false

        // Set by a callback, cleared by the guarded check that consumes it.
        @Volatile private var markerPending = false
        @Volatile private var routePending = false

        /** Checks the new track, registers the listeners and sets the marker. False: refuse and release. */
        fun attach(track: ReplyTrack): Boolean = lock.withLock {
            this.track = track
            if (!track.initialized) return false
            val capacity = track.capacityFrames
            if (capacity !in 1..MAX_CAPACITY_FRAMES) return false
            this.capacity = capacity
            track.listen()
            track.mark(frames)
        }

        override fun play(): Boolean {
            try {
                return lock.withLock {
                    val t = track ?: return false
                    if (released || finished || ended) return false
                    t.play()
                    if (!t.playing) return false
                    // The first known route is the reference. Before the platform routes the track it is null.
                    route = try {
                        t.route()
                    } catch (_: RuntimeException) {
                        null
                    }
                    true
                }
            } catch (_: RuntimeException) {
                return false
            } finally {
                afterCall()
            }
        }

        override fun write(chunk: ShortArray, offset: Int, count: Int): Int {
            try {
                return lock.withLock {
                    val t = track ?: return ERROR
                    if (released || finished || ended || routeBroken) return ERROR
                    if (offset < 0 || count < 0 || offset > chunk.size - count || count > frames - written) return ERROR
                    if (count == 0) return 0
                    val accepted = t.write(chunk, offset, count)
                    if (accepted < 0) return accepted
                    if (accepted > count) return ERROR
                    written += accepted
                    accepted
                }
            } finally {
                afterCall()
            }
        }

        override fun finish(): Boolean = finish { false }

        override fun finish(cancelled: () -> Boolean): Boolean {
            lock.withLock {
                if (track == null || released || finished || ended || routeBroken || written != frames) return false
                finished = true
            }
            try {
                return pad(cancelled)
            } finally {
                afterCall()
            }
        }

        /**
         * Writes one buffer capacity of silence after the reply, non-blocking, within twice the buffer duration plus
         * [PAD_SLACK_MILLIS]. Ends early when the marker already ended the reply. False on a write error, a route
         * change, a release, or no room before the bound.
         */
        private fun pad(cancelled: () -> Boolean): Boolean {
            val zeros = ShortArray(minOf(capacity, ReplyAudio.CHUNK_SAMPLES))
            val until = platform.now() + ReplyAudio.millis(capacity) * 2 + PAD_SLACK_MILLIS
            while (true) {
                if (cancelled()) return false
                poll()
                if (cancelled()) return false
                val accepted = lock.withLock {
                    val t = track ?: return false
                    if (released || routeBroken) return false
                    if (ended || padded >= capacity) return true
                    val request = minOf(zeros.size, capacity - padded)
                    val n = t.write(zeros, 0, request)
                    if (n < 0 || n > request) return false
                    padded += n
                    if (padded >= capacity) return true
                    n
                }
                afterCall()
                if (platform.now() >= until) return false
                if (accepted == 0) {
                    if (cancelled()) return false
                    platform.sleep(PAD_POLL_MILLIS)
                }
            }
        }

        override fun stop() {
            lock.withLock {
                val t = checkNotNull(track)
                check(!released) { "reply track already released" }
                // A completion after a stop never goes out.
                ended = true
                runAll(t::pause, t::flush, t::stop)
                check(t.stopped) { "reply track not stopped" }
            }
        }

        override fun release() {
            lock.withLock {
                val t = track ?: return
                if (released) return
                // Set first: from here no callback touches the track, also if a step below throws.
                released = true
                ended = true
                runAll(t::detach, t::release)
                check(t.released) { "reply track not released" }
            }
        }

        override fun marker() {
            markerPending = true
        }

        override fun routing() {
            routePending = true
        }

        private fun afterCall() = poll()

        override fun poll() {
            var report: Int? = null
            lock.withLock {
                val t = track ?: return
                if (released || ended) return
                run {
                    routePending = false
                    val current = try {
                        t.route()
                    } catch (_: RuntimeException) {
                        routeBroken = true
                        null
                    }
                    val first = route
                    if (first == null && !routeBroken) route = current
                    else if (first != null && current != first) routeBroken = true
                    if (routeBroken) {
                        ended = true
                        report = FAIL
                        return@run
                    }
                    if (!finished || !markerPending) return@run
                    val head = try { t.head() } catch (_: RuntimeException) { -1 }
                    if (routePending) return@run
                    markerPending = false
                    ended = true
                    report = when {
                        head < 0 -> FAIL
                        head < frames -> head
                        head <= frames + padded -> frames
                        else -> FAIL
                    }
                }
            }
            report?.let { if (it == FAIL) events.failed() else events.completed(it) }
        }

        /** Runs every step, also after a failed step, then throws the first failure. */
        private fun runAll(vararg steps: () -> Unit) {
            var failure: Throwable? = null
            for (step in steps) {
                try {
                    step()
                } catch (e: Throwable) {
                    val first = failure
                    if (first == null) failure = e else first.addSuppressed(e)
                }
            }
            failure?.let { throw it }
        }
    }

    companion object {
        /** The requested buffer: 200 ms. A larger platform minimum replaces it. Proposed, not measured. */
        const val BUFFER_FRAMES = 4_800

        /** The largest accepted platform minimum: 500 ms. A larger minimum gives no player. Proposed, not measured. */
        const val MAX_BUFFER_FRAMES = 12_000

        /** The largest accepted real capacity: 1 s. It bounds the silence pad and its wait. Proposed, not measured. */
        const val MAX_CAPACITY_FRAMES = 24_000

        /** The wait between two pad writes that found no room. */
        const val PAD_POLL_MILLIS = 10L

        /** Added to twice the buffer duration for the bound of the pad. */
        const val PAD_SLACK_MILLIS = 100L

        /** The write answer for a refusal of this player. Equal to the Android AudioTrack.ERROR value. */
        const val ERROR = -1

        private const val FAIL = -1
    }
}
