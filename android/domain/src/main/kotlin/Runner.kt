package local.yajarvis.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.speech.Preparation
import local.yajarvis.speech.SpeechFormat
import local.yajarvis.speech.SpeechInput
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.Transcript

/** A platform resource. [release] may block or throw. */
fun interface Release {
    fun release()
}

interface Microphone {
    /** Returns false if the platform did not create a usable recorder. */
    val ready: Boolean
    fun start(): Boolean
    /** Non-blocking read. Returns the sample count or a negative error. */
    fun read(buffer: ShortArray): Int
    fun stop()
    fun release()
}

interface Beeper {
    fun play(millis: Int): Boolean
    fun stop()
    fun release()
}

/** Platform calls. Every call may block. [AudioRunner] calls them only on its worker. */
interface AudioDevice {
    fun permitted(): Boolean
    /** Requests transient focus. Returns null if denied. [lost] may run on any thread. */
    fun focus(lost: () -> Unit): Release?
    /** Returns null if the platform reports no usable buffer size. */
    fun microphone(): Microphone?
    fun beeper(): Beeper
    fun now(): Long
}

/**
 * Process-wide record of operation ownership. Create exactly one per process and give it
 * to every [AudioRunner], including runners of a recreated Activity.
 *
 * Admission: at most one run of the process is admitted from its start until its release ends.
 * A request during that time is refused, not queued.
 *
 * When a run cannot confirm that it released every resource, the gate closes. A closed gate
 * refuses every later run, including runs already queued on the worker. Nothing in the process
 * opens it again: the only recovery is the end of the process, which makes the platform drop
 * the recorder, the tone and the audio focus of this app.
 */
class ReleaseGate {
    private val lock = Any()
    private var admitted = false
    private var owned = false
    private var failed = false
    private val watchers = LinkedHashSet<() -> Unit>()
    private val idleWatchers = LinkedHashSet<() -> Unit>()

    /** True after a run in this process could not confirm release. */
    val closed: Boolean get() = synchronized(lock) { failed }

    /** True while a run of this process is admitted: from its admission until its release ends. */
    val busy: Boolean get() = synchronized(lock) { admitted }

    /** The answer to a new request. */
    internal enum class Admission { ADMITTED, BUSY, CLOSED }

    /** Admits one run. The run must later call [exit] after [enter], or [withdraw]. */
    internal fun admit(): Admission = synchronized(lock) {
        when {
            failed -> Admission.CLOSED
            admitted -> Admission.BUSY
            else -> {
                admitted = true
                Admission.ADMITTED
            }
        }
    }

    /** Ends an admission that never entered. */
    internal fun withdraw() {
        val idle = synchronized(lock) {
            admitted = false
            idleWatchers.toList()
        }
        idle.forEach { it() }
    }

    /** Takes exclusive ownership for one run. Returns false if the gate is closed or owned. */
    internal fun enter(): Boolean = synchronized(lock) {
        if (failed || owned) false else {
            owned = true
            true
        }
    }

    /** Ends ownership. Closes the gate for the rest of the process if [released] is false. */
    internal fun exit(released: Boolean) {
        val notify = synchronized(lock) {
            owned = false
            admitted = false
            // The closure goes first, so a listener never sees an idle gate before its failure.
            (if (released || failed) emptyList() else {
                failed = true
                watchers.toList()
            }) + idleWatchers.toList()
        }
        notify.forEach { it() }
    }

    /**
     * Closes the gate for the rest of the process while the current run still owns it. The admission and the
     * ownership stay until that run calls [exit], so the end of a timer alone never makes the gate idle.
     */
    internal fun fail() {
        val notify = synchronized(lock) {
            if (failed) emptyList() else {
                failed = true
                watchers.toList()
            }
        }
        notify.forEach { it() }
    }

