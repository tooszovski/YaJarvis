package local.yajarvis.session

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import local.yajarvis.speech.Decoded
import local.yajarvis.speech.Preparation
import local.yajarvis.speech.SpeechInput
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.Transcript
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Speech and typed operations of [AudioRunner]. Synthetic PCM, a fake clock and test-owned text only. */
class SpeechRunnerTest {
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

    private val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** [log] plus the health calls "preflight" and "issue", in call order. */
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private inner class Device : AudioDevice {
        @Volatile var clock = 0L
        var millisPerRead = 10L
        /** Clock advance inside start(): a slow recorder start. */
        var startMillis = 0L
        var chunk = 1024
        var value: Short = 7
        /** Overrides the count that read returns. */
        var count: Int? = null
        /** The read number that returns a recorder error. */
        var failRead: Int? = null
        var permittedCalls = 0
        var permitted: (Int) -> Boolean = { true }
        var preflightCalls = 0
        /** The preflight answer for each call number. */
        var preflight: (Int) -> RecordingIssue? = { null }
        /** The recording health that issue() reports, for the number of reads so far. */
        @Volatile var health: (Int) -> RecordingIssue? = { null }
        /** The next calls of issue() that report [RecordingIssue.UNKNOWN] before [health] applies. */
        @Volatile var unknownCalls = 0
        /** Clock advance inside issue(), by call number from 1: the time until the health answer returns. */
        @Volatile var issueDelay: (Int) -> Long = { 0L }
        @Volatile var issueCalls = 0
        /**
         * A platform buffer that keeps audio until a read takes it. Each issue() that reports UNKNOWN adds
         * [UNKNOWN_SAMPLES] samples of [MARKER]; read() returns them before new audio.
         */
        @Volatile var buffered = false
        @Volatile var backlog = 0
        /** The recorder does not override [Microphone.issue]: it has no platform health. */
        var healthless = false
        @Volatile var reads = 0
        /** The clock at the start of each read. */
        val readTimes: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        /** The buffer size of each read: the number of samples that the run asked for. */
        val requests: MutableList<Int> = Collections.synchronizedList(mutableListOf())
        /** Every buffer that a recorder received, once per identity. */
        val scratches: MutableList<ShortArray> = Collections.synchronizedList(mutableListOf())
        var focusGranted = true
        @Volatile var focusLost: (() -> Unit)? = null
        var noMicrophone = false
        var microphoneThrows: RuntimeException? = null
        var ready = true
        var startOk = true
        var fail = emptySet<String>()
        val gates = HashMap<String, Gate>()

        private fun note(name: String) {
            log += name
            events += name
        }

        private fun step(name: String) {
            note(name)
            gates[name]?.pass()
            if (name in fail) throw IllegalStateException(name)
        }

        override fun permitted() = permitted(++permittedCalls)
        override fun preflight(): RecordingIssue? {
            events += "preflight"
            return preflight(++preflightCalls)
        }
        override fun now() = clock
        override fun focus(lost: () -> Unit): Release? {
            note("focus")
            if (!focusGranted) return null
            focusLost = lost
            return Release { step("abandon") }
        }
        override fun microphone(): Microphone? {
            microphoneThrows?.let { throw it }
            if (noMicrophone) return null
            note("open")
            val recorder = Recorder()
            if (!healthless) return recorder
            return object : Microphone {
                override val ready get() = recorder.ready
                override fun start() = recorder.start()
                override fun read(buffer: ShortArray) = recorder.read(buffer)
                override fun stop() = recorder.stop()
                override fun release() = recorder.release()
            }
        }

        private inner class Recorder : Microphone {
            override val ready get() = this@Device.ready
            override fun start(): Boolean {
                note("start")
                clock += startMillis
                return startOk
            }
            override fun read(buffer: ShortArray): Int {
                note("read")
                gates["read"]?.pass()
                if (scratches.none { it === buffer }) scratches += buffer
                requests += buffer.size
                readTimes += clock
                reads++
                if (reads == failRead) return -1
                val n = count ?: minOf(chunk, buffer.size)
                val filled = minOf(maxOf(n, 0), buffer.size)
                // Buffered audio comes out first, in capture order.
                val old = minOf(backlog, filled)
                for (i in 0 until filled) buffer[i] = if (i < old) MARKER else value
                backlog -= old
                clock += millisPerRead
                return n
            }
            override fun issue(): RecordingIssue? {
                val call = ++issueCalls
                events += "issue"
                gates["issue"]?.pass()
                gates["issue$call"]?.pass()
                clock += issueDelay(call)
                val found = if (unknownCalls > 0) {
                    unknownCalls--
                    RecordingIssue.UNKNOWN
                } else {
                    health(reads)
                }
                if (buffered && found == RecordingIssue.UNKNOWN) backlog += UNKNOWN_SAMPLES
                return found
            }
            override fun stop() = step("stop")
            override fun release() = step("release")
        }
        override fun beeper(): Beeper {
            log += "beeper"
            return object : Beeper {
                override fun play(millis: Int) = true.also { log += "play" }
                override fun stop() = step("stopTone")
                override fun release() = step("releaseTone")
            }
        }
    }

    private inner class Speech : SpeechRecognizer {
        var preparation = Preparation.PREPARED
        var decoded: (SpeechInput) -> Decoded = { Decoded(Transcript.Text(SPOKEN), SpeechRelease.CONFIRMED) }
        var prepareGate: Gate? = null
        var decodeGate: Gate? = null
        var decodeThrows: Throwable? = null
        @Volatile var samples: ShortArray? = null
        @Volatile var count = 0
        @Volatile var copy: ShortArray? = null
        /** The value of the cancel callback when the call returned. */
        @Volatile var cancelledAtEnd = false

        override fun prepare(cancelled: () -> Boolean): Preparation {
            log += "prepare"
            prepareGate?.pass()
            return if (preparation == Preparation.PREPARED && cancelled()) Preparation.CANCELLED else preparation
        }

        override fun decode(input: SpeechInput, cancelled: () -> Boolean): Decoded {
            log += "decode"
            samples = input.samples
            count = input.count
            copy = input.samples.copyOf()
            decodeGate?.pass()
            decodeThrows?.let { throw it }
            cancelledAtEnd = cancelled()
            return if (cancelledAtEnd) Decoded(Transcript.Cancelled, SpeechRelease.CONFIRMED) else decoded(input)
        }
    }

