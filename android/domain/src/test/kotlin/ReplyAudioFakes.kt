package local.yajarvis.voice

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import local.yajarvis.session.Release
import org.junit.Assert.assertTrue

/** Synthetic non-zero PCM with a known pattern. Not speech. */
internal fun replyTone(samples: Int) = ShortArray(samples) { ((it % 97) + 1).toShort() }

/** A barrier that a fake platform call waits on. The test sees when the call enters. */
internal class ReplyHold {
    private val entered = CountDownLatch(1)
    private val open = CountDownLatch(1)

    fun pass() {
        entered.countDown()
        assertTrue(open.await(5, TimeUnit.SECONDS))
    }

    fun awaitEntered() = assertTrue(entered.await(5, TimeUnit.SECONDS))

    fun open() = open.countDown()
}

/** A manual watchdog. The test fires the newest pending task. [delays] records each requested delay. */
internal class ReplyAlarms : (Long, Runnable) -> AutoCloseable {
    val pending: MutableList<Runnable> = Collections.synchronizedList(mutableListOf())
    val delays: MutableList<Long> = Collections.synchronizedList(mutableListOf())

    override fun invoke(millis: Long, task: Runnable): AutoCloseable {
        delays += millis
        pending += task
        return AutoCloseable { pending -= task }
    }

    fun fire() {
        val task = synchronized(pending) {
            assertTrue("no pending alarm", pending.isNotEmpty())
            pending.removeAt(pending.size - 1)
        }
        task.run()
    }
}

/**
 * A scripted reply source: a phrase bank or a future native engine, as the runner sees it. Every step goes to the
 * shared [log], so a test can check the order against [FakeReplyDevice].
 */
internal class FakeReplySource(private val log: MutableList<String>) : ReplyAudioBackend {
    @Volatile var available = true
    @Volatile var openFailure: Throwable? = null
    @Volatile var openHold: ReplyHold? = null
    /** Runs inside open, after "open" is logged: for example a slow init that moves the clock. */
    @Volatile var onOpen: () -> Unit = {}
    @Volatile var format = PcmFormat.REPLY
    @Volatile var renderHold: ReplyHold? = null
    @Volatile var renderFailure: Throwable? = null
    @Volatile var status = RenderStatus.RENDERED
    /** The PCM that render writes. Runs after [renderHold]. */
    @Volatile var onRender: (ReplyPcmSink) -> Unit = { it.write(replyTone(DEFAULT_SAMPLES)) }
    @Volatile var fail = emptySet<String>()
    /** A barrier inside the renderer release, before "releaseRenderer" is logged. */
    @Volatile var releaseHold: ReplyHold? = null
    /** Runs inside the renderer release, after [releaseHold]: for example a slow release that moves the clock. */
    @Volatile var onRelease: () -> Unit = {}
    /** The value of the cancellation flag that render read at its end. */
    @Volatile var cancelledSeen: Boolean? = null
    val payloads: MutableList<ReplyPayload> = Collections.synchronizedList(mutableListOf())
    val sinks: MutableList<ReplyPcmSink> = Collections.synchronizedList(mutableListOf())

    private fun step(name: String) {
        log += name
        if (name in fail) throw IllegalStateException(name)
    }

    override fun open(): ReplyRenderer? {
        log += "open"
        openHold?.pass()
        onOpen()
        openFailure?.let { throw it }
        if (!available) return null
        return object : ReplyRenderer {
            override val format: PcmFormat get() = this@FakeReplySource.format

            override fun render(payload: ReplyPayload, sink: ReplyPcmSink, cancelled: () -> Boolean): RenderStatus {
                log += "render"
                payloads += payload
                sinks += sink
                renderHold?.pass()
                renderFailure?.let { throw it }
                onRender(sink)
                cancelledSeen = cancelled()
                return status
            }

            override fun release() {
                releaseHold?.pass()
                onRelease()
                step("releaseRenderer")
            }
        }
    }

    companion object {
        /** 5000 samples: two full player chunks and one chunk of 200. */
        const val DEFAULT_SAMPLES = 5_000
    }
}

/** A scripted focus, player and monotonic clock. The clock moves only when a test or a hook moves it. */
internal class FakeReplyDevice(private val log: MutableList<String>) : ReplyAudioDevice {
    @Volatile var clock = 0L
    @Volatile var granted = true
    @Volatile var onFocus: () -> Unit = {}
    @Volatile var focusLost: (() -> Unit)? = null
    /**
     * A partial acquisition: focus registers the loss listener, as a platform request would, and then throws this.
     * The adapter gives no proof that the request was abandoned.
     */
    @Volatile var focusFailure: Throwable? = null
    @Volatile var playerCreated = true
    @Volatile var playerFailure: Throwable? = null
    @Volatile var playOk = true
    @Volatile var finishOk = true
    /** The most samples that one write accepts. Null: the whole request. */
    @Volatile var acceptLimit: Int? = null
    /** Write number n (from 1) returns this value instead of the normal count. Null: the normal count. */
    @Volatile var writeOverride: (Int) -> Int? = { null }
    /** Runs inside write number n, before the samples are taken. */
    @Volatile var onWrite: (Int) -> Unit = {}
    @Volatile var writeHoldAt = 0
    @Volatile var writeHold: ReplyHold? = null
    /** Runs inside finish. The default reports the end of the playback at once, with the exact frame count. */
    @Volatile var onFinish: (ReplyPlayerEvents, Int) -> Unit = { events, frames -> events.completed(frames) }
    @Volatile var releaseHold: ReplyHold? = null
    @Volatile var fail = emptySet<String>()
    @Volatile var writes = 0
    /** The samples that the player accepted, in order. */
    val played = ShortArray(ReplyAudio.MAX_SAMPLES + 1)
    @Volatile var playedCount = 0
    /** Every array that the runner passed to write, to check that each one is zero-filled at the end. */
    val chunks: MutableList<ShortArray> = Collections.synchronizedList(mutableListOf())
    @Volatile var lastEvents: ReplyPlayerEvents? = null
    @Volatile var lastFrames = -1

    private fun step(name: String) {
        log += name
        if (name in fail) throw IllegalStateException(name)
    }

    override fun now() = clock

    override fun focus(lost: () -> Unit): Release? {
        log += "focus"
        onFocus()
        focusFailure?.let {
            focusLost = lost
            throw it
        }
        if (!granted) return null
        focusLost = lost
        return Release { step("abandon") }
    }

    override fun player(frames: Int, events: ReplyPlayerEvents): ReplyPlayer? {
        log += "player:$frames"
        playerFailure?.let { throw it }
        if (!playerCreated) return null
        lastEvents = events
        lastFrames = frames
        return object : ReplyPlayer {
            override fun play(): Boolean {
                log += "play"
                return playOk
            }

            override fun write(chunk: ShortArray, offset: Int, count: Int): Int {
                val n = ++writes
                log += "write"
                chunks += chunk
                if (n == writeHoldAt) writeHold?.pass()
                onWrite(n)
                writeOverride(n)?.let { return it }
                val accepted = minOf(count, acceptLimit ?: count)
                chunk.copyInto(played, playedCount, offset, offset + accepted)
                playedCount += accepted
                return accepted
            }

            override fun finish(): Boolean {
                log += "finish"
                if (!finishOk) return false
                onFinish(events, frames)
                return true
            }

            override fun stop() = step("stop")

            override fun release() {
                releaseHold?.pass()
                step("releasePlayer")
            }
        }
    }
}
