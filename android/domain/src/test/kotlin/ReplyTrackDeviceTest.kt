package local.yajarvis.voice

import java.util.Collections
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import local.yajarvis.session.ReleaseGate
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A scripted platform track. It plays nothing; the test moves the head and fires the callbacks. */
internal class FakeTrack(val callbacks: ReplyTrackCallbacks, private val log: MutableList<String>) : ReplyTrack {
    @Volatile var ready = true
    @Volatile var capacity = 4_800
    @Volatile var markOk = true
    @Volatile var markedAt = -1
    @Volatile var startOk = true
    @Volatile private var playState = false
    /** The accepted count for a request of n samples. */
    @Volatile var accept: (Int) -> Int = { it }
    /** Runs inside write number n (from 1), before the samples are taken. */
    @Volatile var onWrite: (Int) -> Unit = {}
    /** Runs at the end of each write, after the samples are taken. */
    @Volatile var afterWrite: (FakeTrack) -> Unit = {}
    @Volatile var headValue = 0
    @Volatile var onHead: () -> Unit = {}
    @Volatile var headFailure: RuntimeException? = null
    @Volatile var routeId: Int? = null
    @Volatile var stopConfirmed = true
    @Volatile var releaseConfirmed = true
    @Volatile var fail = emptySet<String>()
    /** Runs inside each named step (listen, play, pause, flush, stop, detach, release), after it is logged. */
    @Volatile var onStep: (String) -> Unit = {}
    @Volatile var heads = 0
    @Volatile var routes = 0
    @Volatile var writes = 0
    @Volatile private var stoppedState = false
    @Volatile private var releasedState = false
    /** Every sample that the track accepted, in order: the reply, then the pad. */
    val taken: MutableList<Short> = Collections.synchronizedList(mutableListOf())

    private fun step(name: String) {
        log += name
        onStep(name)
        if (name in fail) throw IllegalStateException(name)
    }

    override val initialized get() = ready
    override val capacityFrames get() = capacity
    override fun listen() = step("listen")

    override fun mark(frames: Int): Boolean {
        log += "mark:$frames"
        markedAt = frames
        return markOk
    }

    override fun play() {
        step("play")
        playState = startOk
    }

    override val playing get() = playState

    override fun write(samples: ShortArray, offset: Int, count: Int): Int {
        val n = ++writes
        onWrite(n)
        val accepted = accept(count)
        for (i in offset until offset + minOf(maxOf(accepted, 0), count)) taken += samples[i]
        afterWrite(this)
        return accepted
    }

    override fun head(): Int {
        heads++
        onHead()
        headFailure?.let { throw it }
        return headValue
    }

    override fun route(): Int? {
        routes++
        return routeId
    }

    override fun pause() = step("pause")
    override fun flush() = step("flush")

    override fun stop() {
        step("stop")
        stoppedState = stopConfirmed
    }

    override val stopped get() = stoppedState
    override fun detach() = step("detach")

    override fun release() {
        step("release")
        releasedState = releaseConfirmed
    }

    override val released get() = releasedState
}

/**
 * A scripted platform: a manual clock, a manual callback thread ([posted]) or an automatic one ([callbackThread]),
 * a focus request and one track per player.
 */
internal class FakeTrackPlatform : ReplyTrackPlatform {
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile var clock = 0L
    /** Added to the clock after each now() call. */
    @Volatile var tick = 0L
    val posted = LinkedBlockingQueue<Runnable>()
    /** If set, posted tasks run there instead of waiting in [posted]. */
    @Volatile var callbackThread: Executor? = null
    @Volatile var minFrames = 1_000
    @Volatile var granted = true
    @Volatile var requestFailure: RuntimeException? = null
    @Volatile var abandonOk = true
    @Volatile var abandonFailure: RuntimeException? = null
    @Volatile var lost: (() -> Unit)? = null
    @Volatile var created = true
    @Volatile var createFailure: RuntimeException? = null
    @Volatile var bufferFrames = -1
    @Volatile var track: FakeTrack? = null
    /** Runs on each new track before the device sees it. */
    @Volatile var onTrack: (FakeTrack) -> Unit = {}

    override fun now(): Long {
        val now = clock
        clock += tick
        return now
    }