    private val texts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var clarifyGate: Gate? = null
    private var clarifyThrows: RuntimeException? = null
    private val clarifier = Clarifier { text ->
        log += "clarify"
        texts += text
        clarifyGate?.pass()
        clarifyThrows?.let { throw it }
        CommandResult.Reply("? $text")
    }

    private val device = Device()
    private val speech = Speech()
    private val worker = Executors.newSingleThreadExecutor()
    private val gate = ReleaseGate()
    private val main = LinkedBlockingQueue<Runnable>()
    /** Every PCM buffer that a SPEECH run allocated. */
    private val pcms: MutableList<ShortArray> = Collections.synchronizedList(mutableListOf())
    private fun runner(
        gate: ReleaseGate = this.gate,
        worker: Executor = this.worker,
        recognizer: SpeechRecognizer? = speech,
        device: AudioDevice = this.device
    ) = AudioRunner(device, worker, { main.add(it) }, gate, recognizer, clarifier,
        captureMillis = 3000, pollMillis = 0, toneMillis = 1).also { run ->
        run.pcmBuffer = { size -> ShortArray(size).also { pcms += it } }
    }
    private val runner = runner()
    private val reports = mutableListOf<Completion>()
    private val phases = mutableListOf<Phase>()

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    private fun AudioRunner.begin(operation: Operation, text: String? = null) =
        start(Request(operation, text), { phases += it }) { reports += it }

    /** Waits for the report and runs every main-thread callback before it. */
    private fun deliver(): Completion {
        val before = reports.size
        while (reports.size == before) {
            val task = main.poll(5, TimeUnit.SECONDS)
            assertNotNull("no report", task)
            task!!.run()
        }
        return reports.last()
    }

    private fun settle() {
        settleWorker()
        drainMain()
    }