    /** Calls [listener] once when the gate closes; immediately if it is already closed. */
    fun watch(listener: () -> Unit): AutoCloseable {
        val now = synchronized(lock) {
            watchers += listener
            failed
        }
        if (now) listener()
        return AutoCloseable { synchronized(lock) { watchers -= listener } }
    }

    /** Calls [listener] each time the admitted run ends; immediately if no run is admitted now. */
    fun settled(listener: () -> Unit): AutoCloseable {
        val now = synchronized(lock) {
            idleWatchers += listener
            !admitted
        }
        if (now) listener()
        return AutoCloseable { synchronized(lock) { idleWatchers -= listener } }
    }
}

/**
 * Resources of one run in acquisition order. [released] turns false at the first failed release.
 * Used only on the shared worker by [AudioRunner] and [BackgroundMicRunner].
 */
internal class Owned {
    private val stack = ArrayDeque<Release>()
    var released = true

    val depth get() = stack.size

    fun add(release: Release) = stack.addLast(release)

    /** Attempts every release above [depth], newest first, also after a failure. */
    fun releaseTo(depth: Int) {
        while (stack.size > depth) {
            try {
                stack.removeLast().release()
            } catch (_: Throwable) {
                released = false
            }
        }
    }
}

/**
 * Runs each operation on [worker], which must be serial and shared by the whole process.
 * The run that acquires a resource is its only owner and releases it on the worker before
 * it reports. Each run reports exactly once through [deliver]: the result, whether every
 * release step succeeded and, for a clarification, the answer. [cancel] never touches a resource
 * and never blocks.
 *
 * Start and cancel ordering: the cancellation of a run is one atomic write. Immediately before
 * each platform call that acquires a resource (focus, recorder, capture start, tone), the run
 * reads that value; no other platform call lies between the read and the acquiring call.
 * A cancellation ordered before that read prevents the call. A cancellation ordered after it
 * takes effect when the call returns: the run then releases at once, before any read.
 *
 * SPEECH: prepare the model files, then focus, then capture at most [SPEECH_SAMPLES] samples
 * within [captureMillis], then stop and release the recorder, then decode with [speech], then clear
 * the PCM, then clarify with [clarifier], then release the focus. Capture and decode never overlap.
 * A cancellation does not interrupt a native call in progress; its late result is dropped.
 * TEXT: validate and clarify on the worker with the same [clarifier]. TEXT holds no audio resource.
 *
 * TTS_CHECK and TTS_PLAY: one new instance of the default engine of [tts] per run, under the same gate and worker.
 * The check reads the declared voices and never selects a voice or speaks. The playback checks the voices again,
 * selects only a usable voice ([TtsVoices.usable]), reads the client voice back, then takes focus and speaks the
 * fixed phrase once. Budgets: [ttsInitMillis] for init and the voice check, [ttsPlayMillis] from the speak call to
 * its end, and [ttsReleaseMillis] for the release. When the release starts, the run arms the watchdog again at the
 * release limit, so a blocked release ends after [ttsReleaseMillis] and not at the later limit of an earlier stage.
 * The run releases stop, focus and the engine instance; each step runs also after a failure. The independent
 * [watchdog] covers a platform call that does not return: when the budget ends, it closes the gate for the process
 * and reports [Result.RELEASE_FAILED] without a confirmed release. The gate stays owned until the worker returns.
 * Without [watchdog], a TTS run fails closed and touches no engine. If [TtsPlatform.open] throws, the release of a
 * partial instance is not confirmed and the gate closes. A stop of the engine playback is not proven by this
 * process: the engine is an external component.
 */