    override fun sleep(millis: Long) {
        log += "sleep:$millis"
        clock += millis
    }

    override fun post(task: Runnable) {
        val thread = callbackThread
        if (thread != null) thread.execute(task) else posted += task
    }

    /** Runs every queued callback task, as the main looper would. */
    fun runPosted() {
        while (true) (posted.poll() ?: return).run()
    }

    override fun focusRequest(lost: () -> Unit): ReplyFocusRequest {
        this.lost = lost
        return object : ReplyFocusRequest {
            override fun request(): Boolean {
                log += "request"
                requestFailure?.let { throw it }
                return granted
            }

            override fun abandon(): Boolean {
                log += "abandon"
                abandonFailure?.let { throw it }
                return abandonOk
            }
        }
    }

    override fun minBufferFrames() = minFrames

    override fun track(bufferFrames: Int, callbacks: ReplyTrackCallbacks): ReplyTrack? {
        log += "track:$bufferFrames"
        this.bufferFrames = bufferFrames
        createFailure?.let { throw it }
        if (!created) return null
        return FakeTrack(callbacks, log).also {
            onTrack(it)
            track = it
        }
    }
}

/**
 * [ReplyTrackDevice] against a scripted platform (YJ-156). No test plays audio or touches a device. The tests prove
 * the call order, the bounds and the callback rules. Real marker timing, start threshold, tail drain, route callbacks
 * and release time are device gates.
 */
class ReplyTrackDeviceTest {
    private val platform = FakeTrackPlatform()
    private val device = ReplyTrackDevice(platform)
    private val events = Events()

    private class Events : ReplyPlayerEvents {
        val seen: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun completed(frames: Int) {
            seen += "completed:$frames"
        }

        override fun failed() {
            seen += "failed"
        }
    }

    private fun open(frames: Int = FRAMES): Pair<ReplyPlayer, FakeTrack> {
        val player = device.player(frames, events)
        assertNotNull(player)
        return player!! to platform.track!!
    }

    private fun ReplyPlayer.writeAll(frames: Int = FRAMES) {
        val pcm = replyTone(frames)
        var offset = 0
        while (offset < frames) {
            val accepted = write(pcm, offset, minOf(ReplyAudio.CHUNK_SAMPLES, frames - offset))
            assertTrue("write refused: $accepted", accepted > 0)
            offset += accepted
        }
    }

    /** A player that played, took every reply frame and finished. */
    private fun finished(frames: Int = FRAMES): Pair<ReplyPlayer, FakeTrack> {
        val (player, track) = open(frames)
        assertTrue(player.play())
        player.writeAll(frames)
        assertTrue(player.finish())
        return player to track
    }

    /** Runs [block] on another thread and waits: a callback while the worker holds the player lock. */
    private fun fromCallbackThread(block: () -> Unit) {
        val thread = Thread(block)
        thread.start()
        thread.join(5_000)
        assertFalse(thread.isAlive)
    }

    // Focus.

    @Test fun grantedFocusForwardsALossUntilTheReleaseStarts() {
        var losses = 0
        val release = device.focus { losses++ }
        assertNotNull(release)
        platform.lost!!()
        assertEquals(1, losses)
        release!!.release()
        assertEquals(listOf("request", "abandon"), platform.log.toList())
        // A late loss after the release reaches no run.
        platform.lost!!()
        assertEquals(1, losses)
    }

    @Test fun deniedFocusIsWithdrawnBeforeNull() {
        platform.granted = false
        var losses = 0
        assertNull(device.focus { losses++ })
        assertEquals(listOf("request", "abandon"), platform.log.toList())
        platform.lost!!()
        assertEquals(0, losses)
    }

    @Test fun deniedFocusWithAnUnconfirmedWithdrawalThrows() {
        platform.granted = false
        platform.abandonOk = false
        assertThrows(IllegalStateException::class.java) { device.focus {} }
        platform.granted = false
        platform.abandonOk = true
        platform.abandonFailure = IllegalStateException("abandon")
        assertThrows(IllegalStateException::class.java) { device.focus {} }
    }

