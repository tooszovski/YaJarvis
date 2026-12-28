package local.yajarvis.session

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.WakeFormat
import local.yajarvis.speech.WakeOpening
import local.yajarvis.speech.WakeOutcome
import local.yajarvis.speech.WakeRecognition
import local.yajarvis.speech.WakeRefusal
import local.yajarvis.speech.WakeSession
import org.junit.Assert.assertTrue

/** The worker enters [pass] and waits there until the test calls [open]. */
internal class WakeStep {
    private val entered = CountDownLatch(1)
    private val opened = CountDownLatch(1)

    fun pass() {
        entered.countDown()
        check(opened.await(5, TimeUnit.SECONDS)) { "step not opened" }
    }

    fun awaitEntered() = assertTrue("step not entered", entered.await(5, TimeUnit.SECONDS))

    fun open() = opened.countDown()
}

/**
 * A probe device for the wake tests. Both recorders share one log, one read count and one clock; each read
 * advances the clock by [step]. [log] holds "open", "start", "read", "stop", "release" for the probe recorder
 * and "wake-mic", "start", "read", "stop", "release" for the strict wake recorder.
 */
internal class WakeTestDevice : ProbeDevice {
    @Volatile var clock = 0L
    @Volatile var step = 64L
    @Volatile var permitted = true
    @Volatile var preflight: RecordingIssue? = null
    /** The recording issue for the number of reads so far. */
    @Volatile var issue: (Int) -> RecordingIssue? = { null }
    /** The next calls of issue() that report [RecordingIssue.UNKNOWN] before [issue] applies. */
    @Volatile var unknownCalls = 0
    /** Clock advance per issue() call, so a settle wait without reads can end. */
    @Volatile var issueStep = 0L
    @Volatile var chunk: (Int) -> ShortArray? = { ShortArray(WakeFormat.MAX_CHUNK) { 1 } }
    @Volatile var readHold: WakeStep? = null
    @Volatile var failRelease = false
    @Volatile var wakeRecorder = true
    @Volatile var reads = 0
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Every scratch buffer that a recorder received, by identity. */
    val buffers: MutableSet<ShortArray> = Collections.synchronizedSet(HashSet())

    override fun permitted() = permitted
    override fun preflight() = preflight
    override fun now() = clock

    override fun microphone(): ProbeMicrophone {
        log += "open"
        return Recorder()
    }

    override fun wakeMicrophone(): ProbeMicrophone? {
        if (!wakeRecorder) return null
        log += "wake-mic"
        return Recorder()
    }

    private inner class Recorder : ProbeMicrophone {
        override val ready = true

        override fun start(): Boolean {
            log += "start"
            return true
        }

        override fun read(buffer: ShortArray): Int {
            buffers += buffer
            readHold?.let {
                readHold = null
                it.pass()
            }
            reads++
            clock += step
            log += "read"
            val data = chunk(reads) ?: return 0
            data.copyInto(buffer)
            return data.size
        }

        override fun issue(): RecordingIssue? {
            clock += issueStep
            if (unknownCalls > 0) {
                unknownCalls--
                return RecordingIssue.UNKNOWN
            }
            return this@WakeTestDevice.issue(reads)
        }

        override fun stop() {
            log += "stop"
        }

        override fun release() {
            log += "release"
            if (failRelease) error("release failed")
        }
    }
}

/** A wake port that records the order of its calls in the device log: "wake-open", "accept", "wake-release". */
internal class WakeTestPort(private val device: WakeTestDevice) : WakeRecognition {
    @Volatile var refusal: WakeOpening.Refused? = null
    @Volatile var openHold: WakeStep? = null
    /** Clock advance of the preparation. */
    @Volatile var openStep = 0L
    /** The outcome for the count of accepted chunks so far, including this one. */
    @Volatile var outcome: (Int) -> WakeOutcome = { WakeOutcome.NO_MATCH }
    @Volatile var acceptHold: WakeStep? = null
    @Volatile var acceptStep = 0L
    @Volatile var releaseHold: WakeStep? = null
    @Volatile var release = SpeechRelease.CONFIRMED
    @Volatile var opens = 0
    @Volatile var releases = 0
    val counts: MutableList<Int> = Collections.synchronizedList(mutableListOf())
    /** Every chunk array that the port borrowed, by identity. */
    val borrowed: MutableSet<ShortArray> = Collections.synchronizedSet(HashSet())
    /** True if a borrowed chunk held a zero-only prefix: the runner must never feed one. */
    @Volatile var zeroFed = false

    override fun open(cancelled: () -> Boolean): WakeOpening {
        opens++
        device.log += "wake-open"
        openHold?.pass()
        device.clock += openStep
        if (cancelled()) return WakeOpening.Refused(WakeRefusal.CANCELLED, SpeechRelease.CONFIRMED)
        refusal?.let { return it }
        return WakeOpening.Ready(Session())
    }

    private inner class Session : WakeSession {
        override fun accept(samples: ShortArray, count: Int): WakeOutcome {
            counts += count
            borrowed += samples
            if ((0 until count).all { samples[it] == 0.toShort() }) zeroFed = true
            acceptHold?.let {
                acceptHold = null
                it.pass()
            }
            device.clock += acceptStep
            device.log += "accept"
            return outcome(counts.size)
        }

        override fun release(): SpeechRelease {
            releases++
            releaseHold?.let {
                releaseHold = null
                it.pass()
            }
            device.log += "wake-release"
            return release
        }
    }
}
