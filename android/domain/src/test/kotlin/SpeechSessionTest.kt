package local.yajarvis.session

import org.junit.Assert.*
import org.junit.Test

/** Reducer and Session rules for the speech and typed operations. */
class SpeechSessionTest {
    private class Started(val request: Request, val progress: (Phase) -> Unit, val report: (Completion) -> Unit)

    private var visible = true
    private var requests = 0
    private var cancels = 0
    private var state = State()
    private val started = mutableListOf<Started>()
    private val watchers = mutableListOf<() -> Unit>()
    private val audio = object : ForegroundAudio {
        override var unreleased = false
        override fun start(request: Request, progress: (Phase) -> Unit, report: (Completion) -> Unit) {
            started += Started(request, progress, report)
        }
        override fun cancel() { cancels++ }
        override fun watch(listener: () -> Unit): AutoCloseable {
            watchers += listener
            return AutoCloseable { watchers -= listener }
        }
    }
    private fun session(render: (State) -> Unit = { state = it }) = Session(audio, { visible }, { requests++ }, render)
    private val session = session()
    private val answer = Answer("поставь таймер", CommandResult.Reply("Когда?"))

    @Test fun permissionApprovalAloneStartsNothing() {
        session.dispatch(Event.Speech(false))
        assertEquals(1, requests)
        session.dispatch(Event.Permission(true))
        assertTrue(started.isEmpty())
        assertTrue(state.idle)
        session.dispatch(Event.Speech(true))
        assertEquals(Operation.SPEECH, started.single().request.operation)
    }

    @Test fun duplicateTapsAndTypedTextDuringSpeechStartNothing() {
        session.dispatch(Event.Speech(true))
        session.dispatch(Event.Speech(true))
        session.dispatch(Event.Text("включи"))
        session.dispatch(Event.Mic(true))
        session.dispatch(Event.Tone)
        assertEquals(1, started.size)
        started.single().report(Completion(Result.ANSWER, true, answer))
        session.dispatch(Event.Text("включи"))
        session.dispatch(Event.Speech(true))
        assertEquals(2, started.size)
        assertEquals(Operation.TEXT, started.last().request.operation)
        assertEquals("включи", started.last().request.text)
    }

    @Test fun answerIsShownOnlyAfterConfirmedCleanup() {
        session.dispatch(Event.Speech(true))
        started.single().progress(Phase.DECODING)
        assertEquals(Phase.DECODING, state.phase)
        started.single().report(Completion(Result.ANSWER, true, answer))
        assertEquals(Result.ANSWER, state.result)
        assertSame(answer, state.answer)
        assertNull(state.phase)
        assertTrue(state.idle)
        assertEquals("YJ 0.3 · ANSWER", state.summary("0.3"))
    }

    @Test fun failedReleaseDropsTheAnswerAndBlocks() {
        session.dispatch(Event.Text("включи"))
        started.single().report(Completion(Result.ANSWER, false, null))
        assertNull(state.answer)
        assertTrue(state.blocked)
        assertEquals(Result.RELEASE_FAILED, state.result)
        session.dispatch(Event.Text("включи"))
        session.dispatch(Event.Speech(true))
        assertEquals(1, started.size)
    }

    @Test fun cancellationClearsContentAndIgnoresLateEvents() {
        for (reason in Stop.entries) {
            started.clear()
            session.dispatch(Event.Speech(true))
            val run = started.single()
            session.dispatch(Event.Interrupt(reason))
            assertTrue(state.releasing)
            run.progress(Phase.CLARIFYING)
            assertNull(state.phase)
            assertTrue(state.releasing)
            run.report(Completion(Result.ANSWER, true, answer))
            assertNull(state.answer)
            assertNotEquals(Result.ANSWER, state.result)
            assertTrue(state.idle)
            run.progress(Phase.DECODING)
            run.report(Completion(Result.ANSWER, true, answer))
            assertNull(state.answer)
            assertNull(state.phase)
        }
    }

    @Test fun staleEventsOfAReplacedSessionCannotReviveContent() {
        val replaced = mutableListOf<State>()
        val first = session { replaced += it }
        first.dispatch(Event.Speech(true))
        val old = started.single()
        first.close()
        val recreated = session()
        assertTrue(state.idle)
        old.progress(Phase.CLARIFYING)
        old.report(Completion(Result.ANSWER, true, answer))
        assertTrue(replaced.none { it.answer != null || it.phase != null })
        assertNull(state.answer)
        assertNull(state.phase)
        recreated.dispatch(Event.Text("включи"))
        val next = started.last()
        old.report(Completion(Result.ANSWER, true, answer))
        assertEquals(Operation.TEXT, state.operation)
        next.report(Completion(Result.BUSY, true))
        assertEquals(Result.BUSY, state.result)
        assertTrue(state.idle)
    }

    @Test fun pauseClearsAShownAnswer() {
        session.dispatch(Event.Text("включи"))
        started.single().report(Completion(Result.ANSWER, true, answer))
        assertNotNull(state.answer)
        session.dispatch(Event.Interrupt(Stop.PAUSE))
        assertNull(state.answer)
        assertTrue(state.idle)
        session.dispatch(Event.Text("включи"))
        started.last().report(Completion(Result.ANSWER, true, answer))
        session.dispatch(Event.Clear)
        assertNull(state.answer)
        assertEquals(Result.READY, state.result)
    }

    @Test fun backgroundSessionDoesNotStart() {
        visible = false
        session.dispatch(Event.Speech(true))
        session.dispatch(Event.Text("включи"))
        assertTrue(started.isEmpty())
        assertEquals(Result.STOPPED, state.result)
    }

    @Test fun gateClosureDuringTypedTextCancelsIt() {
        session.dispatch(Event.Text("включи"))
        watchers.toList().forEach { it() }
        assertEquals(1, cancels)
        assertTrue(state.blocked)
        started.single().report(Completion(Result.ANSWER, true, answer))
        assertNull(state.answer)
        assertEquals(Result.RELEASE_FAILED, state.result)
    }

    /** AC15: while cleanup is held, Back, navigation and new taps neither hide the release nor start a run. */
    @Test fun heldCleanupKeepsReleasingAndStartsNothing() {
        session.dispatch(Event.Speech(true))
        session.dispatch(Event.Interrupt(Stop.USER))
        val releasing = state
        assertTrue(releasing.releasing)
        for (event in listOf(Event.Interrupt(Stop.BACK), Event.Speech(true), Event.Text("включи"), Event.Mic(true),
            Event.Tone, Event.Clear, Event.Permission(true), Event.Progress(releasing.id, Phase.CLARIFYING))) {
            session.dispatch(event)
            assertEquals(event.toString(), releasing, state)
        }
        assertEquals(1, started.size)
        assertEquals("YJ 0.3 · RELEASING", state.summary("0.3"))
    }

    @Test fun eventsHideTypedText() {
        assertFalse(Event.Text("секрет").toString().contains("секрет"))
        assertFalse(Event.Done(1, Result.ANSWER, true, Answer("секрет", CommandResult.Unsupported)).toString().contains("секрет"))
    }
}