    @Test fun aThrowingRequestIsWithdrawnAndStillThrows() {
        val failure = IllegalStateException("request")
        platform.requestFailure = failure
        var losses = 0
        val thrown = assertThrows(IllegalStateException::class.java) { device.focus { losses++ } }
        assertTrue(thrown === failure)
        assertEquals(listOf("request", "abandon"), platform.log.toList())
        // A loss after the throw reaches no run.
        platform.lost!!()
        assertEquals(0, losses)
    }

    @Test fun aThrowingRequestKeepsItsThrowAlsoWhenTheWithdrawalThrows() {
        val failure = IllegalStateException("request")
        platform.requestFailure = failure
        platform.abandonFailure = IllegalStateException("abandon")
        val thrown = assertThrows(IllegalStateException::class.java) { device.focus {} }
        assertTrue(thrown === failure)
        assertEquals(1, thrown.suppressed.size)
    }

    @Test fun anUnconfirmedAbandonThrowsFromTheRelease() {
        val release = device.focus {}!!
        platform.abandonOk = false
        assertThrows(IllegalStateException::class.java) { release.release() }
    }

    // Player creation.

    @Test fun theBufferIsTheTargetOrALargerPlatformMinimum() {
        open()
        assertEquals(ReplyTrackDevice.BUFFER_FRAMES, platform.bufferFrames)
        platform.minFrames = 6_000
        open()
        assertEquals(6_000, platform.bufferFrames)
        assertEquals(FRAMES, platform.track!!.markedAt)
    }

    @Test fun anUnsupportedOrUnboundedMinimumGivesNoPlayerAndCreatesNothing() {
        for (minimum in listOf(0, -2, ReplyTrackDevice.MAX_BUFFER_FRAMES + 1)) {
            platform.minFrames = minimum
            assertNull(device.player(FRAMES, events))
        }
        assertNull(platform.track)
        assertTrue(platform.log.isEmpty())
    }

    @Test fun aRefusedCreationGivesNullAndAnUnclearOneThrows() {
        platform.created = false
        assertNull(device.player(FRAMES, events))
        platform.created = true
        platform.createFailure = IllegalStateException("create")
        assertThrows(IllegalStateException::class.java) { device.player(FRAMES, events) }
    }

    @Test fun anUnusableTrackIsReleasedBeforeNull() {
        val cases = listOf<(FakeTrack) -> Unit>(
            { it.ready = false },
            { it.capacity = 0 },
            { it.capacity = ReplyTrackDevice.MAX_CAPACITY_FRAMES + 1 },
            { it.markOk = false },
            { it.fail = setOf("listen") }
        )
        for (case in cases) {
            platform.log.clear()
            platform.onTrack = case
            assertNull(device.player(FRAMES, events))
            assertEquals(listOf("detach", "release"), platform.log.filter { it == "detach" || it == "release" })
            assertTrue(platform.track!!.released)
        }
    }

    @Test fun anUnusableTrackWithoutAConfirmedReleaseThrows() {
        platform.onTrack = {
            it.ready = false
            it.releaseConfirmed = false
        }
        assertThrows(IllegalStateException::class.java) { device.player(FRAMES, events) }
        platform.onTrack = {
            it.markOk = false
            it.fail = setOf("release")
        }
        assertThrows(IllegalStateException::class.java) { device.player(FRAMES, events) }
    }

    @Test fun theMarkerSitsAtTheExactReplyFrameCount() {
        open(1)
        assertEquals(1, platform.track!!.markedAt)
        open(ReplyAudio.MAX_SAMPLES)
        assertEquals(ReplyAudio.MAX_SAMPLES, platform.track!!.markedAt)
        assertThrows(IllegalArgumentException::class.java) { device.player(0, events) }
        assertThrows(IllegalArgumentException::class.java) { device.player(ReplyAudio.MAX_SAMPLES + 1, events) }
    }

    // Play and write.

    @Test fun aTrackThatDoesNotPlayGivesFalse() {
        val (player, track) = open()
        track.startOk = false
        assertFalse(player.play())
        val (other, failing) = open()
        failing.fail = setOf("play")
        assertFalse(other.play())
    }

