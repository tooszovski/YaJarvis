package local.yajarvis.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bounded PCM contract of a local reply (YJ-138). The limits are proposed design limits, not measured platform
 * values.
 */
class ReplyAudioTest {
    @Test fun formatAndLimitsAreFixed() {
        assertEquals(PcmFormat(24_000, 1, 16), PcmFormat.REPLY)
        assertEquals(12_000, ReplyAudio.MAX_MILLIS)
        assertEquals(288_000, ReplyAudio.MAX_SAMPLES)
        assertEquals(576_000, ReplyAudio.MAX_BYTES)
        assertEquals(2_400, ReplyAudio.CHUNK_SAMPLES)
        // A full reply is exactly 120 player chunks; no chunk is larger than 100 ms.
        assertEquals(0, ReplyAudio.MAX_SAMPLES % ReplyAudio.CHUNK_SAMPLES)
        assertEquals(120, ReplyAudio.MAX_SAMPLES / ReplyAudio.CHUNK_SAMPLES)
    }

    @Test fun durationRoundsUp() {
        assertEquals(0L, ReplyAudio.millis(0))
        assertEquals(1L, ReplyAudio.millis(1))
        assertEquals(1L, ReplyAudio.millis(24))
        assertEquals(2L, ReplyAudio.millis(25))
        assertEquals(100L, ReplyAudio.millis(ReplyAudio.CHUNK_SAMPLES))
        assertEquals(12_000L, ReplyAudio.millis(ReplyAudio.MAX_SAMPLES))
    }

    @Test fun sinkAcceptsExactlyTheLimit() {
        val sink = ReplyPcmSink()
        assertTrue(sink.write(replyTone(ReplyAudio.MAX_SAMPLES - 1)))
        assertTrue(sink.write(replyTone(1)))
        sink.seal()
        assertEquals(ReplyAudio.MAX_SAMPLES, sink.frames())
    }

    /** No truncation: a write that does not fit is refused whole, and the reply stays refused. */
    @Test fun overflowRefusesTheWholeReply() {
        val sink = ReplyPcmSink(10)
        assertTrue(sink.write(replyTone(6)))
        assertFalse(sink.write(replyTone(5)))
        // A smaller write after the refusal is refused too: the reply is already incomplete.
        assertFalse(sink.write(replyTone(1)))
        sink.seal()
        assertNull(sink.frames())
        val single = ReplyPcmSink(10)
        assertFalse(single.write(replyTone(11)))
        single.seal()
        assertNull(single.frames())
    }

    @Test fun invalidRangesRefuseTheReply() {
        val cases = mapOf<String, (ReplyPcmSink) -> Boolean>(
            "negative offset" to { sink: ReplyPcmSink -> sink.write(replyTone(10), -1, 2) },
            "negative count" to { sink: ReplyPcmSink -> sink.write(replyTone(10), 0, -1) },
            "past the end" to { sink: ReplyPcmSink -> sink.write(replyTone(10), 5, 6) },
            "offset past the end" to { sink: ReplyPcmSink -> sink.write(replyTone(10), 11, 0) }
        )
        for ((case, write) in cases) {
            val sink = ReplyPcmSink(100)
            assertTrue(case, sink.write(replyTone(3)))
            assertFalse(case, write(sink))
            assertFalse(case, sink.write(replyTone(3)))
            sink.seal()
            assertNull(case, sink.frames())
        }
    }

    @Test fun offsetAndCountCopyOnlyTheRange() {
        val sink = ReplyPcmSink(10)
        val source = shortArrayOf(9, 1, 2, 3, 9)
        assertTrue(sink.write(source, 1, 3))
        sink.seal()
        assertEquals(3, sink.frames())
        val out = ShortArray(3)
        sink.copy(out, 0, 3)
        assertEquals(listOf<Short>(1, 2, 3), out.toList())
    }

    @Test fun emptyOrSilentPcmIsNoReply() {
        val empty = ReplyPcmSink()
        empty.seal()
        assertNull(empty.frames())
        val silent = ReplyPcmSink()
        assertTrue(silent.write(ShortArray(4_800)))
        silent.seal()
        assertNull(silent.frames())
    }

