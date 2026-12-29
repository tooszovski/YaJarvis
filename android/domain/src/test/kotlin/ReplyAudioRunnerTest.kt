package local.yajarvis.voice

import java.util.Collections
import java.util.concurrent.CountDownLatch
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reply runner against a scripted source, player, clock and watchdog (YJ-138).
 *
 * Timing: every time value in these tests comes from the manual clock of [FakeReplyDevice]. The tests prove the
 * order of calls, the budget logic and the release rules. No value here is a measured platform timing. First sound,
 * stop latency, the real end of playback and the release time of a real player are device gates. The only real waits
 * are the 5-second safety limits of the test helpers and two 50 ms negative checks that no report came early.
 */
class ReplyAudioRunnerTest {
    private val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var source = FakeReplySource(log)
    private var device = FakeReplyDevice(log)
    private val alarms = ReplyAlarms()
    /** Process-wide objects: the serial audio worker and the release gate that every audio run shares. */
    private val worker = Executors.newSingleThreadExecutor()
    private val gate = ReleaseGate()
    private val main = LinkedBlockingQueue<Runnable>()
    private val done = mutableListOf<ReplyAudioCompletion>()
    private var serial = 0L

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    private fun reset() {
        source = FakeReplySource(log)
        device = FakeReplyDevice(log)
        log.clear()
        done.clear()
    }

    private fun runner(
        gate: ReleaseGate = this.gate,
        backend: ReplyAudioBackend? = source,
        watchdog: ((Long, Runnable) -> AutoCloseable)? = alarms
    ) = ReplyAudioRunner(device, backend, worker, { main.add(it) }, gate, watchdog, pollMillis = 1)

    private fun request(payload: ReplyPayload = ReplyPayload.TimerStarted(90), generation: Long = 1) =
        VoiceEffect.Play(ReplyRequest(++serial, generation, payload))

    private fun ReplyAudioRunner.begin(
        effect: VoiceEffect.Play = request(),
        generation: Long = effect.request.generation
    ) = play(effect, generation) { done += it }

    /** Runs the next main-thread callback, as the Android main looper would. */
    private fun deliver() {
        val task = main.poll(5, TimeUnit.SECONDS)
        assertNotNull("no report", task)
        task!!.run()
    }

    /** Waits until the worker is idle, then runs every pending main-thread callback. */
    private fun drain() {
        worker.submit {}.get(5, TimeUnit.SECONDS)
        while (true) (main.poll() ?: return).run()
    }

    /** One reply on a new runner. Returns its single report. */
    private fun replied(effect: VoiceEffect.Play = request(), gate: ReleaseGate = this.gate): ReplyAudioCompletion {
        log.clear()
        done.clear()
        assertEquals(ReplyStart.STARTED, runner(gate).begin(effect))
        deliver()
        return done.single()
    }

    private val fullPlayback = listOf(
        "open", "render", "releaseRenderer", "focus", "player:${FakeReplySource.DEFAULT_SAMPLES}", "play",
        "write", "write", "write", "finish", "stop", "releasePlayer", "abandon"
    )

    private fun assertZeroed(case: String) {
        assertTrue(case, source.sinks.all { it.zeroed() })
        assertTrue(case, device.chunks.all { chunk -> chunk.all { it.toInt() == 0 } })
    }

    // AC: order, chunking, release of the source before playback, completion from the player only.

    @Test fun completedReplyPlaysEveryChunkAfterTheSourceRelease() {
        val completion = replied()
        assertEquals(ReplyAudioResult.COMPLETED, completion.result)
        assertEquals(ReplyEnd.COMPLETED, completion.end)
        assertTrue(completion.released)
        assertEquals(1L, completion.generation)
        assertEquals(fullPlayback, log.toList())
        assertEquals(FakeReplySource.DEFAULT_SAMPLES, device.lastFrames)
        assertArrayEquals(replyTone(FakeReplySource.DEFAULT_SAMPLES), device.played.copyOf(device.playedCount))
        // Each write gets at most one player chunk.
        assertTrue(device.chunks.all { it.size == ReplyAudio.CHUNK_SAMPLES })
        assertFalse(gate.busy)
        assertFalse(gate.closed)
        assertTrue(alarms.pending.isEmpty())
        assertZeroed("completed")
    }

    @Test fun everyPayloadReachesTheSourceUnchanged() {
        val payloads = listOf(
            ReplyPayload.CurrentTime(7, 5),
            ReplyPayload.TimerRemaining(61),
            ReplyPayload.TimerEnded(TimerEnd.EXPIRED),
            ReplyPayload.TimerProposal(600),
            ReplyPayload.CancelProposal,
            ReplyPayload.TimerStarted(1),
            ReplyPayload.TimerCancelled,
            ReplyPayload.TimerAlreadyExpired,
            ReplyPayload.NoTimer,
            ReplyPayload.TimerBusy,
            ReplyPayload.ProposalExpired,
            ReplyPayload.NotSupported,
            ReplyPayload.NotExecuted,
            ReplyPayload.RepeatCommand
        )
        for (payload in payloads) {
            assertEquals("$payload", ReplyAudioResult.COMPLETED, replied(request(payload)).result)
            assertSame("$payload", payload, source.payloads.last())
        }
    }

