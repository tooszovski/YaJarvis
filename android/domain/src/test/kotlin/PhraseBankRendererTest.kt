package local.yajarvis.voice

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/**
 * The phrase bank renderer with a fake asset reader (YJ-162). The fixture bank has the exact reviewed ids, but its
 * clips are short synthetic PCM (not speech) with digests computed here, so no production digest is involved.
 */
class PhraseBankRendererTest {
    private class Bank(big: Map<String, Int> = emptyMap()) {
        val bytes = LinkedHashMap<String, ByteArray>()
        val clips: Map<String, ReplyClip>

        init {
            ReplyBank.EXPECTED_IDS.sorted().forEachIndexed { i, id ->
                val frames = big[id] ?: (3 + i % 5)
                bytes[id] = ByteArray(frames * 2) { b -> ((i * 31 + b) % 200 + 1).toByte() }
            }
            clips = ReplyBank.index(bytes.map { (id, data) -> ReplyClip(id, sha(data), data.size / 2) })
        }

        /** The little-endian decode of one clip, for the expected PCM. */
        fun samples(id: String): ShortArray {
            val data = bytes.getValue(id)
            return ShortArray(data.size / 2) { ((data[2 * it + 1].toInt() shl 8) or (data[2 * it].toInt() and 0xFF)).toShort() }
        }

        fun expected(ids: List<String>): ShortArray {
            val parts = ids.map { samples(it) }
            val out = ShortArray(parts.sumOf { it.size } + ReplyBank.GAP_FRAMES * (parts.size - 1))
            var at = 0
            parts.forEachIndexed { i, part ->
                if (i > 0) at += ReplyBank.GAP_FRAMES
                part.copyInto(out, at)
                at += part.size
            }
            return out
        }

        companion object {
            fun sha(data: ByteArray): String =
                MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        }
    }

