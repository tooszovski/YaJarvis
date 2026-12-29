package local.yajarvis.connected.transport

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PollingWatchdogTest {
    @Test
    fun stopDuringPollSuppressesAbort() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val aborts = AtomicInteger()
        val watch = PollingWatchdog(1).start(object : WatchGuard {
            override fun shouldAbort(): Boolean {
                entered.countDown()
                try {
                    check(resume.await(2, TimeUnit.SECONDS))
                    return true
                } finally {
                    finished.countDown()
                }
            }

            override fun abort() { aborts.incrementAndGet() }
        })
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            watch.close()
        } finally {
            resume.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(0, aborts.get())
    }
}
