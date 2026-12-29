package local.yajarvis.limit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FixedWindowLimiterTest {
    private fun accepted(limiter: FixedWindowLimiter, times: List<Long>): Int = times.count { limiter.tryAcquire(it) }

    @Test fun invalidLimitsAreRejected() {
        for ((max, window) in listOf(0 to 1L, -1 to 1L, 1 to 0L, 1 to -1L, Int.MIN_VALUE to Long.MIN_VALUE)) {
            try {
                FixedWindowLimiter(max, window)
                throw AssertionError("accepted $max $window")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun atMostMaxEventsInOneWindow() {
        val limiter = FixedWindowLimiter(10, 5_000)
        assertEquals(10, accepted(limiter, List(15) { 1_000L }))
        assertFalse(limiter.tryAcquire(5_999))
        // The window edge: start + window opens a new window with a full count.
        assertTrue(limiter.tryAcquire(6_000))
        assertEquals(9, accepted(limiter, List(12) { 6_000L + it }))
        assertFalse(limiter.tryAcquire(10_999))
    }

    @Test fun theWindowStartsAtTheFirstAcceptedEventNotAtZero() {
        val limiter = FixedWindowLimiter(1, 100)
        assertTrue(limiter.tryAcquire(250))
        assertFalse(limiter.tryAcquire(349))
        assertTrue(limiter.tryAcquire(350))
    }

    @Test fun aLongGapOpensANewWindow() {
        val limiter = FixedWindowLimiter(2, 100)
        assertEquals(2, accepted(limiter, listOf(0L, 0L, 0L)))
        assertEquals(2, accepted(limiter, listOf(1_000_000L, 1_000_050L, 1_000_099L)))
    }

    @Test fun aNegativeTimeIsRefusedAndCountsNothing() {
        val limiter = FixedWindowLimiter(1, 100)
        assertFalse(limiter.tryAcquire(-1))
        assertFalse(limiter.tryAcquire(Long.MIN_VALUE))
        // No window was opened by the refused calls.
        assertTrue(limiter.tryAcquire(0))
        assertFalse(limiter.tryAcquire(-5))
        assertFalse(limiter.tryAcquire(99))
    }

    @Test fun aClockThatGoesBackIsRefusedAndResetsNothing() {
        val limiter = FixedWindowLimiter(3, 1_000)
        assertTrue(limiter.tryAcquire(10_000))
        assertFalse(limiter.tryAcquire(9_999))
        assertFalse(limiter.tryAcquire(0))
        // The refused calls did not count and did not open a window: two events remain in the same window.
        assertEquals(2, accepted(limiter, listOf(10_000L, 10_500L, 10_999L)))
        assertTrue(limiter.tryAcquire(11_000))
        assertFalse(limiter.tryAcquire(10_999))
    }

    @Test fun extremeValuesDoNotOverflow() {
        val wide = FixedWindowLimiter(1, Long.MAX_VALUE)
        assertTrue(wide.tryAcquire(0))
        assertFalse(wide.tryAcquire(Long.MAX_VALUE - 1))
        assertTrue(wide.tryAcquire(Long.MAX_VALUE))

        val late = FixedWindowLimiter(1, 10)
        assertTrue(late.tryAcquire(Long.MAX_VALUE - 5))
        assertFalse(late.tryAcquire(Long.MAX_VALUE))

        val many = FixedWindowLimiter(Int.MAX_VALUE, 1)
        assertEquals(1_000, accepted(many, List(1_000) { 7L }))
    }
}