    @Test fun partialWritesReturnTheAcceptedCountAndKeepTheOrder() {
        val (player, track) = open()
        assertTrue(player.play())
        track.accept = { minOf(it, 1_000) }
        val pcm = replyTone(FRAMES)
        assertEquals(1_000, player.write(pcm, 0, ReplyAudio.CHUNK_SAMPLES))
        track.accept = { 0 }
        assertEquals(0, player.write(pcm, 1_000, 1_400))
        track.accept = { it }
        assertEquals(1_400, player.write(pcm, 1_000, 1_400))
        assertArrayEquals(pcm.copyOf(ReplyAudio.CHUNK_SAMPLES), track.taken.toShortArray())
    }

    @Test fun aPlatformErrorOrAnImpossibleCountIsAnError() {
        val (player, track) = open()
        assertTrue(player.play())
        val pcm = replyTone(ReplyAudio.CHUNK_SAMPLES)
        track.accept = { -6 }
        assertEquals(-6, player.write(pcm, 0, pcm.size))
        track.accept = { it + 1 }
        assertEquals(ReplyTrackDevice.ERROR, player.write(pcm, 0, pcm.size))
    }

    @Test fun thePlayerNeverTakesMoreThanTheDeclaredFramesOrABadRange() {
        val (player, track) = open(100)
        assertTrue(player.play())
        val pcm = replyTone(200)
        assertEquals(ReplyTrackDevice.ERROR, player.write(pcm, 0, 101))
        assertEquals(ReplyTrackDevice.ERROR, player.write(pcm, -1, 10))
        assertEquals(ReplyTrackDevice.ERROR, player.write(pcm, 150, 51))
        assertEquals(0, track.writes)
        assertEquals(100, player.write(pcm, 0, 100))
        assertEquals(ReplyTrackDevice.ERROR, player.write(pcm, 0, 1))
    }

    // Finish and the silence pad.

    @Test fun finishNeedsEveryReplyFrameAndRunsOnce() {
        val (player, _) = open()
        assertTrue(player.play())
        val pcm = replyTone(FRAMES)
        assertEquals(ReplyAudio.CHUNK_SAMPLES, player.write(pcm, 0, ReplyAudio.CHUNK_SAMPLES))
        assertFalse(player.finish())
        val (done, _) = finished()
        assertFalse(done.finish())
        assertEquals(ReplyTrackDevice.ERROR, done.write(pcm, 0, 1))
    }

    @Test fun finishPadsOneCapacityOfSilenceAfterTheReplyAndDoesNotStop() {
        val (_, track) = finished()
        assertEquals(FRAMES + track.capacity, track.taken.size)
        assertArrayEquals(replyTone(FRAMES), track.taken.subList(0, FRAMES).toShortArray())
        assertTrue(track.taken.subList(FRAMES, track.taken.size).all { it.toInt() == 0 })
        assertFalse(platform.log.contains("stop"))
        assertFalse(platform.log.contains("pause"))
    }

    @Test fun aPadWithoutRoomIsBoundedAndFails() {
        val (player, track) = open()
        assertTrue(player.play())
        player.writeAll()
        track.accept = { 0 }
        assertFalse(player.finish())
        // Twice the 200 ms buffer plus 100 ms, in waits of 10 ms.
        val bound = ReplyAudio.millis(track.capacity) * 2 + ReplyTrackDevice.PAD_SLACK_MILLIS
        assertEquals(bound, platform.clock)
        assertEquals((bound / ReplyTrackDevice.PAD_POLL_MILLIS).toInt(), platform.log.count { it.startsWith("sleep:") })
    }

    @Test fun aPadWriteErrorFailsTheFinish() {
        val (player, track) = open()
        assertTrue(player.play())
        player.writeAll()
        track.accept = { -6 }
        assertFalse(player.finish())
    }

    // Marker completion.

    @Test fun theMarkerAfterFinishReportsTheExactFrameCountOnce() {
        val (player, track) = finished()
        track.headValue = FRAMES
        track.callbacks.marker()
        track.callbacks.marker()
        player.poll()
        assertEquals(listOf("completed:$FRAMES"), events.seen.toList())
        assertEquals(1, track.heads)
    }

    @Test fun aHeadInsideTheSilencePadReportsTheReplyFrameCount() {
        val (player, track) = finished()
        track.headValue = FRAMES + track.capacity
        track.callbacks.marker()
        player.poll()
        assertEquals(listOf("completed:$FRAMES"), events.seen.toList())
    }

