package local.yajarvis.command

import java.time.Duration
import local.yajarvis.session.Answer
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Operation
import local.yajarvis.session.Result
import local.yajarvis.session.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandCoordinatorTest {
    private val clocks = ManualClocks()
    private val coordinator = clocks.coordinator()

    private fun proposal(): Proposal {
        val shown = coordinator.view().proposal
        assertNotNull(shown)
        return shown!!
    }

    /** Starts a confirmed timer through the full path and returns the next free attempt id. */
    private fun running(seconds: Int, text: String = "таймер на $seconds секунд", id: Long = 1): Long {
        coordinator.observe(answered(id, text))
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(proposal().token))
        assertTrue(coordinator.view().timer.running)
        return id + 1
    }

    @Test fun anActionWaitsForAnExplicitConfirmation() {
        coordinator.observe(answered(1, "Таймер на 5 минут"))
        val view = coordinator.view()
        assertNotNull(view.proposal)
        val card = view.proposal!!
        assertEquals(AssistantIntent.StartTimer(300), card.action)
        assertEquals("Локальный таймер · 5 минут", CommandText.title(card.action))
        assertEquals("Запустить", CommandText.button(card.action))
        assertEquals(clocks.mono + CommandCoordinator.PROPOSAL_MILLIS, card.expiresAt)
        assertEquals(TimerState.Idle, view.timer.state)
        assertNull(view.notice)

        assertEquals(Confirmation.EXECUTED, coordinator.confirm(card.token))
        val after = coordinator.view()
        assertEquals(TimerState.Running(300, 50_000, 350_000), after.timer.state)
        assertEquals(CommandNotice.TimerStarted(300), after.notice)
        assertEquals("Таймер запущен · 5 минут", CommandText.notice(after.notice!!))
        assertNull(after.proposal)
    }

    @Test fun aClarificationTakesPrecedenceOverTheGrammar() {
        val question = "Повтори команду целиком и укажи, когда или через сколько."
        coordinator.observe(answered(1, "таймер на 5 минут", CommandResult.Reply(question)))
        val view = coordinator.view()
        assertEquals(question, view.clarification)
        assertNull(view.proposal)
        assertNull(view.notice)
        assertEquals(TimerState.Idle, view.timer.state)
    }

    @Test fun aFailedOrIncompleteClarificationRunsNothing() {
        val failures = listOf(
            CommandResult.Error, CommandResult.Unavailable, CommandResult.Malformed,
            CommandResult.Failed(-4), CommandResult.Failed(-5),
        )
        for (failure in failures) for (text in listOf("таймер на 5 минут", "который час", "отмени таймер")) {
            val subject = ManualClocks().coordinator()
            subject.observe(answered(1, text, failure))
            val view = subject.view()
            assertEquals("$failure $text", CommandNotice.NotExecuted, view.notice)
            assertNull(view.proposal)
            assertNull(view.clarification)
            assertEquals(TimerState.Idle, view.timer.state)
        }
    }

    @Test fun unsupportedAlonePermitsNothing() {
        for (text in listOf("включи свет", "запусти сценарий один", "таймер на 11 минут", "таймер на -5 минут")) {
            val subject = ManualClocks().coordinator()
            subject.observe(answered(1, text))
            val view = subject.view()
            assertEquals(text, CommandNotice.NotSupported, view.notice)
            assertEquals("Эта команда пока не поддерживается.", CommandText.notice(view.notice!!))
            assertNull(view.proposal)
        }
    }

    @Test fun onlyASettledConfirmedAnswerCounts() {
        val answer = trusted("таймер на 5 минут")
        val unsettled = listOf(
            State(operation = Operation.TEXT, id = 1),
            State(operation = Operation.SPEECH, id = 1),
            State(result = Result.ANSWER, id = 1, releasing = true, answer = answer),
            State(result = Result.ANSWER, id = 1, blocked = true, answer = answer),
            State(result = Result.STOPPED, id = 1, answer = answer),
            State(result = Result.RELEASE_FAILED, id = 1, blocked = true),
            State(result = Result.ANSWER, id = 1),
        )
        for (state in unsettled) {
            coordinator.observe(state)
            val view = coordinator.view()
            assertNull(state.toString(), view.proposal)
            assertNull(state.toString(), view.notice)
        }
        coordinator.observe(State(result = Result.ANSWER, id = 1, answer = answer))
        assertEquals(AssistantIntent.StartTimer(300), proposal().action)
    }

    @Test fun aRepeatedRenderOfTheSameAnswerIsIgnored() {
        val state = answered(1, "таймер на 5 минут")
        coordinator.observe(state)
        val first = proposal()
        coordinator.observe(state)
        coordinator.observe(state.copy())
        assertEquals(first, proposal())
        coordinator.confirm(first.token)
        coordinator.observe(state)
        val view = coordinator.view()
        assertNull(view.proposal)
        assertEquals(CommandNotice.TimerStarted(300), view.notice)
    }

    @Test fun aDoubleTapStartsOneTimer() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(token))
        clocks.mono += 100
        assertEquals(Confirmation.STALE, coordinator.confirm(token))
        assertEquals(TimerState.Running(300, 50_000, 350_000), coordinator.view().timer.state)
    }

    @Test fun aNewerAttemptMakesAnOldTokenStale() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val old = proposal().token
        coordinator.observe(answered(2, "таймер на 10 секунд"))
        val current = proposal()
        assertEquals(Confirmation.STALE, coordinator.confirm(old))
        assertEquals(current, coordinator.view().proposal)
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(current.token))
        assertEquals(TimerState.Running(10, 50_000, 60_000), coordinator.view().timer.state)
    }

    @Test fun aNewRunOrClearDropsTheProposal() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        coordinator.observe(State(operation = Operation.SPEECH, id = 2))
        assertNull(coordinator.view().proposal)
        assertEquals(Confirmation.STALE, coordinator.confirm(token))

        coordinator.observe(answered(3, "таймер на 5 минут"))
        val again = proposal().token
        coordinator.observe(State(result = Result.READY, id = 3))
        assertNull(coordinator.view().proposal)
        assertEquals(Confirmation.STALE, coordinator.confirm(again))
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    @Test fun aDismissedProposalCannotRun() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        assertFalse(coordinator.dismiss(token + 1))
        assertTrue(coordinator.dismiss(token))
        assertEquals(Confirmation.STALE, coordinator.confirm(token))
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    @Test fun aProposalExpires() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        clocks.mono += CommandCoordinator.PROPOSAL_MILLIS - 1
        assertNotNull(coordinator.view().proposal)
        clocks.mono += 1
        assertEquals(Confirmation.EXPIRED, coordinator.confirm(token))
        val view = coordinator.view()
        assertEquals(CommandNotice.ProposalExpired, view.notice)
        assertEquals(TimerState.Idle, view.timer.state)

        coordinator.observe(answered(2, "таймер на 5 минут"))
        clocks.mono += CommandCoordinator.PROPOSAL_MILLIS
        val shown = coordinator.view()
        assertNull(shown.proposal)
        assertEquals(CommandNotice.ProposalExpired, shown.notice)
    }

    @Test fun aClockThatGoesBackExpiresTheProposal() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        clocks.mono -= 1
        assertEquals(Confirmation.EXPIRED, coordinator.confirm(token))
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    @Test fun aRunningTimerIsNotReplaced() {
        val next = running(300)
        coordinator.observe(answered(next, "таймер на 1 минуту"))
        val view = coordinator.view()
        assertNull(view.proposal)
        assertEquals(CommandNotice.TimerBusy, view.notice)
        assertEquals(TimerState.Running(300, 50_000, 350_000), view.timer.state)
    }

    @Test fun aSpokenCancellationNeedsConfirmation() {
        val next = running(300)
        clocks.mono += 1_000
        coordinator.observe(answered(next, "отмени таймер"))
        val card = proposal()
        assertEquals(AssistantIntent.CancelTimer, card.action)
        assertEquals("Отменить таймер", CommandText.button(card.action))
        assertTrue(coordinator.view().timer.running)
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(card.token))
        val view = coordinator.view()
        assertEquals(TimerState.Cancelled(300, TimerStop.USER, 299_000), view.timer.state)
        assertEquals(CommandNotice.TimerCancelled, view.notice)
    }

    @Test fun aCancellationLosesTheRaceToExpiry() {
        val next = running(5)
        coordinator.observe(answered(next, "отмени таймер"))
        val token = proposal().token
        clocks.mono = 55_000
        assertEquals(Confirmation.REFUSED, coordinator.confirm(token))
        val view = coordinator.view()
        assertEquals(CommandNotice.TimerAlreadyExpired, view.notice)
        assertEquals(TimerState.Expired(5, 55_000), view.timer.state)
        assertEquals("Время таймера вышло.", CommandText.timer(view.timer))
    }

    @Test fun aCancellationOneMillisecondBeforeTheDeadlineWins() {
        running(5)
        clocks.mono = 54_999
        assertEquals(Confirmation.EXECUTED, coordinator.cancelTimer())
        clocks.mono = 60_000
        assertEquals(TimerState.Cancelled(5, TimerStop.USER, 1), coordinator.view().timer.state)
        assertEquals(Confirmation.REFUSED, coordinator.cancelTimer())
        assertEquals(CommandNotice.NoTimer, coordinator.view().notice)
    }

    @Test fun nothingToCancel() {
        coordinator.observe(answered(1, "отмени таймер"))
        val view = coordinator.view()
        assertNull(view.proposal)
        assertEquals(CommandNotice.NoTimer, view.notice)
    }

    @Test fun theTimeQueryReadsTheWallClockOnce() {
        coordinator.observe(answered(1, "Который час?"))
        val notice = coordinator.view().notice
        assertEquals(CommandNotice.CurrentTime(clocks.wall), notice)
        assertEquals("Сейчас 14:05 · время устройства", CommandText.notice(notice!!))
        clocks.wall = clocks.wall.plusHours(3)
        assertEquals(notice, coordinator.view().notice)
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    @Test fun aWallClockChangeDoesNotMoveTheTimer() {
        running(300)
        clocks.mono += 60_000
        clocks.wall = clocks.wall.minusHours(3)
        val view = coordinator.view()
        assertEquals(240_000L, view.timer.remainingMillis)
        assertEquals(clocks.wall.plus(Duration.ofSeconds(240)), view.timerEndsAt)
        clocks.wall = clocks.wall.plusDays(1)
        assertEquals(240_000L, coordinator.view().timer.remainingMillis)
        clocks.mono += 240_000
        val done = coordinator.view()
        assertEquals(TimerState.Expired(300, 350_000), done.timer.state)
        assertNull(done.timerEndsAt)
    }

    @Test fun theStatusShowsTheLiveRemainingTime() {
        coordinator.observe(answered(1, "сколько осталось"))
        assertEquals("Таймер не запущен.", CommandText.notice(coordinator.view().notice!!))
        val next = running(300, id = 2)
        clocks.mono += 12_345
        coordinator.observe(answered(next, "статус таймера"))
        val notice = coordinator.view().notice as CommandNotice.TimerStatus
        assertEquals(288L, notice.timer.remainingSeconds)
        assertEquals("Осталось 4:48", CommandText.notice(notice))
    }

    @Test fun leavingCancelsTheTimerAndTheProposal() {
        val next = running(300)
        coordinator.observe(answered(next, "отмени таймер"))
        val token = proposal().token
        clocks.mono += 10_000
        coordinator.leave()
        assertEquals(Confirmation.INACTIVE, coordinator.confirm(token))
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        val away = coordinator.view()
        assertFalse(away.active)
        assertNull(away.proposal)
        assertEquals(TimerState.Cancelled(300, TimerStop.LEFT_SCREEN, 290_000), away.timer.state)

        coordinator.enter()
        val back = coordinator.view()
        assertTrue(back.active)
        assertNull(back.proposal)
        assertEquals(Confirmation.STALE, coordinator.confirm(token))
        assertEquals("Таймер отменён: экран команд был закрыт.", CommandText.timer(back.timer))
    }

    @Test fun anAnswerWhileInactiveIsDroppedForGood() {
        val subject = clocks.coordinator(active = false)
        val state = answered(1, "таймер на 5 минут")
        subject.observe(state)
        assertNull(subject.view().proposal)
        subject.enter()
        subject.observe(state)
        assertNull(subject.view().proposal)
        subject.observe(answered(2, "таймер на 5 минут"))
        assertNotNull(subject.view().proposal)
    }

    /** YJ-095: leave keeps no answer, and a render of the same Session state after the return shows nothing again. */
    @Test fun aStaleAnswerDoesNotRepublishAfterLeaveAndEnter() {
        val state = answered(1, "который час")
        coordinator.observe(state)
        assertEquals(CommandNotice.CurrentTime(clocks.wall), coordinator.view().notice)
        coordinator.leave()
        assertNull(coordinator.view().notice)
        coordinator.enter()
        // The Activity renders the same Session state again after the return.
        coordinator.observe(state)
        coordinator.observe(state.copy())
        assertNull(coordinator.view().notice)
        // A render of the same run id with another Answer object is the same answer: not evaluated again.
        coordinator.observe(state.copy(answer = Answer("который час", CommandResult.Unsupported, true)))
        assertNull(coordinator.view().notice)
        assertNull(coordinator.view().proposal)
        // A new run is evaluated as before.
        coordinator.observe(answered(2, "который час"))
        assertEquals(CommandNotice.CurrentTime(clocks.wall), coordinator.view().notice)
    }

    @Test fun aClarificationIsNotShownAgainAfterLeaveAndEnter() {
        val state = answered(1, "таймер на 5 минут", CommandResult.Reply("Уточни время."))
        coordinator.observe(state)
        assertEquals("Уточни время.", coordinator.view().clarification)
        coordinator.leave()
        assertNull(coordinator.view().clarification)
        coordinator.enter()
        coordinator.observe(state)
        assertNull(coordinator.view().clarification)
    }

    /** No field of the coordinator can hold an [Answer], so no answer text stays after leave or close. */
    @Test fun theCoordinatorKeepsNoAnswerReference() {
        for (field in CommandCoordinator::class.java.declaredFields) {
            assertFalse(field.name, Answer::class.java.isAssignableFrom(field.type))
        }
    }

    @Test fun closeIsTerminal() {
        running(300)
        coordinator.close()
        coordinator.enter()
        coordinator.observe(answered(5, "таймер на 5 минут"))
        val view = coordinator.view()
        assertFalse(view.active)
        assertNull(view.proposal)
        assertNull(view.notice)
        assertEquals(TimerState.Cancelled(300, TimerStop.CLOSED, 300_000), view.timer.state)
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        assertEquals(Confirmation.INACTIVE, coordinator.confirm(1))
    }

    @Test fun anAnswerWithoutTheRawPathFlagIsNeverParsed() {
        for (text in listOf("таймер на 5 минут", "который час", "отмени таймер", "статус таймера")) {
            val subject = ManualClocks().coordinator()
            subject.observe(State(result = Result.ANSWER, id = 1, answer = Answer(text, CommandResult.Unsupported)))
            val view = subject.view()
            assertEquals(text, CommandNotice.NotSupported, view.notice)
            assertNull(text, view.proposal)
            subject.observe(State(result = Result.ANSWER, id = 2, answer = Answer(text, CommandResult.Unsupported, false)))
            assertEquals(text, CommandNotice.NotSupported, subject.view().notice)
            assertEquals(text, TimerState.Idle, subject.view().timer.state)
        }
    }

    /** The review sequence: a running timer, a failed release, then a direct cancel tap. */
    @Test fun aFailedReleaseStopsTheTimerAndRefusesEveryAction() {
        val failures = listOf(
            State(result = Result.RELEASE_FAILED, id = 2, blocked = true),
            // `Event.Unreleased` during a run: the release state stays until the run reports.
            State(result = Result.RELEASE_FAILED, id = 2, releasing = true, blocked = true),
            // A stale render of a failed release still stops the timer: the failure is process-wide.
            State(result = Result.RELEASE_FAILED, id = 0, blocked = true),
        )
        for (failed in failures) {
            val clocks = ManualClocks()
            val subject = clocks.coordinator()
            subject.observe(answered(1, "таймер на 5 минут"))
            assertEquals(Confirmation.EXECUTED, subject.confirm(subject.view().proposal!!.token))
            subject.observe(answered(2, "отмени таймер"))
            val token = subject.view().proposal!!.token
            clocks.mono += 10_000
            subject.observe(failed)
            val view = subject.view()
            val stopped = TimerState.Cancelled(300, TimerStop.RELEASE_FAILED, 290_000)
            assertEquals(failed.toString(), stopped, view.timer.state)
            assertNull(failed.toString(), view.proposal)
            // No notice: the stop was not an owner action.
            assertNull(failed.toString(), view.notice)
            assertEquals("Таймер остановлен: освобождение аудио не подтверждено.", CommandText.timer(view.timer))
            assertEquals(failed.toString(), Confirmation.INACTIVE, subject.cancelTimer())
            assertEquals(failed.toString(), Confirmation.STALE, subject.confirm(token))
            assertEquals(failed.toString(), stopped, subject.view().timer.state)
        }
    }

    @Test fun directActionsNeedAnIdleSession() {
        // Fail closed before the first render of `Session`.
        assertEquals(Confirmation.INACTIVE, ManualClocks().coordinator().cancelTimer())
        val next = running(300)
        val busy = listOf(
            State(operation = Operation.TEXT, id = next),
            State(operation = Operation.SPEECH, id = next + 1),
            State(result = Result.STOPPED, id = next + 1, releasing = true),
        )
        for (state in busy) {
            coordinator.observe(state)
            assertEquals(state.toString(), Confirmation.INACTIVE, coordinator.cancelTimer())
            assertTrue(state.toString(), coordinator.view().timer.running)
        }
        // The release ended. The idle `Session` admits the direct cancel tap again.
        coordinator.observe(State(result = Result.STOPPED, id = next + 1))
        assertEquals(Confirmation.EXECUTED, coordinator.cancelTimer())
        assertEquals(TimerState.Cancelled(300, TimerStop.USER, 300_000), coordinator.view().timer.state)
        assertEquals(CommandNotice.TimerCancelled, coordinator.view().notice)
    }

    @Test fun aStaleRenderOfAnEarlierRunIsIgnored() {
        val old = answered(1, "таймер на 5 минут")
        coordinator.observe(old)
        val first = proposal()
        coordinator.observe(State(operation = Operation.SPEECH, id = 2))
        assertNull(coordinator.view().proposal)
        // A late render of run 1 brings back no proposal and admits no action during run 2.
        coordinator.observe(old)
        coordinator.observe(answered(1, "таймер на 10 секунд"))
        assertNull(coordinator.view().proposal)
        assertEquals(Confirmation.STALE, coordinator.confirm(first.token))
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        coordinator.observe(answered(2, "таймер на 10 секунд"))
        assertEquals(AssistantIntent.StartTimer(10), proposal().action)
    }

    /** YJ-113: while audio output owns the screen, every action tap is refused, and the proposal stays as it was. */
    @Test fun aHoldRefusesActionsAndKeepsTheProposal() {
        val next = running(300)
        coordinator.observe(answered(next, "отмени таймер"))
        val card = proposal()
        val hold = coordinator.holdActions()
        assertTrue(coordinator.actionsHeld)
        clocks.mono += 1_000
        assertEquals(Confirmation.INACTIVE, coordinator.confirm(card.token))
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        // A refused tap during the hold consumes nothing, unlike a tap during a Session run.
        assertEquals(card, coordinator.view().proposal)
        assertTrue(coordinator.view().timer.running)
        hold.close()
        assertFalse(coordinator.actionsHeld)
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(card.token))
        assertEquals(TimerState.Cancelled(300, TimerStop.USER, 299_000), coordinator.view().timer.state)
    }

    /** The hold does not move the deadline of the proposal. */
    @Test fun aProposalExpiresAtItsOriginalDeadlineDuringAHold() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val card = proposal()
        val hold = coordinator.holdActions()
        clocks.mono += CommandCoordinator.PROPOSAL_MILLIS - 1
        assertEquals(card, coordinator.view().proposal)
        clocks.mono += 1
        assertNull(coordinator.view().proposal)
        assertEquals(CommandNotice.ProposalExpired, coordinator.view().notice)
        hold.close()
        assertEquals(Confirmation.STALE, coordinator.confirm(card.token))
        assertEquals(TimerState.Idle, coordinator.view().timer.state)

        // Without a view tick during the hold, the tap after it checks the expiry again.
        coordinator.observe(answered(2, "таймер на 5 минут"))
        val again = proposal()
        val second = coordinator.holdActions()
        clocks.mono += CommandCoordinator.PROPOSAL_MILLIS
        second.close()
        assertEquals(Confirmation.EXPIRED, coordinator.confirm(again.token))
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    @Test fun eachHoldClosesOnce() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        val first = coordinator.holdActions()
        val second = coordinator.holdActions()
        first.close()
        first.close()
        assertTrue(coordinator.actionsHeld)
        assertEquals(Confirmation.INACTIVE, coordinator.confirm(token))
        second.close()
        assertFalse(coordinator.actionsHeld)
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(token))
    }

    /** Repeated renders of the settled Session state during a hold keep the proposal (the YJ-110 trap). */
    @Test fun rendersDuringAHoldKeepTheProposal() {
        val state = answered(1, "таймер на 5 минут")
        coordinator.observe(state)
        val card = proposal()
        val hold = coordinator.holdActions()
        repeat(3) {
            coordinator.observe(state)
            clocks.mono += 250
            coordinator.view()
        }
        assertEquals(card, coordinator.view().proposal)
        hold.close()
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(card.token))
    }

    @Test fun aFailedReleaseDuringAHoldStillStopsTheTimer() {
        val next = running(300)
        coordinator.observe(answered(next, "отмени таймер"))
        val hold = coordinator.holdActions()
        coordinator.observe(State(result = Result.RELEASE_FAILED, id = next, blocked = true))
        val view = coordinator.view()
        assertNull(view.proposal)
        assertEquals(TimerState.Cancelled(300, TimerStop.RELEASE_FAILED, 300_000), view.timer.state)
        hold.close()
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
    }

    @Test fun aDismissStaysPossibleDuringAHold() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        val hold = coordinator.holdActions()
        assertTrue(coordinator.dismiss(token))
        hold.close()
        assertEquals(Confirmation.STALE, coordinator.confirm(token))
    }

    @Test fun aHoldAfterCloseChangesNothing() {
        coordinator.close()
        val hold = coordinator.holdActions()
        assertFalse(coordinator.actionsHeld)
        hold.close()
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
    }

    /** One outcome id per evaluated answer or tap result; a repeated render, a view tick or a dropped answer adds none. */
    @Test fun eachOutcomeHasOneId() {
        assertEquals(0L, coordinator.outcome)
        val state = answered(1, "таймер на 5 минут")
        coordinator.observe(state)
        val first = coordinator.outcome
        assertTrue(first > 0)
        coordinator.observe(state)
        coordinator.observe(state.copy())
        assertEquals(first, coordinator.outcome)
        val old = proposal().token
        clocks.mono += CommandCoordinator.PROPOSAL_MILLIS
        assertEquals(CommandNotice.ProposalExpired, coordinator.view().notice)
        assertEquals("a view tick is no outcome", first, coordinator.outcome)

        coordinator.observe(answered(2, "таймер на 5 минут"))
        val second = coordinator.outcome
        assertTrue(second > first)
        assertEquals(Confirmation.STALE, coordinator.confirm(old))
        assertEquals(second, coordinator.outcome)
        assertEquals(Confirmation.EXECUTED, coordinator.confirm(proposal().token))
        val executed = coordinator.outcome
        assertTrue(executed > second)

        coordinator.leave()
        coordinator.observe(answered(3, "который час"))
        assertEquals("a dropped answer is no outcome", executed, coordinator.outcome)
        coordinator.enter()
        assertEquals(Confirmation.REFUSED, coordinator.cancelTimer())
        assertTrue(coordinator.outcome > executed)
    }

    /** YJ-119: Stop of the voice loop clears the transient content. The timer is not transient content. */
    @Test fun clearDropsTheOutcomeAndKeepsTheTimer() {
        val next = running(300)
        val state = answered(next, "отмени таймер")
        coordinator.observe(state)
        val card = proposal()
        val outcome = coordinator.outcome
        coordinator.clear()
        val view = coordinator.view()
        assertNull(view.proposal)
        assertNull(view.notice)
        assertNull(view.clarification)
        assertTrue(view.timer.running)
        assertEquals("a clear is no outcome", outcome, coordinator.outcome)
        assertEquals(Confirmation.STALE, coordinator.confirm(card.token))
        // A repeated render of the same Session state does not bring the cleared answer back.
        coordinator.observe(state)
        coordinator.observe(state.copy())
        assertNull(coordinator.view().proposal)
        // The timer card stays usable.
        assertEquals(Confirmation.EXECUTED, coordinator.cancelTimer())

        coordinator.observe(answered(next + 1, "таймер на 5 минут", CommandResult.Reply("Уточни время.")))
        assertEquals("Уточни время.", coordinator.view().clarification)
        coordinator.clear()
        assertNull(coordinator.view().clarification)
        // A new run is evaluated as before.
        coordinator.observe(answered(next + 2, "который час"))
        assertEquals(CommandNotice.CurrentTime(clocks.wall), coordinator.view().notice)
    }

    @Test fun aClearDuringAHoldKeepsTheHold() {
        coordinator.observe(answered(1, "таймер на 5 минут"))
        val token = proposal().token
        val hold = coordinator.holdActions()
        coordinator.clear()
        assertTrue(coordinator.actionsHeld)
        assertEquals(Confirmation.INACTIVE, coordinator.confirm(token))
        hold.close()
        assertEquals(Confirmation.STALE, coordinator.confirm(token))
        assertEquals(TimerState.Idle, coordinator.view().timer.state)
    }

    /** YJ-119: a reply playback that could not confirm its release fails closed also without a blocked Session state. */
    @Test fun aReleaseFailureOutsideSessionFailsClosed() {
        val next = running(300)
        coordinator.observe(answered(next, "отмени таймер"))
        val token = proposal().token
        clocks.mono += 10_000
        coordinator.releaseFailed()
        val stopped = TimerState.Cancelled(300, TimerStop.RELEASE_FAILED, 290_000)
        val view = coordinator.view()
        assertEquals(stopped, view.timer.state)
        assertNull(view.proposal)
        assertNull(view.notice)
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        assertEquals(Confirmation.STALE, coordinator.confirm(token))

        // Sticky: an idle Session state without a failed release admits nothing, and a new answer shows nothing.
        coordinator.observe(State(result = Result.READY, id = next + 1))
        assertEquals(Confirmation.INACTIVE, coordinator.cancelTimer())
        coordinator.observe(answered(next + 2, "таймер на 5 минут"))
        assertNull(coordinator.view().proposal)
        assertNull(coordinator.view().notice)

        // The blocked Session state that follows through the shared gate changes nothing more.
        clocks.mono += 1_000
        coordinator.observe(State(result = Result.RELEASE_FAILED, id = next + 2, blocked = true))
        coordinator.releaseFailed()
        assertEquals(stopped, coordinator.view().timer.state)
    }

    @Test fun texts() {
        val durations = mapOf(
            1 to "1 секунда", 2 to "2 секунды", 5 to "5 секунд", 11 to "11 секунд", 21 to "21 секунда",
            59 to "59 секунд", 60 to "1 минута", 90 to "1 минута 30 секунд", 120 to "2 минуты", 300 to "5 минут",
            600 to "10 минут",
        )
        for ((seconds, text) in durations) assertEquals(text, CommandText.duration(seconds))
        assertEquals("5:00", CommandText.clock(300))
        assertEquals("0:59", CommandText.clock(59))
        assertEquals("Отменить локальный таймер", CommandText.title(AssistantIntent.CancelTimer))
    }
}
