package local.yajarvis.command

/**
 * One local command that [IntentParser] recognized. An intent is data only and executes nothing.
 * A [Query] reads local state and has no side effect. An [Action] changes local state; it runs only through
 * [CommandCoordinator.confirm] after a separate owner tap on its proposal.
 */
sealed interface AssistantIntent {
    sealed interface Query : AssistantIntent
    sealed interface Action : AssistantIntent

    /** "который час", "сколько времени": the time and zone of the device clock at the moment of the request. */
    data object CurrentTime : Query

    /** "статус таймера", "сколько осталось": the live state of the local timer. */
    data object TimerStatus : Query

    /** "[поставь] таймер на N секунд|минут". [seconds] is in [MIN_SECONDS]..[MAX_SECONDS]. */
    data class StartTimer(val seconds: Int) : Action {
        init {
            require(seconds in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS)
        }
    }

    /** "отмени таймер". */
    data object CancelTimer : Action

    companion object {
        const val MIN_SECONDS = 1
        const val MAX_SECONDS = 600
    }
}
