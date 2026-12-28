package local.yajarvis.command

import local.yajarvis.session.CommandResult
import local.yajarvis.session.Completion
import local.yajarvis.session.Event
import local.yajarvis.session.Operation
import local.yajarvis.session.Result
import local.yajarvis.session.Session
import local.yajarvis.session.Stop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The real `Session` reducer feeds the coordinator, as the app does in its render callback. */
class CommandSessionPathTest {
    private val clocks = ManualClocks()
    private val coordinator = clocks.coordinator()
    private val audio = ScriptedAudio()
    private val session = Session(audio, foreground = { true }, request = {}, render = coordinator::observe)

    /** The completion of the trusted raw path; [CommandRunnerPathTest] covers the real `AudioRunner`. */
    private fun answer(text: String, result: CommandResult = CommandResult.Unsupported) =
        Completion(Result.ANSWER, true, trusted(text, result))

    @Test fun typedTextAndSpeechReachTheSameProposal() {
        session.dispatch(Event.Text("Поставь таймер на 5 минут."))
        assertEquals(Operation.TEXT, audio.requests.last().operation)
        audio.finish(answer("Поставь таймер на 5 минут."))
        val typed = coordinator.view().proposal
        assertEquals(AssistantIntent.StartTimer(300), typed?.action)

        session.dispatch(Event.Speech(true))
        assertEquals(Operation.SPEECH, audio.requests.last().operation)
        // The new run drops the typed proposal before its own answer arrives.
        assertNull(coordinator.view().proposal)
        audio.finish(answer("поставь таймер на пять минут"))
        val spoken = coordinator.view().proposal
        assertEquals(typed?.action, spoken?.action)
        assertEquals(Confirmation.STALE, coordinator.confirm(typed!!.token))
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(spoken!!.token))
        assertEquals(TimerState.Running(300, 50_000, 350_000), coordinator.view().timer.state)
    }

    @Test fun aLateAnswerAfterAStopRunsNothing() {
        session.dispatch(Event.Speech(true))
        session.dispatch(Event.Interrupt(Stop.USER))
        assertEquals(1, audio.cancels)
        audio.finish(Completion(Result.STOPPED, true))
        assertNull(coordinator.view().proposal)
        assertNull(coordinator.view().notice)

        session.dispatch(Event.Text("таймер на 5 минут"))
        session.dispatch(Event.Interrupt(Stop.PAUSE))
        // The audio layer drops a late answer itself; this checks the next layer too.
        audio.finish(answer("таймер на 5 минут"))
        assertNull(coordinator.view().proposal)
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    @Test fun aFailedReleaseRunsNothing() {
        session.dispatch(Event.Text("таймер на 5 минут"))
        audio.finish(Completion(Result.RELEASE_FAILED, false))
        val view = coordinator.view()
        assertNull(view.proposal)
        assertNull(view.notice)
        assertEquals(TimerState.Idle, view.timer.state)
    }

    @Test fun aRustErrorRunsNothing() {
        session.dispatch(Event.Text("таймер на 5 минут"))
        audio.finish(answer("таймер на 5 минут", CommandResult.Failed(-4)))
        val view = coordinator.view()
        assertNull(view.proposal)
        assertEquals(CommandNotice.NotExecuted, view.notice)
    }

    @Test fun aClarificationFromSpeechIsShownOnly() {
        session.dispatch(Event.Speech(true))
        audio.finish(answer("поставь таймер", CommandResult.Reply("Повтори команду целиком и укажи, когда или через сколько.")))
        val view = coordinator.view()
        assertEquals("Повтори команду целиком и укажи, когда или через сколько.", view.clarification)
        assertNull(view.proposal)
    }

    @Test fun clearRemovesTheOutcome() {
        session.dispatch(Event.Text("который час"))
        audio.finish(answer("который час"))
        assertEquals(CommandNotice.CurrentTime(clocks.wall), coordinator.view().notice)
        session.dispatch(Event.Clear)
        assertNull(coordinator.view().notice)
    }
}