    @Test fun aShortHeadIsReportedAsItIsSoTheRunnerRefusesIt() {
        val (player, track) = finished()
        track.headValue = FRAMES - 1
        track.callbacks.marker()
        player.poll()
        assertEquals(listOf("completed:${FRAMES - 1}"), events.seen.toList())
    }

    @Test fun anImpossibleHeadOrAFailedReadIsAFailure() {
        val (player, track) = finished()
        track.headValue = FRAMES + track.capacity + 1
        track.callbacks.marker()
        player.poll()
        val (otherPlayer, other) = finished()
        other.headFailure = IllegalStateException("head")
        other.callbacks.marker()
        otherPlayer.poll()
        assertEquals(listOf("failed", "failed"), events.seen.toList())
    }

    @Test fun acceptedSamplesWithoutAMarkerNeverComplete() {
        val (player, track) = finished()
        track.headValue = FRAMES
        platform.runPosted()
        assertTrue(events.seen.isEmpty())
        assertEquals(0, track.heads)
    }

    @Test fun anEarlyMarkerWaitsForFinish() {
        val (player, track) = open()
        assertTrue(player.play())
        player.writeAll()
        track.headValue = FRAMES
        // The marker before finish: nothing goes out and the head is not read yet.
        track.callbacks.marker()
        platform.runPosted()
        assertTrue(events.seen.isEmpty())
        assertEquals(0, track.heads)
        assertTrue(player.finish())
        player.poll()
        assertEquals(listOf("completed:$FRAMES"), events.seen.toList())
    }

    @Test fun aMarkerWhileTheWorkerHoldsTheLockIsCheckedAgainAfterTheCall() {
        val (player, track) = open()
        assertTrue(player.play())
        player.writeAll()
        track.headValue = FRAMES
        // The first pad write: the callback thread finds the lock taken and does not wait.
        val padWrite = track.writes + 1
        track.onWrite = { n -> if (n == padWrite) fromCallbackThread { track.callbacks.marker() } }
        assertTrue(player.finish())
        player.poll()
        assertEquals(listOf("completed:$FRAMES"), events.seen.toList())
    }

    @Test fun aMarkerAfterStopGivesNoCompletion() {
        val (player, track) = finished()
        player.stop()
        track.headValue = FRAMES
        track.callbacks.marker()
        platform.runPosted()
        assertTrue(events.seen.isEmpty())
        assertEquals(0, track.heads)
    }

    @Test fun lateCallbacksAfterTheReleaseTouchNothing() {
        val (player, track) = finished()
        player.stop()
        player.release()
        val routes = track.routes
        track.headValue = FRAMES
        track.callbacks.marker()
        track.callbacks.routing()
        platform.runPosted()
        assertTrue(events.seen.isEmpty())
        assertEquals(0, track.heads)
        assertEquals(routes, track.routes)
    }

    @Test fun aCallbackWhileTheReleaseHoldsTheLockIsDroppedAndNeverPostedAgain() {
        val (player, track) = finished()
        track.headValue = FRAMES
        track.routeId = 9
        // Inside the detach step the worker holds the lock: the callbacks find it taken and do not wait.
        track.onStep = { step ->
            if (step == "detach") {
                fromCallbackThread {
                    track.callbacks.marker()
                    track.callbacks.routing()
                }
            }
        }
        val routes = track.routes
        player.release()
        assertTrue(platform.posted.isEmpty())
        // A callback that the platform delivers after the release also touches nothing.
        track.callbacks.marker()
        track.callbacks.routing()
        platform.runPosted()
        assertTrue(events.seen.isEmpty())
        assertEquals(0, track.heads)
        assertEquals(routes, track.routes)
    }

    // Route.

    @Test fun aRouteChangeAfterTheStartFailsOnceAndStopsTheWrites() {
        val (player, track) = open()
        track.routeId = 7
        assertTrue(player.play())
        track.routeId = 9
        track.callbacks.routing()
        player.poll()
        assertEquals(listOf("failed"), events.seen.toList())
        assertEquals(ReplyTrackDevice.ERROR, player.write(replyTone(10), 0, 10))
        track.callbacks.routing()
        track.headValue = FRAMES
        track.callbacks.marker()
        player.poll()
        assertEquals(listOf("failed"), events.seen.toList())
        assertFalse(player.finish())
    }

