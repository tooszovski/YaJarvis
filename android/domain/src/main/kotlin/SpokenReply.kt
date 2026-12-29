package local.yajarvis.voice

import local.yajarvis.command.AssistantIntent
import local.yajarvis.command.CommandCoordinator
import local.yajarvis.command.CommandNotice
import local.yajarvis.command.CommandView
import local.yajarvis.command.TimerState
import local.yajarvis.command.TimerStop

/** The fixed end of a timer for a spoken status. */
enum class TimerEnd {
    EXPIRED,
    /** An owner tap or the departure from the command screen. */
    CANCELLED,
    /** A clock fault or an unconfirmed audio release. */
    STOPPED
}

/**
 * The closed set of semantic replies that a voice reply can speak (YJ-110). A payload holds only bounded numbers,
 * enums or nothing: never [local.yajarvis.session.Answer.text], a clarification of the core, a transcript, a prompt
 * or a rendered UI string. [SpokenText] renders it through fixed Russian templates.
 *
 * Keep a payload in transient memory only. [toString] names the kind and hides every value.
 */
sealed interface ReplyPayload {
    /** The device time at the request: [hour] 0..23, [minute] 0..59. */
    data class CurrentTime(val hour: Int, val minute: Int) : ReplyPayload {
        init {
            require(hour in 0..23 && minute in 0..59)
        }

        override fun toString() = "CurrentTime"
    }

    /** A running timer at the request: [seconds] left, rounded up, in the timer bounds. */
    data class TimerRemaining(val seconds: Int) : ReplyPayload {
        init {
            require(seconds in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS)
        }

        override fun toString() = "TimerRemaining"
    }

    /** A status request found a timer that is no longer running. */
    data class TimerEnded(val end: TimerEnd) : ReplyPayload {
        override fun toString() = "TimerEnded"
    }

    /** A start proposal waits for the tap on the screen. Speaking it confirms nothing. */
    data class TimerProposal(val seconds: Int) : ReplyPayload {
        init {
            require(seconds in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS)
        }

        override fun toString() = "TimerProposal"
    }

    /** A cancellation proposal waits for the tap on the screen. */
    data object CancelProposal : ReplyPayload

    /** Only after [CommandCoordinator] really started the timer. */
    data class TimerStarted(val seconds: Int) : ReplyPayload {
        init {
            require(seconds in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS)
        }

        override fun toString() = "TimerStarted"
    }

    /** Only after [CommandCoordinator] really cancelled the timer. */
    data object TimerCancelled : ReplyPayload
    data object TimerAlreadyExpired : ReplyPayload
    data object NoTimer : ReplyPayload
    data object TimerBusy : ReplyPayload
    data object ProposalExpired : ReplyPayload
    data object NotSupported : ReplyPayload

    /** The clarification failed or the timer clock failed. Nothing ran. */
    data object NotExecuted : ReplyPayload

    /** The core asked a question. Its text is not spoken; the owner repeats the complete command. */
    data object RepeatCommand : ReplyPayload
}

/**
 * Maps a command outcome of [CommandCoordinator] to an optional [ReplyPayload]. [plan] takes each outcome id once,
 * so a repeated render, a recomposition or a timer tick never gives a second reply. Not thread-safe: main thread.
 */
class ReplyPlanner {
    private var planned = 0L

    /**
     * The payload for [outcome] ([CommandCoordinator.outcome]) and the [view] read with it, or null. Null also when
     * [outcome] is not newer than the last planned one, or when the outcome shows nothing. The id is used up in
     * both cases.
     */
    fun plan(outcome: Long, view: CommandView): ReplyPayload? {
        if (outcome <= planned) return null
        planned = outcome
        return payload(view)
    }