class AudioRunner(
    private val device: AudioDevice,
    private val worker: Executor,
    private val deliver: Executor,
    private val gate: ReleaseGate,
    private val speech: SpeechRecognizer? = null,
    private val clarifier: Clarifier? = null,
    private val captureMillis: Long = 3000,
    private val pollMillis: Long = 15,
    private val toneMillis: Int = 200,
    private val tts: TtsPlatform? = null,
    /** Runs the task once after the delay on a thread that is not the main thread and not the worker. */
    private val watchdog: ((Long, Runnable) -> AutoCloseable)? = null,
    private val ttsInitMillis: Long = TTS_INIT_MILLIS,
    private val ttsPlayMillis: Long = TTS_PLAY_MILLIS,
    private val ttsReleaseMillis: Long = TTS_RELEASE_MILLIS
) : ForegroundAudio {
    private var current: Run? = null

    private class Run(val request: Request, val progress: (Phase) -> Unit, val report: (Completion) -> Unit) {
        private val stop = AtomicReference<Result?>(null)
        private val wake = CountDownLatch(1)
        val reported = AtomicBoolean(false)
        /** Set once by the worker after its release, or by the watchdog when the budget ended first. */
        val settled = AtomicBoolean(false)
        /** TTS only: the watchdog limit on the clock of [tts]. The worker moves it at each stage. */
        @Volatile var limit = 0L
        @Volatile var alarm: AutoCloseable? = null

        val operation get() = request.operation

        /** The reason of the first cancellation, or null while the run is active. */
        val stopped: Result? get() = stop.get()

        val cancelled: () -> Boolean = { stop.get() != null }

        fun cancel(why: Result) {
            if (stop.compareAndSet(null, why)) wake.countDown()
        }

        /** Waits up to [millis]. Returns false if the run was cancelled. */
        fun pause(millis: Long) = !wake.await(millis, TimeUnit.MILLISECONDS)
    }

    private class Outcome(val result: Result, val answer: Answer? = null, val tts: TtsReport? = null)

    private class Cancelled : RuntimeException()

    override val unreleased get() = gate.closed

    override val busy get() = gate.busy

    override fun watch(listener: () -> Unit): AutoCloseable = gate.watch { deliver.execute(listener) }

    override fun settled(listener: () -> Unit): AutoCloseable = gate.settled { deliver.execute(listener) }

    override fun start(request: Request, progress: (Phase) -> Unit, report: (Completion) -> Unit) {
        check(current == null)
        val run = Run(request, progress, report)
        current = run
        when (gate.admit()) {
            ReleaseGate.Admission.CLOSED -> return publish(run, Completion(Result.RELEASE_FAILED, true))
            ReleaseGate.Admission.BUSY -> return publish(run, Completion(Result.BUSY, true))
            ReleaseGate.Admission.ADMITTED -> Unit
        }
        try {
            worker.execute { execute(run) }
        } catch (_: Throwable) {
            // A worker that refuses the task in any way must not keep the admission.
            gate.withdraw()
            publish(run, Completion(Result.ERROR, true))
        }
    }

    override fun cancel() {
        current?.cancel(Result.STOPPED)
        current = null
    }

    /**
     * Reports once. A cancellation, for example a focus loss, can arrive after the worker formed [completion]
     * and before the dispatch thread delivers it. The dispatch thread checks the cancellation again immediately
     * before delivery and then drops the answer. The release status stays as the worker found it.
     */
    private fun publish(run: Run, completion: Completion) {
        if (!run.reported.compareAndSet(false, true)) return
        deliver.execute {
            val stop = run.stopped
            run.report(
                if (stop != null && completion.answer != null) Completion(stop, completion.released, tts = completion.tts)
                else completion
            )
        }
    }

    /**
     * Posts a phase change. The dispatch thread runs it before the report (FIFO) and drops it if the run
     * was cancelled meanwhile. A progress event never carries PCM or text.
     */
    private fun Run.phase(phase: Phase) {
        if (stopped != null) return
        deliver.execute { if (stopped == null) progress(phase) }
    }

    private fun execute(run: Run) {
        // A run admitted before the gate closed is refused here and touches no resource.
        if (!gate.enter()) {
            gate.withdraw()
            return publish(run, Completion(if (gate.closed) Result.RELEASE_FAILED else Result.ERROR, true))
        }
        val owned = Owned()
        var outcome = Outcome(Result.ERROR)
        try {
            outcome = try {
                perform(run, owned)
            } catch (_: Cancelled) {
                Outcome(Result.STOPPED)
            } catch (_: SecurityException) {
                Outcome(Result.DENIED)
            } catch (_: RuntimeException) {
                Outcome(Result.ERROR)
            }
        } finally {
            if (run.operation == Operation.SPEECH || run.operation == Operation.TEXT) run.phase(Phase.RELEASING)
            // The release budget starts now. A clock or alarm failure keeps the earlier alarm armed and never skips
            // the release.
            if (run.voiced) tts?.let { platform -> watchdog?.let { alarm -> releaseBudget(run, platform, alarm) } }
            owned.releaseTo(0)
            // If the watchdog settled the run first, its verdict stands: the release was not confirmed in time.
            val own = run.settled.compareAndSet(false, true)
            try {
                run.alarm?.close()
            } catch (_: Throwable) {
                // A pending alarm that cannot be cancelled finds the run settled and does nothing.
            }
            val released = owned.released && own
            gate.exit(released)
            val stopped = run.stopped
            // Content leaves the worker only with a confirmed release and no cancellation.
            val answer = outcome.answer?.takeIf { stopped == null && released }
            val result = stopped ?: if (outcome.result == Result.ANSWER && answer == null) Result.ERROR else outcome.result
            publish(run, Completion(result, released, answer, outcome.tts))
        }
    }

    private val Run.voiced get() = operation == Operation.TTS_CHECK || operation == Operation.TTS_PLAY

    /** The commitment point. See the class comment. */
    private fun Run.ensureActive() {
        if (stopped != null) throw Cancelled()
    }

    private fun perform(run: Run, owned: Owned): Outcome = when (run.operation) {
        Operation.TEXT -> clarify(run, requireNotNull(run.request.text))
        Operation.SPEECH -> listen(run, owned)
        Operation.MIC, Operation.TONE -> {
            run.ensureActive()
            val focus = device.focus { run.cancel(Result.NO_FOCUS) } ?: return Outcome(Result.NO_FOCUS)
            owned.add(focus)
            Outcome(if (run.operation == Operation.MIC) measure(run, owned) else play(run, owned))
        }
        Operation.TTS_CHECK, Operation.TTS_PLAY -> voice(run, owned)
    }

    /**
     * One TTS run. No microphone, no recognizer and no clarifier. The engine receives only the fixed phrase
     * of the adapter. A cancellation does not interrupt a platform call in progress; the release starts when it returns.
     */
    private fun voice(run: Run, owned: Owned): Outcome {
        val platform = tts ?: return Outcome(Result.TTS_INIT_FAILED)
        // Without the independent watchdog, a blocked engine call could hold the gate without a report. Fail closed.
        val alarm = watchdog ?: return Outcome(Result.ERROR)
        val play = run.operation == Operation.TTS_PLAY
        val initUntil = platform.now() + ttsInitMillis
        run.limit = initUntil + ttsReleaseMillis
        guard(run, platform, alarm)
        var report = TtsReport()
        fun end(result: Result) = Outcome(result, tts = report)
        val signals = TtsSignals("yj-tts-${UTTERANCES.incrementAndGet()}")

        run.ensureActive()
        val engine = try {
            platform.open(signals)
        } catch (_: Throwable) {
            // The adapter could not confirm that no partial instance remains. Fail closed for the process.
            owned.released = false
            return end(Result.ERROR)
        } ?: return end(Result.TTS_INIT_FAILED)
        owned.add(Release(engine::shutdown))
        // The init callback may come before open returned, later, twice or never. Only the first status counts.
        while (signals.initialized == null) {
            if (platform.now() >= initUntil) return end(Result.TTS_TIMEOUT)
            if (!run.pause(pollMillis)) throw Cancelled()
        }
        if (signals.initialized != true) return end(Result.TTS_INIT_FAILED)
        run.ensureActive()
        report = report.copy(engine = TtsVoices.label(engine.defaultEngine()))
        run.ensureActive()
        val voices = engine.voices()
        // The filter runs before any voice selection: a selection could start a download of missing data.
        // A name that occurs twice is never usable, so setVoice cannot get another entry of that name.
        val chosen = TtsVoices.choose(voices)
        report = report.copy(
            voices = voices?.size,
            russian = voices.orEmpty().count { it.language == "ru" },
            eligible = TtsVoices.usable(voices).size,
            voice = TtsVoices.label(chosen?.name)
        )
        if (chosen == null) return end(Result.TTS_NO_VOICE)
        if (platform.now() >= initUntil) return end(Result.TTS_TIMEOUT)
        if (!play) return end(Result.TTS_ELIGIBLE)

        run.ensureActive()
        if (!engine.select(chosen.name)) return end(Result.TTS_NO_VOICE)
        run.ensureActive()
        // The client voice as getVoice describes it: the requested name in a new list, not the voice of synthesis.
        val selected = engine.current()
        if (selected == null || selected.name != chosen.name || !TtsVoices.eligible(selected)) {
            return end(Result.TTS_NO_VOICE)
        }
        report = report.copy(confirmed = true)
        if (platform.now() >= initUntil) return end(Result.TTS_TIMEOUT)
        run.ensureActive()
        // Focus immediately before the phrase. Any loss, also a duck, cancels; a later gain resumes nothing.
        val focus = platform.focus { run.cancel(Result.NO_FOCUS) } ?: return end(Result.NO_FOCUS)
        owned.add(focus)
        val playUntil = platform.now() + ttsPlayMillis
        run.limit = playUntil + ttsReleaseMillis
        // The commitment point of the phrase: no other platform call lies between this read and speak.
        run.ensureActive()
        owned.add(Release(engine::stop))
        if (!engine.speak(signals.utterance)) return end(Result.ERROR)
        while (true) {
            when (signals.ended) {
                UtteranceEvent.DONE -> return end(Result.TTS_COMPLETED)
                UtteranceEvent.ERROR, UtteranceEvent.STOPPED -> return end(Result.ERROR)
                UtteranceEvent.START, null -> Unit
            }
            if (platform.now() >= playUntil) return end(Result.TTS_TIMEOUT)
            if (!run.pause(pollMillis)) throw Cancelled()
        }
    }

    /**
     * Arms the watchdog at [Run.limit]. When it fires before the limit, it arms again. When the limit passed and the
     * worker did not settle the run, the watchdog cancels the run, closes the gate and reports an unconfirmed release.
     */
    private fun guard(run: Run, platform: TtsPlatform, alarm: (Long, Runnable) -> AutoCloseable) {
        run.alarm = alarm(maxOf(1L, run.limit - platform.now()), Runnable {
            if (run.settled.get()) return@Runnable
            val again = platform.now() < run.limit && try {
                guard(run, platform, alarm)
                true
            } catch (_: Throwable) {
                false
            }
            if (!again && run.settled.compareAndSet(false, true)) {
                run.cancel(Result.TTS_TIMEOUT)
                gate.fail()
                publish(run, Completion(Result.RELEASE_FAILED, false))
            }
        })
    }

    /**
     * Starts the release budget: moves [Run.limit] to now plus [ttsReleaseMillis] and arms the watchdog at that
     * limit. Only the earlier alarm is closed, and only after the new alarm is armed. If the clock or the alarm
     * throws, the earlier alarm stays armed and still ends the run at its own, later time, so the release stays
     * bounded. Does nothing when [voice] armed no watchdog or when the watchdog already settled the run.
     * An earlier alarm that fires at the same time can arm one more alarm. The alarm that this call armed stays
     * pending in that case, so the new limit still holds; the extra alarm later finds the run settled.
     */
    private fun releaseBudget(run: Run, platform: TtsPlatform, alarm: (Long, Runnable) -> AutoCloseable) {
        val earlier = run.alarm ?: return
        if (run.settled.get()) return
        try {
            run.limit = platform.now() + ttsReleaseMillis
            guard(run, platform, alarm)
        } catch (_: Throwable) {
            return
        }
        try {
            earlier.close()
        } catch (_: Throwable) {
            // An earlier alarm that cannot be cancelled fires once, finds the new limit and arms again or ends the run.
        }
    }

    private fun play(run: Run, owned: Owned): Result {
        run.ensureActive()
        val beeper = device.beeper()
        owned.add(Release(beeper::release))
        run.ensureActive()
        owned.add(Release(beeper::stop))
        if (!beeper.play(toneMillis)) return Result.ERROR
        run.pause(toneMillis + 50L)
        run.ensureActive()
        return Result.TONE_END
    }

    private fun measure(run: Run, owned: Owned): Result {
        if (!device.permitted()) return Result.DENIED
        run.ensureActive()
        val input = device.microphone() ?: return Result.ERROR
        owned.add(Release(input::release))
        if (!input.ready) return Result.ERROR
        if (!device.permitted()) return Result.DENIED
        run.ensureActive()
        owned.add(Release(input::stop))
        if (!input.start()) return Result.ERROR
        run.ensureActive()
        val until = device.now() + captureMillis
        val meter = Meter()
        val buffer = ShortArray(1024)
        try {
            while (device.now() < until) {
                if (!device.permitted()) return Result.DENIED
                run.ensureActive()
                val count = input.read(buffer)
                if (count < 0) return Result.ERROR
                meter.accept(buffer, count)
                buffer.fill(0)
                if (!run.pause(pollMillis)) throw Cancelled()
            }
            return meter.result
        } finally {
            buffer.fill(0)
        }
    }

    /** One manual speech request. The PCM never leaves this call and is zero-filled before it returns. */
    private fun listen(run: Run, owned: Owned): Outcome {
        val speech = speech ?: return Outcome(Result.SPEECH_UNAVAILABLE)
        run.phase(Phase.PREPARING)
        run.ensureActive()
        // Preparation opens no microphone and no focus.
        when (speech.prepare(run.cancelled)) {
            Preparation.PREPARED -> Unit
            Preparation.CANCELLED -> throw Cancelled()
            Preparation.UNAVAILABLE -> return Outcome(Result.SPEECH_UNAVAILABLE)
            Preparation.BLOCKED -> {
                owned.released = false
                return Outcome(Result.SPEECH_UNAVAILABLE)
            }
        }
        if (!device.permitted()) return Outcome(Result.DENIED)
        run.ensureActive()
        // The focus stays through decode and clarification, so a focus loss cancels either phase.
        val focus = device.focus { run.cancel(Result.NO_FOCUS) } ?: return Outcome(Result.NO_FOCUS)
        owned.add(focus)
        val recorder = owned.depth
        val pcm = ShortArray(SPEECH_SAMPLES)
        try {
            run.phase(Phase.CAPTURING)
            val meter = Meter()
            val count = capture(run, owned, pcm, meter)
            // Stop and release the recorder before decode. An unconfirmed release suppresses all content.
            owned.releaseTo(recorder)
            if (count < 0) return Outcome(CAPTURE_FAILURES[-count - 1])
            if (!owned.released) return Outcome(Result.ERROR)
            run.ensureActive()
            if (meter.result != Result.SIGNAL) return Outcome(meter.result)
            run.phase(Phase.DECODING)
            val decoded = try {
                speech.decode(SpeechInput(pcm, count, SpeechFormat.SAMPLE_RATE, SpeechFormat.CHANNELS), run.cancelled)
            } catch (_: Throwable) {
                // The contract says decode never throws. If it does, the native state is unknown.
                owned.released = false
                return Outcome(Result.ERROR)
            } finally {
                // The decoder borrowed the PCM until it returned. Clear it now, before the Rust call.
                pcm.fill(0)
            }
            if (!decoded.release.confirmed) {
                owned.released = false
                return Outcome(Result.SPEECH_UNAVAILABLE)
            }
            run.ensureActive()
            return when (val transcript = decoded.transcript) {
                is Transcript.Text -> clarify(run, transcript.value)
                Transcript.NoSpeech -> Outcome(Result.NO_SPEECH)
                Transcript.Unavailable -> Outcome(Result.SPEECH_UNAVAILABLE)
                Transcript.Cancelled -> throw Cancelled()
                Transcript.InvalidInput -> Outcome(Result.ERROR)
            }
        } finally {
            // Also clears the PCM on each exit before decode. Never earlier: the decoder borrows it.
            pcm.fill(0)
        }
    }

    /**
     * Copies at most [pcm].size samples into [pcm] until the cap, the deadline, or a stop condition.
     * Returns the sample count, or a negative index into [CAPTURE_FAILURES].
     */
    private fun capture(run: Run, owned: Owned, pcm: ShortArray, meter: Meter): Int {
        if (!device.permitted()) return DENIED
        run.ensureActive()
        val input = device.microphone() ?: return FAILED
        owned.add(Release(input::release))
        if (!input.ready) return FAILED
        if (!device.permitted()) return DENIED
        run.ensureActive()
        owned.add(Release(input::stop))
        if (!input.start()) return FAILED
        run.ensureActive()
        val until = device.now() + captureMillis
        val scratch = ShortArray(SCRATCH_SAMPLES)
        var count = 0
        try {
            while (count < pcm.size && device.now() < until) {
                if (!device.permitted()) return DENIED
                run.ensureActive()
                // The permission check can block. Check the deadline again immediately before the read.
                if (device.now() >= until) break
                val read = input.read(scratch)
                if (read < 0 || read > scratch.size) return FAILED
                val accepted = minOf(read, pcm.size - count)
                scratch.copyInto(pcm, count, 0, accepted)
                meter.accept(scratch, accepted)
                count += accepted
                scratch.fill(0)
                if (count < pcm.size && !run.pause(pollMillis)) throw Cancelled()
            }
            return count
        } finally {
            scratch.fill(0)
        }
    }

    /**
     * The shared path of typed text and transcripts: one validation, one [Clarifier], no truncation.
     * The local command eligibility comes from [raw] before [Clarifier.accept]; only the flag leaves this call.
     */
    private fun clarify(run: Run, raw: String): Outcome {
        val local = LocalInput.eligible(raw)
        val text = Clarifier.accept(raw) ?: return Outcome(Result.INVALID_INPUT)
        val clarifier = clarifier ?: return Outcome(Result.ANSWER, Answer(text, CommandResult.Unavailable, local))
        run.phase(Phase.CLARIFYING)
        run.ensureActive()
        val result = try {
            clarifier.clarify(text)
        } catch (_: Exception) {
            CommandResult.Error
        }
        // A cancellation during the call drops its late result.
        run.ensureActive()
        return Outcome(Result.ANSWER, Answer(text, result, local))
    }

    companion object {
        /** Three seconds at 16 kHz mono: 96,000 bytes of PCM16. */
        const val SPEECH_SAMPLES = 48_000

        /** The recorder read buffer. A read count above it is a recorder failure. */
        const val SCRATCH_SAMPLES = 1024

        /** The budget of the engine init and the voice check. */
        const val TTS_INIT_MILLIS = 5_000L

        /** The budget from the speak call to the end of the phrase. */
        const val TTS_PLAY_MILLIS = 8_000L

        /** The budget of the TTS release before the watchdog closes the gate. */
        const val TTS_RELEASE_MILLIS = 2_000L

        /** Process-wide, so an utterance ID of an earlier run or Activity never matches a new run. */
        private val UTTERANCES = AtomicLong()

        private const val DENIED = -1
        private const val FAILED = -2
        private val CAPTURE_FAILURES = arrayOf(Result.DENIED, Result.ERROR)
    }
}