    @Test fun theSameRouteOrAFirstRouteIsNotAChangeButALostRouteIs() {
        val (player, track) = open()
        track.routeId = null
        assertTrue(player.play())
        track.routeId = 7
        track.callbacks.routing()
        player.poll()
        track.callbacks.routing()
        player.poll()
        assertTrue(events.seen.isEmpty())
        track.routeId = null
        track.callbacks.routing()
        player.poll()
        assertEquals(listOf("failed"), events.seen.toList())
    }

    @Test fun aRouteChangeWhileTheWorkerHoldsTheLockIsCheckedAgainAfterTheCall() {
        val (player, track) = open()
        track.routeId = 7
        assertTrue(player.play())
        track.onWrite = { n ->
            if (n == 1) {
                track.routeId = 9
                fromCallbackThread { track.callbacks.routing() }
            }
        }
        assertEquals(ReplyAudio.CHUNK_SAMPLES, player.write(replyTone(FRAMES), 0, ReplyAudio.CHUNK_SAMPLES))
        player.poll()
        assertEquals(listOf("failed"), events.seen.toList())
        assertEquals(ReplyTrackDevice.ERROR, player.write(replyTone(FRAMES), 0, 10))
    }

    @Test fun routeLossRecordedUnderWorkerLockPrecedesMarker() {
        val (player, track) = open()
        track.routeId = 7
        assertTrue(player.play())
        player.writeAll()
        track.headValue = FRAMES
        val next = track.writes + 1
        track.onWrite = { n ->
            if (n == next) fromCallbackThread {
                track.routeId = 9
                track.callbacks.routing()
                track.callbacks.marker()
            }
        }
        assertFalse(player.finish())
        assertEquals(listOf("failed"), events.seen.toList())
    }

    @Test fun callbacksOnlyRecordAndWorkerReadsPlatform() {
        val (player, track) = finished()
        track.headValue = FRAMES
        val heads = track.heads
        val routes = track.routes
        fromCallbackThread {
            track.callbacks.routing()
            track.callbacks.marker()
        }
        assertEquals(heads, track.heads)
        assertEquals(routes, track.routes)
        assertTrue(events.seen.isEmpty())
        player.poll()
        assertEquals(heads + 1, track.heads)
        assertTrue(track.routes > routes)
        assertEquals(listOf("completed:$FRAMES"), events.seen.toList())
    }

    @Test fun repeatedRoutingDuringHeadDefersMarkerUntilAStablePoll() {
        val (player, track) = finished()
        track.routeId = 7
        track.callbacks.routing()
        track.headValue = FRAMES
        track.callbacks.marker()
        track.onHead = { track.callbacks.routing() }
        repeat(4) { i ->
            player.poll()
            assertEquals(i + 1, track.heads)
            assertTrue(events.seen.isEmpty())
        }
        track.onHead = {}
        player.poll()
        assertEquals(5, track.heads)
        assertEquals(listOf("completed:$FRAMES"), events.seen.toList())
    }

    @Test fun maximumPaddingStopsAfterCancellationDuringZeroProgress() {
        platform.onTrack = { it.capacity = ReplyTrackDevice.MAX_CAPACITY_FRAMES }
        val (player, track) = open()
        assertTrue(player.play())
        player.writeAll()
        var cancelled = false
        track.accept = { 0 }
        track.onWrite = { cancelled = true }
        val before = track.writes
        assertFalse(player.finish { cancelled })
        assertEquals(before + 1, track.writes)
        assertEquals(0L, platform.clock)
    }

    // Stop and release.

    @Test fun stopPausesFlushesAndStopsAndMustBeConfirmed() {
        val (player, track) = finished()
        player.stop()
        assertEquals(listOf("pause", "flush", "stop"), platform.log.filter { it in setOf("pause", "flush", "stop") })
        val (other, unconfirmed) = finished()
        unconfirmed.stopConfirmed = false
        assertThrows(IllegalStateException::class.java) { other.stop() }
        assertTrue(track.stopped)
    }

