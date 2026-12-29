package local.yajarvis.limit

/**
 * A fixed window counter over a caller clock in milliseconds (YJ-095). Pure and not thread-safe: one owner thread.
 *
 * - The first accepted event opens a window at its time. At most [max] events count in the [windowMillis] that
 *   follow the window start. This is a fixed window, not a sliding window: up to 2 * [max] events can pass in
 *   [windowMillis] across a window edge.
 * - An event at or after `windowStart + windowMillis` opens a new window with its own count.
 * - Fail closed: a negative time, or a time before the current window start (a clock that went back), is refused.
 *   Such a call counts nothing, opens no window and resets nothing.
 * - No arithmetic overflow: both times are not negative when they are subtracted.
 */
class FixedWindowLimiter(private val max: Int, private val windowMillis: Long) {
    init {
        require(max > 0) { "max must be positive" }
        require(windowMillis > 0) { "windowMillis must be positive" }
    }

    private var opened = false
    private var windowStart = 0L
    private var count = 0

    /** True if the event at [nowMillis] is admitted and counted. */
    fun tryAcquire(nowMillis: Long): Boolean {
        if (nowMillis < 0) return false
        if (opened && nowMillis < windowStart) return false
        if (!opened || nowMillis - windowStart >= windowMillis) {
            opened = true
            windowStart = nowMillis
            count = 0
        }
        if (count >= max) return false
        count++
        return true
    }
}
