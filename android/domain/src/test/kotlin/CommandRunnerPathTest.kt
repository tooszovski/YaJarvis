package local.yajarvis.command

import local.yajarvis.session.AudioDevice
import local.yajarvis.session.AudioRunner
import local.yajarvis.session.Beeper
import local.yajarvis.session.Clarifier
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Event
import local.yajarvis.session.Microphone
import local.yajarvis.session.RecordingIssue
import local.yajarvis.session.Release
import local.yajarvis.session.ReleaseGate
import local.yajarvis.session.Result
import local.yajarvis.session.Session
import local.yajarvis.session.State
import local.yajarvis.session.Stop
import local.yajarvis.speech.Decoded
import local.yajarvis.speech.Preparation
import local.yajarvis.speech.SpeechInput
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.Transcript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real `AudioRunner` and the real `Session` feed the coordinator through the render callback, as the app does.
 * The worker and the dispatch thread are queues that this test runs on its own thread, so each step is deterministic.
 * Synthetic PCM, a fake recognizer and test-owned text only. This is not a test of JNI or of the Vosk recognizer.
 */
class CommandRunnerPathTest {
    private class Device : AudioDevice {
        var clock = 0L
        /** The audio focus release throws: the run cannot confirm its release. */
        var failRelease = false

        override fun permitted() = true
        /** A healthy platform: screen on, no system mute. */
        override fun preflight(): RecordingIssue? = null
        override fun now() = clock
        override fun focus(lost: () -> Unit): Release =
            Release { if (failRelease) throw IllegalStateException("abandon") }
        override fun microphone(): Microphone = object : Microphone {
            override val ready = true
            override fun start() = true
            override fun read(buffer: ShortArray): Int {
                val count = minOf(SAMPLES_PER_READ, buffer.size)
                buffer.fill(7.toShort(), 0, count)
                clock += 1_000
                return count
            }
            /** A known, healthy recording. */
            override fun issue(): RecordingIssue? = null
            override fun stop() = Unit
            override fun release() = Unit
        }
        override fun beeper(): Beeper = throw IllegalStateException("no tone in this test")
    }

    private class Speech : SpeechRecognizer {
        var transcript = "поставь таймер на пять минут"
        override fun prepare(cancelled: () -> Boolean) = Preparation.PREPARED
        override fun decode(input: SpeechInput, cancelled: () -> Boolean) =
            Decoded(Transcript.Text(transcript), SpeechRelease.CONFIRMED)
    }

    private val device = Device()
    private val speech = Speech()
    /** The texts that reached the clarifier. */
    private val texts = ArrayList<String>()
    private var reply: (String) -> CommandResult = { CommandResult.Unsupported }
    private val clarifier = Clarifier { text ->
        texts += text
        reply(text)
    }
    private val worker = ArrayDeque<Runnable>()
    private val main = ArrayDeque<Runnable>()
    private val gate = ReleaseGate()
    private val runner = AudioRunner(
        device, { worker.addLast(it) }, { main.addLast(it) }, gate, speech, clarifier,
        captureMillis = 3_000, pollMillis = 0
    )
    private val clocks = ManualClocks()
    private val coordinator = clocks.coordinator()
    private val states = ArrayList<State>()
    private val session = Session(runner, foreground = { true }, request = {}) { state ->
        states += state
        coordinator.observe(state)
    }

    /** Runs each queued worker task and each dispatch callback until both queues are empty. */
    private fun drain() {
        while (true) (worker.removeFirstOrNull() ?: main.removeFirstOrNull() ?: return).run()
    }

    private fun typed(raw: String): State {
        session.dispatch(Event.Text(raw))
        drain()
        return states.last()
    }

    private fun spoken(transcript: String): State {
        speech.transcript = transcript
        session.dispatch(Event.Speech(true))
        drain()
        return states.last()
    }

    private fun proposal(): Proposal {
        val shown = coordinator.view().proposal
        assertNotNull(shown)
        return shown!!
    }

