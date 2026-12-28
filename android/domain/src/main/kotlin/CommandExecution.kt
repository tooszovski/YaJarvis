package local.yajarvis.command

import java.time.ZonedDateTime
import java.util.Locale

/** The visible result of one command attempt. Only the listed outcomes exist; none of them is a remote action. */
sealed interface CommandNotice {
    /** The core had no clarification, and the text is not a supported local command. Nothing ran. */
    data object NotSupported : CommandNotice

    /** The clarification failed (error, unavailable core, malformed text) or the timer clock failed. Nothing ran. */
    data object NotExecuted : CommandNotice

    /** The device time at the request. A snapshot: it does not change later. */
    data class CurrentTime(val at: ZonedDateTime) : CommandNotice

    /** The timer state at the request. The live state is [CommandView.timer]. */
    data class TimerStatus(val timer: TimerView) : CommandNotice

    /** Only after the timer set its real deadline. */
    data class TimerStarted(val seconds: Int) : CommandNotice

    data object TimerCancelled : CommandNotice

    /** A cancellation came at or after the deadline. The expiry stands. */
    data object TimerAlreadyExpired : CommandNotice

    data object NoTimer : CommandNotice

    /** A timer runs. A new one does not replace it; the owner cancels it first. */
    data object TimerBusy : CommandNotice

    /** The confirmation came after [CommandCoordinator.PROPOSAL_MILLIS]. Nothing ran. */
    data object ProposalExpired : CommandNotice
}

/**
 * One action that waits for an explicit owner tap. [token] is single-use: [CommandCoordinator.confirm] accepts it
 * once, and a newer attempt makes it stale. [expiresAt] is on the [MonotonicClock].
 */
data class Proposal(val token: Long, val action: AssistantIntent.Action, val expiresAt: Long)

enum class Confirmation {
    /** The action ran. */
    EXECUTED,
    /** The action was checked again and refused. [CommandView.notice] tells why. */
    REFUSED,
    /** The proposal was older than [CommandCoordinator.PROPOSAL_MILLIS]. Nothing ran. */
    EXPIRED,
    /** No proposal with this token waits: a duplicate tap, a newer attempt or a cleared screen. Nothing ran. */
    STALE,
    /**
     * The command screen is not in the foreground, the coordinator closed, or the last `Session` state does not
     * admit an action: a run or a release is in progress, or a release failed. Nothing ran.
     */
    INACTIVE
}

/**
 * Everything the command screen shows, read at one moment. Read it again for each frame of a live timer.
 * [timerEndsAt] is the current wall time plus the remaining time, so it moves when the owner changes the wall
 * clock, but the remaining time does not.
 */
data class CommandView(
    val active: Boolean,
    /** The question of the Rust core. Shown as text only; never parsed and never executed. */
    val clarification: String?,
    val proposal: Proposal?,
    val notice: CommandNotice?,
    val timer: TimerView,
    val timerEndsAt: ZonedDateTime?
)

/** Russian texts of the command screen. Pure functions; no text says more than the domain state proves. */
object CommandText {
    const val SCOPE = "Работает, пока открыт этот экран. При уходе отменяется."
    const val CANCEL_TIMER = "Отменить таймер"

    fun title(action: AssistantIntent.Action): String = when (action) {
        is AssistantIntent.StartTimer -> "Локальный таймер · ${duration(action.seconds)}"
        AssistantIntent.CancelTimer -> "Отменить локальный таймер"
    }

    fun button(action: AssistantIntent.Action): String = when (action) {
        is AssistantIntent.StartTimer -> "Запустить"
        AssistantIntent.CancelTimer -> CANCEL_TIMER
    }

    fun notice(notice: CommandNotice): String = when (notice) {
        CommandNotice.NotSupported -> "Эта команда пока не поддерживается."
        CommandNotice.NotExecuted -> "Команда не выполнена."
        is CommandNotice.CurrentTime -> "Сейчас ${time(notice.at)} · время устройства"
        is CommandNotice.TimerStatus -> timer(notice.timer)
        is CommandNotice.TimerStarted -> "Таймер запущен · ${duration(notice.seconds)}"
        CommandNotice.TimerCancelled -> "Таймер отменён."
        CommandNotice.TimerAlreadyExpired -> "Время таймера уже вышло."
        CommandNotice.NoTimer -> "Таймер не запущен."
        CommandNotice.TimerBusy -> "Таймер уже работает. Сначала отмените его."
        CommandNotice.ProposalExpired -> "Подтверждение устарело. Повторите команду."
    }

    fun timer(view: TimerView): String = when (val state = view.state) {
        TimerState.Idle -> "Таймер не запущен."
        is TimerState.Running -> "Осталось ${clock(view.remainingSeconds)}"
        is TimerState.Expired -> "Время таймера вышло."
        is TimerState.Cancelled -> when (state.reason) {
            TimerStop.USER -> "Таймер отменён."
            TimerStop.LEFT_SCREEN, TimerStop.CLOSED -> "Таймер отменён: экран команд был закрыт."
            TimerStop.CLOCK_FAULT -> "Таймер остановлен: сбой часов."
            TimerStop.RELEASE_FAILED -> "Таймер остановлен: освобождение аудио не подтверждено."
        }
    }

    /** "5 минут", "1 минута 30 секунд", "45 секунд". */
    fun duration(seconds: Int): String {
        val minutes = seconds / 60
        val rest = seconds % 60
        val parts = ArrayList<String>(2)
        if (minutes > 0) parts += "$minutes ${plural(minutes, "минута", "минуты", "минут")}"
        if (rest > 0 || minutes == 0) parts += "$rest ${plural(rest, "секунда", "секунды", "секунд")}"
        return parts.joinToString(" ")
    }

    /** "4:59". */
    fun clock(seconds: Long): String = String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)

    /** "14:05" in the zone of [at]. */
    fun time(at: ZonedDateTime): String = String.format(Locale.ROOT, "%02d:%02d", at.hour, at.minute)

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val tens = n % 100
        val ones = n % 10
        return when {
            tens in 11..14 -> many
            ones == 1 -> one
            ones in 2..4 -> few
            else -> many
        }
    }
}