    @Test fun aFailedStopStepStillRunsTheOtherStepsAndThrows() {
        val (player, track) = finished()
        track.fail = setOf("pause")
        platform.log.clear()
        assertThrows(IllegalStateException::class.java) { player.stop() }
        assertEquals(listOf("pause", "flush", "stop"), platform.log.toList())
    }

    @Test fun releaseDetachesThenReleasesAndMustBeConfirmed() {
        val (player, track) = finished()
        player.stop()
        platform.log.clear()
        player.release()
        assertEquals(listOf("detach", "release"), platform.log.toList())
        assertTrue(track.released)
        val (other, failing) = finished()
        failing.fail = setOf("detach")
        platform.log.clear()
        assertThrows(IllegalStateException::class.java) { other.release() }
        assertEquals(listOf("detach", "release"), platform.log.toList())
        val (third, unconfirmed) = finished()
        unconfirmed.releaseConfirmed = false
        assertThrows(IllegalStateException::class.java) { third.release() }
    }

    // The reviewed runner on this device.

    private val worker = Executors.newSingleThreadExecutor()
    private val callbackThread = Executors.newSingleThreadExecutor()

    @After fun stopThreads() {
        worker.shutdownNow()
        callbackThread.shutdownNow()
    }

    private fun runReply(configure: (FakeTrack) -> Unit): Pair<ReplyAudioCompletion, ReleaseGate> {
        val main = LinkedBlockingQueue<Runnable>()
        val gate = ReleaseGate()
        val source = FakeReplySource(Collections.synchronizedList(mutableListOf()))
        platform.callbackThread = callbackThread
        platform.onTrack = configure
        val runner = ReplyAudioRunner(device, source, worker, { main.add(it) }, gate, ReplyAlarms(), pollMillis = 1)
        val done = mutableListOf<ReplyAudioCompletion>()
        val effect = VoiceEffect.Play(ReplyRequest(1, 1, ReplyPayload.TimerStarted(90)))
        assertEquals(ReplyStart.STARTED, runner.play(effect, 1) { done += it })
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", task)
        task!!.run()
        return done.single() to gate
    }

    /** Plays the marker on the callback thread once the track took the reply and the whole pad. */
    private fun markerAtTheEnd(head: (FakeTrack) -> Int): (FakeTrack) -> Unit = { track ->
        val frames = FakeReplySource.DEFAULT_SAMPLES
        track.afterWrite = { t ->
            if (t.taken.size == frames + t.capacity) {
                t.headValue = head(t)
                callbackThread.execute { t.callbacks.marker() }
            }
        }
    }

    @Test fun theRunnerCompletesOnlyThroughTheMarkerWithTheExactHead() {
        val (completion, gate) = runReply(markerAtTheEnd { FakeReplySource.DEFAULT_SAMPLES })
        assertEquals(ReplyAudioResult.COMPLETED, completion.result)
        assertTrue(completion.released)
        assertFalse(gate.closed)
        val log = platform.log.toList()
        assertEquals(listOf("request", "track:${ReplyTrackDevice.BUFFER_FRAMES}"), log.take(2))
        assertEquals(listOf("pause", "flush", "stop", "detach", "release", "abandon"), log.takeLast(6))
    }

    @Test fun theRunnerTimesOutWhenEverySampleIsAcceptedButNoMarkerComes() {
        platform.tick = 50
        val (completion, gate) = runReply {}
        assertEquals(ReplyAudioResult.TIMEOUT, completion.result)
        assertTrue(completion.released)
        assertFalse(gate.closed)
        assertEquals(FakeReplySource.DEFAULT_SAMPLES + ReplyTrackDevice.BUFFER_FRAMES, platform.track!!.taken.size)
    }

    @Test fun theRunnerFailsOnAShortHeadAtTheMarker() {
        val (completion, _) = runReply(markerAtTheEnd { FakeReplySource.DEFAULT_SAMPLES - 1 })
        assertEquals(ReplyAudioResult.FAILED, completion.result)
        assertTrue(completion.released)
    }

    @Test fun theRunnerStopsOnAFocusLossAndReleasesEverything() {
        val (completion, gate) = runReply { track ->
            track.afterWrite = { t -> if (t.writes == 1) callbackThread.submit { platform.lost!!() }.get(5, TimeUnit.SECONDS) }
        }
        assertEquals(ReplyAudioResult.NO_FOCUS, completion.result)
        assertTrue(completion.released)
        assertFalse(gate.closed)
        assertEquals(listOf("pause", "flush", "stop", "detach", "release", "abandon"), platform.log.takeLast(6))
    }

