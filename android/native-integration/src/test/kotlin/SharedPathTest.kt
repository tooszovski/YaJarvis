package local.yajarvis.nativeintegration

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import local.yajarvis.session.AudioDevice
import local.yajarvis.session.AudioRunner
import local.yajarvis.session.Beeper
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Completion
import local.yajarvis.session.Microphone
import local.yajarvis.session.Operation
import local.yajarvis.session.RecordingIssue
import local.yajarvis.session.Release
import local.yajarvis.session.ReleaseGate
import local.yajarvis.session.Request
import local.yajarvis.session.Result
import local.yajarvis.speech.Decoded
import local.yajarvis.speech.Preparation
import local.yajarvis.speech.SpeechInput
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.Transcript
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AC6: typed text and a transcript reach the real Rust core through the same runner path.
 * Synthetic PCM and a fake decoder only; the clarifier is the real JNI bridge.
 */
class SharedPathTest {
    private val device = object : AudioDevice {
        private var clock = 0L
        override fun permitted() = true
        /** A healthy platform: screen on, no system mute. */
        override fun preflight(): RecordingIssue? = null
        override fun focus(lost: () -> Unit): Release? = Release {}
        override fun microphone(): Microphone = object : Microphone {
            override val ready = true
            override fun start() = true
            override fun read(buffer: ShortArray): Int {
                buffer.fill(9)
                clock += 100
                return buffer.size
            }
            /** A known, healthy recording. */
            override fun issue(): RecordingIssue? = null
            override fun stop() = Unit
            override fun release() = Unit
        }
        override fun beeper(): Beeper = error("no tone in this test")
        override fun now() = clock
    }

    private var transcript = ""
    private val speech = object : SpeechRecognizer {
        override fun prepare(cancelled: () -> Boolean) = Preparation.PREPARED
        override fun decode(input: SpeechInput, cancelled: () -> Boolean) =
            Decoded(Transcript.Text(transcript), SpeechRelease.CONFIRMED)
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = LinkedBlockingQueue<Runnable>()
    private val runner = AudioRunner(device, worker, { main.add(it) }, ReleaseGate(), speech, NativeClarifier, pollMillis = 0)

    @After fun stop() {
        worker.shutdownNow()
    }

    private fun run(request: Request): Completion {
        var done: Completion? = null
        runner.start(request, {}) { done = it }
        while (done == null) assertNotNull(main.poll(10, TimeUnit.SECONDS)?.run())
        runner.cancel()
        return done!!
    }

    private fun both(text: String): Pair<Completion, Completion> {
        transcript = text
        return run(Request(Operation.SPEECH)) to run(Request(Operation.TEXT, text))
    }

    @Test fun typedTextAndTranscriptGetTheSameRustResult() {
        val known = mapOf(
            "Джарвис, поставь таймер!" to CommandResult.Reply("Повтори команду целиком и укажи, когда или через сколько."),
            "включи мой плейлист" to CommandResult.Reply("Какой плейлист включить? Назови его название."),
            "таймер на 5 минут" to CommandResult.Unsupported
        )
        for ((text, expected) in known) {
            val (spoken, typed) = both(" $text ")
            for (done in listOf(spoken, typed)) {
                assertEquals(text, Result.ANSWER, done.result)
                assertTrue(done.released)
                assertEquals(text, done.answer!!.text)
                assertEquals(text, expected, done.answer!!.result)
            }
            assertEquals(NativeClarifier.clarify(text), typed.answer!!.result)
        }
    }

    @Test fun oversizedTextReachesNeitherPath() {
        val (spoken, typed) = both("таймер" + "x".repeat(251))
        assertEquals(Result.INVALID_INPUT, spoken.result)
        assertEquals(Result.INVALID_INPUT, typed.result)
    }
}
