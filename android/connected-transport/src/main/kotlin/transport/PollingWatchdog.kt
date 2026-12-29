package local.yajarvis.connected.transport

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * The real [Watchdog]: one daemon thread per attempt that checks the guard every [intervalMillis] and closes the
 * channel once when the guard says so. [CancelSignal][local.yajarvis.remote.CancelSignal] has no listener, so a poll is
 * the only way to see a cancel while a step blocks. It calls only [WatchGuard.abort], which closes the plain connection
 * and never waits for a blocked step. The T1 unit tests poll by hand; the T2 loopback tests run this class.
 */
class PollingWatchdog(private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS) : Watchdog {
    init {
        require(intervalMillis in 1..1_000)
    }

    override fun start(guard: WatchGuard): AutoCloseable {
        val stopped = AtomicBoolean(false)
        val interval = TimeUnit.MILLISECONDS.toNanos(intervalMillis)
        val thread = Thread({
            var abort = false
            while (!stopped.get() && !abort) {
                abort = try {
                    guard.shouldAbort()
                } catch (_: Exception) {
                    // A guard that cannot decide stops the attempt.
                    true
                }
                if (!abort) LockSupport.parkNanos(interval)
            }
            if (abort && !stopped.get()) guard.abort()
        }, THREAD_NAME)
        thread.isDaemon = true
        thread.start()
        return AutoCloseable {
            stopped.set(true)
            LockSupport.unpark(thread)
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_MILLIS = 25L
        private const val THREAD_NAME = "remote-watchdog"
    }
}