    @Test fun runnerCancellationStopsZeroProgressPaddingAtMaximumCapacity() {
        val main = LinkedBlockingQueue<Runnable>()
        val source = FakeReplySource(Collections.synchronizedList(mutableListOf()))
        val runner = ReplyAudioRunner(device, source, worker, { main.add(it) }, ReleaseGate(), ReplyAlarms(), pollMillis = 1)
        platform.onTrack = { track ->
            track.capacity = ReplyTrackDevice.MAX_CAPACITY_FRAMES
            track.accept = { count -> if (track.taken.size >= FakeReplySource.DEFAULT_SAMPLES) 0 else count }
            track.onWrite = { if (track.taken.size == FakeReplySource.DEFAULT_SAMPLES) runner.cancel() }
        }
        val done = mutableListOf<ReplyAudioCompletion>()
        val effect = VoiceEffect.Play(ReplyRequest(1, 1, ReplyPayload.TimerStarted(90)))
        assertEquals(ReplyStart.STARTED, runner.play(effect, 1) { done += it })
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull(task)
        task!!.run()
        assertEquals(ReplyAudioResult.STOPPED, done.single().result)
        assertTrue(done.single().released)
        assertEquals(0L, platform.clock)
    }

    @Test fun focusLossStopsZeroProgressPaddingAtMaximumCapacity() {
        val (completion, _) = runReply { track ->
            track.capacity = ReplyTrackDevice.MAX_CAPACITY_FRAMES
            track.accept = { count -> if (track.taken.size >= FakeReplySource.DEFAULT_SAMPLES) 0 else count }
            track.onWrite = {
                if (track.taken.size == FakeReplySource.DEFAULT_SAMPLES) platform.lost!!()
            }
        }
        assertEquals(ReplyAudioResult.NO_FOCUS, completion.result)
        assertTrue(completion.released)
        assertEquals(0L, platform.clock)
    }

    @Test fun repeatedRoutingDuringHeadAllowsRunnerCancellationAndDeadline() {
        for (cancel in listOf(true, false)) {
            val main = LinkedBlockingQueue<Runnable>()
            val source = FakeReplySource(Collections.synchronizedList(mutableListOf()))
            val runner = ReplyAudioRunner(device, source, worker, { main.add(it) }, ReleaseGate(), ReplyAlarms(), pollMillis = 1)
            platform.clock = 0
            platform.onTrack = { track ->
                track.routeId = 7
                track.afterWrite = { t ->
                    if (t.taken.size == FakeReplySource.DEFAULT_SAMPLES + t.capacity) {
                        t.headValue = FakeReplySource.DEFAULT_SAMPLES
                        t.callbacks.marker()
                    }
                }
                track.onHead = {
                    track.callbacks.routing()
                    if (track.heads == 3) {
                        if (cancel) runner.cancel() else platform.clock = 1_000_000
                    }
                }
            }
            val done = mutableListOf<ReplyAudioCompletion>()
            val effect = VoiceEffect.Play(ReplyRequest(1, 1, ReplyPayload.TimerStarted(90)))
            assertEquals(ReplyStart.STARTED, runner.play(effect, 1) { done += it })
            val task = main.poll(5, TimeUnit.SECONDS)
            assertNotNull(task)
            task!!.run()
            assertEquals(if (cancel) ReplyAudioResult.STOPPED else ReplyAudioResult.TIMEOUT, done.single().result)
            assertTrue(done.single().released)
            assertEquals(3, platform.track!!.heads)
        }
    }

    @Test fun theRunnerReportsAnUnconfirmedTrackReleaseAndClosesTheGate() {
        val marker = markerAtTheEnd { FakeReplySource.DEFAULT_SAMPLES }
        val (completion, gate) = runReply { track ->
            marker(track)
            track.releaseConfirmed = false
        }
        assertEquals(ReplyAudioResult.RELEASE_FAILED, completion.result)
        assertFalse(completion.released)
        assertTrue(gate.closed)
    }

    private companion object {
        const val FRAMES = 5_000
    }
}