    @Test fun framesNeedASealedSink() {
        val sink = ReplyPcmSink()
        assertTrue(sink.write(replyTone(10)))
        assertNull(sink.frames())
        sink.seal()
        assertEquals(10, sink.frames())
    }

    /** A source that keeps the sink cannot add PCM after the render call returned. */
    @Test fun sealedSinkRefusesLateWrites() {
        val sink = ReplyPcmSink()
        assertTrue(sink.write(replyTone(10)))
        sink.seal()
        assertFalse(sink.write(replyTone(10)))
        assertEquals(10, sink.frames())
    }

    @Test fun clearZeroFillsAndSeals() {
        val sink = ReplyPcmSink()
        assertTrue(sink.write(replyTone(ReplyAudio.MAX_SAMPLES)))
        assertFalse(sink.zeroed())
        sink.clear()
        assertTrue(sink.zeroed())
        assertNull(sink.frames())
        assertFalse(sink.write(replyTone(1)))
    }

    @Test fun capacityIsBounded() {
        for (capacity in listOf(0, -1, ReplyAudio.MAX_SAMPLES + 1)) {
            assertTrue("$capacity", runCatching { ReplyPcmSink(capacity) }.isFailure)
        }
    }

    @Test fun diagnosticTextHoldsNoContent() {
        val sink = ReplyPcmSink()
        sink.write(replyTone(10))
        assertEquals("ReplyPcmSink", sink.toString())
        val completion = ReplyAudioCompletion(7, 3, ReplyAudioResult.COMPLETED, true)
        assertEquals("ReplyAudioCompletion(id=7, generation=3, COMPLETED, released=true)", completion.toString())
        assertEquals(ReplyEnd.COMPLETED, completion.end)
    }

    @Test fun everyResultMapsToOneLoopEnd() {
        val expected = mapOf(
            ReplyAudioResult.COMPLETED to ReplyEnd.COMPLETED,
            ReplyAudioResult.BUSY to ReplyEnd.BUSY,
            ReplyAudioResult.STALE to ReplyEnd.STOPPED,
            ReplyAudioResult.STOPPED to ReplyEnd.STOPPED,
            ReplyAudioResult.NO_FOCUS to ReplyEnd.STOPPED,
            ReplyAudioResult.BLOCKED to ReplyEnd.FAILED,
            ReplyAudioResult.UNAVAILABLE to ReplyEnd.FAILED,
            ReplyAudioResult.INVALID to ReplyEnd.FAILED,
            ReplyAudioResult.TIMEOUT to ReplyEnd.FAILED,
            ReplyAudioResult.FAILED to ReplyEnd.FAILED,
            ReplyAudioResult.RELEASE_FAILED to ReplyEnd.FAILED,
            ReplyAudioResult.HUNG to ReplyEnd.FAILED
        )
        assertEquals(ReplyAudioResult.values().toSet(), expected.keys)
        for ((result, end) in expected) assertEquals("$result", end, result.end)
    }

    /** The ports take a closed [ReplyPayload] and PCM only. No port parameter can carry text or an untyped value. */
    @Test fun portsTakeNoText() {
        val ports = listOf(
            ReplyAudioBackend::class.java,
            ReplyRenderer::class.java,
            ReplyPlayerEvents::class.java,
            ReplyPlayer::class.java,
            ReplyAudioDevice::class.java
        )
        for (port in ports) {
            for (method in port.methods) {
                for (type in method.parameterTypes) {
                    val where = "${port.simpleName}.${method.name}"
                    assertFalse(where, CharSequence::class.java.isAssignableFrom(type))
                    assertFalse(where, CharArray::class.java == type)
                    assertFalse(where, ByteArray::class.java == type)
                    assertNotEquals(where, Any::class.java, type)
                }
            }
        }
        val render = ReplyRenderer::class.java.methods.single { it.name == "render" }
        assertEquals(ReplyPayload::class.java, render.parameterTypes.first())
        val write = ReplyPcmSink::class.java.methods.filter { it.name == "write" }
        assertTrue(write.isNotEmpty())
        for (method in write) assertEquals(ShortArray::class.java, method.parameterTypes.first())
    }
}
