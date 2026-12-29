package local.yajarvis.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class RunnerTest {
    /** A gate that a fake platform call waits on. The test sees when the call enters. */
    private class Gate {
        val entered = CountDownLatch(1)
        private val open = CountDownLatch(1)
        fun pass() {
            entered.countDown()
            assertTrue(open.await(5, TimeUnit.SECONDS))
        }
        fun awaitEntered() = assertTrue(entered.await(5, TimeUnit.SECONDS))
        fun open() = open.countDown()
    }

    private class Fake : AudioDevice {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        var focusGate: Gate? = null
        var openGate: Gate? = null
        var startGate: Gate? = null
        var fail = emptySet<String>()
        var samples: Short = 0
        var focusLost: (() -> Unit)? = null
        /** Runs inside each permitted() call, with the call number. */
        var onPermitted: (Int) -> Unit = {}
        var permittedCalls = 0
        @Volatile var clock = 0L
        /** Calls of the command health checks. The probes must make none. */
        @Volatile var healthCalls = 0

        private fun step(name: String) {
            log += name
            if (name in fail) throw IllegalStateException(name)
        }

        override fun permitted(): Boolean {
            onPermitted(++permittedCalls)
            return true
        }
        override fun preflight(): RecordingIssue? {
            healthCalls++
            return RecordingIssue.UNKNOWN
        }
        override fun now() = clock
        override fun focus(lost: () -> Unit): Release? {
            focusGate?.pass()
            log += "focus"
            focusLost = lost
            return Release { step("abandon") }
        }
        override fun microphone(): Microphone? {
            openGate?.pass()
            log += "open"
            return object : Microphone {
                override val ready = true
                override fun start(): Boolean {
                    log += "start"
                    startGate?.pass()
                    return true
                }
                override fun read(buffer: ShortArray): Int {
                    log += "read"
                    buffer[0] = samples
                    clock += 1000
                    return 1
                }
                override fun issue(): RecordingIssue? {
                    healthCalls++
                    return RecordingIssue.UNKNOWN
                }
                override fun stop() = step("stop")
                override fun release() = step("release")
            }
        }
        override fun beeper(): Beeper {
            log += "beeper"
            return object : Beeper {
                override fun play(millis: Int): Boolean {
                    log += "play"
                    return true
                }
                override fun stop() = step("stopTone")
                override fun release() = step("releaseTone")
            }
        }
    }

    private val device = Fake()
    /** Process-wide objects. A recreated Activity gets a new runner that shares them. */
    private val worker = Executors.newSingleThreadExecutor()
    private val gate = ReleaseGate()
    private val main = LinkedBlockingQueue<Runnable>()
    private fun runner(gate: ReleaseGate = this.gate) =
        AudioRunner(device, worker, { main.add(it) }, gate, captureMillis = 3000, pollMillis = 1, toneMillis = 1)
    private val runner = runner()
    private val reports = mutableListOf<Pair<Result, Boolean>>()

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    private fun AudioRunner.begin(operation: Operation = Operation.MIC) =
        start(Request(operation), {}) { reports += it.result to it.released }
    private fun start(operation: Operation = Operation.MIC) = runner.begin(operation)

    /** Runs the next main-thread callback, as the Android main looper would. */
    private fun deliver() {
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", task)
        task!!.run()
    }

    /** Waits until the worker is idle, then runs every pending main-thread callback. */
    private fun drain() {
        worker.submit {}.get(5, TimeUnit.SECONDS)
        while (true) (main.poll() ?: return).run()
    }

    private fun settle() {
        worker.submit {}.get(5, TimeUnit.SECONDS)
        assertTrue(main.isEmpty())
    }

    /** YJ-125: the strict command health is for SPEECH only. The MIC and TONE probes poll no health and stay as they were. */
    @Test fun probesIgnoreTheCommandHealthChecks() {
        device.samples = 3
        start()
        deliver()
        runner.cancel()
        start(Operation.TONE)
        deliver()
        assertEquals(listOf(Result.SIGNAL to true, Result.TONE_END to true), reports)
        assertEquals(0, device.healthCalls)
        assertFalse(runner.unreleased)
    }

    @Test fun completedCaptureReleasesInReverseOrderBeforeReport() {
        device.samples = 3
        start()
        deliver()
        assertEquals(listOf(Result.SIGNAL to true), reports)
        assertEquals(listOf("focus", "open", "start", "read", "read", "read", "stop", "release", "abandon"), device.log)
        assertFalse(runner.unreleased)
    }

    @Test fun blockedFocusRequestCannotOpenMicrophoneAfterCancel() {
        device.focusGate = Gate()
        start()
        device.focusGate!!.awaitEntered()
        runner.cancel()
        device.focusGate!!.open()
        deliver()
        assertEquals(listOf("focus", "abandon"), device.log)
        assertEquals(listOf(Result.STOPPED to true), reports)
    }

    @Test fun blockedOpenCannotStartCaptureAfterCancel() {
        device.openGate = Gate()
        start()
        device.openGate!!.awaitEntered()
        runner.cancel()
        assertTrue("cancel must not wait for the worker", main.isEmpty())
        device.openGate!!.open()
        deliver()
        assertEquals(listOf("focus", "open", "release", "abandon"), device.log)
        assertEquals(listOf(Result.STOPPED to true), reports)
    }

    /** Finding 2: a cancel after the last earlier check, but before the start commitment, must prevent start. */
    @Test fun cancelBeforeCommitmentPreventsEachAcquisition() {
        // Call 1 precedes the recorder open, call 2 precedes the capture start.
        val expected = mapOf(
            1 to listOf("focus", "abandon"),
            2 to listOf("focus", "open", "release", "abandon")
        )
        for ((call, log) in expected) {
            device.log.clear()
            reports.clear()
            device.permittedCalls = 0
            val run = runner()
            device.onPermitted = { if (it == call) run.cancel() }
            run.begin()
            deliver()
            assertEquals("cancel in call $call", log, device.log.toList())
            assertEquals(listOf(Result.STOPPED to true), reports)
            device.onPermitted = {}
            drain()
        }
    }

    /** The residual window: cancel after commitment. Capture stops and releases as soon as start returns. */
    @Test fun cancelDuringStartReleasesWhenStartReturns() {
        device.startGate = Gate()
        start()
        device.startGate!!.awaitEntered()
        runner.cancel()
        device.startGate!!.open()
        deliver()
        assertEquals(listOf("focus", "open", "start", "stop", "release", "abandon"), device.log)
        assertEquals(listOf(Result.STOPPED to true), reports)
    }

    @Test fun cancelDuringPermissionBeforeReadPreventsRead() {
        device.onPermitted = { if (it == 3) runner.cancel() }
        start()
        deliver()
        assertEquals(listOf("focus", "open", "start", "stop", "release", "abandon"), device.log.toList())
        assertEquals(listOf(Result.STOPPED to true), reports)
    }

    @Test fun concurrentContendersHaveOnlyOneOwner() {
        val contenders = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        try {
            val results = (1..2).map {
                contenders.submit<Boolean> {
                    ready.countDown()
                    check(go.await(5, TimeUnit.SECONDS))
                    gate.enter()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            assertEquals(listOf(false, true), results.map { it.get(5, TimeUnit.SECONDS) }.sorted())
            gate.exit(true)
            assertTrue(gate.enter())
            gate.exit(true)
        } finally {
            go.countDown()
            contenders.shutdownNow()
        }
    }

    @Test fun focusLossEndsCaptureWithRelease() {
        device.startGate = Gate()
        start()
        device.startGate!!.awaitEntered()
        device.focusLost!!()
        device.startGate!!.open()
        deliver()
        assertEquals(listOf(Result.NO_FOCUS to true), reports)
        assertFalse("read" in device.log)
    }

    @Test fun everyReleaseStepRunsAndFailureIsReported() {
        for (failing in listOf("stop", "release", "abandon")) {
            val gate = ReleaseGate()
            device.log.clear()
            device.fail = setOf(failing)
            reports.clear()
            runner(gate).begin()
            deliver()
            assertEquals(failing, listOf(Result.ZERO_PCM to false), reports)
            assertEquals(failing, listOf("stop", "release", "abandon"), device.log.takeLast(3))
            assertTrue(failing, gate.closed)
        }
    }

    @Test fun toneReleaseFailureIsReported() {
        device.fail = setOf("stopTone")
        start(Operation.TONE)
        deliver()
        assertEquals(listOf(Result.TONE_END to false), reports)
        assertEquals(listOf("focus", "beeper", "play", "stopTone", "releaseTone", "abandon"), device.log)
        assertTrue(runner.unreleased)
    }

    /** Admission: a request while the previous run still releases is refused, not queued. */
    @Test fun nextRunIsRefusedUntilPreviousRelease() {
        val gate = Gate()
        device.startGate = gate
        start()
        gate.awaitEntered()
        runner.cancel()
        start(Operation.TONE)
        deliver()
        assertEquals(listOf(Result.BUSY to true), reports)
        runner.cancel()
        gate.open()
        deliver()
        start(Operation.TONE)
        deliver()
        runner.cancel()
        settle()
        assertEquals(
            listOf("focus", "open", "start", "stop", "release", "abandon",
                "focus", "beeper", "play", "stopTone", "releaseTone", "abandon"),
            device.log
        )
        assertEquals(listOf(Result.BUSY to true, Result.STOPPED to true, Result.TONE_END to true), reports)
    }

    /** Finding 1: failure before recreation. The recreated runner sees it and touches nothing. */
    @Test fun failedReleaseBlocksRunnerOfRecreatedActivity() {
        device.fail = setOf("release")
        start()
        deliver()
        runner.cancel()
        val recreated = runner()
        assertTrue(recreated.unreleased)
        device.log.clear()
        recreated.begin(Operation.TONE)
        deliver()
        assertEquals(listOf(Result.ZERO_PCM to false, Result.RELEASE_FAILED to true), reports)
        assertEquals(emptyList<String>(), device.log.toList())
        settle()
        assertEquals(emptyList<String>(), device.log.toList())
    }

    @Test fun closedGateRefusesWithoutQueueingOnWorker() {
        device.fail = setOf("release")
        start()
        deliver()
        val queued = mutableListOf<Runnable>()
        val recreated = AudioRunner(device, { queued += it }, { main.add(it) }, gate)
        recreated.begin(Operation.TONE)
        assertTrue(queued.isEmpty())
        deliver()
        assertEquals(Result.RELEASE_FAILED to true, reports.last())
    }

    /** Finding 1: failure during recreation. A run requested during the failing run is refused and never starts. */
    @Test fun refusedRunDuringFailedReleaseTouchesNothing() {
        device.fail = setOf("abandon")
        device.startGate = Gate()
        start()
        device.startGate!!.awaitEntered()
        runner.cancel()
        val recreated = runner()
        var notified = 0
        val watch = recreated.watch { notified++ }
        assertFalse(recreated.unreleased)
        recreated.begin(Operation.TONE)
        device.startGate!!.open()
        drain()
        assertEquals(listOf("focus", "open", "start", "stop", "release", "abandon"), device.log.toList())
        assertEquals(listOf(Result.BUSY to true, Result.STOPPED to false), reports)
        assertEquals(1, notified)
        recreated.cancel()
        recreated.begin(Operation.TONE)
        drain()
        assertEquals(Result.RELEASE_FAILED to true, reports.last())
        assertEquals(6, device.log.size)
        watch.close()
    }

    @Test fun closedGateNotifiesNewWatcherAndClosedWatcherHearsNothing() {
        var early = 0
        runner.watch { early++ }.close()
        device.fail = setOf("release")
        start()
        drain()
        assertEquals(0, early)
        var late = 0
        runner().watch { late++ }
        drain()
        assertEquals(1, late)
    }

    /** Recovery: only a new process has a new gate. The same process never reopens the gate. */
    @Test fun onlyNewProcessGateAllowsAnotherRun() {
        device.fail = setOf("release")
        start()
        deliver()
        runner.cancel()
        device.fail = emptySet()
        repeat(3) {
            val again = runner()
            again.begin(Operation.TONE)
            deliver()
            again.cancel()
        }
        assertEquals(3, reports.count { it == Result.RELEASE_FAILED to true })
        device.log.clear()
        runner(ReleaseGate()).begin(Operation.TONE)
        deliver()
        assertEquals(Result.TONE_END to true, reports.last())
        assertEquals(listOf("focus", "beeper", "play", "stopTone", "releaseTone", "abandon"), device.log.toList())
    }

    /** End to end: Session, Activity recreation during a release, failed release, stale result. */
    @Test fun recreatedSessionKeepsFailureAndIgnoresStaleResult() {
        val stale = mutableListOf<State>()
        val rendered = mutableListOf<State>()
        fun session(into: MutableList<State>) = Session(runner(), { true }, {}, { into += it })
        device.fail = setOf("release")
        device.startGate = Gate()
        val first = session(stale)
        first.dispatch(Event.Mic(true))
        device.startGate!!.awaitEntered()
        first.close()
        val second = session(rendered)
        // The first run still owns the gate: the new Activity shows its release and starts nothing.
        assertTrue(rendered.last().releasing)
        assertFalse(rendered.last().idle)
        second.dispatch(Event.Mic(true))
        second.dispatch(Event.Interrupt(Stop.BACK))
        assertNull(rendered.last().operation)
        assertTrue(rendered.last().releasing)
        device.startGate!!.open()
        drain()
        val failed = rendered.last()
        assertEquals("YJ 0.2 · RELEASE_FAILED", failed.summary("0.2"))
        assertTrue(failed.blocked)
        assertFalse(failed.releasing)
        assertEquals(1, device.log.count { it == "focus" })
        assertTrue(stale.none { it.result == Result.SIGNAL })
        second.dispatch(Event.Tone)
        second.dispatch(Event.Mic(true))
        second.dispatch(Event.Permission(true))
        drain()
        assertEquals(failed, rendered.last())
        second.close()
        val third = session(rendered)
        assertTrue(rendered.last().blocked)
        third.dispatch(Event.Tone)
        drain()
        assertEquals(1, device.log.count { it == "focus" })
        third.close()
    }

    // TTS: the same gate and worker, one engine instance per run, the fixed phrase only.

    private class FakeTts : TtsPlatform {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        val utterances = java.util.Collections.synchronizedList(mutableListOf<String>())
        @Volatile var clock = 0L
        /** Added to [clock] by each now() call of the worker. */
        @Volatile var tick = 0L
        var created = true
        /** Thrown by open after the log entry: the adapter could not confirm that no partial instance remains. */
        var openFailure: Throwable? = null
        /** The init status. Null: the engine never reports. */
        var init: Boolean? = true
        /** Report init from another thread after open returned, then report the opposite status. */
        var lateInit = false
        var openGate: Gate? = null
        var speakGate: Gate? = null
        var shutdownGate: Gate? = null
        var granted = true
        var installed: List<TtsVoice>? = listOf(RU)
        var selectOk = true
        var selected: (String?) -> TtsVoice? = { name -> installed?.firstOrNull { it.name == name } }
        var speakOk = true
        var fail = emptySet<String>()
        var onFocus: () -> Unit = {}
        /** Runs inside speak after the log entry. Default: start, then done. */
        var onSpeak: (TtsCallbacks, String) -> Unit = { callbacks, id ->
            callbacks.utterance(id, UtteranceEvent.START)
            callbacks.utterance(id, UtteranceEvent.DONE)
        }
        @Volatile var callbacks: TtsCallbacks? = null
        @Volatile var focusLost: (() -> Unit)? = null
        private var chosen: String? = null

        private fun step(name: String) {
            log += name
            if (name in fail) throw IllegalStateException(name)
        }

        override fun now(): Long {
            clock += tick
            return clock
        }

        override fun open(callbacks: TtsCallbacks): TtsEngine? {
            openGate?.pass()
            log += "open"
            this.callbacks = callbacks
            openFailure?.let { throw it }
            if (!created) return null
            val status = init
            if (status != null && !lateInit) callbacks.initialized(status)
            if (status != null && lateInit) Thread {
                Thread.sleep(20)
                callbacks.initialized(status)
                callbacks.initialized(!status)
            }.start()
            return engine
        }

        override fun focus(lost: () -> Unit): Release? {
            log += "focus"
            onFocus()
            if (!granted) return null
            focusLost = lost
            return Release { step("abandon") }
        }

        private val engine = object : TtsEngine {
            override fun defaultEngine(): String {
                log += "engine"
                return "com.example.tts"
            }
            override fun voices(): List<TtsVoice>? {
                log += "voices"
                return installed
            }
            override fun select(name: String): Boolean {
                log += "select:$name"
                chosen = name
                return selectOk
            }
            override fun current(): TtsVoice? {
                log += "current"
                return selected(chosen)
            }
            override fun speak(utterance: String): Boolean {
                log += "speak"
                utterances += utterance
                speakGate?.pass()
                if (!speakOk) return false
                onSpeak(requireNotNull(callbacks), utterance)
                return true
            }
            override fun stop() = step("stop")
            override fun shutdown() {
                shutdownGate?.pass()
                step("shutdown")
            }
        }
    }

    /** A manual watchdog. The test fires the newest pending task. [delays] records each requested delay. */
    private class Alarms : (Long, Runnable) -> AutoCloseable {
        val pending = java.util.Collections.synchronizedList(mutableListOf<Runnable>())
        val delays = java.util.Collections.synchronizedList(mutableListOf<Long>())
        override fun invoke(millis: Long, task: Runnable): AutoCloseable {
            delays += millis
            pending += task
            return AutoCloseable { pending -= task }
        }
        fun fire() {
            val task = synchronized(pending) {
                assertTrue("no pending alarm", pending.isNotEmpty())
                pending.removeAt(pending.size - 1)
            }
            task.run()
        }
    }

    private val tts = FakeTts()
    private val alarms = Alarms()
    private val done = java.util.Collections.synchronizedList(mutableListOf<Completion>())

    private fun ttsRunner(gate: ReleaseGate = this.gate, watchdog: ((Long, Runnable) -> AutoCloseable)? = alarms) =
        AudioRunner(device, worker, { main.add(it) }, gate, pollMillis = 1, tts = tts, watchdog = watchdog)

    private fun AudioRunner.voice(operation: Operation) = start(Request(operation), {}) { done += it }

    private fun spoken(operation: Operation = Operation.TTS_PLAY, gate: ReleaseGate = this.gate): Completion {
        tts.log.clear()
        done.clear()
        ttsRunner(gate).voice(operation)
        deliver()
        return done.single()
    }

    private val fullPlayback = listOf(
        "open", "engine", "voices", "select:ru-RU-local", "current", "focus", "speak", "stop", "abandon", "shutdown"
    )

    @Test fun ttsCheckReadsVoicesWithoutSelectionOrSpeech() {
        val completion = spoken(Operation.TTS_CHECK)
        assertEquals(Result.TTS_ELIGIBLE, completion.result)
        assertTrue(completion.released)
        assertEquals(TtsReport("com.example.tts", 1, 1, 1, "ru-RU-local", confirmed = false), completion.tts)
        assertEquals(listOf("open", "engine", "voices", "shutdown"), tts.log.toList())
        assertTrue(tts.utterances.isEmpty())
        assertTrue(alarms.pending.isEmpty())
        assertFalse(gate.busy)
        assertTrue(device.log.isEmpty())
    }

    @Test fun ttsPlaybackChecksAgainAndSpeaksTheFixedPhraseOnce() {
        val completion = spoken()
        assertEquals(Result.TTS_COMPLETED, completion.result)
        assertTrue(completion.released)
        assertTrue(completion.tts!!.confirmed)
        assertEquals(fullPlayback, tts.log.toList())
        assertEquals(1, tts.utterances.size)
        assertTrue(tts.utterances.single().startsWith("yj-tts-"))
        // A second run is a new engine instance with a new utterance ID.
        spoken()
        assertEquals(2, tts.utterances.size)
        assertEquals(2, tts.utterances.toSet().size)
        assertTrue("no microphone, no tone", device.log.isEmpty())
    }

    @Test fun ineligibleVoicesNeverReachSetVoice() {
        val cases = mapOf(
            "null list" to null,
            "empty list" to emptyList(),
            "network" to listOf(RU.copy(networkRequired = true)),
            "not installed" to listOf(RU.copy(features = setOf(TtsVoices.NOT_INSTALLED))),
            "features unknown" to listOf(RU.copy(features = null)),
            "network synthesis" to listOf(RU.copy(features = setOf(TtsVoices.NETWORK_SYNTHESIS))),
            "other language" to listOf(RU.copy(name = "en-US", language = "en", country = "US")),
            // T4: setVoice gets a voice by name, so a duplicate name is rejected before selection in either order.
            "duplicate: eligible, then ineligible" to listOf(RU, RU.copy(networkRequired = true)),
            "duplicate: ineligible, then eligible" to listOf(RU.copy(features = setOf(TtsVoices.NOT_INSTALLED)), RU),
            "duplicate: two eligible entries" to listOf(RU, RU.copy(features = setOf("embeddedTts")))
        )
        for ((case, voices) in cases) {
            for (operation in listOf(Operation.TTS_CHECK, Operation.TTS_PLAY)) {
                tts.installed = voices
                val completion = spoken(operation)
                assertEquals(case, Result.TTS_NO_VOICE, completion.result)
                assertTrue(case, completion.released)
                assertEquals(case, 0, completion.tts!!.eligible)
                assertNull(case, completion.tts!!.voice)
                assertEquals(case, listOf("open", "engine", "voices", "shutdown"), tts.log.toList())
            }
        }
        assertTrue(tts.utterances.isEmpty())
    }

    /** T4: a duplicate name never reaches setVoice; a unique eligible voice in the same list still does. */
    @Test fun duplicateNameIsSkippedAndAUniqueVoiceIsSelected() {
        val unique = RU.copy(name = "ru-RU-unique")
        for (duplicates in listOf(listOf(RU, RU.copy(networkRequired = true)), listOf(RU.copy(networkRequired = true), RU))) {
            tts.installed = duplicates + unique
            val completion = spoken()
            assertEquals(Result.TTS_COMPLETED, completion.result)
            assertEquals(1, completion.tts!!.eligible)
            assertEquals("ru-RU-unique", completion.tts!!.voice)
            assertTrue(tts.log.none { it == "select:ru-RU-local" })
            assertTrue("select:ru-RU-unique" in tts.log)
        }
    }

    @Test fun failedSelectionOrMismatchedVoiceBlocksSpeech() {
        val cases = mapOf<String, () -> Unit>(
            "setVoice failed" to { tts.selectOk = false },
            "no current voice" to { tts.selected = { null } },
            "other voice" to { tts.selected = { RU.copy(name = "ru-RU-other") } },
            "current needs network" to { tts.selected = { RU.copy(networkRequired = true) } },
            "current not installed" to { tts.selected = { RU.copy(features = setOf(TtsVoices.NOT_INSTALLED)) } }
        )
        for ((case, setup) in cases) {
            tts.selectOk = true
            tts.selected = { name -> tts.installed?.firstOrNull { it.name == name } }
            setup()
            val completion = spoken()
            assertEquals(case, Result.TTS_NO_VOICE, completion.result)
            assertFalse(case, completion.tts!!.confirmed)
            // A failed setVoice ends the run before the read-back; every other case reads the client voice back.
            val readBack = if (case == "setVoice failed") emptyList() else listOf("current")
            assertEquals(
                case,
                listOf("open", "engine", "voices", "select:ru-RU-local") + readBack + "shutdown",
                tts.log.toList()
            )
            assertFalse(case, "speak" in tts.log)
        }
        assertTrue(tts.utterances.isEmpty())
    }

    @Test fun initFailureOrMissingEngineEndsWithoutVoices() {
        tts.init = false
        assertEquals(Result.TTS_INIT_FAILED, spoken().result)
        assertEquals(listOf("open", "shutdown"), tts.log.toList())
        tts.created = false
        val missing = spoken()
        assertEquals(Result.TTS_INIT_FAILED, missing.result)
        assertTrue(missing.released)
        assertEquals(listOf("open"), tts.log.toList())
    }

    @Test fun missingInitCallbackTimesOutAndReleases() {
        tts.init = null
        tts.tick = 1000
        val completion = spoken()
        assertEquals(Result.TTS_TIMEOUT, completion.result)
        assertTrue(completion.released)
        assertEquals(listOf("open", "shutdown"), tts.log.toList())
    }

    @Test fun lateInitCallbackCountsOnceAndARepeatIsIgnored() {
        tts.lateInit = true
        assertEquals(Result.TTS_COMPLETED, spoken().result)
        tts.init = false
        assertEquals(Result.TTS_INIT_FAILED, spoken().result)
    }

    @Test fun foreignEarlyAndRepeatedUtteranceCallbacks() {
        // Foreign and empty IDs never end the run. Without its own end the run times out and releases everything.
        tts.onSpeak = { callbacks, id ->
            callbacks.utterance("yj-tts-0", UtteranceEvent.DONE)
            callbacks.utterance(null, UtteranceEvent.DONE)
            callbacks.utterance(id, UtteranceEvent.START)
            tts.tick = 1000
        }
        val silent = spoken()
        assertEquals(Result.TTS_TIMEOUT, silent.result)
        assertTrue(silent.released)
        assertEquals(fullPlayback, tts.log.toList())
        // The first terminal event counts; a repeat changes nothing.
        tts.tick = 0
        tts.onSpeak = { callbacks, id ->
            callbacks.utterance(id, UtteranceEvent.DONE)
            callbacks.utterance(id, UtteranceEvent.ERROR)
        }
        assertEquals(Result.TTS_COMPLETED, spoken().result)
        // A late end from another thread is accepted within the budget.
        tts.onSpeak = { callbacks, id ->
            Thread {
                Thread.sleep(20)
                callbacks.utterance(id, UtteranceEvent.DONE)
            }.start()
        }
        assertEquals(Result.TTS_COMPLETED, spoken().result)
        tts.onSpeak = { callbacks, id -> callbacks.utterance(id, UtteranceEvent.ERROR) }
        assertEquals(Result.ERROR, spoken().result)
        tts.onSpeak = { callbacks, id -> callbacks.utterance(id, UtteranceEvent.STOPPED) }
        assertEquals(Result.ERROR, spoken().result)
        tts.speakOk = false
        val refused = spoken()
        assertEquals(Result.ERROR, refused.result)
        assertEquals(fullPlayback, tts.log.toList())
    }

    @Test fun cancelBeforeOpenTouchesNoEngine() {
        val hold = Gate()
        worker.execute { hold.pass() }
        val run = ttsRunner()
        run.voice(Operation.TTS_PLAY)
        hold.awaitEntered()
        run.cancel()
        hold.open()
        deliver()
        assertEquals(Result.STOPPED, done.single().result)
        assertTrue(done.single().released)
        assertTrue(tts.log.isEmpty())
        assertTrue(alarms.pending.isEmpty())
    }

    @Test fun cancelDuringInitReleasesTheInstance() {
        tts.init = null
        tts.openGate = Gate()
        val run = ttsRunner()
        run.voice(Operation.TTS_PLAY)
        tts.openGate!!.awaitEntered()
        run.cancel()
        assertTrue("cancel must not wait for the worker", main.isEmpty())
        tts.openGate!!.open()
        deliver()
        assertEquals(Result.STOPPED, done.single().result)
        assertEquals(listOf("open", "shutdown"), tts.log.toList())
        // A late init of the cancelled instance changes nothing.
        tts.callbacks!!.initialized(true)
        settle()
    }

    @Test fun cancelDuringFocusPreventsSpeech() {
        val run = ttsRunner()
        tts.onFocus = { run.cancel() }
        run.voice(Operation.TTS_PLAY)
        deliver()
        assertEquals(Result.STOPPED, done.single().result)
        assertEquals(
            listOf("open", "engine", "voices", "select:ru-RU-local", "current", "focus", "abandon", "shutdown"),
            tts.log.toList()
        )
        assertTrue(tts.utterances.isEmpty())
    }

    @Test fun cancelDuringPlaybackStopsAndDropsLateEnd() {
        tts.speakGate = Gate()
        tts.onSpeak = { callbacks, id -> callbacks.utterance(id, UtteranceEvent.START) }
        val run = ttsRunner()
        run.voice(Operation.TTS_PLAY)
        tts.speakGate!!.awaitEntered()
        run.cancel()
        tts.speakGate!!.open()
        deliver()
        assertEquals(Result.STOPPED, done.single().result)
        assertTrue(done.single().released)
        assertEquals(fullPlayback, tts.log.toList())
        tts.callbacks!!.utterance(tts.utterances.single(), UtteranceEvent.DONE)
        settle()
        assertEquals(1, done.size)
    }

    @Test fun deniedFocusOrAnyLossEndsWithoutResume() {
        tts.granted = false
        val denied = spoken()
        assertEquals(Result.NO_FOCUS, denied.result)
        assertEquals(
            listOf("open", "engine", "voices", "select:ru-RU-local", "current", "focus", "shutdown"), tts.log.toList()
        )
        assertTrue(tts.utterances.isEmpty())
        tts.granted = true
        tts.onSpeak = { callbacks, id ->
            callbacks.utterance(id, UtteranceEvent.START)
            tts.focusLost!!()
        }
        val lost = spoken()
        assertEquals(Result.NO_FOCUS, lost.result)
        assertTrue(lost.released)
        assertEquals(fullPlayback, tts.log.toList())
        assertEquals(1, tts.utterances.size)
    }

    @Test fun ttsExcludesEveryOtherOperationAndTheProbe() {
        tts.speakGate = Gate()
        tts.onSpeak = { callbacks, id -> callbacks.utterance(id, UtteranceEvent.START) }
        val run = ttsRunner()
        run.voice(Operation.TTS_PLAY)
        tts.speakGate!!.awaitEntered()
        // Runners of a recreated Activity share the gate.
        for (request in listOf(Request(Operation.MIC), Request(Operation.TONE), Request(Operation.SPEECH),
            Request(Operation.TEXT, "поставь таймер"), Request(Operation.TTS_CHECK), Request(Operation.TTS_PLAY))) {
            ttsRunner().start(request, {}) { reports += it.result to it.released }
        }
        assertEquals(ReleaseGate.Admission.BUSY, gate.admit())
        // A stopped run still holds the gate during its release.
        run.cancel()
        assertEquals(ReleaseGate.Admission.BUSY, gate.admit())
        tts.speakGate!!.open()
        drain()
        assertEquals(List(6) { Result.BUSY to true }, reports)
        assertEquals(Result.STOPPED, done.single().result)
        assertTrue(device.log.isEmpty())
        assertEquals(1, tts.utterances.size)
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        gate.withdraw()
    }

    @Test fun otherOperationsAndTheProbeExcludeTts() {
        device.startGate = Gate()
        start()
        device.startGate!!.awaitEntered()
        ttsRunner().voice(Operation.TTS_CHECK)
        runner.cancel()
        device.startGate!!.open()
        drain()
        assertEquals(Result.BUSY, done.single().result)
        // The background probe holds an admission: TTS gets BUSY and touches nothing.
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        done.clear()
        ttsRunner().voice(Operation.TTS_PLAY)
        deliver()
        assertEquals(Result.BUSY, done.single().result)
        gate.withdraw()
        assertTrue(tts.log.isEmpty())
    }

    @Test fun everyTtsReleaseStepRunsAndFailureClosesTheGate() {
        for (failing in listOf("stop", "abandon", "shutdown")) {
            val gate = ReleaseGate()
            tts.fail = setOf(failing)
            val completion = spoken(gate = gate)
            assertEquals(failing, Result.TTS_COMPLETED, completion.result)
            assertFalse(failing, completion.released)
            assertEquals(failing, listOf("stop", "abandon", "shutdown"), tts.log.takeLast(3))
            assertTrue(failing, gate.closed)
        }
    }

    @Test fun watchdogClosesTheGateWhenReleaseDoesNotReturn() {
        tts.init = false
        tts.shutdownGate = Gate()
        var notified = 0
        val watch = runner.watch { notified++ }
        ttsRunner().voice(Operation.TTS_PLAY)
        tts.shutdownGate!!.awaitEntered()
        // Before the limit the watchdog only arms again.
        alarms.fire()
        assertEquals(1, alarms.pending.size)
        assertTrue(main.isEmpty())
        assertFalse(gate.closed)
        tts.clock = 60_000
        alarms.fire()
        // The worker is still blocked, so wait for the main-thread callbacks only: the closure, then the report.
        deliver()
        deliver()
        assertEquals(1, notified)
        val expired = done.single()
        assertEquals(Result.RELEASE_FAILED, expired.result)
        assertFalse(expired.released)
        assertTrue(gate.closed)
        // The timer alone never makes the gate idle: the blocked run still owns it.
        assertTrue(gate.busy)
        tts.log.clear()
        done.clear()
        ttsRunner().voice(Operation.TTS_CHECK)
        deliver()
        assertEquals(Result.RELEASE_FAILED, done.single().result)
        assertTrue(tts.log.isEmpty())
        // The blocked call returns: no second report, and the gate stays closed.
        done.clear()
        tts.shutdownGate!!.open()
        drain()
        assertTrue(done.isEmpty())
        assertTrue(gate.closed)
        assertFalse(gate.busy)
        assertEquals(1, notified)
        watch.close()
    }

    @Test fun watchdogCoversABlockedSpeakCall() {
        tts.speakGate = Gate()
        ttsRunner().voice(Operation.TTS_PLAY)
        tts.speakGate!!.awaitEntered()
        tts.clock = 60_000
        alarms.fire()
        deliver()
        assertEquals(Result.RELEASE_FAILED, done.single().result)
        assertFalse(done.single().released)
        tts.speakGate!!.open()
        drain()
        assertEquals(1, done.size)
        // The returning worker still attempts every release step.
        assertEquals(listOf("stop", "abandon", "shutdown"), tts.log.takeLast(3))
        assertTrue(gate.closed)
    }

    /** T5: the release budget starts at the release. A blocked release ends after that budget, not at an earlier stage limit. */
    @Test fun releaseArmsTheWatchdogAgainAtTheReleaseLimit() {
        for (operation in listOf(Operation.TTS_CHECK, Operation.TTS_PLAY)) {
            val gate = ReleaseGate()
            tts.clock = 0
            tts.log.clear()
            done.clear()
            alarms.delays.clear()
            tts.shutdownGate = Gate()
            ttsRunner(gate).voice(operation)
            tts.shutdownGate!!.awaitEntered()
            assertEquals("$operation", AudioRunner.TTS_INIT_MILLIS + AudioRunner.TTS_RELEASE_MILLIS, alarms.delays.first())
            assertEquals("$operation", AudioRunner.TTS_RELEASE_MILLIS, alarms.delays.last())
            // The earlier alarm at the later limit is closed: only the release alarm is pending.
            assertEquals("$operation", 1, alarms.pending.size)
            // Before the release limit the watchdog only arms again.
            tts.clock = AudioRunner.TTS_RELEASE_MILLIS - 1
            alarms.fire()
            assertEquals("$operation", 1, alarms.pending.size)
            assertTrue("$operation", main.isEmpty())
            assertFalse("$operation", gate.closed)
            tts.clock = AudioRunner.TTS_RELEASE_MILLIS
            alarms.fire()
            deliver()
            val expired = done.single()
            assertEquals("$operation", Result.RELEASE_FAILED, expired.result)
            assertFalse("$operation", expired.released)
            assertTrue("$operation", gate.closed)
            // The blocked call returns: no second report and no alarm left.
            tts.shutdownGate!!.open()
            drain()
            assertEquals("$operation", 1, done.size)
            assertTrue("$operation", alarms.pending.isEmpty())
        }
    }

    /** T7: an open that throws may leave a partial instance. The run fails closed and claims no release. */
    @Test fun throwingOpenClosesTheGateWithoutAReleaseClaim() {
        for (failure in listOf(IllegalStateException("open"), SecurityException("open"), LinkageError("open"))) {
            val gate = ReleaseGate()
            tts.openFailure = failure
            val completion = spoken(gate = gate)
            assertEquals("$failure", Result.ERROR, completion.result)
            assertFalse("$failure", completion.released)
            assertEquals("$failure", listOf("open"), tts.log.toList())
            assertTrue("$failure", gate.closed)
            assertTrue("$failure", alarms.pending.isEmpty())
        }
        assertTrue(tts.utterances.isEmpty())
    }

    @Test fun ttsWithoutWatchdogFailsClosedAndWithoutEngineReportsInitFailure() {
        ttsRunner(watchdog = null).voice(Operation.TTS_PLAY)
        deliver()
        assertEquals(Result.ERROR, done.single().result)
        assertTrue(tts.log.isEmpty())
        done.clear()
        AudioRunner(device, worker, { main.add(it) }, gate, watchdog = alarms).voice(Operation.TTS_CHECK)
        deliver()
        assertEquals(Result.TTS_INIT_FAILED, done.single().result)
        assertFalse(gate.closed)
    }

    /** End to end: the session refuses the phrase until a positive check, and the status holds no phrase. */
    @Test fun sessionRunsCheckThenPhrase() {
        val rendered = mutableListOf<State>()
        val session = Session(ttsRunner(), { true }, {}, { rendered += it })
        session.dispatch(Event.TtsPlay)
        assertEquals(State(), rendered.last())
        session.dispatch(Event.TtsCheck)
        assertEquals(Operation.TTS_CHECK, rendered.last().operation)
        drain()
        assertEquals(Result.TTS_ELIGIBLE, rendered.last().result)
        session.dispatch(Event.TtsPlay)
        assertEquals(Operation.TTS_PLAY, rendered.last().operation)
        drain()
        val finished = rendered.last()
        assertEquals(Result.TTS_COMPLETED, finished.result)
        assertTrue(finished.idle)
        val status = finished.summary("0.4")
        assertTrue(status, status.startsWith("YJ 0.4 · TTS_COMPLETED · default com.example.tts"))
        assertFalse(status, status.contains("Проверка"))
        assertEquals(1, tts.utterances.size)
        session.close()
    }

    private companion object {
        val RU = TtsVoice("ru-RU-local", "ru", "RU", networkRequired = false, features = emptySet())
    }
}
