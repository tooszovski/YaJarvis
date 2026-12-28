package local.yajarvis.session

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue

/** A barrier that a fake platform call waits on. The test sees when the call enters. */
internal class Hold {
    private val entered = CountDownLatch(1)
    private val open = CountDownLatch(1)

    fun pass() {
        entered.countDown()
        assertTrue(open.await(5, TimeUnit.SECONDS))
    }

    fun awaitEntered() = assertTrue(entered.await(5, TimeUnit.SECONDS))

    fun open() = open.countDown()
}

/** A watchdog alarm that the test fires by hand. */
internal class Alarm(val millis: Long, private val task: Runnable) : AutoCloseable {
    @Volatile var closed = false

    override fun close() {
        closed = true
    }

    fun fire() {
        if (!closed) task.run()
    }
}

/** A scripted probe device. Each read advances [clock] by [readStep]. */
internal class FakeProbe : ProbeDevice {
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Every buffer that the runner passed to read, to check that each one is zero-filled at the end. */
    val buffers: MutableList<ShortArray> = Collections.synchronizedList(mutableListOf())
    @Volatile var clock = 0L
    @Volatile var permitted = true
    @Volatile var readStep = 100L
    @Volatile var issue: RecordingIssue? = null
    /** The issue of [preflight], before any recorder exists. */
    @Volatile var preflight: RecordingIssue? = null
    @Volatile var fail = emptySet<String>()
    @Volatile var readHold: Hold? = null
    /** A barrier inside [microphone] after "open" is logged: a slow platform open. */
    @Volatile var openHold: Hold? = null
    /** The clock advance of one [microphone] call. */
    @Volatile var openStep = 0L
    /** After the copy of the samples, read returns this error instead of the count. */
    @Volatile var errorAfterCopy = false
    @Volatile var reads = 0
    /** The samples of read number n (from 1); null is an empty read. */
    @Volatile var chunk: (Int) -> ShortArray? = { shortArrayOf(5, -5) }

    private fun step(name: String) {
        log += name
        if (name in fail) throw IllegalStateException(name)
    }

    override fun permitted() = permitted

    override fun now() = clock

    override fun preflight() = preflight

    override fun microphone(): ProbeMicrophone {
        log += "open"
        openHold?.pass()
        clock += openStep
        return object : ProbeMicrophone {
            override val ready = true

            override fun start(): Boolean {
                log += "start"
                return true
            }

            override fun read(buffer: ShortArray): Int {
                log += "read"
                buffers += buffer
                readHold?.pass()
                val samples = chunk(++reads)
                clock += readStep
                if (samples == null) return 0
                samples.copyInto(buffer)
                return if (errorAfterCopy) -3 else samples.size
            }

            override fun issue() = issue

            override fun stop() = step("stop")

            override fun release() = step("release")
        }
    }
}