    /** Waits until the worker ran every task. Runs no main-thread callback. */
    private fun settleWorker() {
        worker.submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun drainMain() {
        while (true) (main.poll() ?: return).run()
    }

    @Test fun speechReleasesTheRecorderBeforeDecodeAndReportsTheRustResult() {
        runner.begin(Operation.SPEECH)
        val done = deliver()
        assertEquals(Result.ANSWER, done.result)
        assertTrue(done.released)
        assertEquals(SPOKEN, done.answer!!.text)
        assertEquals(CommandResult.Reply("? $SPOKEN"), done.answer!!.result)
        val order = log.filter { it != "read" }
        assertEquals(listOf("prepare", "focus", "open", "start", "stop", "release", "decode", "clarify", "abandon"), order)
        assertEquals(listOf(Phase.PREPARING, Phase.CAPTURING, Phase.DECODING, Phase.CLARIFYING, Phase.RELEASING), phases)
        assertEquals(listOf(SPOKEN), texts)
        assertFalse(gate.closed)
        assertFalse("the answer text must not reach toString", done.toString().contains(SPOKEN))
    }

    @Test fun oversizedChunksCannotExceedTheSampleCap() {
        device.millisPerRead = 0
        device.chunk = Int.MAX_VALUE
        runner.begin(Operation.SPEECH)
        assertEquals(Result.ANSWER, deliver().result)
        assertEquals(AudioRunner.SPEECH_SAMPLES, speech.count)
        assertEquals(48_000, AudioRunner.SPEECH_SAMPLES)
        assertEquals(AudioRunner.SPEECH_SAMPLES, speech.samples!!.size)
        assertEquals((AudioRunner.SPEECH_SAMPLES + 1023) / 1024, log.count { it == "read" })
    }

    @Test fun readCountOutsideTheScratchBufferIsACaptureFailure() {
        for (count in listOf(AudioRunner.SCRATCH_SAMPLES + 1, -3)) {
            log.clear()
            device.count = count
            runner().begin(Operation.SPEECH)
            assertEquals(Result.ERROR, deliver().result)
            assertFalse("decode" in log)
            assertEquals(listOf("stop", "release", "abandon"), log.takeLast(3))
        }
    }

    /**
     * YJ-129: no read starts at or after the end of the 3 s window, and a read that returns at or after it is
     * discarded. Every decoded sample was read before the window end.
     */
    @Test fun noReadStartsAfterTheDeadlineAndALateReadIsDiscarded() {
        device.millisPerRead = 1000
        runner.begin(Operation.SPEECH)
        assertEquals(Result.ANSWER, deliver().result)
        assertEquals(listOf(0L, 1000L, 2000L), device.readTimes.toList())
        // The third read returns at 3000: its chunk never counts.
        assertEquals(2 * 1024, speech.count)
        runner.cancel()
        settle()
        // Reads that return at 999, 1998 and 2997 count. The fourth starts at 2997 and returns at 3996.
        reset()
        device.millisPerRead = 999
        runner().begin(Operation.SPEECH)
        assertEquals(Result.ANSWER, deliver().result)
        assertEquals(listOf(0L, 999L, 1998L, 2997L), device.readTimes.toList())
        assertEquals(3 * 1024, speech.count)
        assertFalse(speech.copy!!.drop(speech.count).any { it != 0.toShort() })
    }

    @Test fun permissionRevokedDuringLateReadDiscardsEarlierPcm() {
        device.millisPerRead = 1000
        device.permitted = { device.reads < 3 }
        runner.begin(Operation.SPEECH)
        val done = deliver()
        assertEquals(Result.DENIED, done.result)
        assertTrue(done.released)
        assertNull(done.answer)
        assertEquals(3, device.reads)
        assertFalse("decode" in log)
        assertFalse("clarify" in log)
        assertEquals(listOf("stop", "release", "abandon"), log.takeLast(3))
        assertNoAudioLeft("permission revoked during late read")
        assertFalse(gate.closed)
    }

    @Test fun unhealthyStateDuringLateReadDiscardsEarlierPcm() {
        for (issue in RecordingIssue.entries) {
            reset()
            device.millisPerRead = 1000
            device.health = { reads -> if (reads >= 3) issue else null }
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals(issue.name, Result.ERROR, done.result)
            assertTrue(issue.name, done.released)
            assertNull(issue.name, done.answer)
            assertEquals(issue.name, 3, device.reads)
            assertFalse(issue.name, "decode" in log)
            assertFalse(issue.name, "clarify" in log)
            assertEquals(issue.name, listOf("stop", "release", "abandon"), log.takeLast(3))
            assertNoAudioLeft(issue.name)
            assertFalse(issue.name, gate.closed)
            run.cancel()
            settle()
        }
    }

    /** YJ-129: each read asks for at most the remaining capacity, so the reads never take more than 48,000 samples. */
    @Test fun readRequestsNeverExceedTheRemainingCapacity() {
        for (chunk in listOf(Int.MAX_VALUE, 1000, 700)) {
            reset()
            device.millisPerRead = 0
            device.chunk = chunk
            val run = runner()
            run.begin(Operation.SPEECH)
            assertEquals("chunk=$chunk", Result.ANSWER, deliver().result)
            assertEquals("chunk=$chunk", AudioRunner.SPEECH_SAMPLES, speech.count)
            var taken = 0
            for (asked in device.requests.toList()) {
                assertTrue("chunk=$chunk", asked in 1..AudioRunner.SCRATCH_SAMPLES)
                assertTrue("chunk=$chunk", asked <= AudioRunner.SPEECH_SAMPLES - taken)
                taken += minOf(chunk, asked)
            }
            assertEquals("chunk=$chunk", AudioRunner.SPEECH_SAMPLES, taken)
            if (chunk == Int.MAX_VALUE) assertEquals(AudioRunner.SPEECH_SAMPLES % AudioRunner.SCRATCH_SAMPLES, device.requests.last())
            assertNoAudioLeft("chunk=$chunk")
            run.cancel()
            settle()
        }
    }

    @Test fun heldRecorderReleaseKeepsDecodeFromStarting() {
        val held = Gate()
        device.gates["release"] = held
        runner.begin(Operation.SPEECH)
        held.awaitEntered()
        Thread.sleep(50)
        assertFalse("decode" in log)
        held.open()
        assertEquals(Result.ANSWER, deliver().result)
        assertTrue(log.indexOf("release") < log.indexOf("decode"))
    }

    @Test fun pcmStaysUnchangedUntilDecodeReturnsThenIsZero() {
        val held = Gate()
        speech.decodeGate = held
        runner.begin(Operation.SPEECH)
        held.awaitEntered()
        runner.cancel()
        Thread.sleep(50)
        val pcm = speech.samples!!
        assertArrayEquals("cancel must not clear borrowed PCM", speech.copy, pcm)
        assertTrue(pcm.take(speech.count).all { it == 7.toShort() })
        held.open()
        val done = deliver()
        assertEquals(Result.STOPPED, done.result)
        assertNull(done.answer)
        assertTrue(pcm.all { it == 0.toShort() })
        assertFalse("clarify" in log)
    }

    @Test fun cancellationInEachPhaseSuppressesContent() {
        val phases = listOf<(Gate) -> Unit>(
            { speech.prepareGate = it },
            { device.gates["stop"] = it },
            { speech.decodeGate = it },
            { clarifyGate = it }
        )
        for ((index, hold) in phases.withIndex()) {
            log.clear()
            speech.prepareGate = null
            speech.decodeGate = null
            clarifyGate = null
            device.gates.clear()
            val held = Gate()
            hold(held)
            val run = runner()
            run.begin(Operation.SPEECH)
            held.awaitEntered()
            run.cancel()
            held.open()
            val done = deliver()
            assertEquals("phase $index", Result.STOPPED, done.result)
            assertTrue(done.released)
            assertNull(done.answer)
            if (index == 0) assertFalse("focus" in log)
            if (index < 2) assertFalse("decode" in log)
            if (index < 3) assertFalse("clarify" in log)
            settle()
        }
        assertFalse(gate.closed)
    }

    @Test fun focusLossDuringDecodeOrClarificationCancels() {
        for (decode in listOf(true, false)) {
            log.clear()
            val held = Gate()
            speech.decodeGate = if (decode) held else null
            clarifyGate = if (decode) null else held
            val run = runner()
            run.begin(Operation.SPEECH)
            held.awaitEntered()
            device.focusLost!!()
            held.open()
            val done = deliver()
            assertEquals(Result.NO_FOCUS, done.result)
            assertNull(done.answer)
            assertEquals(!decode, "clarify" in log)
            run.cancel()
            settle()
        }
    }

    @Test fun eachFailedReleaseClosesTheGateAndEveryOtherReleaseRuns() {
        for (failing in listOf("stop", "release", "abandon")) {
            log.clear()
            val gate = ReleaseGate()
            device.fail = setOf(failing)
            runner(gate).begin(Operation.SPEECH)
            val done = deliver()
            assertFalse(failing, done.released)
            assertNull(failing, done.answer)
            assertTrue(failing, gate.closed)
            assertTrue(failing, listOf("stop", "release", "abandon").all { it in log })
            if (failing != "abandon") assertFalse("decode must not run after an unconfirmed recorder release", "decode" in log)
            settle()
            assertEquals(1, reports.count { it === done })
        }
    }

    @Test fun unconfirmedDecoderReleaseClosesTheGate() {
        for (release in listOf(SpeechRelease.FAILED, SpeechRelease.BLOCKED)) {
            log.clear()
            val gate = ReleaseGate()
            speech.decoded = { Decoded(Transcript.Unavailable, release) }
            runner(gate).begin(Operation.SPEECH)
            val done = deliver()
            assertFalse(done.released)
            assertNull(done.answer)
            assertTrue(gate.closed)
            assertEquals(listOf("decode", "abandon"), log.takeLast(2))
            assertFalse("clarify" in log)
        }
        log.clear()
        val gate = ReleaseGate()
        speech.preparation = Preparation.BLOCKED
        runner(gate).begin(Operation.SPEECH)
        assertFalse(deliver().released)
        assertTrue(gate.closed)
        assertEquals(listOf("prepare"), log.toList())
    }

    @Test fun decoderThatThrowsIsAnUnconfirmedRelease() {
        speech.decodeThrows = IllegalStateException("native")
        runner.begin(Operation.SPEECH)
        val done = deliver()
        assertFalse(done.released)
        assertTrue(gate.closed)
        assertTrue(speech.samples!!.all { it == 0.toShort() })
    }

    @Test fun typedFallbackFollowsSpeechFailuresWithConfirmedCleanup() {
        val failures = listOf(
            Result.SPEECH_UNAVAILABLE to { speech.preparation = Preparation.UNAVAILABLE },
            Result.SPEECH_UNAVAILABLE to { speech.decoded = { Decoded(Transcript.Unavailable, SpeechRelease.CONFIRMED) } },
            Result.NO_SPEECH to { speech.decoded = { Decoded(Transcript.NoSpeech, SpeechRelease.CONFIRMED) } }
        )
        for ((expected, setup) in failures) {
            speech.preparation = Preparation.PREPARED
            speech.decoded = { Decoded(Transcript.Text(SPOKEN), SpeechRelease.CONFIRMED) }
            setup()
            val run = runner()
            run.begin(Operation.SPEECH)
            assertEquals(expected, deliver().result)
            run.cancel()
            run.begin(Operation.TEXT, "поставь таймер")
            assertEquals(Result.ANSWER, deliver().result)
            run.cancel()
        }
        val missing = runner(recognizer = null)
        log.clear()
        missing.begin(Operation.SPEECH)
        assertEquals(Result.SPEECH_UNAVAILABLE, deliver().result)
        assertTrue(log.isEmpty())
        missing.cancel()
        missing.begin(Operation.TEXT, "включи")
        assertEquals(CommandResult.Reply("? включи"), deliver().answer!!.result)
        assertFalse(gate.closed)
    }

    @Test fun typedTextAndTranscriptShareValidationAndClarifier() {
        speech.decoded = { Decoded(Transcript.Text(" $SPOKEN "), SpeechRelease.CONFIRMED) }
        runner.begin(Operation.SPEECH)
        val spoken = deliver()
        runner.cancel()
        runner.begin(Operation.TEXT, "\t$SPOKEN  ")
        val typed = deliver()
        runner.cancel()
        assertEquals(listOf(SPOKEN, SPOKEN), texts)
        assertEquals(spoken.answer!!.result, typed.answer!!.result)
        assertEquals(spoken.answer!!.text, typed.answer!!.text)
        for (bad in listOf("   ", "x".repeat(Clarifier.LIMIT + 1), "a\uD800")) {
            runner.begin(Operation.TEXT, bad)
            val done = deliver()
            runner.cancel()
            assertEquals(Result.INVALID_INPUT, done.result)
            assertNull(done.answer)
        }
        speech.decoded = { Decoded(Transcript.Text("я".repeat(Clarifier.LIMIT + 1)), SpeechRelease.CONFIRMED) }
        runner.begin(Operation.SPEECH)
        assertEquals(Result.INVALID_INPUT, deliver().result)
        assertEquals(2, texts.size)
    }

    @Test fun typedTextUsesTheWorkerAndNeverTheCaller() {
        val queued = mutableListOf<Runnable>()
        val run = runner(worker = { queued += it })
        run.begin(Operation.TEXT, "включи")
        assertTrue(texts.isEmpty())
        assertEquals(1, queued.size)
        queued.single().run()
        assertEquals(Result.ANSWER, deliver().result)
        assertEquals(listOf(Phase.CLARIFYING, Phase.RELEASING), phases)
        assertFalse("focus" in log)
    }

    @Test fun permissionLossStopsReadsAndReleases() {
        device.permitted = { it < 4 }
        runner.begin(Operation.SPEECH)
        assertEquals(Result.DENIED, deliver().result)
        assertEquals(listOf("stop", "release", "abandon"), log.takeLast(3))
        assertFalse("decode" in log)
        log.clear()
        device.permitted = { false }
        val second = runner()
        second.begin(Operation.SPEECH)
        assertEquals(Result.DENIED, deliver().result)
        assertFalse("focus" in log)
        second.cancel()
        log.clear()
        device.permitted = { true }
        device.microphoneThrows = SecurityException("RECORD_AUDIO")
        second.begin(Operation.SPEECH)
        assertEquals(Result.DENIED, deliver().result)
        assertEquals(listOf("prepare", "focus", "abandon"), log.toList())
        assertFalse(gate.closed)
    }

    @Test fun silentOrMissingPcmIsNotDecoded() {
        device.value = 0
        runner.begin(Operation.SPEECH)
        assertEquals(Result.ZERO_PCM, deliver().result)
        runner.cancel()
        device.count = 0
        runner.begin(Operation.SPEECH)
        assertEquals(Result.NO_DATA, deliver().result)
        assertFalse("decode" in log)
    }

    @Test fun resourceErrorsEndSafely() {
        val cases = listOf<Pair<Result, () -> Unit>>(
            Result.NO_FOCUS to { device.focusGranted = false },
            Result.ERROR to { device.noMicrophone = true },
            Result.ERROR to { device.ready = false },
            Result.ERROR to { device.startOk = false }
        )
        for ((expected, setup) in cases) {
            device.focusGranted = true
            device.noMicrophone = false
            device.ready = true
            device.startOk = true
            setup()
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals(expected, done.result)
            assertTrue(done.released)
            run.cancel()
        }
        assertFalse("decode" in log)
        assertFalse(gate.closed)
        for (failure in listOf<() -> Unit>({ throw RejectedExecutionException() }, { throw IllegalStateException() })) {
            val rejecting = runner(worker = { failure() })
            rejecting.begin(Operation.SPEECH)
            assertEquals(Result.ERROR, deliver().result)
            rejecting.cancel()
            runner.begin(Operation.TEXT, "включи")
            val next = deliver()
            assertEquals("a rejected run must not keep the admission", Result.ANSWER, next.result)
            assertEquals(CommandResult.Reply("? включи"), next.answer!!.result)
            runner.cancel()
        }
    }

    /** Restores the retry case of the removed ClarifyGateTest: a failed call, then a successful call. */
    @Test fun aFailedClarificationIsContainedAndTheNextOneSucceeds() {
        clarifyThrows = IllegalStateException("core")
        runner.begin(Operation.TEXT, "включи")
        val failed = deliver()
        assertEquals(Result.ANSWER, failed.result)
        assertEquals(CommandResult.Error, failed.answer!!.result)
        assertTrue(failed.released)
        runner.cancel()
        clarifyThrows = null
        runner.begin(Operation.TEXT, "поставь таймер")
        val next = deliver()
        assertEquals(CommandResult.Reply("? поставь таймер"), next.answer!!.result)
        assertEquals(listOf("включи", "поставь таймер"), texts)
        assertFalse(gate.closed)
    }

    /** Restores the stale failure case of the removed ClarifyGateTest. */
    @Test fun aStaleClarificationFailureIsDroppedAndHoldsTheGateUntilItReturns() {
        val held = Gate()
        clarifyGate = held
        clarifyThrows = IllegalStateException("core")
        runner.begin(Operation.TEXT, "включи")
        held.awaitEntered()
        runner.cancel()
        runner.begin(Operation.TEXT, "поставь таймер")
        assertEquals("the stale call still owns the gate", Result.BUSY, deliver().result)
        runner.cancel()
        held.open()
        val stale = deliver()
        assertEquals(Result.STOPPED, stale.result)
        assertNull(stale.answer)
        assertTrue(stale.released)
        clarifyGate = null
        clarifyThrows = null
        runner.begin(Operation.TEXT, "поставь таймер")
        assertEquals(CommandResult.Reply("? поставь таймер"), deliver().answer!!.result)
        assertEquals(listOf("включи", "поставь таймер"), texts)
    }

    /** AC8, AC9: a focus loss after the worker formed the report, but before its delivery, drops the answer. */
    @Test fun focusLossAfterTheReportIsQueuedDropsTheAnswer() {
        for (operation in listOf(Operation.SPEECH, Operation.TEXT)) {
            log.clear()
            val run = runner()
            if (operation == Operation.SPEECH) run.begin(operation) else run.begin(operation, SPOKEN)
            settleWorker()
            assertFalse("the report must wait on the dispatch thread", reports.any { it.answer != null })
            if (operation == Operation.SPEECH) device.focusLost!!() else run.cancel()
            val done = deliver()
            assertNull(operation.name, done.answer)
            assertEquals(operation.name, if (operation == Operation.SPEECH) Result.NO_FOCUS else Result.STOPPED, done.result)
            assertTrue("the release status stays", done.released)
            run.cancel()
            settle()
        }
        assertFalse(gate.closed)
    }

    /** AC12: the PCM is zero before the Rust call starts, also when the call blocks. */
    @Test fun pcmIsZeroBeforeClarificationStarts() {
        val held = Gate()
        clarifyGate = held
        runner.begin(Operation.SPEECH)
        held.awaitEntered()
        val pcm = speech.samples!!
        assertTrue("PCM must be cleared after decode and before Rust", pcm.all { it == 0.toShort() })
        runner.cancel()
        held.open()
        assertEquals(Result.STOPPED, deliver().result)
    }

    /** AC3: a permission check that returns after the deadline starts no further read. */
    @Test fun noReadStartsWhenThePermissionCheckPassesTheDeadline() {
        // Calls: 1 before focus, 2 before the recorder opens, 3 before it starts, then one after each health poll:
        // 4 before the first read, 5 before the second.
        device.permitted = { call ->
            if (call == 5) device.clock += 3000
            true
        }
        runner.begin(Operation.SPEECH)
        assertEquals(Result.ANSWER, deliver().result)
        assertEquals(1, log.count { it == "read" })
        assertEquals(1024, speech.count)
    }

    /** AC9, AC15: a recreated Activity shows the release of the earlier run and starts nothing until it ends. */
    @Test fun recreatedSessionShowsThePriorReleaseUntilItEnds() {
        for (fails in listOf(false, true)) {
            log.clear()
            val gate = ReleaseGate()
            val held = Gate()
            device.gates.clear()
            device.gates["release"] = held
            device.fail = if (fails) setOf("release") else emptySet()
            val first = Session(runner(gate), { true }, { fail("no permission request") }) {}
            first.dispatch(Event.Speech(true))
            held.awaitEntered()
            first.close()
            var shown = State()
            val second = Session(runner(gate), { true }, { fail("no permission request") }) { shown = it }
            drainMain()
            assertTrue("fails=$fails", shown.releasing)
            assertFalse(shown.idle)
            assertEquals("YJ 0.3 · RELEASING", shown.summary("0.3"))
            for (event in listOf(Event.Speech(true), Event.Text("включи"), Event.Mic(true), Event.Tone, Event.Clear,
                Event.Permission(true), Event.Interrupt(Stop.BACK), Event.Interrupt(Stop.USER))) {
                second.dispatch(event)
                assertTrue(event.toString(), shown.releasing)
                assertFalse(event.toString(), shown.idle)
            }
            held.open()
            settle()
            assertFalse(shown.releasing)
            assertEquals(fails, shown.blocked)
            assertEquals(if (fails) Result.RELEASE_FAILED else Result.READY, shown.result)
            assertEquals(!fails, shown.idle)
            assertEquals("one run only", 1, log.count { it == "prepare" })
            assertFalse("decode" in log)
            second.close()
            drainMain()
        }
    }

    @Test fun secondRequestIsRejectedAndNotQueued() {
        val held = Gate()
        speech.decodeGate = held
        runner.begin(Operation.SPEECH)
        held.awaitEntered()
        val recreated = runner()
        recreated.begin(Operation.TEXT, "включи")
        assertEquals(Result.BUSY, deliver().result)
        assertTrue(texts.isEmpty())
        recreated.cancel()
        held.open()
        assertEquals(Result.ANSWER, deliver().result)
        settle()
        assertEquals(listOf(SPOKEN), texts)
        recreated.begin(Operation.TEXT, "включи")
        assertEquals(Result.ANSWER, deliver().result)
    }

    @Test fun closedGateRefusesTypedText() {
        device.fail = setOf("abandon")
        runner.begin(Operation.SPEECH)
        deliver()
        runner.cancel()
        texts.clear()
        runner.begin(Operation.TEXT, "включи")
        val done = deliver()
        assertEquals(Result.RELEASE_FAILED, done.result)
        assertNull(done.answer)
        assertTrue(texts.isEmpty())
    }

    @Test fun probesNeverCallSpeech() {
        runner.begin(Operation.MIC)
        assertEquals(Result.SIGNAL, deliver().result)
        runner.cancel()
        runner.begin(Operation.TONE)
        assertEquals(Result.TONE_END, deliver().result)
        assertFalse(log.any { it == "prepare" || it == "decode" || it == "clarify" })
        assertTrue(phases.isEmpty())
    }

    @Test fun staleProgressAfterCancelIsNotDelivered() {
        val held = Gate()
        speech.prepareGate = held
        runner.begin(Operation.SPEECH)
        held.awaitEntered()
        main.poll(5, TimeUnit.SECONDS)!!.run()
        assertEquals(listOf(Phase.PREPARING), phases.toList())
        runner.cancel()
        held.open()
        assertEquals(Result.STOPPED, deliver().result)
        assertEquals(listOf(Phase.PREPARING), phases.toList())
    }

    /** Clears the logs and the recorder script between the cases of one test. */
    private fun reset() {
        log.clear()
        events.clear()
        pcms.clear()
        speech.copy = null
        speech.count = 0
        device.clock = 0
        device.millisPerRead = 10
        device.chunk = 1024
        device.startMillis = 0
        device.scratches.clear()
        device.readTimes.clear()
        device.requests.clear()
        device.reads = 0
        device.permittedCalls = 0
        device.permitted = { true }
        device.preflightCalls = 0
        device.preflight = { null }
        device.health = { null }
        device.unknownCalls = 0
        device.issueDelay = { 0L }
        device.issueCalls = 0
        device.buffered = false
        device.backlog = 0
        device.failRead = null
        device.fail = emptySet()
        device.gates.clear()
    }

    /** The PCM of each run and every read buffer are zero. At least one run allocated PCM. */
    private fun assertNoAudioLeft(label: String) {
        assertTrue(label, pcms.isNotEmpty())
        assertTrue("$label: PCM", pcms.all { pcm -> pcm.all { it == 0.toShort() } })
        assertTrue("$label: read buffer", device.scratches.all { buffer -> buffer.all { it == 0.toShort() } })
    }

    /** YJ-125 A7: a platform condition before the capture opens no recorder. The first check also takes no focus. */
    @Test fun preflightIssueOpensNoRecorder() {
        for (issue in RecordingIssue.entries) {
            reset()
            device.preflight = { issue }
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals(issue.name, Result.ERROR, done.result)
            assertTrue(issue.name, done.released)
            assertNull(issue.name, done.answer)
            assertEquals(issue.name, listOf("prepare"), log.toList())
            run.cancel()
            settle()
        }
        // The second preflight runs after the focus, immediately before the recorder opens.
        reset()
        device.preflight = { call -> if (call == 2) RecordingIssue.MUTED else null }
        runner.begin(Operation.SPEECH)
        assertEquals(Result.ERROR, deliver().result)
        assertEquals(listOf("prepare", "focus", "abandon"), log.toList())
        assertEquals(listOf("preflight", "focus", "preflight", "abandon"), events.toList())
        assertFalse(gate.closed)
    }

    /**
     * YJ-125 A7: each reported issue during the capture ends it before the next read, and a later healthy poll never
     * resumes it. UNKNOWN here comes after healthy checks: an earlier healthy state does not cover a stale one.
     */
    @Test fun healthIssueDuringCaptureStopsReadsBeforeDecode() {
        for (issue in RecordingIssue.entries) {
            reset()
            device.health = { reads -> if (reads == 2) issue else null }
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals(issue.name, Result.ERROR, done.result)
            assertTrue(issue.name, done.released)
            assertNull(issue.name, done.answer)
            assertEquals(issue.name, 2, log.count { it == "read" })
            assertFalse(issue.name, "decode" in log)
            assertEquals(issue.name, listOf("stop", "release", "abandon"), log.takeLast(3))
            assertNoAudioLeft(issue.name)
            run.cancel()
            settle()
        }
        assertFalse(gate.closed)
    }

    /** YJ-125: the last chunk counts only with a good health after it. The check runs before the recorder stops. */
    @Test fun healthIssueAfterTheLastReadDiscardsTheCapture() {
        for (atCap in listOf(false, true)) {
            reset()
            // 999: the third read returns at 2997, inside the window, so the poll after it decides.
            device.millisPerRead = if (atCap) 0 else 999
            device.chunk = if (atCap) Int.MAX_VALUE else 1024
            val last = if (atCap) (AudioRunner.SPEECH_SAMPLES + 1023) / 1024 else 3
            device.health = { reads -> if (reads >= last) RecordingIssue.SILENCED else null }
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals("atCap=$atCap", Result.ERROR, done.result)
            assertTrue(done.released)
            assertEquals(last, log.count { it == "read" })
            assertFalse("decode" in log)
            assertTrue(events.lastIndexOf("issue") < events.indexOf("stop"))
            assertNoAudioLeft("atCap=$atCap")
            run.cancel()
            settle()
        }
    }

    /**
     * YJ-129 HIGH: the platform cannot prove which buffered samples came before a valid health. So the first poll
     * after the start must be known and good: one UNKNOWN ends the attempt with no read, no decode and no second poll,
     * also when a healthy answer would follow inside the old 500 ms settle time. The fake platform buffer holds the
     * marked audio of each UNKNOWN poll; the run never reads it.
     */
    @Test fun anInitialUnknownRefusesWithoutAReadEvenWhenHealthWouldFollow() {
        for (unknowns in listOf(1, 2, 4, Int.MAX_VALUE)) {
            reset()
            val label = "unknowns=$unknowns"
            device.buffered = true
            device.unknownCalls = unknowns
            device.issueDelay = { 100L }
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals(label, Result.ERROR, done.result)
            assertTrue(label, done.released)
            assertNull(label, done.answer)
            assertEquals(label, 1, device.issueCalls)
            assertTrue("$label: the platform buffer held audio of the unknown interval", device.backlog > 0)
            assertFalse(label, "read" in log)
            assertFalse(label, "decode" in log)
            assertEquals(label, listOf("stop", "release", "abandon"), log.takeLast(3))
            assertNoAudioLeft(label)
            run.cancel()
            settle()
        }
        assertFalse(gate.closed)
    }

    /** YJ-129 HIGH: audio of an UNKNOWN poll stays in the platform buffer and never reaches decode, on any path. */
    @Test fun bufferedAudioOfAnUnknownPollNeverReachesDecode() {
        // Healthy from the first poll: decode gets only new audio, and nothing of an unknown interval exists.
        reset()
        device.buffered = true
        val healthy = runner()
        healthy.begin(Operation.SPEECH)
        assertEquals(Result.ANSWER, deliver().result)
        assertFalse(speech.copy!!.contains(MARKER))
        healthy.cancel()
        settle()
        // UNKNOWN after healthy polls: the run ends before it reads the marked audio.
        reset()
        device.buffered = true
        device.health = { reads -> if (reads == 2) RecordingIssue.UNKNOWN else null }
        val later = runner()
        later.begin(Operation.SPEECH)
        val done = deliver()
        assertEquals(Result.ERROR, done.result)
        assertEquals(2, device.reads)
        assertEquals(UNKNOWN_SAMPLES, device.backlog)
        assertFalse("decode" in log)
        assertNull(speech.copy)
        assertNoAudioLeft("later unknown")
    }

    /**
     * YJ-129: the first health answer must return before [AudioRunner.FIRST_HEALTH_MILLIS] after the start call.
     * A later answer, also a healthy one, refuses the attempt. A slow start uses the same limit and polls nothing.
     */
    @Test fun aLateFirstHealthAnswerRefusesTheAttempt() {
        val limit = AudioRunner.FIRST_HEALTH_MILLIS
        for ((delay, admitted) in listOf(limit - 1 to true, limit to false, 3000L to false)) {
            reset()
            val label = "delay=$delay"
            device.issueDelay = { call -> if (call == 1) delay else 0L }
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            if (admitted) {
                assertEquals(label, Result.ANSWER, done.result)
                assertEquals(label, limit - 1, device.readTimes.first())
            } else {
                assertEquals(label, Result.ERROR, done.result)
                assertTrue(label, done.released)
                assertEquals(label, 1, device.issueCalls)
                assertFalse(label, "read" in log)
                assertFalse(label, "decode" in log)
                assertEquals(label, listOf("stop", "release", "abandon"), log.takeLast(3))
                assertNoAudioLeft(label)
            }
            run.cancel()
            settle()
        }
        for (startMillis in listOf(limit, 3000L)) {
            reset()
            device.startMillis = startMillis
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals("start=$startMillis", Result.ERROR, done.result)
            assertFalse("start=$startMillis", "issue" in events)
            assertFalse("start=$startMillis", "read" in log)
            assertEquals("start=$startMillis", listOf("stop", "release", "abandon"), log.takeLast(3))
            run.cancel()
            settle()
        }
    }

    /**
     * YJ-129: a healthy poll that returns at or after the window end authorizes no read. It still confirms the chunks
     * before it. Poll 3 follows read 2 at 20 ms.
     */
    @Test fun aHealthyPollThatReturnsAtTheDeadlineAuthorizesNoRead() {
        for ((returnsAt, reads) in listOf(2999L to 3, 3000L to 2)) {
            reset()
            val label = "returnsAt=$returnsAt"
            device.issueDelay = { call -> if (call == 3) returnsAt - 20 else 0L }
            val run = runner()
            run.begin(Operation.SPEECH)
            assertEquals(label, Result.ANSWER, deliver().result)
            assertEquals(label, reads, device.reads)
            assertTrue(label, device.readTimes.all { it < 3000 })
            // With three reads, the third returns at 3009 and is discarded.
            assertEquals(label, 2 * 1024, speech.count)
            assertEquals(label, if (reads == 3) 4 else 3, device.issueCalls)
            run.cancel()
            settle()
        }
    }

    /** YJ-129 item 3: a mute, a screen-off or a permission loss while the recorder is created starts no recording. */
    @Test fun aChangeDuringTheRecorderOpenStartsNoRecording() {
        for (issue in listOf(RecordingIssue.MUTED, RecordingIssue.SCREEN_OFF, RecordingIssue.UNKNOWN)) {
            reset()
            // Calls: 1 before the focus, 2 before the open, 3 after the open and before the start.
            device.preflight = { call -> if (call == 3) issue else null }
            val run = runner()
            run.begin(Operation.SPEECH)
            val done = deliver()
            assertEquals(issue.name, Result.ERROR, done.result)
            assertTrue(issue.name, done.released)
            assertEquals(issue.name, listOf("prepare", "focus", "open", "release", "abandon"), log.toList())
            assertEquals(issue.name, 3, device.preflightCalls)
            assertNoAudioLeft(issue.name)
            run.cancel()
            settle()
        }
        // Permission calls: 1 before the focus, 2 before the open, 3 after the open.
        reset()
        device.permitted = { it < 3 }
        runner.begin(Operation.SPEECH)
        val denied = deliver()
        assertEquals(Result.DENIED, denied.result)
        assertTrue(denied.released)
        assertEquals(listOf("prepare", "focus", "open", "release", "abandon"), log.toList())
        assertFalse(gate.closed)
    }

    /** YJ-129 item 3: a permission loss during an unknown or unhealthy poll ends with DENIED and prompt cleanup. */
    @Test fun aPermissionLossDuringAnUnhealthyPollIsDenied() {
        // Calls 1 to 3 come before the start. Call 4 follows the first health poll.
        reset()
        device.unknownCalls = Int.MAX_VALUE
        device.permitted = { it < 4 }
        val first = runner()
        first.begin(Operation.SPEECH)
        val done = deliver()
        assertEquals(Result.DENIED, done.result)
        assertTrue(done.released)
        assertEquals(1, device.issueCalls)
        assertFalse("read" in log)
        assertEquals(listOf("stop", "release", "abandon"), log.takeLast(3))
        first.cancel()
        settle()
        // After one read: an UNKNOWN poll with a revoked permission is DENIED, not ERROR.
        reset()
        device.health = { reads -> if (reads == 1) RecordingIssue.UNKNOWN else null }
        device.permitted = { it < 5 }
        val later = runner()
        later.begin(Operation.SPEECH)
        assertEquals(Result.DENIED, deliver().result)
        assertEquals(1, device.reads)
        assertFalse("decode" in log)
        assertNoAudioLeft("later")
        assertFalse(gate.closed)
    }

    /** YJ-125: unknown health refuses. A recorder or a device without platform health never captures a command. */
    @Test fun missingPlatformHealthRefusesTheCapture() {
        device.healthless = true
        runner.begin(Operation.SPEECH)
        val done = deliver()
        assertEquals(Result.ERROR, done.result)
        assertTrue(done.released)
        assertFalse("read" in log)
        assertFalse("decode" in log)
        assertEquals(listOf("stop", "release", "abandon"), log.takeLast(3))
        runner.cancel()
        settle()
        device.healthless = false
        log.clear()
        val plain = object : AudioDevice {
            override fun permitted() = device.permitted()
            override fun focus(lost: () -> Unit) = device.focus(lost)
            override fun microphone() = device.microphone()
            override fun beeper() = device.beeper()
            override fun now() = device.now()
        }
        val run = runner(device = plain)
        run.begin(Operation.SPEECH)
        assertEquals(Result.ERROR, deliver().result)
        assertEquals(listOf("prepare"), log.toList())
        assertFalse(gate.closed)
    }

    /**
     * YJ-125 A6, YJ-129: a cancellation during a health poll that then returns healthy, or during the permission check
     * after it, starts no further read. Poll 1 precedes the first read; poll 3 follows read 2.
     */
    @Test fun cancellationAroundAHealthyPollStartsNoFurtherRead() {
        for (call in listOf(1, 3)) {
            reset()
            val label = "poll $call"
            val held = Gate()
            device.gates["issue$call"] = held
            val run = runner()
            run.begin(Operation.SPEECH)
            held.awaitEntered()
            run.cancel()
            held.open()
            val done = deliver()
            assertEquals(label, Result.STOPPED, done.result)
            assertTrue(label, done.released)
            assertEquals(label, call - 1, device.reads)
            assertEquals(label, call, device.issueCalls)
            assertFalse(label, "decode" in log)
            assertEquals(label, listOf("stop", "release", "abandon"), log.takeLast(3))
            assertNoAudioLeft(label)
            settle()
        }
        // Permission call 5 follows poll 2, after one read.
        reset()
        val run = runner()
        device.permitted = { call ->
            if (call == 5) run.cancel()
            true
        }
        run.begin(Operation.SPEECH)
        assertEquals(Result.STOPPED, deliver().result)
        assertEquals(1, device.reads)
        assertFalse("decode" in log)
        assertNoAudioLeft("permission")
        assertFalse(gate.closed)
    }

    /** YJ-125 A2, A6, A8: the PCM and the read buffer are zero on each exit that never reaches decode. */
    @Test fun pcmIsZeroOnEveryExitWithoutDecode() {
        val exits = listOf<Triple<String, Result, () -> Unit>>(
            Triple("health", Result.ERROR) { device.health = { if (it == 2) RecordingIssue.MUTED else null } },
            // Permission calls 4, 5 and 6 come before reads 1, 2 and 3.
            Triple("permission", Result.DENIED) { device.permitted = { it < 6 } },
            Triple("read error", Result.ERROR) { device.failRead = 3 },
            Triple("recorder stop", Result.RELEASE_FAILED) { device.fail = setOf("stop") },
            Triple("recorder release", Result.RELEASE_FAILED) { device.fail = setOf("release") }
        )
        for ((label, expected, setup) in exits) {
            reset()
            setup()
            val gate = ReleaseGate()
            val run = runner(gate)
            run.begin(Operation.SPEECH)
            val done = deliver()
            val unreleased = expected == Result.RELEASE_FAILED
            assertEquals(label, !unreleased, done.released)
            if (!unreleased) assertEquals(label, expected, done.result)
            assertNull(label, done.answer)
            assertTrue(label, log.count { it == "read" } >= 2)
            assertFalse("$label: no decode", "decode" in log)
            assertEquals(label, unreleased, gate.closed)
            assertNoAudioLeft(label)
            run.cancel()
            settle()
        }
        // A cancellation while a read is in progress: the chunk never reaches the PCM, and the read buffer is cleared.
        reset()
        val held = Gate()
        device.gates["read"] = held
        runner.begin(Operation.SPEECH)
        held.awaitEntered()
        runner.cancel()
        held.open()
        val done = deliver()
        assertEquals(Result.STOPPED, done.result)
        assertTrue(done.released)
        assertEquals(1, log.count { it == "read" })
        assertFalse("decode" in log)
        assertNoAudioLeft("cancel")
        assertFalse(gate.closed)
    }

    @Test fun requestHidesTypedText() {
        assertFalse(Request(Operation.TEXT, SPOKEN).toString().contains(SPOKEN))
        assertFalse(Answer(SPOKEN, CommandResult.Unsupported).toString().contains(SPOKEN))
    }

    private companion object {
        const val SPOKEN = "поставь таймер"
        /** The sample value of audio that the fake platform buffered during an UNKNOWN poll. */
        const val MARKER: Short = -13
        /** The audio that the fake platform buffers per UNKNOWN poll: 100 ms at 16 kHz. */
        const val UNKNOWN_SAMPLES = 1600
    }
}