    @Test fun strictTypedTextAndTranscriptReachTheSameProposal() {
        val typed = typed("Поставь таймер на 5 минут.")
        assertEquals(Result.ANSWER, typed.result)
        assertTrue(typed.answer!!.localEligible)
        val first = proposal()
        assertEquals(AssistantIntent.StartTimer(300), first.action)

        val spoken = spoken("поставь таймер на пять минут")
        assertEquals(Result.ANSWER, spoken.result)
        assertTrue(spoken.answer!!.localEligible)
        val second = proposal()
        assertEquals(first.action, second.action)
        assertEquals(Confirmation.STALE, coordinator.confirm(first.token))
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(second.token))
        assertTrue(coordinator.view().timer.running)
        assertEquals(listOf("Поставь таймер на 5 минут.", "поставь таймер на пять минут"), texts)
        assertFalse(gate.closed)
    }

    @Test fun spacePaddingWithinTheLimitStaysEligible() {
        val text = "таймер на 5 минут"
        for (raw in listOf(" $text ", " ".repeat(Clarifier.LIMIT - text.length) + text)) {
            val state = typed(raw)
            assertTrue(raw, state.answer!!.localEligible)
            assertEquals(text, state.answer!!.text)
            assertEquals(AssistantIntent.StartTimer(300), proposal().action)
        }
        val state = spoken("  $text ")
        assertTrue(state.answer!!.localEligible)
        assertEquals(AssistantIntent.StartTimer(300), proposal().action)
    }

    @Test fun outerControlsAndOversizedPaddingDenyTheLocalIntent() {
        val text = "таймер на 5 минут"
        val typedInputs = listOf(
            "\n$text\t", "\t$text", "$text\n", "\r\n$text", NBSP + text, text + NBSP, " \t$text ",
            EM_SPACE + text, IDEOGRAPHIC_SPACE + text,
            " ".repeat(Clarifier.LIMIT - text.length + 1) + text,
            text + " ".repeat(Clarifier.LIMIT - text.length + 1),
        )
        val spokenInputs = listOf("\n$text", "$text\t", NBSP + text, " ".repeat(Clarifier.LIMIT) + text)
        for ((voice, raw) in typedInputs.map { false to it } + spokenInputs.map { true to it }) {
            val state = if (voice) spoken(raw) else typed(raw)
            // 0.4 behavior stays: the clarifier takes the trimmed text and the answer exists.
            assertEquals(raw, Result.ANSWER, state.result)
            assertEquals(raw, text, state.answer!!.text)
            assertEquals(raw, text, texts.last())
            assertFalse(raw, state.answer!!.localEligible)
            val view = coordinator.view()
            assertEquals(raw, CommandNotice.NotSupported, view.notice)
            assertNull(raw, view.proposal)
            assertEquals(raw, TimerState.Idle, view.timer.state)
        }
    }

    @Test fun aClarificationOfPaddedTextIsStillShown() {
        val question = "Повтори команду целиком и укажи, когда или через сколько."
        reply = { CommandResult.Reply(question) }
        for (state in listOf(typed("\tпоставь таймер\n"), spoken(NBSP + "поставь таймер"))) {
            assertFalse(state.answer!!.localEligible)
            val view = coordinator.view()
            assertEquals(question, view.clarification)
            assertNull(view.proposal)
            assertNull(view.notice)
        }
        assertEquals(listOf("поставь таймер", "поставь таймер"), texts)
    }

    @Test fun aStoppedRunAndALateRenderOfAnEarlierRunRunNothing() {
        session.dispatch(Event.Text("таймер на 5 минут"))
        session.dispatch(Event.Interrupt(Stop.PAUSE))
        drain()
        assertEquals(Result.STOPPED, states.last().result)
        assertNull(states.last().answer)
        assertTrue("the cancelled run never reached the clarifier", texts.isEmpty())
        assertNull(coordinator.view().proposal)

        val earlier = typed("таймер на 5 минут")
        val first = proposal()
        speech.transcript = "который час"
        session.dispatch(Event.Speech(true))
        assertNull(coordinator.view().proposal)
        // A late duplicate render of the earlier run brings back nothing and admits no action during the new run.
        coordinator.observe(earlier)
        coordinator.observe(earlier.copy())
        assertNull(coordinator.view().proposal)
        assertEquals(Confirmation.STALE, coordinator.confirm(first.token))
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        drain()
        val notice = CommandNotice.CurrentTime(clocks.wall)
        assertEquals(notice, coordinator.view().notice)
        // A repeated render of the same settled answer changes nothing either.
        coordinator.observe(states.last())
        coordinator.observe(states.last().copy())
        coordinator.observe(earlier)
        assertEquals(notice, coordinator.view().notice)
        assertNull(coordinator.view().proposal)
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    @Test fun aFailedReleaseWhileATimerRunsStopsItAndRefusesActions() {
        typed("таймер на 5 минут")
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(proposal().token))
        typed("отмени таймер")
        val cancel = proposal()
        assertEquals(AssistantIntent.CancelTimer, cancel.action)
        clocks.mono += 10_000

        device.failRelease = true
        session.dispatch(Event.Speech(true))
        // A run is in progress: the direct cancel tap is refused, and the timer still runs.
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        assertTrue(coordinator.view().timer.running)
        drain()

        val failed = states.last()
        assertTrue(failed.blocked)
        assertEquals(Result.RELEASE_FAILED, failed.result)
        assertNull(failed.answer)
        assertTrue(gate.closed)
        val stopped = TimerState.Cancelled(300, TimerStop.RELEASE_FAILED, 290_000)
        val view = coordinator.view()
        assertEquals(stopped, view.timer.state)
        assertNull(view.proposal)
        assertNull("no claim of an owner action", view.notice)
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        assertEquals(Confirmation.STALE, coordinator.confirm(cancel.token))

        // Nothing in the process opens the gateway again.
        device.failRelease = false
        val after = typed("таймер на 5 минут")
        assertTrue(after.blocked)
        assertNull(coordinator.view().proposal)
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        assertEquals(stopped, coordinator.view().timer.state)
    }

    private companion object {
        const val SAMPLES_PER_READ = 16
        /** Built from code points, so the source holds no invisible character. */
        val NBSP = Char(0x00A0).toString()
        val EM_SPACE = Char(0x2003).toString()
        val IDEOGRAPHIC_SPACE = Char(0x3000).toString()
    }
}
