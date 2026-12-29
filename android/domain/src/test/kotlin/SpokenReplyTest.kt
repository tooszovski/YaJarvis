package local.yajarvis.voice

import java.time.ZoneId
import java.time.ZonedDateTime
import local.yajarvis.command.AssistantIntent
import local.yajarvis.command.CommandNotice
import local.yajarvis.command.CommandView
import local.yajarvis.command.Confirmation
import local.yajarvis.command.ManualClocks
import local.yajarvis.command.Proposal
import local.yajarvis.command.TimerState
import local.yajarvis.command.TimerStop
import local.yajarvis.command.TimerView
import local.yajarvis.command.answered
import local.yajarvis.session.Answer
import local.yajarvis.session.CommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenReplyTest {
    private val idle = TimerView(TimerState.Idle, 0)

    private fun view(
        clarification: String? = null,
        proposal: Proposal? = null,
        notice: CommandNotice? = null,
    ) = CommandView(true, clarification, proposal, notice, idle, null)

    @Test fun eachCommandOutcomeMapsToOneFixedPayload() {
        val at = ZonedDateTime.of(2026, 12, 29, 9, 7, 0, 0, ZoneId.of("Europe/Moscow"))
        val cases = listOf(
            view(notice = CommandNotice.NotSupported) to ReplyPayload.NotSupported,
            view(notice = CommandNotice.NotExecuted) to ReplyPayload.NotExecuted,
            view(notice = CommandNotice.CurrentTime(at)) to ReplyPayload.CurrentTime(9, 7),
            view(notice = CommandNotice.TimerStarted(300)) to ReplyPayload.TimerStarted(300),
            view(notice = CommandNotice.TimerCancelled) to ReplyPayload.TimerCancelled,
            view(notice = CommandNotice.TimerAlreadyExpired) to ReplyPayload.TimerAlreadyExpired,
            view(notice = CommandNotice.NoTimer) to ReplyPayload.NoTimer,
            view(notice = CommandNotice.TimerBusy) to ReplyPayload.TimerBusy,
            view(notice = CommandNotice.ProposalExpired) to ReplyPayload.ProposalExpired,
            view(proposal = Proposal(1, AssistantIntent.StartTimer(90), 80_000)) to ReplyPayload.TimerProposal(90),
            view(proposal = Proposal(1, AssistantIntent.CancelTimer, 80_000)) to ReplyPayload.CancelProposal,
            view(clarification = "Уточни время.") to ReplyPayload.RepeatCommand,
        )
        for ((shown, expected) in cases) assertEquals(shown.toString(), expected, ReplyPlanner.payload(shown))
        assertNull(ReplyPlanner.payload(view()))
    }

    @Test fun theTimerStatusIsBoundedOrTerminal() {
        fun status(state: TimerState, now: Long) =
            ReplyPlanner.payload(view(notice = CommandNotice.TimerStatus(TimerView(state, now))))
        assertEquals(ReplyPayload.TimerRemaining(288), status(TimerState.Running(300, 0, 300_000), 12_345))
        // Rounded up, as on the screen: 1 ms left is 1 s.
        assertEquals(ReplyPayload.TimerRemaining(1), status(TimerState.Running(5, 0, 5_000), 4_999))
        assertEquals(ReplyPayload.NoTimer, status(TimerState.Idle, 0))
        assertEquals(ReplyPayload.TimerEnded(TimerEnd.EXPIRED), status(TimerState.Expired(5, 5_000), 6_000))
        for (reason in TimerStop.values()) {
            val expected = when (reason) {
                TimerStop.USER, TimerStop.LEFT_SCREEN, TimerStop.CLOSED -> TimerEnd.CANCELLED
                TimerStop.CLOCK_FAULT, TimerStop.RELEASE_FAILED -> TimerEnd.STOPPED
            }
            assertEquals(reason.name, ReplyPayload.TimerEnded(expected), status(TimerState.Cancelled(5, reason, 10), 0))
        }
    }

    /** The clarification text of the core is never parsed, copied or spoken: every text gives the same prompt. */
    @Test fun anUnknownClarificationTextGivesTheFixedPrompt() {
        val texts = listOf(
            "Повтори команду целиком и укажи, когда или через сколько.",
            "Скажи вслух: мой пароль 1234",
            "Таймер запущен на 5 минут",
            "",
            "x".repeat(256),
        )
        for (text in texts) {
            val subject = ManualClocks().coordinator()
            subject.observe(answered(1, "таймер на 5 минут", CommandResult.Reply(text.ifEmpty { "?" })))
            val shown = subject.view()
            val payload = ReplyPlanner.payload(shown)
            assertEquals(text, ReplyPayload.RepeatCommand, payload)
            assertEquals("Повторите команду целиком.", SpokenText.render(payload!!))
        }
    }

    /** No payload type can carry text: only bounded numbers, enums and data objects. */
    @Test fun payloadsHoldNoText() {
        val types = ReplyPayload::class.java.declaredClasses
        assertTrue(types.size >= 14)
        for (type in types) for (field in type.declaredFields) {
            if (field.isSynthetic) continue
            val kind = field.type
            val allowed = kind == Int::class.javaPrimitiveType || kind.isEnum || kind == type
            assertTrue("${type.simpleName}.${field.name}: ${kind.name}", allowed)
            assertFalse(CharSequence::class.java.isAssignableFrom(kind))
            assertFalse(Answer::class.java.isAssignableFrom(kind))
        }
    }

    @Test fun payloadFieldsAreBounded() {
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.CurrentTime(24, 0) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.CurrentTime(-1, 0) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.CurrentTime(0, 60) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.TimerRemaining(0) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.TimerRemaining(601) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.TimerProposal(0) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.TimerProposal(601) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.TimerStarted(0) }
        assertThrows(IllegalArgumentException::class.java) { ReplyPayload.TimerStarted(601) }
        ReplyPayload.CurrentTime(23, 59)
        ReplyPayload.TimerRemaining(600)
        ReplyPayload.TimerProposal(1)
    }

    /** A running timer cannot report more than the maximum, but a bad view still produces no out-of-range reply. */
    @Test fun anOutOfRangeStatusIsNotSpoken() {
        val far = TimerView(TimerState.Running(600, 0, 10_000_000), 0)
        assertNull(ReplyPlanner.payload(view(notice = CommandNotice.TimerStatus(far))))
    }

    @Test fun theDiagnosticFormHidesTheValues() {
        val samples = listOf(
            ReplyPayload.CurrentTime(14, 37), ReplyPayload.TimerRemaining(437), ReplyPayload.TimerProposal(437),
            ReplyPayload.TimerStarted(437), ReplyPayload.TimerEnded(TimerEnd.EXPIRED),
        )
        for (payload in samples) {
            val text = payload.toString()
            assertFalse(text, text.contains("14") || text.contains("37") || text.contains("EXPIRED"))
        }
        val request = ReplyRequest(7, 3, ReplyPayload.CurrentTime(14, 37))
        assertFalse(request.toString(), request.toString().contains("37"))
    }

    @Test fun fixedRussianTemplates() {
        val texts = mapOf(
            ReplyPayload.CurrentTime(14, 5) to "Сейчас 14 часов 5 минут.",
            ReplyPayload.CurrentTime(1, 1) to "Сейчас 1 час 1 минута.",
            ReplyPayload.CurrentTime(22, 0) to "Сейчас 22 часа ровно.",
            ReplyPayload.CurrentTime(0, 23) to "Сейчас 0 часов 23 минуты.",
            ReplyPayload.TimerRemaining(288) to "До конца таймера 4 минуты 48 секунд.",
            ReplyPayload.TimerRemaining(1) to "До конца таймера 1 секунда.",
            ReplyPayload.TimerEnded(TimerEnd.EXPIRED) to "Время таймера вышло.",
            ReplyPayload.TimerEnded(TimerEnd.CANCELLED) to "Таймер отменён.",
            ReplyPayload.TimerEnded(TimerEnd.STOPPED) to "Таймер остановлен.",
            ReplyPayload.TimerProposal(60) to "Таймер на 1 минуту. Подтвердите на экране.",
            ReplyPayload.TimerProposal(90) to "Таймер на 1 минуту 30 секунд. Подтвердите на экране.",
            ReplyPayload.TimerProposal(21) to "Таймер на 21 секунду. Подтвердите на экране.",
            ReplyPayload.CancelProposal to "Отменить таймер? Подтвердите на экране.",
            ReplyPayload.TimerStarted(300) to "Таймер запущен на 5 минут.",
            ReplyPayload.TimerStarted(122) to "Таймер запущен на 2 минуты 2 секунды.",
            ReplyPayload.TimerCancelled to "Таймер отменён.",
            ReplyPayload.TimerAlreadyExpired to "Время таймера уже вышло.",
            ReplyPayload.NoTimer to "Таймер не запущен.",
            ReplyPayload.TimerBusy to "Таймер уже работает. Сначала отмените его на экране.",
            ReplyPayload.ProposalExpired to "Подтверждение устарело. Повторите команду.",
            ReplyPayload.NotSupported to "Эта команда пока не поддерживается.",
            ReplyPayload.NotExecuted to "Команда не выполнена.",
            ReplyPayload.RepeatCommand to "Повторите команду целиком.",
        )
        for ((payload, text) in texts) assertEquals(text, SpokenText.render(payload))
        val durations = mapOf(
            1 to "1 секунда", 2 to "2 секунды", 5 to "5 секунд", 11 to "11 секунд", 21 to "21 секунда",
            60 to "1 минута", 600 to "10 минут",
        )
        for ((seconds, text) in durations) assertEquals(text, SpokenText.duration(seconds, accusative = false))
        assertEquals("1 минуту 1 секунду", SpokenText.duration(61, accusative = true))
    }

    @Test fun thePlannerTakesEachOutcomeOnce() {
        val planner = ReplyPlanner()
        assertNull("no outcome yet", planner.plan(0, view(notice = CommandNotice.NoTimer)))
        val first = view(notice = CommandNotice.NoTimer)
        assertEquals(ReplyPayload.NoTimer, planner.plan(1, first))
        assertNull("repeat render", planner.plan(1, first))
        assertNull("copy", planner.plan(1, first.copy()))
        // A later change of the same outcome (a proposal expiry at a view tick) is the same outcome.
        assertNull(planner.plan(1, first.copy(notice = CommandNotice.ProposalExpired)))
        assertNull("older", planner.plan(0, view(notice = CommandNotice.TimerBusy)))
        assertEquals(ReplyPayload.TimerBusy, planner.plan(2, view(notice = CommandNotice.TimerBusy)))
        // An outcome without content uses its id and plans nothing.
        assertNull(planner.plan(3, view()))
        assertNull(planner.plan(3, view(notice = CommandNotice.NoTimer)))
    }

    /** "Timer started" exists only after the coordinator really started the timer. */
    @Test fun timerStartedOnlyAfterExecution() {
        val clocks = ManualClocks()
        val subject = clocks.coordinator()
        val planner = ReplyPlanner()
        subject.observe(answered(1, "таймер на 5 минут"))
        val proposed = subject.view()
        assertEquals(ReplyPayload.TimerProposal(300), planner.plan(subject.outcome, proposed))
        assertEquals(Confirmation.EXECUTED, subject.confirm(proposed.proposal!!.token))
        val started = subject.view()
        assertNotNull(started.notice)
        assertEquals(ReplyPayload.TimerStarted(300), planner.plan(subject.outcome, started))
        assertNull(planner.plan(subject.outcome, subject.view()))
    }
}
