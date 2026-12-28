package local.yajarvis.command

/** Why a running timer ended before its deadline. */
enum class TimerStop {
    /** An explicit owner tap: the timer card button or a confirmed "отмени таймер". */
    USER,
    /** The command screen left the foreground: pause, stop, window focus loss, navigation or recreation. */
    LEFT_SCREEN,
    /** The coordinator closed. */
    CLOSED,
    /** The monotonic clock went back. The remaining time is unknown, so the timer stops and never reports expiry. */
    CLOCK_FAULT,
    /** An audio run of this process could not confirm its release, so the command gateway closed. Not an owner action. */
    RELEASE_FAILED
}

/** The state of the one local timer. Times are on the [MonotonicClock]. */
sealed interface TimerState {
    data object Idle : TimerState

    data class Running(val seconds: Int, val startedAt: Long, val deadline: Long) : TimerState

    /** The clock reached [deadline] before any cancellation. Visual only: no sound, no notification. */
    data class Expired(val seconds: Int, val deadline: Long) : TimerState

    /** Stopped before the deadline. [remainingMillis] is the rest at the stop. */
    data class Cancelled(val seconds: Int, val reason: TimerStop, val remainingMillis: Long) : TimerState
}

/** One clock read and the state at that read. The remaining time comes from the deadline, never from ticks. */
data class TimerView(val state: TimerState, val now: Long) {
    val running: Boolean get() = state is TimerState.Running

    /** Positive while [running], else 0. */
    val remainingMillis: Long get() = (state as? TimerState.Running)?.let { it.deadline - now } ?: 0L

    /** [remainingMillis] rounded up: 1 ms left shows 1 s, and 0 s shows only at the deadline. */
    val remainingSeconds: Long get() = (remainingMillis + 999) / 1000
}

sealed interface TimerStart {
    data class Started(val timer: TimerState.Running) : TimerStart
    /** A timer runs. It is never replaced silently; cancel it first. */
    data object Busy : TimerStart
    data object ClockFault : TimerStart
    data object Closed : TimerStart
}

sealed interface TimerCancel {
    data class Cancelled(val timer: TimerState.Cancelled) : TimerCancel
    /** The deadline came first. The expiry stands. */
    data object AlreadyExpired : TimerCancel
    data object NotRunning : TimerCancel
    data object ClockFault : TimerCancel
}

/**
 * One RAM-only foreground timer. No thread, no alarm, no persistence, no sound and no notification:
 * the state changes only inside these calls. Not thread-safe; [CommandCoordinator] calls it on the main thread.
 *
 * Order: each call reads the clock once and first resolves expiry. If the read is at or after the deadline, the
 * timer has expired, and a later cancel has no effect. If it is before the deadline, a cancel wins and the timer
 * never expires. So expiry and cancellation have one order, the order of the clock reads.
 *
 * A new instance starts [TimerState.Idle]. Nothing restores a timer after recreation or process restart.
 */
class LocalTimer(private val clock: MonotonicClock) {
    private var state: TimerState = TimerState.Idle
    private var last: Long? = null
    private var closed = false

    /** The state at a new clock read. */
    fun view(): TimerView {
        val now = read()
        return TimerView(state, now ?: last ?: 0L)
    }

    /** Sets a real deadline now plus [seconds]. Refuses while a timer runs. */
    fun start(seconds: Int): TimerStart {
        require(seconds in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS)
        if (closed) return TimerStart.Closed
        val now = read() ?: return TimerStart.ClockFault
        if (state is TimerState.Running) return TimerStart.Busy
        val deadline = try {
            Math.addExact(now, seconds * 1000L)
        } catch (_: ArithmeticException) {
            return TimerStart.ClockFault
        }
        val running = TimerState.Running(seconds, now, deadline)
        state = running
        return TimerStart.Started(running)
    }

    fun cancel(reason: TimerStop): TimerCancel {
        val now = read() ?: return TimerCancel.ClockFault
        return when (val current = state) {
            is TimerState.Running -> {
                val cancelled = TimerState.Cancelled(current.seconds, reason, current.deadline - now)
                state = cancelled
                TimerCancel.Cancelled(cancelled)
            }
            is TimerState.Expired -> TimerCancel.AlreadyExpired
            else -> TimerCancel.NotRunning
        }
    }

    /** Cancels a running timer with [TimerStop.CLOSED]. Later starts are refused. */
    fun close() {
        if (closed) return
        cancel(TimerStop.CLOSED)
        closed = true
    }

    /** Reads the clock once and resolves expiry. After a regression, stops a running timer and returns null. */
    private fun read(): Long? {
        val now = clock.millis()
        val previous = last
        if (previous != null && now < previous) {
            val current = state
            // Expiry up to the previous read is already resolved, so the deadline is after that read.
            if (current is TimerState.Running) {
                state = TimerState.Cancelled(current.seconds, TimerStop.CLOCK_FAULT, current.deadline - previous)
            }
            return null
        }
        last = now
        val current = state
        if (current is TimerState.Running && now >= current.deadline) {
            state = TimerState.Expired(current.seconds, current.deadline)
        }
        return now
    }
}
