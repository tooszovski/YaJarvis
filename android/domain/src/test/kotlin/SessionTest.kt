package local.yajarvis.session

import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    private val idle = State()
    private val active = reduce(idle, Event.Mic(true)).state

    @Test fun permissionDoesNotStartCapture() {
        val request = reduce(idle, Event.Mic(false))
        assertEquals(Effect.REQUEST, request.effect)
        for (allowed in listOf(false, true)) {
            val result = reduce(request.state, Event.Permission(allowed))
            assertNull(result.state.operation)
            assertEquals(Effect.NONE, result.effect)
            assertEquals(if (allowed) Result.READY else Result.DENIED, result.state.result)
        }
    }

    @Test fun exclusiveSession() {
        assertEquals(Effect.CAPTURE, reduce(idle, Event.Mic(true)).effect)
        assertEquals(Effect.TONE, reduce(idle, Event.Tone).effect)
        for (event in listOf(Event.Mic(true), Event.Tone, Event.Permission(true))) {
            assertEquals(Step(active), reduce(active, event))
        }
    }

    @Test fun interruptionsReleaseOnceAndRejectStaleCompletion() {
        for (reason in Stop.entries) {
            for (running in listOf(active, reduce(idle, Event.Tone).state)) {
                val stop = reduce(running, Event.Interrupt(reason))
                assertEquals(Effect.CLOSE, stop.effect)
                assertNull(stop.state.operation)
                assertTrue(stop.state.releasing)
                assertEquals(Effect.NONE, reduce(stop.state, Event.Interrupt(reason)).effect)
                assertEquals(Step(stop.state), reduce(stop.state, Event.Mic(true)))
                assertEquals(Step(stop.state), reduce(stop.state, Event.Tone))
                val released = reduce(stop.state, Event.Done(running.id, Result.SIGNAL))
                assertEquals(Effect.NONE, released.effect)
                assertEquals(stop.state.result, released.state.result)
                assertTrue(released.state.idle)
                val next = reduce(released.state, Event.Mic(true)).state
                assertEquals(Step(next), reduce(next, Event.Done(running.id, Result.SIGNAL)))
            }
        }
    }

    @Test fun terminalResultsClose() {
        for (outcome in listOf(Result.ZERO_PCM, Result.SIGNAL, Result.ERROR, Result.NO_DATA, Result.NO_FOCUS)) {
            val step = reduce(active, Event.Done(active.id, outcome))
            assertEquals(Effect.CLOSE, step.effect)
            assertEquals("YJ 0.2 · ${outcome.name}", step.state.summary("0.2"))
        }
    }

    @Test fun statusNamesTheGivenAppVersion() {
        assertEquals("YJ 0.3-test · READY", idle.summary("0.3-test"))
        assertEquals("YJ 0.2 · MIC", active.summary("0.2"))
    }

    @Test fun releaseFailureIsVisibleAndBoundToItsRun() {
        val done = reduce(active, Event.Done(active.id, Result.SIGNAL, released = false))
        assertEquals("YJ 0.2 · RELEASE_FAILED", done.state.summary("0.2"))
        assertTrue(done.state.blocked)
        val stop = reduce(active, Event.Interrupt(Stop.USER)).state
        assertEquals("YJ 0.2 · RELEASING", stop.summary("0.2"))
        assertEquals(Step(stop), reduce(stop, Event.Done(active.id - 1, Result.SIGNAL, released = false)))
        val failed = reduce(stop, Event.Done(active.id, Result.SIGNAL, released = false)).state
        assertEquals("YJ 0.2 · RELEASE_FAILED", failed.summary("0.2"))
        assertTrue(failed.blocked)
        assertFalse(failed.idle)
        for (event in listOf(Event.Mic(true), Event.Mic(false), Event.Tone, Event.Permission(true),
            Event.Interrupt(Stop.USER), Event.Done(failed.id, Result.SIGNAL), Event.Unreleased)) {
            assertEquals(Step(failed), reduce(failed, event))
        }
    }

    @Test fun gateRefusalBlocks() {
        val refused = reduce(active, Event.Done(active.id, Result.RELEASE_FAILED, released = true)).state
        assertTrue(refused.blocked)
        assertEquals(Result.RELEASE_FAILED, refused.result)
    }

    @Test fun gateClosureBlocksEveryState() {
        val stop = reduce(active, Event.Interrupt(Stop.USER)).state
        for (state in listOf(idle, active, stop)) {
            val step = reduce(state, Event.Unreleased)
            assertEquals(if (state.operation != null) Effect.CLOSE else Effect.NONE, step.effect)
            assertNull(step.state.operation)
            assertTrue(step.state.blocked)
            assertEquals(state.operation != null || state.releasing, step.state.releasing)
            val end = if (step.state.releasing) reduce(step.state, Event.Done(state.id, Result.SIGNAL)).state else step.state
            assertEquals("YJ 0.2 · RELEASE_FAILED", end.summary("0.2"))
            assertTrue(end.blocked)
            assertEquals(Step(end), reduce(end, Event.Mic(true)))
        }
    }

    private val report = TtsReport("com.example.tts", 3, 2, 1, "ru-RU-local")

    @Test fun ttsPhraseNeedsAPositiveCheck() {
        assertEquals(Step(idle), reduce(idle, Event.TtsPlay))
        val check = reduce(idle, Event.TtsCheck)
        assertEquals(Effect.TTS, check.effect)
        assertEquals(Operation.TTS_CHECK, check.state.operation)
        val eligible = reduce(check.state, Event.Done(check.state.id, Result.TTS_ELIGIBLE, tts = report))
        assertEquals(Effect.CLOSE, eligible.effect)
        assertEquals(report, eligible.state.tts)
        assertTrue(eligible.state.idle)
        val play = reduce(eligible.state, Event.TtsPlay)
        assertEquals(Effect.TTS, play.effect)
        assertEquals(Operation.TTS_PLAY, play.state.operation)
        assertNull("a new run starts without the old report", play.state.tts)
        val none = reduce(idle, Event.TtsCheck).state.let {
            reduce(it, Event.Done(it.id, Result.TTS_NO_VOICE, tts = TtsReport(voices = 0))).state
        }
        assertEquals(Step(none), reduce(none, Event.TtsPlay))
    }

    @Test fun ttsRunExcludesEveryOtherRequest() {
        val eligible = State(result = Result.TTS_ELIGIBLE, tts = report)
        for (running in listOf(reduce(idle, Event.TtsCheck).state, reduce(eligible, Event.TtsPlay).state)) {
            for (event in listOf(Event.Mic(true), Event.Tone, Event.Speech(true), Event.Text("x"), Event.TtsCheck,
                Event.TtsPlay, Event.Permission(true), Event.Clear)) {
                assertEquals(Step(running), reduce(running, event))
            }
        }
    }

    @Test fun ttsInterruptionsReleaseAndDropTheLateReport() {
        val eligible = State(result = Result.TTS_ELIGIBLE, tts = report)
        for (reason in Stop.entries) {
            val running = reduce(eligible, Event.TtsPlay).state
            val stop = reduce(running, Event.Interrupt(reason))
            assertEquals(Effect.CLOSE, stop.effect)
            assertTrue(stop.state.releasing)
            assertEquals("YJ 0.4 · RELEASING", stop.state.summary("0.4"))
            val released = reduce(stop.state, Event.Done(running.id, Result.TTS_COMPLETED, tts = report)).state
            assertTrue(released.idle)
            assertNull(released.tts)
            assertEquals(if (reason == Stop.FOCUS) Result.NO_FOCUS else if (reason == Stop.PERMISSION) Result.DENIED
                else Result.STOPPED, released.result)
            assertEquals(Step(released), reduce(released, Event.TtsPlay))
        }
    }

    @Test fun ttsStatusHoldsOnlyBoundedFields() {
        val check = reduce(idle, Event.TtsCheck).state
        assertEquals("YJ 0.4 · TTS_CHECK", check.summary("0.4"))
        val done = reduce(check, Event.Done(check.id, Result.TTS_ELIGIBLE, tts = report)).state
        assertEquals(
            "YJ 0.4 · TTS_ELIGIBLE · default com.example.tts · voices 3 · ru 2 · eligible 1 · voice ru-RU-local",
            done.summary("0.4")
        )
        assertNull(reduce(done, Event.Clear).state.tts)
        assertNull(reduce(done, Event.Permission(true)).state.tts)
        assertNull(reduce(done, Event.Unreleased).state.tts)
        // An idle interruption keeps the diagnostic fields: they are not content.
        assertEquals(report, reduce(done, Event.Interrupt(Stop.PAUSE)).state.tts)
    }

    @Test fun ttsReleaseFailureBlocks() {
        val check = reduce(idle, Event.TtsCheck).state
        val failed = reduce(check, Event.Done(check.id, Result.TTS_ELIGIBLE, released = false, tts = report)).state
        assertTrue(failed.blocked)
        assertEquals(Result.RELEASE_FAILED, failed.result)
        assertEquals(Step(failed), reduce(failed, Event.TtsPlay))
        assertEquals(Step(failed), reduce(failed, Event.TtsCheck))
    }

    @Test fun ttsStartsOnlyInTheForeground() {
        val starts = mutableListOf<Request>()
        val audio = object : ForegroundAudio {
            override val unreleased = false
            override val busy = false
            override fun start(request: Request, progress: (Phase) -> Unit, report: (Completion) -> Unit) {
                starts += request
            }
            override fun cancel() = Unit
            override fun watch(listener: () -> Unit) = AutoCloseable {}
            override fun settled(listener: () -> Unit) = AutoCloseable {}
        }
        var foreground = false
        val rendered = mutableListOf<State>()
        val session = Session(audio, { foreground }, {}, { rendered += it })
        session.dispatch(Event.TtsCheck)
        assertTrue(starts.isEmpty())
        assertEquals(Result.STOPPED, rendered.last().result)
        foreground = true
        session.dispatch(Event.TtsCheck)
        assertEquals(Operation.TTS_CHECK, starts.single().operation)
        assertNull(starts.single().text)
    }

    @Test fun emptyIsNotMute() {
        val meter = Meter()
        assertEquals(Result.NO_DATA, meter.result)
        meter.accept(shortArrayOf(0, 0, 7), 2)
        assertEquals(Result.ZERO_PCM, meter.result)
        meter.accept(shortArrayOf(-1), 1)
        meter.accept(shortArrayOf(0), 1)
        assertEquals(Result.SIGNAL, meter.result)
    }
}
