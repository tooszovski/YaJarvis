package local.yajarvis.voice

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.session.Owned
import local.yajarvis.session.Release
import local.yajarvis.session.ReleaseGate

/**
 * Plays one local reply (YJ-138, YJ-146): a closed [ReplyPayload] goes to the [backend], the bounded PCM goes to one
 * player. The runner owns every resource it acquires and releases it on [worker] before it reports.
 *
 * Shared resources: [worker] is the serial audio worker of the process and [gate] the process-wide
 * [ReleaseGate], the same objects that `AudioRunner` and the background probe use. A reply therefore never overlaps
 * a capture: while a capture run holds the gate, from its admission until the end of its release (the recorder stop
 * and release, then the focus), [play] gets [ReplyAudioResult.BUSY]. Nothing is queued or retried.
 *
 * One request: [play] takes one [VoiceEffect.Play] with the current interaction generation. An effect with an id that
 * is not newer than the last used id returns [ReplyStart.DUPLICATE]: it runs nothing and never reports. Every other
 * request reports exactly once through [deliver]. Create one runner per [VoiceLoop], because the ids of a loop are
 * its own serial. Call [play] and [cancel] on the thread of [deliver] (the main thread).
 *
 * Stages, each one bounded:
 * 1. Open one renderer within [openMillis], check its format, render into a runner-owned [ReplyPcmSink] within
 *    [renderMillis], and seal the sink. Then release the renderer under its own budget of [releaseMillis]. Audio
 *    output starts only after a verified renderer release. An invalid, oversized, silent or empty reply is refused
 *    whole; nothing is truncated.
 * 2. Request focus, create one player, start it, and write the PCM in chunks of at most
 *    [ReplyAudio.CHUNK_SAMPLES]. A partial write continues with the rest of the chunk; no progress until the
 *    deadline is a timeout. The deadline is the PCM duration plus [playSlackMillis]. It is read after each blocking
 *    call: after the focus, after the player creation, before each write and after the last write.
 * 3. Before [ReplyPlayer.finish], read the cancellation and the deadline again. Then wait for
 *    [ReplyPlayerEvents.completed] with the exact frame count. Accepted buffers are not the end. A completion that
 *    comes before [ReplyPlayer.finish] does not count.
 * 4. Release under its own budget of [releaseMillis]: stop the player, release it, abandon the focus. Every step runs,
 *    also after a failed step.
 *
 * Terminal order: one atomic value per run holds its first terminal event: a Stop ([cancel]), a focus loss, the
 * watchdog, or a counted completion. The first event wins; every later event changes nothing. So a Stop or a focus
 * loss before the completion excludes [ReplyAudioResult.COMPLETED] and therefore the follow-up of [VoiceLoop]. A
 * completion is a success only if the worker reads it and then reads a clock value before the playback deadline. A
 * completion that the worker sees at or after the deadline is [ReplyAudioResult.TIMEOUT], also inside the watchdog
 * grace.
 *
 * Start and cancel ordering: immediately before each acquiring platform call (renderer, focus, player, playback
 * start, each write, finish) the run reads its terminal value. A cancellation after the read takes effect when the
 * call returns. A focus loss cancels; a later gain resumes nothing. A cancelled or ended run never starts again: there
 * is no retry path, and the callbacks of one player go to an object of that run only.
 *
 * Ownership: an acquisition that throws ([ReplyAudioBackend.open], [ReplyAudioDevice.focus],
 * [ReplyAudioDevice.player], [ReplyRenderer.render]) gives no proof that no partial resource remains. The run then
 * reports [ReplyAudioResult.RELEASE_FAILED] with `released = false` and closes [gate]. Only a null answer is proof that
 * nothing was acquired.
 *
 * Release verification: a release is verified only if every step returned without a throw before its release limit
 * on the [ReplyAudioDevice.now] clock and the watchdog did not end the run first. A step that returns late is not
 * verified, also when the watchdog did not run yet.
 *
 * PCM ownership: the sink and the chunk buffer belong to the run. The chunk is zero-filled after each chunk; both are
 * zero-filled on every path where the worker returns. No PCM, payload or text leaves the worker. Nothing is stored.
 *
 * Watchdog: the independent [watchdog] covers a platform call that does not return. Each stage moves its limit to
 * the stage deadline plus [releaseMillis]; each release moves it to now plus [releaseMillis]. When the limit passes
 * and the worker did not settle, the watchdog ends the run, closes [gate] for the process, zero-fills the sink and
 * reports [ReplyAudioResult.HUNG] with an unconfirmed release. HUNG differs from RELEASE_FAILED: the worker did not
 * return, so no release step is known to have run. The gate stays owned until the worker returns. Without a watchdog
 * the run fails closed and touches nothing. An unconfirmed release closes [gate] in every case.
 *
 * The budgets are proposed limits ([OPEN_MILLIS], [RENDER_MILLIS], [PLAY_SLACK_MILLIS], [RELEASE_MILLIS]), not
 * measured values. A stop of a real player and the real end of sound are device gates.
 */
