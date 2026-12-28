package local.yajarvis.command

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTimerTest {
    private var now = 10_000L
    private val timer = LocalTimer { now }

    @Test fun startSetsAnExactMonotonicDeadline() {
        assertEquals(TimerState.Idle, timer.view().state)
        val started = timer.start(300)
        assertEquals(TimerStart.Started(TimerState.Running(300, 10_000, 310_000)), started)
        now += 1
        val view = timer.view()
        assertEquals(299_999L, view.remainingMillis)
        assertEquals(300L, view.remainingSeconds)
        now = 309_001
        assertEquals(1L, timer.view().remainingSeconds)
        now = 309_999
        assertEquals(1L, timer.view().remainingMillis)
        now = 310_000
        assertEquals(TimerState.Expired(300, 310_000), timer.view().state)
        assertEquals(0L, timer.view().remainingMillis)
    }

    @Test fun remainingComesFromTheDeadlineNotFromTicks() {
        timer.start(300)
        // No read for 200 s, as when the screen skipped frames.
        now += 200_000
        assertEquals(100_000L, timer.view().remainingMillis)
        now += 99_999
        assertTrue(timer.view().running)
        now += 1
        assertFalse(timer.view().running)
    }

    @Test fun aRunningTimerIsNeverReplaced() {
        timer.start(60)
        now += 1_000
        assertEquals(TimerStart.Busy, timer.start(30))
        assertEquals(TimerState.Running(60, 10_000, 70_000), timer.view().state)
        now = 70_000
        assertEquals(TimerStart.Started(TimerState.Running(30, 70_000, 100_000)), timer.start(30))
    }

    @Test fun cancelBeforeTheDeadlineWins() {
        timer.start(5)
        now = 14_999
        assertEquals(TimerCancel.Cancelled(TimerState.Cancelled(5, TimerStop.USER, 1)), timer.cancel(TimerStop.USER))
        now = 20_000
        assertEquals(TimerState.Cancelled(5, TimerStop.USER, 1), timer.view().state)
    }

    @Test fun expiryWinsAtTheDeadline() {
        timer.start(5)
        now = 15_000
        assertEquals(TimerCancel.AlreadyExpired, timer.cancel(TimerStop.USER))
        assertEquals(TimerState.Expired(5, 15_000), timer.view().state)
        assertEquals(TimerCancel.AlreadyExpired, timer.cancel(TimerStop.LEFT_SCREEN))
    }

    @Test fun cancelWithoutATimer() {
        assertEquals(TimerCancel.NotRunning, timer.cancel(TimerStop.USER))
        timer.start(1)
        timer.cancel(TimerStop.USER)
        assertEquals(TimerCancel.NotRunning, timer.cancel(TimerStop.USER))
    }

    @Test fun leavingTheScreenCancels() {
        timer.start(120)
        now += 20_000
        timer.cancel(TimerStop.LEFT_SCREEN)
        now += 200_000
        assertEquals(TimerState.Cancelled(120, TimerStop.LEFT_SCREEN, 100_000), timer.view().state)
    }

    @Test fun aClockThatGoesBackStopsTheTimer() {
        timer.start(60)
        now += 5_000
        timer.view()
        now -= 1
        assertEquals(TimerState.Cancelled(60, TimerStop.CLOCK_FAULT, 55_000), timer.view().state)
        assertEquals(TimerStart.ClockFault, timer.start(10))
        now += 2
        assertEquals(TimerStart.Started(TimerState.Running(10, 15_001, 25_001)), timer.start(10))
    }

    @Test fun closeCancelsAndRefusesLaterStarts() {
        timer.start(60)
        timer.close()
        assertEquals(TimerState.Cancelled(60, TimerStop.CLOSED, 60_000), timer.view().state)
        assertEquals(TimerStart.Closed, timer.start(10))
    }

    @Test fun aNewInstanceRestoresNothing() {
        timer.start(60)
        assertEquals(TimerState.Idle, LocalTimer { now }.view().state)
    }

    @Test fun durationsOutsideTheBoundsThrow() {
        assertThrows(IllegalArgumentException::class.java) { timer.start(0) }
        assertThrows(IllegalArgumentException::class.java) { timer.start(601) }
        assertEquals(TimerState.Idle, timer.view().state)
    }
}