    companion object {
        /**
         * The pure mapping. A clarification always gives [ReplyPayload.RepeatCommand]: its text is not read.
         * Then a waiting proposal, then the notice. An out-of-range value gives null, never a clipped number.
         */
        fun payload(view: CommandView): ReplyPayload? {
            if (view.clarification != null) return ReplyPayload.RepeatCommand
            val proposal = view.proposal
            if (proposal != null) return when (val action = proposal.action) {
                is AssistantIntent.StartTimer -> ReplyPayload.TimerProposal(action.seconds)
                AssistantIntent.CancelTimer -> ReplyPayload.CancelProposal
            }
            return when (val notice = view.notice ?: return null) {
                CommandNotice.NotSupported -> ReplyPayload.NotSupported
                CommandNotice.NotExecuted -> ReplyPayload.NotExecuted
                is CommandNotice.CurrentTime -> ReplyPayload.CurrentTime(notice.at.hour, notice.at.minute)
                is CommandNotice.TimerStatus -> status(notice)
                is CommandNotice.TimerStarted -> seconds(notice.seconds)?.let { ReplyPayload.TimerStarted(it) }
                CommandNotice.TimerCancelled -> ReplyPayload.TimerCancelled
                CommandNotice.TimerAlreadyExpired -> ReplyPayload.TimerAlreadyExpired
                CommandNotice.NoTimer -> ReplyPayload.NoTimer
                CommandNotice.TimerBusy -> ReplyPayload.TimerBusy
                CommandNotice.ProposalExpired -> ReplyPayload.ProposalExpired
            }
        }

        private fun status(notice: CommandNotice.TimerStatus): ReplyPayload? = when (val state = notice.timer.state) {
            TimerState.Idle -> ReplyPayload.NoTimer
            is TimerState.Running -> {
                val left = notice.timer.remainingSeconds
                if (left >= AssistantIntent.MIN_SECONDS && left <= AssistantIntent.MAX_SECONDS) {
                    ReplyPayload.TimerRemaining(left.toInt())
                } else {
                    null
                }
            }
            is TimerState.Expired -> ReplyPayload.TimerEnded(TimerEnd.EXPIRED)
            is TimerState.Cancelled -> ReplyPayload.TimerEnded(
                when (state.reason) {
                    TimerStop.USER, TimerStop.LEFT_SCREEN, TimerStop.CLOSED -> TimerEnd.CANCELLED
                    TimerStop.CLOCK_FAULT, TimerStop.RELEASE_FAILED -> TimerEnd.STOPPED
                }
            )
        }

        private fun seconds(value: Int): Int? =
            value.takeIf { it in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS }
    }
}

/**
 * The fixed Russian templates of spoken replies. Pure functions of a [ReplyPayload]; the only variable parts are the
 * bounded numbers of the payload. Independent of the screen texts, so a change of a UI string never changes speech.
 */
object SpokenText {
    fun render(payload: ReplyPayload): String = when (payload) {
        is ReplyPayload.CurrentTime -> {
            val hours = "${payload.hour} ${plural(payload.hour, "час", "часа", "часов")}"
            if (payload.minute == 0) {
                "Сейчас $hours ровно."
            } else {
                "Сейчас $hours ${payload.minute} ${plural(payload.minute, "минута", "минуты", "минут")}."
            }
        }
        is ReplyPayload.TimerRemaining -> "До конца таймера ${duration(payload.seconds, accusative = false)}."
        is ReplyPayload.TimerEnded -> when (payload.end) {
            TimerEnd.EXPIRED -> "Время таймера вышло."
            TimerEnd.CANCELLED -> "Таймер отменён."
            TimerEnd.STOPPED -> "Таймер остановлен."
        }
        is ReplyPayload.TimerProposal ->
            "Таймер на ${duration(payload.seconds, accusative = true)}. Подтвердите на экране."
        ReplyPayload.CancelProposal -> "Отменить таймер? Подтвердите на экране."
        is ReplyPayload.TimerStarted -> "Таймер запущен на ${duration(payload.seconds, accusative = true)}."
        ReplyPayload.TimerCancelled -> "Таймер отменён."
        ReplyPayload.TimerAlreadyExpired -> "Время таймера уже вышло."
        ReplyPayload.NoTimer -> "Таймер не запущен."
        ReplyPayload.TimerBusy -> "Таймер уже работает. Сначала отмените его на экране."
        ReplyPayload.ProposalExpired -> "Подтверждение устарело. Повторите команду."
        ReplyPayload.NotSupported -> "Эта команда пока не поддерживается."
        ReplyPayload.NotExecuted -> "Команда не выполнена."
        ReplyPayload.RepeatCommand -> "Повторите команду целиком."
    }

    /** "5 минут", "1 минута 30 секунд"; with [accusative] "1 минуту 30 секунд" (after "на"). */
    fun duration(seconds: Int, accusative: Boolean): String {
        val minutes = seconds / 60
        val rest = seconds % 60
        val parts = ArrayList<String>(2)
        if (minutes > 0) {
            parts += "$minutes ${plural(minutes, if (accusative) "минуту" else "минута", "минуты", "минут")}"
        }
        if (rest > 0 || minutes == 0) {
            parts += "$rest ${plural(rest, if (accusative) "секунду" else "секунда", "секунды", "секунд")}"
        }
        return parts.joinToString(" ")
    }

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
