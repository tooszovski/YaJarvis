package local.yajarvis.speech.vosk

import java.io.IOException
import local.yajarvis.speech.Decoded
import local.yajarvis.speech.Preparation
import local.yajarvis.speech.SpeechFormat
import local.yajarvis.speech.SpeechInput
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.Transcript
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoderTest {
    private class Fake(
        val segmentAfter: Set<Int> = emptySet(),
        val results: ArrayDeque<String> = ArrayDeque(),
        val final: String = """{"text" : ""}""",
        val failModel: Boolean = false,
        val failRecognizer: Boolean = false,
        val failAcceptAt: Int = -1,
        val acceptCodes: Map<Int, Int> = emptyMap(),
        val recognizerClose: () -> Unit = {},
        val modelClose: () -> Unit = {},
        val prepareFailure: Throwable? = null
    ) : Engine {
        val log = mutableListOf<String>()
        val fed = mutableListOf<Short>()
        val chunks = mutableListOf<ShortArray>()
        var maxChunk = 0

        override fun prepare(cancelled: () -> Boolean) {
            log += "prepare"
            prepareFailure?.let { throw it }
            if (cancelled()) throw CancelSignal()
        }

        override fun openModel(cancelled: () -> Boolean): EngineModel {
            log += "model.open"
            if (failModel) throw IOException("no model")
            return object : EngineModel {
                override fun recognizer(sampleRate: Float): EngineRecognizer {
                    log += "recognizer.open:${sampleRate.toInt()}"
                    if (failRecognizer) throw IOException("no recognizer")
                    return recognizer()
                }
                override fun close() { log += "model.close"; modelClose() }
            }
        }

        private fun recognizer(): EngineRecognizer {
            var calls = 0
            // The native adapter is used here, so the int-code mapping runs inside the decoder.
            return NativeRecognizer(
                acceptWaveform = { samples, count ->
                    if (calls == failAcceptAt) throw IllegalStateException("decode failed")
                    calls++
                    log += "accept"
                    chunks += samples
                    maxChunk = maxOf(maxChunk, count)
                    for (i in 0 until count) fed += samples[i]
                    acceptCodes[calls] ?: if (calls in segmentAfter) 1 else 0
                },
                result = { log += "result"; results.removeFirst() },
                finalResult = { log += "final"; final },
                free = { log += "recognizer.close"; recognizerClose() }
            )
        }

        val opened get() = log.any { it == "model.open" || it.startsWith("recognizer.open") }
    }

    private fun pcm(count: Int, size: Int = count, rate: Int = 16_000, channels: Int = 1) =
        SpeechInput(ShortArray(size) { (it % 2000 + 1).toShort() }, count, rate, channels)

    private val never = { false }
    private fun ok(t: Transcript) = Decoded(t, SpeechRelease.CONFIRMED)

    // Bounds (AC1)

    @Test fun rejectsInvalidCountsAndFormatsWithoutNativeResources() {
        val cases = listOf(
            pcm(0, 10), pcm(-1, 10), pcm(SpeechFormat.MAX_SAMPLES + 1), pcm(11, 10),
            pcm(100, rate = 8_000), pcm(100, rate = 44_100), pcm(100, channels = 2), pcm(100, channels = 0)
        )
        for (input in cases) {
            val fake = Fake()
            assertEquals(input.toString(), ok(Transcript.InvalidInput), Decoder(fake).decode(input, never))
            assertTrue(fake.log.isEmpty())
        }
    }

    @Test fun acceptsSingleSampleAndUpperBound() {
        for (count in listOf(1, SpeechFormat.MAX_SAMPLES)) {
            val fake = Fake()
            val input = pcm(count, count + 5)
            assertEquals(ok(Transcript.NoSpeech), Decoder(fake).decode(input, never))
            assertEquals(input.samples.copyOf(count).toList(), fake.fed)
            assertTrue(fake.maxChunk <= 1_600)
            assertEquals("recognizer.open:16000", fake.log[1])
        }
    }

    @Test fun feedsAllSamplesInBoundedChunksAndRetainsNoInput() {
        val fake = Fake()
        val input = pcm(4_000)
        val before = input.samples.copyOf()
        Decoder(fake).decode(input, never)
        assertEquals(3, fake.log.count { it == "accept" }) // 1,600 + 1,600 + 800
        assertEquals(1_600, fake.maxChunk)
        assertEquals(before.toList(), fake.fed)
        assertArrayEquals("caller buffer must stay unchanged", before, input.samples)
        fake.chunks.forEach {
            assertNotSame(input.samples, it)
            assertTrue("temporary PCM must be cleared", it.all { s -> s == 0.toShort() })
        }
    }

    // Results (AC2)

    @Test fun joinsCompletedSegmentsAndFinalTailInOrder() {
        val fake = Fake(
            segmentAfter = setOf(1, 3),
            results = ArrayDeque(listOf("""{"text" : "включи"}""", """{"text" : "свет"}""")),
            final = """{"text" : "на кухне"}"""
        )
        val result = Decoder(fake).decode(pcm(6_000), never)
        assertEquals(ok(Transcript.Text("включи свет на кухне")), result)
        assertEquals(1, fake.log.count { it == "final" })
        assertEquals(2, fake.log.count { it == "result" })
    }

    @Test fun skipsEmptySegments() {
        val fake = Fake(segmentAfter = setOf(1), results = ArrayDeque(listOf("""{"text":""}""")),
            final = """{"text":"да"}""")
        assertEquals(ok(Transcript.Text("да")), Decoder(fake).decode(pcm(3_200), never))
    }

    @Test fun emptyTextIsNoSpeech() {
        assertEquals(ok(Transcript.NoSpeech), Decoder(Fake(final = """{"text" : "  "}""")).decode(pcm(500), never))
    }

    @Test fun malformedJsonIsUnavailableAndCloses() {
        val fake = Fake(final = """{"text" : "да""")
        assertEquals(ok(Transcript.Unavailable), Decoder(fake).decode(pcm(500), never))
        assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
    }

    // Resources and failures (AC3)

    @Test fun successClosesRecognizerThenModelOnce() {
        val fake = Fake()
        Decoder(fake).decode(pcm(100), never)
        assertEquals(
            listOf("model.open", "recognizer.open:16000", "accept", "final", "recognizer.close", "model.close"),
            fake.log
        )
    }

    @Test fun modelFailureIsUnavailable() {
        val fake = Fake(failModel = true)
        assertEquals(ok(Transcript.Unavailable), Decoder(fake).decode(pcm(100), never))
        assertEquals(listOf("model.open"), fake.log)
    }

    @Test fun nativeLinkFailureIsUnavailable() {
        val engine = object : Engine {
            override fun prepare(cancelled: () -> Boolean) = throw UnsatisfiedLinkError("libvosk")
            override fun openModel(cancelled: () -> Boolean): EngineModel = throw UnsatisfiedLinkError("libvosk")
        }
        assertEquals(ok(Transcript.Unavailable), Decoder(engine).decode(pcm(100), never))
        assertEquals(Preparation.UNAVAILABLE, Decoder(engine).prepare(never))
    }

    @Test fun recognizerFailureClosesModelOnly() {
        val fake = Fake(failRecognizer = true)
        assertEquals(ok(Transcript.Unavailable), Decoder(fake).decode(pcm(100), never))
        assertEquals(listOf("model.open", "recognizer.open:16000", "model.close"), fake.log)
    }

    @Test fun decodeFailureClosesBothInOrder() {
        val fake = Fake(failAcceptAt = 1)
        assertEquals(ok(Transcript.Unavailable), Decoder(fake).decode(pcm(4_000), never))
        assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
        assertEquals(1, fake.log.count { it == "recognizer.close" })
        assertEquals(1, fake.log.count { it == "model.close" })
    }

    // Native -1 and other codes (M3)

    @Test fun nativeAcceptFailureCodeIsUnavailableAndReadsNoResult() {
        for (code in listOf(-1, 2, Int.MIN_VALUE)) {
            val fake = Fake(acceptCodes = mapOf(2 to code), results = ArrayDeque(listOf("""{"text":"нет"}""")))
            assertEquals("code $code", ok(Transcript.Unavailable), Decoder(fake).decode(pcm(4_000), never))
            assertEquals(2, fake.log.count { it == "accept" })
            assertFalse(fake.log.contains("result"))
            assertFalse(fake.log.contains("final"))
            assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
        }
    }

    // Release status (step 1)

    @Test fun recognizerCloseFailureStillClosesModelAndDropsText() {
        val fake = Fake(final = """{"text":"секрет"}""", recognizerClose = { throw IllegalStateException("free") })
        val result = Decoder(fake).decode(pcm(100), never)
        assertEquals(Decoded(Transcript.Unavailable, SpeechRelease.FAILED), result)
        assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
    }

    @Test fun modelCloseFailureIsFailed() {
        val fake = Fake(final = """{"text":"секрет"}""", modelClose = { throw IOException("free") })
        assertEquals(Decoded(Transcript.Unavailable, SpeechRelease.FAILED), Decoder(fake).decode(pcm(100), never))
    }

    @Test fun closeErrorsOfAnyTypeAreFailed() {
        val errors = listOf<() -> Unit>({ throw UnsatisfiedLinkError("free") }, { throw StackOverflowError() })
        for (error in errors) {
            val fake = Fake(recognizerClose = error, modelClose = error)
            assertEquals(Decoded(Transcript.NoSpeech, SpeechRelease.FAILED), Decoder(fake).decode(pcm(100), never))
            assertEquals(1, fake.log.count { it == "model.close" })
        }
    }

    @Test fun cancelledWithFailedReleaseStaysCancelledAndFailed() {
        val fake = Fake(recognizerClose = { throw IllegalStateException("free") })
        var polls = 0
        val result = Decoder(fake).decode(pcm(4_000)) { ++polls >= 4 }
        assertEquals(Decoded(Transcript.Cancelled, SpeechRelease.FAILED), result)
    }

    @Test fun failedReleaseBlocksEveryLaterOperation() {
        val fake = Fake(modelClose = { throw IllegalStateException("free") })
        val decoder = Decoder(fake)
        assertEquals(SpeechRelease.FAILED, decoder.decode(pcm(100), never).release)
        val opensBefore = fake.log.count { it == "model.open" }
        assertEquals(Decoded(Transcript.Unavailable, SpeechRelease.BLOCKED), decoder.decode(pcm(100), never))
        assertEquals(Decoded(Transcript.Unavailable, SpeechRelease.BLOCKED), decoder.decode(pcm(0), never))
        assertEquals(Preparation.BLOCKED, decoder.prepare(never))
        assertEquals(opensBefore, fake.log.count { it == "model.open" })
        assertFalse(fake.log.contains("prepare"))
        assertFalse(SpeechRelease.BLOCKED.confirmed)
        assertFalse(SpeechRelease.FAILED.confirmed)
    }

    @Test(expected = IllegalArgumentException::class)
    fun textWithUnconfirmedReleaseCannotBeBuilt() {
        Decoded(Transcript.Text("да"), SpeechRelease.FAILED)
    }

    @Test fun decodedToStringHidesText() {
        assertEquals("Decoded(Text(length=2), CONFIRMED)", ok(Transcript.Text("да")).toString())
    }

    // Reuse and per-decode lifetime (step 3, step 5)

    @Test fun eachDecodeOwnsAndReleasesItsOwnModel() {
        val fake = Fake(final = """{"text":"да"}""")
        val decoder = Decoder(fake)
        repeat(3) { assertEquals(ok(Transcript.Text("да")), decoder.decode(pcm(100), never)) }
        val cycle = listOf("model.open", "recognizer.open:16000", "accept", "final", "recognizer.close", "model.close")
        assertEquals(cycle + cycle + cycle, fake.log)
    }

    // Cancellation (AC3)

    private fun cancelAt(n: Int): () -> Boolean {
        var calls = 0
        return { ++calls >= n }
    }

    @Test fun cancelBeforeInitOpensNothing() {
        val fake = Fake()
        assertEquals(ok(Transcript.Cancelled), Decoder(fake).decode(pcm(100), { true }))
        assertFalse(fake.opened)
    }

    @Test fun cancelAtEveryPollReturnsCancelledAndCloses() {
        // Segments make result() run, so the polls cover init, chunks, result, final, release and return.
        var polls = 0
        val counting = Fake(segmentAfter = setOf(2), results = ArrayDeque(listOf("""{"text":"раз"}""")),
            final = """{"text":"два"}""")
        assertEquals(ok(Transcript.Text("раз два")), Decoder(counting).decode(pcm(4_000)) { polls++; false })
        assertTrue(polls >= 9)
        for (n in 1..polls) {
            val fake = Fake(segmentAfter = setOf(2), results = ArrayDeque(listOf("""{"text":"раз"}""")),
                final = """{"text":"два"}""")
            assertEquals("poll $n", ok(Transcript.Cancelled), Decoder(fake).decode(pcm(4_000), cancelAt(n)))
            if (fake.log.contains("model.open")) {
                assertEquals("poll $n", "model.close", fake.log.last())
                assertEquals(1, fake.log.count { it == "model.close" })
            }
            if (fake.log.any { it.startsWith("recognizer.open") }) {
                assertEquals(1, fake.log.count { it == "recognizer.close" })
            }
        }
    }

    @Test fun cancelBetweenChunksStopsFeeding() {
        val fake = Fake()
        // Polls: before init, after model, after recognizer, after first accept.
        assertEquals(ok(Transcript.Cancelled), Decoder(fake).decode(pcm(8_000), cancelAt(4)))
        assertEquals(1, fake.log.count { it == "accept" })
        assertFalse(fake.log.contains("final"))
    }

    @Test fun lateCancelDuringReleaseDiscardsTranscript() {
        var cancel = false
        val fake = Fake(final = """{"text":"поздно"}""", recognizerClose = { cancel = true })
        assertEquals(ok(Transcript.Cancelled), Decoder(fake).decode(pcm(100)) { cancel })
        assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
    }

    @Test fun throwingCancelCallbackCountsAsCancel() {
        val fake = Fake(final = """{"text":"да"}""")
        var calls = 0
        val result = Decoder(fake).decode(pcm(100)) { if (++calls == 3) throw IllegalStateException("ui") else false }
        assertEquals(ok(Transcript.Cancelled), result)
        assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
    }

    @Test fun cancelDuringStagingInDecodeOpensNothing() {
        val engine = object : Engine {
            var opened = false
            override fun prepare(cancelled: () -> Boolean) = Unit
            override fun openModel(cancelled: () -> Boolean): EngineModel {
                if (cancelled()) throw CancelSignal()
                opened = true
                throw AssertionError("must not open")
            }
        }
        var polls = 0
        assertEquals(ok(Transcript.Cancelled), Decoder(engine).decode(pcm(100)) { ++polls >= 2 })
        assertFalse(engine.opened)
    }

    // Preparation (step 2)

    @Test fun prepareStagesWithoutOpeningNativeResources() {
        val fake = Fake()
        assertEquals(Preparation.PREPARED, Decoder(fake).prepare(never))
        assertEquals(listOf("prepare"), fake.log)
    }

    @Test fun prepareReportsCancelAndFailure() {
        assertEquals(Preparation.CANCELLED, Decoder(Fake()).prepare { true })
        val fake = Fake()
        assertEquals(Preparation.CANCELLED, Decoder(fake).prepare(cancelAt(2)))
        assertEquals(listOf("prepare"), fake.log)
        assertEquals(Preparation.CANCELLED, Decoder(Fake()).prepare(cancelAt(3)))
        assertEquals(Preparation.UNAVAILABLE, Decoder(Fake(prepareFailure = IOException("disk"))).prepare(never))
        assertEquals(Preparation.CANCELLED, Decoder(Fake()).prepare { throw IllegalStateException("ui") })
    }
}