    /** A stream that counts its reads and closes. */
    private class Tracked(
        data: ByteArray,
        private val source: Source,
        private val failAfter: Int = -1
    ) : ByteArrayInputStream(data) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            source.maxRequest = maxOf(source.maxRequest, len)
            if (failAfter in 0..source.bytesRead) throw IOException("synthetic read failure")
            if (source.zeroReads) return 0
            return super.read(b, off, len).also { if (it > 0) source.bytesRead += it }
        }

        override fun read(): Int = super.read().also { if (it >= 0) source.bytesRead += 1 }

        override fun close() {
            if (source.closeFails) throw IOException("synthetic close failure")
            source.closed += 1
            super.close()
        }
    }

    /** An endless stream of non-zero bytes. */
    private class Endless(private val source: Source) : InputStream() {
        override fun read(): Int = 1.also { source.bytesRead += 1 }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            source.maxRequest = maxOf(source.maxRequest, len)
            b.fill(1, off, off + len)
            source.bytesRead += len
            return len
        }

        override fun close() {
            source.closed += 1
        }
    }

    private class Source(private val bank: Bank) : ReplyClipSource {
        val opened = mutableListOf<String>()
        val replaced = mutableMapOf<String, ByteArray>()
        val missing = mutableSetOf<String>()
        val notFound = mutableSetOf<String>()
        val endless = mutableSetOf<String>()
        var failReadAfter = -1
        var zeroReads = false
        var closeFails = false
        var closed = 0
        var bytesRead = 0
        var maxRequest = 0

        override fun open(path: String): InputStream? {
            opened += path
            if (path in missing) return null
            if (path in notFound) throw FileNotFoundException(path)
            if (path in endless) return Endless(this)
            val id = path.removePrefix("reply-bank/").removeSuffix(".pcm")
            val data = replaced[path] ?: bank.bytes.getValue(id)
            return Tracked(data.copyOf(), this, failReadAfter)
        }
    }

    private val payload = ReplyPayload.TimerProposal(81)
    private val ids = listOf("timer-propose", "minute-acc-01", "second-acc-21", "confirm-screen")
    private val paths = ids.map { "reply-bank/$it.pcm" }

    private fun renderer(bank: Bank, source: Source, registry: Map<String, ReplyClip> = bank.clips) =
        PhraseBankRenderer(source, registry)

    private fun samples(sink: ReplyPcmSink): ShortArray? {
        sink.seal()
        val frames = sink.frames() ?: return null
        return ShortArray(frames).also { sink.copy(it, 0, frames) }
    }

    /** Nothing reached the sink, every opened stream was closed, and the release is confirmed. */
    private fun assertNothingWritten(sink: ReplyPcmSink, source: Source, renderer: PhraseBankRenderer) {
        assertNull(samples(sink))
        assertTrue(sink.zeroed())
        assertEquals(source.opened.size - source.missing.size - source.notFound.size, source.closed)
        renderer.release()
    }

    @Test fun rendersTheExactClipsWithFiftyMillisecondGapsInOneWrite() {
        val bank = Bank()
        val source = Source(bank)
        val renderer = renderer(bank, source)
        assertEquals(PcmFormat.REPLY, renderer.format)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.RENDERED, renderer.render(payload, sink) { false })
        assertEquals(ids, ReplyBank.ids(payload))
        assertEquals(paths, source.opened)
        assertEquals(4, source.closed)
        val pcm = samples(sink)!!
        assertEquals(ReplyBank.frames(ids.map { bank.clips.getValue(it) }).toInt(), pcm.size)
        assertArrayEquals(bank.expected(ids), pcm)
        assertEquals(1_200, ReplyBank.GAP_FRAMES)
        renderer.release()
    }

    @Test fun aChangedByteInTheLastClipWritesNothing() {
        val bank = Bank()
        val source = Source(bank)
        source.replaced[paths.last()] = bank.bytes.getValue(ids.last()).copyOf().also { it[0] = (it[0] + 1).toByte() }
        val renderer = renderer(bank, source)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.FAILED, renderer.render(payload, sink) { false })
        assertEquals(paths, source.opened)
        assertNothingWritten(sink, source, renderer)
    }

    @Test fun aShortOrLongClipWritesNothing() {
        for (delta in listOf(-2, -1, 1, 2)) {
            val bank = Bank()
            val source = Source(bank)
            val data = bank.bytes.getValue(ids[1])
            source.replaced[paths[1]] = if (delta < 0) data.copyOf(data.size + delta) else data + ByteArray(delta) { 7 }
            val renderer = renderer(bank, source)
            val sink = ReplyPcmSink()
            assertEquals("delta $delta", RenderStatus.FAILED, renderer.render(payload, sink) { false })
            assertEquals(paths.take(2), source.opened)
            assertNothingWritten(sink, source, renderer)
        }
    }

    @Test fun aMissingAssetIsUnsupportedAndWritesNothing() {
        for (notFound in listOf(false, true)) {
            val bank = Bank()
            val source = Source(bank)
            if (notFound) source.notFound += paths[2] else source.missing += paths[2]
            val renderer = renderer(bank, source)
            val sink = ReplyPcmSink()
            assertEquals(RenderStatus.UNSUPPORTED, renderer.render(payload, sink) { false })
            assertEquals(paths.take(3), source.opened)
            assertNothingWritten(sink, source, renderer)
        }
    }

    @Test fun aReadFailureWritesNothing() {
        val bank = Bank(big = mapOf("timer-propose" to 10_000))
        val source = Source(bank)
        source.failReadAfter = 8_192
        val renderer = renderer(bank, source)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.FAILED, renderer.render(payload, sink) { false })
        assertNothingWritten(sink, source, renderer)
    }

    @Test fun anIdOutsideTheRegistryOpensNothing() {
        val bank = Bank()
        val source = Source(bank)
        val renderer = renderer(bank, source, bank.clips - "confirm-screen")
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.UNSUPPORTED, renderer.render(payload, sink) { false })
        assertTrue(source.opened.isEmpty())
        assertNothingWritten(sink, source, renderer)
    }

    @Test fun theBackendOpensOnlyWithTheExactReviewedIdSet() {
        val bank = Bank()
        val source = Source(bank)
        assertNull(PhraseBankBackend(source) { bank.clips - "exactly" }.open())
        val extra = bank.clips + ("minute-00" to ReplyClip("minute-00", "0".repeat(64), 1))
        assertNull(PhraseBankBackend(source) { extra }.open())
        val renderer = requireNotNull(PhraseBankBackend(source) { bank.clips }.open())
        assertEquals(PcmFormat.REPLY, renderer.format)
        assertTrue(source.opened.isEmpty())
        renderer.release()
    }

    @Test fun aCancellationBeforeOrDuringTheReadsWritesNothing() {
        val bank = Bank()
        val before = Source(bank)
        val first = renderer(bank, before)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.CANCELLED, first.render(payload, sink) { true })
        assertTrue(before.opened.isEmpty())
        assertNothingWritten(sink, before, first)

        val during = Source(bank)
        val second = renderer(bank, during)
        val other = ReplyPcmSink()
        // The flag turns true while the second clip is open: its first chunk read sees it.
        assertEquals(RenderStatus.CANCELLED, second.render(payload, other) { during.opened.size >= 2 })
        assertEquals(paths.take(2), during.opened)
        assertNothingWritten(other, during, second)

        val atEnd = Source(bank)
        val third = renderer(bank, atEnd)
        val last = ReplyPcmSink()
        // Only the final check before the sink write sees the cancellation: all four clips were read and closed.
        assertEquals(RenderStatus.CANCELLED, third.render(payload, last) { atEnd.closed == 4 })
        assertEquals(paths, atEnd.opened)
        assertNothingWritten(last, atEnd, third)
    }

    @Test fun anUnconfirmedCloseFailsTheRenderAndTheRelease() {
        val bank = Bank()
        val source = Source(bank)
        source.closeFails = true
        val renderer = renderer(bank, source)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.FAILED, renderer.render(payload, sink) { false })
        assertEquals(paths.take(1), source.opened)
        assertNull(samples(sink))
        assertThrows(IllegalStateException::class.java) { renderer.release() }
    }

    @Test fun anEndlessAssetIsReadOnlyToItsLengthPlusOneByte() {
        val bank = Bank()
        val source = Source(bank)
        source.endless += paths[0]
        val renderer = renderer(bank, source)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.FAILED, renderer.render(payload, sink) { false })
        assertEquals(bank.clips.getValue(ids[0]).bytes + 1, source.bytesRead)
        assertNothingWritten(sink, source, renderer)
    }

    @Test fun readsUseBoundedChunks() {
        val bank = Bank(big = mapOf("timer-propose" to 10_000))
        val source = Source(bank)
        val renderer = renderer(bank, source)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.RENDERED, renderer.render(payload, sink) { false })
        assertEquals(ReplyClipReader.READ_BYTES, source.maxRequest)
        assertArrayEquals(bank.expected(ids), samples(sink))
        renderer.release()
    }

    @Test fun aStreamWithoutProgressFailsInsteadOfLooping() {
        val bank = Bank()
        val source = Source(bank)
        source.zeroReads = true
        val renderer = renderer(bank, source)
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.FAILED, renderer.render(payload, sink) { false })
        assertNothingWritten(sink, source, renderer)
    }

    @Test fun aSinkThatCannotHoldTheReplyRefusesItWhole() {
        val bank = Bank()
        val source = Source(bank)
        val renderer = renderer(bank, source)
        val sink = ReplyPcmSink(capacity = 10)
        assertEquals(RenderStatus.FAILED, renderer.render(payload, sink) { false })
        assertNull(samples(sink))
        renderer.release()
    }

    @Test fun aReleasedRendererRendersNothing() {
        val bank = Bank()
        val source = Source(bank)
        val renderer = renderer(bank, source)
        renderer.release()
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.FAILED, renderer.render(payload, sink) { false })
        assertTrue(source.opened.isEmpty())
        assertNull(samples(sink))
    }

    @Test fun everyFixturePayloadRendersItsExactClips() {
        val bank = Bank()
        val samples = listOf(
            ReplyPayload.CurrentTime(0, 0), ReplyPayload.CurrentTime(23, 59), ReplyPayload.TimerRemaining(600),
            ReplyPayload.TimerStarted(60), ReplyPayload.TimerEnded(TimerEnd.STOPPED), ReplyPayload.RepeatCommand
        )
        for (p in samples) {
            val source = Source(bank)
            val renderer = renderer(bank, source)
            val sink = ReplyPcmSink()
            assertEquals(RenderStatus.RENDERED, renderer.render(p, sink) { false })
            val expectedIds = ReplyBank.ids(p)!!
            assertEquals(expectedIds.map { "reply-bank/$it.pcm" }, source.opened)
            assertArrayEquals(bank.expected(expectedIds), samples(sink))
            renderer.release()
        }
    }
}