    /** The report waits for the completion callback of the player. Accepted buffers alone are not the end. */
    @Test fun reportComesOnlyAfterThePlayerCompletion() {
        val finished = CountDownLatch(1)
        device.onFinish = { _, _ -> finished.countDown() }
        runner().begin()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        // Negative check, not a timing measurement: every write was accepted, but no completion came yet.
        assertNull(main.poll(50, TimeUnit.MILLISECONDS))
        assertTrue(gate.busy)
        assertFalse("stop" in log)
        device.lastEvents!!.completed(device.lastFrames)
        deliver()
        assertEquals(ReplyAudioResult.COMPLETED, done.single().result)
        assertEquals(fullPlayback, log.toList())
    }

    @Test fun completionBeforeTheEndOfDataIsIgnored() {
        device.onWrite = { n -> if (n == 1) device.lastEvents!!.completed(FakeReplySource.DEFAULT_SAMPLES) }
        // No completion after finish: the run reaches its playback deadline.
        device.onFinish = { _, _ -> device.clock = 1_000_000 }
        val completion = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, completion.result)
        assertTrue(completion.released)
        assertEquals(fullPlayback, log.toList())
    }

    @Test fun wrongOrFailedPlayerEndIsAFailure() {
        val cases = mapOf<String, () -> Unit>(
            "frames short" to { device.onFinish = { events, frames -> events.completed(frames - 1) } },
            "frames over" to { device.onFinish = { events, frames -> events.completed(frames + 1) } },
            "negative frames" to { device.onFinish = { events, _ -> events.completed(-1) } },
            "failed" to { device.onFinish = { events, _ -> events.failed() } },
            "first end counts" to {
                device.onFinish = { events, frames ->
                    events.failed()
                    events.completed(frames)
                }
            },
            "finish refused" to { device.finishOk = false },
            "play refused" to { device.playOk = false }
        )
        for ((case, setup) in cases) {
            reset()
            setup()
            val completion = replied()
            assertEquals(case, ReplyAudioResult.FAILED, completion.result)
            assertTrue(case, completion.released)
            assertEquals(case, listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
            assertZeroed(case)
        }
    }

    @Test fun playerFailureDuringWritesEndsTheRun() {
        device.onWrite = { n -> if (n == 1) device.lastEvents!!.failed() }
        val completion = replied()
        assertEquals(ReplyAudioResult.FAILED, completion.result)
        assertTrue(completion.released)
        assertEquals(1, device.writes)
        assertFalse("finish" in log)
    }

    // AC: invalid input is refused whole, before focus and before any player.

    @Test fun invalidPcmIsRefusedWholeBeforeFocus() {
        val cases = mapOf<String, Pair<() -> Unit, ReplyAudioResult>>(
            "one sample over" to Pair({ source.onRender = { it.write(replyTone(ReplyAudio.MAX_SAMPLES + 1)) } }, ReplyAudioResult.INVALID),
            "over across writes" to Pair({
                source.onRender = {
                    it.write(replyTone(ReplyAudio.MAX_SAMPLES))
                    it.write(replyTone(1))
                }
            }, ReplyAudioResult.INVALID),
            "write after a refusal" to Pair({
                source.onRender = {
                    it.write(replyTone(ReplyAudio.MAX_SAMPLES + 1))
                    it.write(replyTone(100))
                }
            }, ReplyAudioResult.INVALID),
            "empty" to Pair({ source.onRender = {} }, ReplyAudioResult.INVALID),
            "silence" to Pair({ source.onRender = { it.write(ShortArray(4_800)) } }, ReplyAudioResult.INVALID),
            "bad range" to Pair({ source.onRender = { it.write(replyTone(100), 50, 51) } }, ReplyAudioResult.INVALID),
            "unsupported payload" to Pair({ source.status = RenderStatus.UNSUPPORTED }, ReplyAudioResult.UNAVAILABLE),
            "render failed" to Pair({ source.status = RenderStatus.FAILED }, ReplyAudioResult.FAILED),
            "cancel without a request" to Pair({ source.status = RenderStatus.CANCELLED }, ReplyAudioResult.FAILED)
        )
        for ((case, setup) in cases) {
            reset()
            setup.first()
            val completion = replied()
            assertEquals(case, setup.second, completion.result)
            assertTrue(case, completion.released)
            assertEquals(case, listOf("open", "render", "releaseRenderer"), log.toList())
            assertEquals(case, 0, device.playedCount)
            assertZeroed(case)
            assertFalse(case, gate.busy)
        }
    }

    /** A format change needs a proven conversion. The runner never relabels PCM: a mismatch skips render. */
    @Test fun otherFormatIsRefusedBeforeRender() {
        for (format in listOf(PcmFormat(22_050, 1, 16), PcmFormat(48_000, 1, 16), PcmFormat(24_000, 2, 16), PcmFormat(24_000, 1, 8))) {
            reset()
            source.format = format
            val completion = replied()
            assertEquals("$format", ReplyAudioResult.INVALID, completion.result)
            assertTrue("$format", completion.released)
            assertEquals("$format", listOf("open", "releaseRenderer"), log.toList())
        }
    }

    @Test fun exactLimitPlaysWithoutTruncation() {
        source.onRender = { it.write(replyTone(ReplyAudio.MAX_SAMPLES)) }
        val completion = replied()
        assertEquals(ReplyAudioResult.COMPLETED, completion.result)
        assertEquals(ReplyAudio.MAX_SAMPLES, device.lastFrames)
        assertEquals(ReplyAudio.MAX_SAMPLES / ReplyAudio.CHUNK_SAMPLES, device.writes)
        assertArrayEquals(replyTone(ReplyAudio.MAX_SAMPLES), device.played.copyOf(device.playedCount))
        assertZeroed("limit")
    }

    @Test fun missingBackendRendererOrPlayerIsUnavailable() {
        runner(backend = null).begin()
        deliver()
        assertEquals(ReplyAudioResult.UNAVAILABLE, done.single().result)
        assertTrue(done.single().released)
        assertTrue(log.isEmpty())
        assertTrue(alarms.delays.isEmpty())

        reset()
        source.available = false
        val noRenderer = replied()
        assertEquals(ReplyAudioResult.UNAVAILABLE, noRenderer.result)
        assertTrue(noRenderer.released)
        assertEquals(listOf("open"), log.toList())

        reset()
        device.playerCreated = false
        val noPlayer = replied()
        assertEquals(ReplyAudioResult.UNAVAILABLE, noPlayer.result)
        assertTrue(noPlayer.released)
        assertEquals(
            listOf("open", "render", "releaseRenderer", "focus", "player:${FakeReplySource.DEFAULT_SAMPLES}", "abandon"),
            log.toList()
        )
        assertFalse(gate.closed)
    }

    /** Without the independent watchdog a hung call could hold the gate without a report. Fail closed, touch nothing. */
    @Test fun withoutWatchdogNothingIsTouched() {
        runner(watchdog = null).begin()
        deliver()
        assertEquals(ReplyAudioResult.FAILED, done.single().result)
        assertTrue(done.single().released)
        assertTrue(log.isEmpty())
        assertFalse(gate.busy)
        assertFalse(gate.closed)
    }

    // AC: explicit generation, one-use effect, no queue, shared gate, release of the capture before playback.

    @Test fun staleGenerationIsRefusedAndTouchesNothing() {
        val effect = request(generation = 1)
        assertEquals(ReplyStart.REFUSED, runner().begin(effect, generation = 2))
        deliver()
        val completion = done.single()
        assertEquals(ReplyAudioResult.STALE, completion.result)
        assertEquals(ReplyEnd.STOPPED, completion.end)
        assertEquals(effect.request.id, completion.id)
        assertTrue(completion.released)
        assertTrue(log.isEmpty())
        assertFalse(gate.busy)
    }

    /** A repeated effect never plays again and never reports: a second report would drop the action hold too early. */
    @Test fun effectIsUsedOnce() {
        val effect = request()
        val run = runner()
        assertEquals(ReplyStart.STARTED, run.begin(effect))
        assertEquals(ReplyStart.DUPLICATE, run.begin(effect))
        deliver()
        assertEquals(ReplyStart.DUPLICATE, run.begin(effect))
        val older = VoiceEffect.Play(ReplyRequest(effect.request.id - 1, 1, ReplyPayload.NoTimer))
        assertEquals(ReplyStart.DUPLICATE, run.begin(older))
        drain()
        assertEquals(1, done.size)
        assertEquals(ReplyAudioResult.COMPLETED, done.single().result)
        assertEquals(1, log.count { it == "render" })
        assertEquals(1, log.count { it == "play" })
    }

    /** An admitted capture holds the shared gate until its release ends. The reply is refused, not queued. */
    @Test fun replyWaitsForNoCaptureAndIsNeverQueued() {
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        val effect = request()
        val run = runner()
        assertEquals(ReplyStart.REFUSED, run.begin(effect))
        deliver()
        assertEquals(ReplyAudioResult.BUSY, done.single().result)
        assertEquals(ReplyEnd.BUSY, done.single().end)
        assertTrue(done.single().released)
        assertTrue(log.isEmpty())
        // The capture released: the refused effect does not start by itself and cannot be started again.
        gate.withdraw()
        assertEquals(ReplyStart.DUPLICATE, run.begin(effect))
        drain()
        assertEquals(1, done.size)
        assertTrue(log.isEmpty())
        assertEquals(ReplyAudioResult.COMPLETED, replied().result)
    }

    @Test fun playingReplyExcludesCaptureAndOtherReplies() {
        device.writeHoldAt = 1
        device.writeHold = ReplyHold()
        val effect = request()
        val run = runner()
        assertEquals(ReplyStart.STARTED, run.begin(effect))
        device.writeHold!!.awaitEntered()
        // A capture of the command screen and a reply of a recreated screen get BUSY.
        assertEquals(ReleaseGate.Admission.BUSY, gate.admit())
        assertEquals(ReplyStart.REFUSED, runner().begin())
        deliver()
        assertEquals(ReplyAudioResult.BUSY, done.single().result)
        // A stopped reply still holds the gate during its release.
        run.cancel(effect.request.id)
        assertEquals(ReleaseGate.Admission.BUSY, gate.admit())
        device.writeHold!!.open()
        drain()
        assertEquals(listOf(ReplyAudioResult.BUSY, ReplyAudioResult.STOPPED), done.map { it.result })
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        gate.withdraw()
    }

    @Test fun closedGateBlocksEveryReply() {
        assertEquals(ReleaseGate.Admission.ADMITTED, gate.admit())
        assertTrue(gate.enter())
        gate.exit(false)
        assertTrue(gate.closed)
        assertEquals(ReplyStart.REFUSED, runner().begin())
        deliver()
        val completion = done.single()
        assertEquals(ReplyAudioResult.BLOCKED, completion.result)
        // The process holds an unconfirmed resource, so the loop must block.
        assertFalse(completion.released)
        assertTrue(log.isEmpty())
    }

    // AC: cancellation, focus, stale callbacks.

    @Test fun cancelBeforeTheWorkerRunsTouchesNothing() {
        val hold = ReplyHold()
        worker.execute { hold.pass() }
        val effect = request()
        val run = runner()
        assertEquals(ReplyStart.STARTED, run.begin(effect))
        hold.awaitEntered()
        run.cancel(effect.request.id)
        hold.open()
        deliver()
        assertEquals(ReplyAudioResult.STOPPED, done.single().result)
        assertTrue(done.single().released)
        assertTrue(log.isEmpty())
        assertTrue(alarms.pending.isEmpty())
        assertFalse(gate.busy)
    }

    @Test fun cancelDuringRenderReleasesTheSourceAndPlaysNothing() {
        source.renderHold = ReplyHold()
        val run = runner()
        run.begin()
        source.renderHold!!.awaitEntered()
        // The lifecycle cancel: Home, Back or Activity end.
        run.cancel()
        assertTrue("cancel must not wait for the worker", main.isEmpty())
        source.renderHold!!.open()
        deliver()
        assertEquals(ReplyAudioResult.STOPPED, done.single().result)
        assertTrue(done.single().released)
        assertEquals(listOf("open", "render", "releaseRenderer"), log.toList())
        assertEquals(true, source.cancelledSeen)
        assertZeroed("render cancel")
    }

    @Test fun cancelDuringPlaybackStopsAndDropsTheLateEnd() {
        device.writeHoldAt = 2
        device.writeHold = ReplyHold()
        val effect = request()
        val run = runner()
        run.begin(effect)
        device.writeHold!!.awaitEntered()
        run.cancel(effect.request.id)
        assertTrue("cancel must not wait for the worker", main.isEmpty())
        device.writeHold!!.open()
        deliver()
        val completion = done.single()
        assertEquals(ReplyAudioResult.STOPPED, completion.result)
        assertEquals(ReplyEnd.STOPPED, completion.end)
        assertTrue(completion.released)
        // No write after the cancel, no finish, and every release step.
        assertEquals(2, device.writes)
        assertFalse("finish" in log)
        assertEquals(listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
        // A late completion of the stopped player changes nothing and restarts nothing.
        device.lastEvents!!.completed(device.lastFrames)
        drain()
        assertEquals(1, done.size)
        assertEquals(1, log.count { it == "play" })
        assertZeroed("playback cancel")
    }

    @Test fun cancelOfAnotherIdChangesNothing() {
        device.writeHoldAt = 1
        device.writeHold = ReplyHold()
        val effect = request()
        val run = runner()
        run.begin(effect)
        device.writeHold!!.awaitEntered()
        run.cancel(effect.request.id + 100)
        device.writeHold!!.open()
        deliver()
        assertEquals(ReplyAudioResult.COMPLETED, done.single().result)
    }

    @Test fun deniedFocusOrAnyLossEndsWithoutResume() {
        device.granted = false
        val denied = replied()
        assertEquals(ReplyAudioResult.NO_FOCUS, denied.result)
        assertEquals(ReplyEnd.STOPPED, denied.end)
        assertTrue(denied.released)
        assertEquals(listOf("open", "render", "releaseRenderer", "focus"), log.toList())

        reset()
        device.onWrite = { n -> if (n == 1) device.focusLost!!() }
        val lost = replied()
        assertEquals(ReplyAudioResult.NO_FOCUS, lost.result)
        assertTrue(lost.released)
        assertEquals(1, device.writes)
        assertEquals(listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
        // A later focus callback of the ended run resumes nothing.
        device.focusLost!!()
        assertTrue(main.isEmpty())
        assertEquals(1, log.count { it == "play" })
    }

    @Test fun callbacksOfAnEarlierRunNeverEndANewRun() {
        assertEquals(ReplyAudioResult.COMPLETED, replied().result)
        val oldEvents = device.lastEvents!!
        val oldLost = device.focusLost!!
        val finished = CountDownLatch(1)
        device.onFinish = { _, _ -> finished.countDown() }
        log.clear()
        done.clear()
        runner().begin()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        oldEvents.completed(FakeReplySource.DEFAULT_SAMPLES)
        oldEvents.failed()
        oldLost()
        // Negative check, not a timing measurement.
        assertNull(main.poll(50, TimeUnit.MILLISECONDS))
        device.lastEvents!!.completed(device.lastFrames)
        deliver()
        assertEquals(ReplyAudioResult.COMPLETED, done.single().result)
    }

    // AC: partial writes.

    @Test fun partialWritesContinueUntilEverySampleIsAccepted() {
        device.acceptLimit = 1_000
        val completion = replied()
        assertEquals(ReplyAudioResult.COMPLETED, completion.result)
        // 2400 = 1000 + 1000 + 400, twice, then 200.
        assertEquals(7, device.writes)
        assertArrayEquals(replyTone(FakeReplySource.DEFAULT_SAMPLES), device.played.copyOf(device.playedCount))
    }

    @Test fun stalledOrBrokenWritesEndTheRun() {
        val cases = mapOf<String, Pair<() -> Unit, ReplyAudioResult>>(
            "no progress" to Pair({
                device.writeOverride = { 0 }
                device.onWrite = { n -> if (n == 3) device.clock = 1_000_000 }
            }, ReplyAudioResult.TIMEOUT),
            "error after a partial write" to Pair({
                device.acceptLimit = 1_000
                device.writeOverride = { n -> if (n == 2) -3 else null }
            }, ReplyAudioResult.FAILED),
            "more than requested" to Pair({ device.writeOverride = { ReplyAudio.CHUNK_SAMPLES + 1 } }, ReplyAudioResult.FAILED),
            "write throws" to Pair({ device.writeOverride = { throw IllegalStateException("write") } }, ReplyAudioResult.FAILED)
        )
        for ((case, setup) in cases) {
            reset()
            setup.first()
            val completion = replied()
            assertEquals(case, setup.second, completion.result)
            assertTrue(case, completion.released)
            assertFalse(case, "finish" in log)
            assertEquals(case, listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
            assertFalse(case, gate.closed)
            assertZeroed(case)
        }
    }

    // AC: deadlines.

    @Test fun slowOpenOrRenderTimesOutBeforeFocus() {
        source.onOpen = { device.clock = ReplyAudioRunner.OPEN_MILLIS }
        val open = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, open.result)
        assertTrue(open.released)
        assertEquals(listOf("open", "releaseRenderer"), log.toList())

        reset()
        source.onRender = { sink ->
            sink.write(replyTone(FakeReplySource.DEFAULT_SAMPLES))
            device.clock = ReplyAudioRunner.RENDER_MILLIS
        }
        val render = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, render.result)
        assertTrue(render.released)
        assertEquals(listOf("open", "render", "releaseRenderer"), log.toList())
        assertZeroed("render timeout")
    }

    @Test fun missingCompletionTimesOutAndReleases() {
        device.onFinish = { _, _ -> device.clock = 1_000_000 }
        val completion = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, completion.result)
        assertEquals(ReplyEnd.FAILED, completion.end)
        assertTrue(completion.released)
        assertEquals(fullPlayback, log.toList())
    }

    @Test fun eachStageMovesTheWatchdog() {
        assertEquals(ReplyAudioResult.COMPLETED, replied().result)
        val release = ReplyAudioRunner.RELEASE_MILLIS
        val play = ReplyAudio.millis(FakeReplySource.DEFAULT_SAMPLES) + ReplyAudioRunner.PLAY_SLACK_MILLIS
        // Open, render, the renderer release under its own budget, playback, then the final release.
        assertEquals(
            listOf(
                ReplyAudioRunner.OPEN_MILLIS + release,
                ReplyAudioRunner.RENDER_MILLIS + release,
                release,
                play + release,
                release
            ),
            alarms.delays.toList()
        )
        assertTrue(alarms.pending.isEmpty())
    }

    // AC: failure cleanup and gate closure.

    @Test fun everyReleaseStepRunsAndAFailureClosesTheGate() {
        for (failing in listOf("stop", "releasePlayer", "abandon")) {
            reset()
            val gate = ReleaseGate()
            device.fail = setOf(failing)
            val completion = replied(gate = gate)
            assertEquals(failing, ReplyAudioResult.RELEASE_FAILED, completion.result)
            assertFalse(failing, completion.released)
            assertEquals(failing, listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
            assertTrue(failing, gate.closed)
            assertFalse(failing, gate.busy)
            assertZeroed(failing)
        }
    }

    @Test fun unconfirmedSourceReleasePlaysNothingAndClosesTheGate() {
        source.fail = setOf("releaseRenderer")
        val completion = replied()
        assertEquals(ReplyAudioResult.RELEASE_FAILED, completion.result)
        assertFalse(completion.released)
        assertEquals(listOf("open", "render", "releaseRenderer"), log.toList())
        assertTrue(gate.closed)
        assertZeroed("source release")
    }

    /** A throwing open, render or player creation may leave native state. The run fails closed. */
    @Test fun throwingCreationOrRenderClosesTheGate() {
        val cases = mapOf<String, Pair<() -> Unit, List<String>>>(
            "open state" to Pair({ source.openFailure = IllegalStateException("open") }, listOf("open")),
            "open security" to Pair({ source.openFailure = SecurityException("open") }, listOf("open")),
            "open linkage" to Pair({ source.openFailure = LinkageError("open") }, listOf("open")),
            "render" to Pair({ source.renderFailure = IllegalStateException("render") }, listOf("open", "render", "releaseRenderer")),
            "player" to Pair(
                { device.playerFailure = IllegalStateException("player") },
                listOf("open", "render", "releaseRenderer", "focus", "player:${FakeReplySource.DEFAULT_SAMPLES}", "abandon")
            )
        )
        for ((case, setup) in cases) {
            reset()
            val gate = ReleaseGate()
            setup.first()
            val completion = replied(gate = gate)
            assertEquals(case, ReplyAudioResult.RELEASE_FAILED, completion.result)
            assertFalse(case, completion.released)
            assertEquals(case, setup.second, log.toList())
            assertTrue(case, gate.closed)
            assertTrue(case, alarms.pending.isEmpty())
            assertZeroed(case)
        }
    }

    @Test fun watchdogClosesTheGateWhenRenderHangs() {
        source.renderHold = ReplyHold()
        runner().begin()
        source.renderHold!!.awaitEntered()
        // Before the limit the watchdog only arms again.
        alarms.fire()
        assertEquals(1, alarms.pending.size)
        assertTrue(main.isEmpty())
        assertFalse(gate.closed)
        device.clock = 60_000
        alarms.fire()
        deliver()
        val expired = done.single()
        // HUNG, not RELEASE_FAILED: the worker did not return, so no release step is known to have run.
        assertEquals(ReplyAudioResult.HUNG, expired.result)
        assertFalse(expired.released)
        assertTrue(gate.closed)
        // The timer alone never makes the gate idle: the hung run still owns it.
        assertTrue(gate.busy)
        // The runner-owned PCM is zero-filled and sealed before the report, while the render is still blocked.
        assertTrue(source.sinks.single().zeroed())
        assertFalse(source.sinks.single().write(replyTone(10)))
        log.clear()
        assertEquals(ReplyStart.REFUSED, runner().begin())
        deliver()
        assertEquals(ReplyAudioResult.BLOCKED, done.last().result)
        assertTrue(log.isEmpty())
        // The hung call returns: no second report, no playback, and the release still runs.
        source.renderHold!!.open()
        drain()
        assertEquals(2, done.size)
        assertEquals(listOf("releaseRenderer"), log.toList())
        assertTrue(gate.closed)
        assertFalse(gate.busy)
        assertZeroed("hung render")
    }

    @Test fun watchdogEndsAHungReleaseAtTheReleaseLimit() {
        device.releaseHold = ReplyHold()
        runner().begin()
        device.releaseHold!!.awaitEntered()
        assertEquals(ReplyAudioRunner.RELEASE_MILLIS, alarms.delays.last())
        assertEquals(1, alarms.pending.size)
        device.clock = ReplyAudioRunner.RELEASE_MILLIS - 1
        alarms.fire()
        assertEquals(1, alarms.pending.size)
        assertTrue(main.isEmpty())
        device.clock = ReplyAudioRunner.RELEASE_MILLIS
        alarms.fire()
        deliver()
        assertEquals(ReplyAudioResult.HUNG, done.single().result)
        assertFalse(done.single().released)
        assertTrue(gate.closed)
        device.releaseHold!!.open()
        drain()
        assertEquals(1, done.size)
        assertEquals(listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
        assertTrue(alarms.pending.isEmpty())
    }

    @Test fun schedulerFailureAtEitherReleaseReportsBeforeCleanupReturns() {
        for (rendererRelease in listOf(true, false)) {
            reset()
            val gate = ReleaseGate()
            val hold = ReplyHold()
            if (rendererRelease) source.releaseHold = hold else device.releaseHold = hold
            var calls = 0
            val scheduler: (Long, Runnable) -> AutoCloseable = { delay, task ->
                calls++
                if (calls == if (rendererRelease) 3 else 5) throw IllegalStateException("rearm")
                alarms(delay, task)
            }
            val player = runner(gate = gate, watchdog = scheduler)
            assertEquals(ReplyStart.STARTED, player.begin())
            hold.awaitEntered()
            deliver()
            assertEquals(ReplyAudioResult.HUNG, done.single().result)
            assertFalse(done.single().released)
            assertTrue(gate.closed)
            assertTrue(gate.busy)
            assertEquals(ReplyStart.REFUSED, runner(gate = gate).begin())
            deliver()
            assertEquals(ReplyAudioResult.BLOCKED, done.last().result)
            hold.open()
            drain()
            assertEquals(2, done.size)
            assertFalse(gate.busy)
            assertTrue(gate.closed)
            if (rendererRelease) {
                assertEquals(listOf("open", "render", "releaseRenderer"), log.toList())
            } else {
                assertEquals(listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
            }
            assertTrue(alarms.pending.isEmpty())
            assertZeroed("scheduler failure")
        }
    }

    @Test fun pcmIsZeroedOnEveryExit() {
        val cases = mapOf<String, () -> Unit>(
            "completed" to {},
            "oversize" to {
                source.onRender = {
                    it.write(replyTone(ReplyAudio.MAX_SAMPLES))
                    it.write(replyTone(1))
                }
            },
            "render failed" to { source.status = RenderStatus.FAILED },
            "focus denied" to { device.granted = false },
            "write error" to { device.writeOverride = { n -> if (n == 2) -1 else null } },
            "no completion" to { device.onFinish = { _, _ -> device.clock = 1_000_000 } }
        )
        for ((case, setup) in cases) {
            reset()
            setup()
            replied()
            assertEquals(case, 1, source.sinks.size)
            assertZeroed(case)
            // A source that kept the sink cannot add PCM later.
            assertFalse(case, source.sinks.single().write(replyTone(10)))
        }
    }

    // YJ-146 regressions. Each test failed against the YJ-138 runner.

    /** The playback deadline of the default reply when stage 2 starts at clock 0. */
    private val playUntil = ReplyAudio.millis(FakeReplySource.DEFAULT_SAMPLES) + ReplyAudioRunner.PLAY_SLACK_MILLIS

    /**
     * Finding 1: a focus adapter that registered its listener and then threw gives no proof that the request was
     * abandoned. The ownership is uncertain, so the run reports an unconfirmed release and closes the shared gate.
     */
    @Test fun focusThatThrowsAfterAPartialAcquisitionClosesTheGate() {
        for (failure in listOf(IllegalStateException("focus"), SecurityException("focus"), LinkageError("focus"))) {
            reset()
            val gate = ReleaseGate()
            var unreleased = 0
            gate.watch { unreleased++ }
            device.focusFailure = failure
            val completion = replied(gate = gate)
            val case = failure.javaClass.simpleName
            assertEquals(case, ReplyAudioResult.RELEASE_FAILED, completion.result)
            assertFalse(case, completion.released)
            // No player after the uncertain focus. Nothing else to release: the renderer went before the focus.
            assertEquals(case, listOf("open", "render", "releaseRenderer", "focus"), log.toList())
            assertTrue(case, gate.closed)
            assertFalse(case, gate.busy)
            // The gate watcher is the path that gives `Session` its `Event.Unreleased`.
            assertEquals(case, 1, unreleased)
            assertTrue(case, alarms.pending.isEmpty())
            assertZeroed(case)
            // The registered listener fires late: no second report, no restart.
            device.focusLost!!()
            drain()
            assertEquals(case, 1, done.size)
            assertEquals(case, 0, device.playedCount)
        }
    }

    /**
     * Finding 2: the renderer release has its own budget of [ReplyAudioRunner.RELEASE_MILLIS] from its start. The
     * render ends at 4000 ms, inside its budget. The earlier limit (render deadline plus release) would be 7000 ms.
     */
    @Test fun rendererReleaseHasItsOwnDeadline() {
        val release = ReplyAudioRunner.RELEASE_MILLIS
        source.onRender = { sink ->
            sink.write(replyTone(FakeReplySource.DEFAULT_SAMPLES))
            device.clock = 4_000
        }
        source.releaseHold = ReplyHold()
        runner().begin()
        source.releaseHold!!.awaitEntered()
        assertEquals(release, alarms.delays.last())
        assertEquals(1, alarms.pending.size)
        device.clock = 4_000 + release - 1
        alarms.fire()
        assertTrue(main.isEmpty())
        device.clock = 4_000 + release
        alarms.fire()
        deliver()
        val hung = done.single()
        assertEquals(ReplyAudioResult.HUNG, hung.result)
        assertFalse(hung.released)
        assertTrue(gate.closed)
        assertTrue(gate.busy)
        // The watchdog zero-filled the runner-owned PCM before it reported, while the worker was still blocked.
        assertTrue(source.sinks.single().zeroed())
        // The release returns late: it is not a verified release, and nothing plays.
        source.releaseHold!!.open()
        drain()
        assertEquals(1, done.size)
        assertEquals(listOf("open", "render", "releaseRenderer"), log.toList())
        assertFalse(gate.busy)
        assertTrue(alarms.pending.isEmpty())
    }

    /** Finding 2: a renderer release that returns after its budget, before the watchdog ran, refuses the playback. */
    @Test fun lateRendererReleaseRefusesPlayback() {
        source.onRelease = { device.clock += 3_000 }
        val late = replied()
        assertEquals(ReplyAudioResult.RELEASE_FAILED, late.result)
        assertFalse(late.released)
        assertEquals(listOf("open", "render", "releaseRenderer"), log.toList())
        assertTrue(gate.closed)
        assertZeroed("late release")

        // At one millisecond under the budget the release is verified and the reply plays.
        reset()
        val gate = ReleaseGate()
        source.onRelease = { device.clock += ReplyAudioRunner.RELEASE_MILLIS - 1 }
        val inTime = replied(gate = gate)
        assertEquals(ReplyAudioResult.COMPLETED, inTime.result)
        assertTrue(inTime.released)
        assertFalse(gate.closed)
    }

    /** Finding 3: the first terminal event wins. A focus loss inside finish comes before the completion. */
    @Test fun focusLossInsideFinishBeatsTheLaterCompletion() {
        device.onFinish = { events, frames ->
            device.focusLost!!()
            events.completed(frames)
        }
        val completion = replied()
        assertEquals(ReplyAudioResult.NO_FOCUS, completion.result)
        assertEquals(ReplyEnd.STOPPED, completion.end)
        assertTrue(completion.released)
        assertEquals(fullPlayback, log.toList())
        assertZeroed("focus loss in finish")
    }

    /** Finding 3: a Stop that the run received during finish excludes a later completion. */
    @Test fun stopDuringFinishBeatsTheLaterCompletion() {
        val hold = ReplyHold()
        device.onFinish = { events, frames ->
            hold.pass()
            events.completed(frames)
        }
        val effect = request()
        val run = runner()
        run.begin(effect)
        hold.awaitEntered()
        run.cancel(effect.request.id)
        hold.open()
        deliver()
        val completion = done.single()
        assertEquals(ReplyAudioResult.STOPPED, completion.result)
        assertEquals(ReplyEnd.STOPPED, completion.end)
        assertTrue(completion.released)
        assertEquals(fullPlayback, log.toList())
    }

    /** Finding 3, the other order: a completion that came first stays the end. A later loss changes nothing. */
    @Test fun completionBeforeAFocusLossStaysCompleted() {
        device.onFinish = { events, frames ->
            events.completed(frames)
            device.focusLost!!()
        }
        val completion = replied()
        assertEquals(ReplyAudioResult.COMPLETED, completion.result)
        assertTrue(completion.released)
    }

    /** Finding 3: a real race of the completion on the worker and a Stop on the main thread. One report each time. */
    @Test fun completionAndStopRaceGiveOneReport() {
        repeat(100) { i ->
            reset()
            val go = CountDownLatch(1)
            device.onFinish = { events, frames ->
                go.countDown()
                events.completed(frames)
            }
            val effect = request()
            val run = runner()
            assertEquals(ReplyStart.STARTED, run.begin(effect))
            assertTrue(go.await(5, TimeUnit.SECONDS))
            run.cancel(effect.request.id)
            deliver()
            drain()
            assertEquals("$i", 1, done.size)
            assertTrue("$i", done.single().result in setOf(ReplyAudioResult.COMPLETED, ReplyAudioResult.STOPPED))
            assertTrue("$i", done.single().released)
            assertFalse("$i", gate.busy)
            assertFalse("$i", gate.closed)
            assertZeroed("race $i")
        }
    }

    /** Finding 4: finish returns with a completion at the deadline, inside the watchdog grace. That is no success. */
    @Test fun lateCompletionInTheWatchdogGraceIsATimeout() {
        device.onFinish = { events, frames ->
            device.clock = playUntil
            events.completed(frames)
        }
        val late = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, late.result)
        assertTrue(late.released)
        assertFalse(gate.closed)
        assertEquals(fullPlayback, log.toList())

        reset()
        device.onFinish = { events, frames ->
            device.clock = playUntil - 1
            events.completed(frames)
        }
        assertEquals(ReplyAudioResult.COMPLETED, replied().result)
    }

    /** Finding 4: a completion callback that arrives after the deadline, before the watchdog limit, is a timeout. */
    @Test fun asyncLateCompletionIsATimeout() {
        val finished = CountDownLatch(1)
        device.onFinish = { _, _ -> finished.countDown() }
        runner().begin()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        device.clock = playUntil + ReplyAudioRunner.RELEASE_MILLIS - 1
        device.lastEvents!!.completed(device.lastFrames)
        deliver()
        val late = done.single()
        assertEquals(ReplyAudioResult.TIMEOUT, late.result)
        assertTrue(late.released)
        assertFalse(gate.closed)
    }

    /** Finding 4: the last write blocks past the deadline. The run never calls finish. */
    @Test fun lastWritePastTheDeadlineNeverFinishes() {
        device.onWrite = { n -> if (n == 3) device.clock = playUntil }
        val late = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, late.result)
        assertTrue(late.released)
        assertEquals(3, device.writes)
        assertFalse("finish" in log)
        assertEquals(listOf("stop", "releasePlayer", "abandon"), log.takeLast(3))
        assertZeroed("late write")
    }

    /** Finding 4: a focus loss during the last write ends the run before finish. */
    @Test fun focusLossDuringTheLastWriteNeverFinishes() {
        device.onWrite = { n -> if (n == 3) device.focusLost!!() }
        val lost = replied()
        assertEquals(ReplyAudioResult.NO_FOCUS, lost.result)
        assertTrue(lost.released)
        assertFalse("finish" in log)
    }

    /** Finding 4: the deadline is checked after each blocking acquisition, before the next platform call. */
    @Test fun slowFocusOrPlayerStartTimesOut() {
        device.onFocus = { device.clock = playUntil }
        val focus = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, focus.result)
        assertTrue(focus.released)
        assertEquals(listOf("open", "render", "releaseRenderer", "focus", "abandon"), log.toList())

        reset()
        device.onWrite = { n -> if (n == 1) device.clock = playUntil }
        device.writeOverride = { n -> if (n == 1) 0 else null }
        val stalled = replied()
        assertEquals(ReplyAudioResult.TIMEOUT, stalled.result)
        assertEquals(1, device.writes)
        assertFalse("finish" in log)
    }
}
