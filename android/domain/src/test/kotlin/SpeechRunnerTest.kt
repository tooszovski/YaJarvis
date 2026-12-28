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

    private inner class Device : AudioDevice {
        @Volatile var clock = 0L
        var millisPerRead = 10L
        var chunk = 1024
        var value: Short = 7
        /** Overrides the count that read returns. */
        var count: Int? = null
        var permittedCalls = 0
        var permitted: (Int) -> Boolean = { true }
        var focusGranted = true
        @Volatile var focusLost: (() -> Unit)? = null
        var noMicrophone = false
        var microphoneThrows: RuntimeException? = null
        var ready = true
        var startOk = true
        var fail = emptySet<String>()
        val gates = HashMap<String, Gate>()

        private fun step(name: String) {
            log += name
            gates[name]?.pass()
            if (name in fail) throw IllegalStateException(name)
        }

        override fun permitted() = permitted(++permittedCalls)
        override fun now() = clock
        override fun focus(lost: () -> Unit): Release? {
            log += "focus"
            if (!focusGranted) return null
            focusLost = lost
            return Release { step("abandon") }
        }
        override fun microphone(): Microphone? {
            microphoneThrows?.let { throw it }
            if (noMicrophone) return null
            log += "open"
            return object : Microphone {
                override val ready get() = this@Device.ready
                override fun start(): Boolean {
                    log += "start"
                    return startOk
                }
                override fun read(buffer: ShortArray): Int {
                    log += "read"
                    val n = count ?: minOf(chunk, buffer.size)
                    for (i in 0 until minOf(maxOf(n, 0), buffer.size)) buffer[i] = value
                    clock += millisPerRead
                    return n
                }
                override fun stop() = step("stop")
                override fun release() = step("release")
            }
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
    private fun runner(
        gate: ReleaseGate = this.gate,
        worker: Executor = this.worker,
        recognizer: SpeechRecognizer? = speech
    ) = AudioRunner(device, worker, { main.add(it) }, gate, recognizer, clarifier,
        captureMillis = 3000, pollMillis = 0, toneMillis = 1)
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
        worker.submit {}.get(5, TimeUnit.SECONDS)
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

    @Test fun noReadStartsAfterTheDeadline() {
        device.millisPerRead = 1000
        runner.begin(Operation.SPEECH)
        assertEquals(Result.ANSWER, deliver().result)
        assertEquals(3, log.count { it == "read" })
        assertEquals(3 * 1024, speech.count)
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
        clarifyThrows = IllegalStateException("core")
        runner.begin(Operation.TEXT, "включи")
        assertEquals(CommandResult.Error, deliver().answer!!.result)
        runner.cancel()
        val rejecting = runner(worker = { throw RejectedExecutionException() })
        rejecting.begin(Operation.SPEECH)
        assertEquals(Result.ERROR, deliver().result)
        rejecting.cancel()
        runner.begin(Operation.TEXT, "включи")
        assertEquals("a rejected run must not keep the admission", Result.ANSWER, deliver().result)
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

    @Test fun requestHidesTypedText() {
        assertFalse(Request(Operation.TEXT, SPOKEN).toString().contains(SPOKEN))
        assertFalse(Answer(SPOKEN, CommandResult.Unsupported).toString().contains(SPOKEN))
    }

    private companion object {
        const val SPOKEN = "поставь таймер"
    }
}