class ReplyAudioRunner(
    private val device: ReplyAudioDevice,
    private val backend: ReplyAudioBackend?,
    private val worker: Executor,
    private val deliver: Executor,
    private val gate: ReleaseGate,
    /** Runs the task once after the delay on a thread that is not the main thread and not the worker. */
    private val watchdog: ((Long, Runnable) -> AutoCloseable)?,
    private val pollMillis: Long = 15,
    private val openMillis: Long = OPEN_MILLIS,
    private val renderMillis: Long = RENDER_MILLIS,
    private val playSlackMillis: Long = PLAY_SLACK_MILLIS,
    private val releaseMillis: Long = RELEASE_MILLIS
) {
    init {
        require(pollMillis > 0 && openMillis > 0 && renderMillis > 0 && playSlackMillis >= 0 && releaseMillis > 0)
    }

    private class Run(val request: ReplyRequest, val report: (ReplyAudioCompletion) -> Unit) {
        /**
         * The first terminal event: a cancellation reason ([ReplyAudioResult.STOPPED], [ReplyAudioResult.NO_FOCUS],
         * [ReplyAudioResult.HUNG]) or [ReplyAudioResult.COMPLETED]. Set once; a later event changes nothing.
         */
        private val end = AtomicReference<ReplyAudioResult?>(null)
        private val wake = CountDownLatch(1)
        val reported = AtomicBoolean(false)
        /** Set once by the worker after its release, or by the watchdog when the limit passed first. */
        val settled = AtomicBoolean(false)
        /** The watchdog limit on the clock of the device. The worker moves it at each stage. */
        @Volatile var limit = 0L
        @Volatile var alarm: AutoCloseable? = null
        /** The runner-owned PCM of this run. The watchdog zero-fills it when it ends a hung run. */
        @Volatile var sink: ReplyPcmSink? = null

        /** The cancellation that won the terminal order, or null. */
        val stopped: ReplyAudioResult? get() = end.get()?.takeIf { it != ReplyAudioResult.COMPLETED }

        /** True if a counted completion won the terminal order. */
        val completed: Boolean get() = end.get() == ReplyAudioResult.COMPLETED

        val cancelled: () -> Boolean = { stopped != null }

        fun cancel(why: ReplyAudioResult) = decide(why)

        fun complete() = decide(ReplyAudioResult.COMPLETED)

        private fun decide(what: ReplyAudioResult) {
            if (end.compareAndSet(null, what)) wake.countDown()
        }

        /** Waits up to [millis]. Returns at once after the terminal event. */
        fun pause(millis: Long) {
            wake.await(millis, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Records the callbacks of one player for one run. A later player gets a new object. The first end counts: a
     * failure, a wrong frame count, or the exact frame count after [arm]. Only the exact count goes to [Run.complete],
     * where it competes with the cancellations of the run.
     */
    private class PlayerSignals(private val run: Run, private val frames: Int) : ReplyPlayerEvents {
        private val lock = Any()
        private var armed = false
        private var ended = false

        /** True after a failure or a completion with a wrong frame count. */
        @Volatile var broken = false
            private set

        /** Called immediately before [ReplyPlayer.finish]. A completion before it does not count. */
        fun arm() {
            synchronized(lock) { armed = true }
        }

        override fun completed(frames: Int) {
            synchronized(lock) {
                if (!armed || ended) return
                ended = true
                if (frames == this.frames) run.complete() else broken = true
            }
        }

        override fun failed() {
            synchronized(lock) {
                if (ended) return
                ended = true
                broken = true
            }
        }
    }

    private class Cancelled : RuntimeException()

    private var current: Run? = null
    private var consumed = Long.MIN_VALUE

    /**
     * Starts the playback of [effect] if its generation equals [generation], the current generation of the loop. The
     * effect is used up at this call. [report] gets the single [ReplyAudioCompletion] on [deliver], unless the answer
     * is [ReplyStart.DUPLICATE].
     */
    fun play(effect: VoiceEffect.Play, generation: Long, report: (ReplyAudioCompletion) -> Unit): ReplyStart {
        val request = effect.request
        if (request.id <= consumed) return ReplyStart.DUPLICATE
        consumed = request.id
        val run = Run(request, report)
        if (request.generation != generation) {
            publish(run, ReplyAudioResult.STALE, true)
            return ReplyStart.REFUSED
        }
        when (gate.admit()) {
            ReleaseGate.Admission.CLOSED -> {
                publish(run, ReplyAudioResult.BLOCKED, false)
                return ReplyStart.REFUSED
            }
            ReleaseGate.Admission.BUSY -> {
                publish(run, ReplyAudioResult.BUSY, true)
                return ReplyStart.REFUSED
            }
            ReleaseGate.Admission.ADMITTED -> Unit
        }
        current = run
        try {
            worker.execute { execute(run) }
        } catch (_: Throwable) {
            // A worker that refuses the task in any way must not keep the admission.
            gate.withdraw()
            current = null
            publish(run, ReplyAudioResult.FAILED, true)
            return ReplyStart.REFUSED
        }
        return ReplyStart.STARTED
    }

    /** [VoiceEffect.CancelReply]: cancels the active run only if its id is [id]. Never blocks, touches no resource. */
    fun cancel(id: Long) {
        val run = current ?: return
        if (run.request.id == id) run.cancel(ReplyAudioResult.STOPPED)
    }

    /** A lifecycle stop (Home, Back, Activity end): cancels the active run. Never blocks, touches no resource. */
    fun cancel() {
        current?.cancel(ReplyAudioResult.STOPPED)
    }

    /** Reports once, on [deliver]. */
    private fun publish(run: Run, result: ReplyAudioResult, released: Boolean) {
        if (!run.reported.compareAndSet(false, true)) return
        val completion = ReplyAudioCompletion(run.request.id, run.request.generation, result, released)
        deliver.execute {
            if (current === run) current = null
            run.report(completion)
        }
    }

    private fun execute(run: Run) {
        // A run admitted before the gate closed is refused here and touches no resource.
        if (!gate.enter()) {
            gate.withdraw()
            val closed = gate.closed
            return publish(run, if (closed) ReplyAudioResult.BLOCKED else ReplyAudioResult.FAILED, !closed)
        }
        val owned = Owned()
        var sink: ReplyPcmSink? = null
        var result = ReplyAudioResult.FAILED
        try {
            result = try {
                // Allocated inside the guarded block: an allocation failure still exits the gate and reports.
                val pcm = ReplyPcmSink()
                sink = pcm
                run.sink = pcm
                perform(run, owned, pcm)
            } catch (_: Cancelled) {
                ReplyAudioResult.STOPPED
            } catch (_: Throwable) {
                ReplyAudioResult.FAILED
            }
        } finally {
            // No PCM outlives the run, whatever the release finds.
            sink?.clear()
            // Every release step runs under its own budget. A clock or alarm failure never skips a step.
            try {
                releaseWithin(run, owned, 0)
            } catch (_: Throwable) {
                owned.released = false
            }
            // If the watchdog settled the run first, its verdict stands: the worker did not return in time.
            val own = run.settled.compareAndSet(false, true)
            try {
                run.alarm?.close()
            } catch (_: Throwable) {
                // A pending alarm that cannot be cancelled finds the run settled and does nothing.
            }
            val released = owned.released && own
            gate.exit(released)
            publish(run, outcome(run, result, released), released)
        }
    }

    /**
     * The single result of a run whose worker returned. COMPLETED needs both the worker verdict and the terminal
     * order; a cancellation that won the order replaces every other result.
     */
    private fun outcome(run: Run, result: ReplyAudioResult, released: Boolean): ReplyAudioResult {
        if (!released) return ReplyAudioResult.RELEASE_FAILED
        if (result == ReplyAudioResult.COMPLETED && run.completed) return ReplyAudioResult.COMPLETED
        run.stopped?.let { return it }
        // A COMPLETED verdict without the terminal event cannot happen. Fail closed if it does.
        return if (result == ReplyAudioResult.COMPLETED) ReplyAudioResult.FAILED else result
    }

    /** The commitment point. See the class comment. */
    private fun Run.ensureActive() {
        if (stopped != null) throw Cancelled()
    }

    /** Reads the cancellation first, then the clock. Returns [ReplyAudioResult.TIMEOUT] at or after [until], else null. */
    private fun Run.checkpoint(until: Long): ReplyAudioResult? {
        ensureActive()
        return if (device.now() >= until) ReplyAudioResult.TIMEOUT else null
    }

    private fun perform(run: Run, owned: Owned, sink: ReplyPcmSink): ReplyAudioResult {
        val source = backend ?: return ReplyAudioResult.UNAVAILABLE
        // Without the independent watchdog, a hung call could hold the gate without a report. Fail closed.
        val alarm = watchdog ?: return ReplyAudioResult.FAILED
        val openUntil = device.now() + openMillis
        run.limit = openUntil + releaseMillis
        guard(run, alarm)

        // Stage 1: render the complete reply, then release the renderer before any audio output.
        run.ensureActive()
        val renderer = try {
            source.open()
        } catch (_: Throwable) {
            // The adapter could not confirm that no partial instance remains. Fail closed for the process.
            owned.released = false
            return ReplyAudioResult.FAILED
        } ?: return ReplyAudioResult.UNAVAILABLE
        val base = owned.depth
        owned.add(Release(renderer::release))
        if (device.now() >= openUntil) return ReplyAudioResult.TIMEOUT
        val format = try {
            renderer.format
        } catch (_: Throwable) {
            null
        }
        // A format change needs a proven conversion. The runner never relabels PCM.
        if (format != PcmFormat.REPLY) return ReplyAudioResult.INVALID
        val renderUntil = device.now() + renderMillis
        stage(run, alarm, renderUntil + releaseMillis)
        run.ensureActive()
        val status = try {
            renderer.render(run.request.payload, sink, run.cancelled)
        } catch (_: Throwable) {
            // The contract says render never throws. If it does, the native state is unknown.
            owned.released = false
            return ReplyAudioResult.FAILED
        }
        sink.seal()
        // The render budget ends when render returns. The renderer release has its own budget and does not count here.
        val renderLate = device.now() >= renderUntil
        // A late or unconfirmed renderer release plays nothing; the final report is RELEASE_FAILED.
        if (!releaseWithin(run, owned, base)) return ReplyAudioResult.FAILED
        when (status) {
            RenderStatus.RENDERED -> Unit
            RenderStatus.UNSUPPORTED -> return ReplyAudioResult.UNAVAILABLE
            RenderStatus.FAILED -> return ReplyAudioResult.FAILED
            RenderStatus.CANCELLED -> if (run.stopped != null) throw Cancelled() else return ReplyAudioResult.FAILED
        }
        run.ensureActive()
        if (renderLate) return ReplyAudioResult.TIMEOUT
        val frames = sink.frames() ?: return ReplyAudioResult.INVALID

        // Stage 2: focus, one player, chunked writes. The deadline is read after each blocking call.
        val playUntil = device.now() + ReplyAudio.millis(frames) + playSlackMillis
        stage(run, alarm, playUntil + releaseMillis)
        run.ensureActive()
        val focus = try {
            device.focus { run.cancel(ReplyAudioResult.NO_FOCUS) }
        } catch (_: Throwable) {
            // A partial acquisition: no proof that the focus request and its listener are gone. Fail closed.
            owned.released = false
            return ReplyAudioResult.FAILED
        } ?: return ReplyAudioResult.NO_FOCUS
        owned.add(focus)
        run.checkpoint(playUntil)?.let { return it }
        val signals = PlayerSignals(run, frames)
        val player = try {
            device.player(frames, signals)
        } catch (_: Throwable) {
            // The adapter could not confirm that no partial player remains. Fail closed for the process.
            owned.released = false
            return ReplyAudioResult.FAILED
        } ?: return ReplyAudioResult.UNAVAILABLE
        owned.add(Release(player::release))
        run.checkpoint(playUntil)?.let { return it }
        owned.add(Release(player::stop))
        if (!player.play()) return ReplyAudioResult.FAILED
        val chunk = ShortArray(ReplyAudio.CHUNK_SAMPLES)
        try {
            var written = 0
            while (written < frames) {
                val count = minOf(ReplyAudio.CHUNK_SAMPLES, frames - written)
                sink.copy(chunk, written, count)
                var offset = 0
                while (offset < count) {
                    run.checkpoint(playUntil)?.let { return it }
                    player.poll()
                    run.checkpoint(playUntil)?.let { return it }
                    if (signals.broken) return ReplyAudioResult.FAILED
                    val accepted = player.write(chunk, offset, count - offset)
                    if (accepted < 0 || accepted > count - offset) return ReplyAudioResult.FAILED
                    offset += accepted
                    if (accepted == 0) run.pause(pollMillis)
                }
                chunk.fill(0)
                written += count
            }
        } finally {
            chunk.fill(0)
        }

        // Stage 3: only the completion callback of the player ends the reply. The last write may have blocked.
        if (signals.broken) return ReplyAudioResult.FAILED
        run.checkpoint(playUntil)?.let { return it }
        signals.arm()
        if (!player.finish(run.cancelled)) return ReplyAudioResult.FAILED
        while (true) {
            if (run.completed) {
                return if (device.now() < playUntil) ReplyAudioResult.COMPLETED else ReplyAudioResult.TIMEOUT
            }
            run.checkpoint(playUntil)?.let { return it }
            player.poll()
            // The terminal value first, then the clock: the completion came before this clock read.
            if (run.completed) {
                return if (device.now() < playUntil) ReplyAudioResult.COMPLETED else ReplyAudioResult.TIMEOUT
            }
            run.checkpoint(playUntil)?.let { return it }
            if (signals.broken) return ReplyAudioResult.FAILED
            run.pause(pollMillis)
        }
    }

    /**
     * Releases every resource above [depth], newest first, under its own budget: the watchdog first moves to now plus
     * [releaseMillis]. Every step runs, also after a failed step. Returns true only for a verified release: no step
     * threw, and the last step returned before the limit. A late return marks the release unconfirmed, also when the
     * watchdog did not run yet. With nothing to release, returns the earlier verdict.
     */
    private fun releaseWithin(run: Run, owned: Owned, depth: Int): Boolean {
        if (owned.depth <= depth) return owned.released
        val alarm = watchdog
        val until = if (alarm == null || run.alarm == null) null else try {
            (device.now() + releaseMillis).also { stage(run, alarm, it) }
        } catch (_: Throwable) {
            null
        }
        if (until == null) {
            owned.released = false
            if (run.settled.compareAndSet(false, true)) {
                run.cancel(ReplyAudioResult.HUNG)
                gate.fail()
                publish(run, ReplyAudioResult.HUNG, false)
                try {
                    run.sink?.clear()
                } catch (_: Throwable) {
                    // The final cleanup will try again.
                }
            }
        }
        owned.releaseTo(depth)
        val inTime = until != null && try {
            device.now() < until
        } catch (_: Throwable) {
            false
        }
        if (!inTime) owned.released = false
        return owned.released
    }

    /**
     * Arms the watchdog at [Run.limit]. When it fires before the limit, it arms again. When the limit passed and the
     * worker did not settle the run, the watchdog cancels the run, closes the gate, zero-fills the runner-owned sink
     * and reports [ReplyAudioResult.HUNG] with an unconfirmed release.
     */
    private fun guard(run: Run, alarm: (Long, Runnable) -> AutoCloseable) {
        run.alarm = alarm(maxOf(1L, run.limit - device.now()), Runnable {
            if (run.settled.get()) return@Runnable
            val again = try {
                if (device.now() < run.limit) {
                    guard(run, alarm)
                    true
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }
            if (!again && run.settled.compareAndSet(false, true)) {
                run.cancel(ReplyAudioResult.HUNG)
                gate.fail()
                try {
                    // Thread-safe: a blocked renderer cannot add PCM after this, and the worker cannot copy more.
                    run.sink?.clear()
                } catch (_: Throwable) {
                    // The report stays HUNG; the worker zero-fills the sink again if it returns.
                }
                publish(run, ReplyAudioResult.HUNG, false)
            }
        })
    }

    /**
     * Moves [Run.limit] to [limit] and arms a new alarm for it, also when the new limit is earlier. The earlier alarm
     * closes only after the new one is armed. If the clock or the alarm throws, the caller handles the failure.
     * Does nothing when the watchdog already settled the run.
     */
    private fun stage(run: Run, alarm: (Long, Runnable) -> AutoCloseable, limit: Long) {
        val earlier = run.alarm
        if (run.settled.get()) return
        run.limit = limit
        guard(run, alarm)
        try {
            earlier?.close()
        } catch (_: Throwable) {
            // An earlier alarm that cannot be cancelled fires once, finds the new limit and arms again or ends the run.
        }
    }

    companion object {
        /** The budget of [ReplyAudioBackend.open]. Proposed, not measured. */
        const val OPEN_MILLIS = 5_000L

        /** The budget of [ReplyRenderer.render]. Proposed, not measured. */
        const val RENDER_MILLIS = 5_000L

        /** Added to the PCM duration for the playback deadline: start latency and the drain of the player buffer. */
        const val PLAY_SLACK_MILLIS = 2_000L

        /**
         * The budget of each release (the renderer release, then the final release), from its start. A step that
         * returns later is not a verified release; the watchdog ends a step that does not return. Proposed, not measured.
         */
        const val RELEASE_MILLIS = 2_000L
    }
}
