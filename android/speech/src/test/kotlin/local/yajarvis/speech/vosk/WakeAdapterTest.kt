package local.yajarvis.speech.vosk

import java.io.File
import java.io.IOException
import java.lang.reflect.Modifier
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.WakeFormat
import local.yajarvis.speech.WakeOpening
import local.yajarvis.speech.WakeOutcome
import local.yajarvis.speech.WakeRefusal
import local.yajarvis.speech.WakeSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WakeAdapterTest {
    private val w = WakeResultJson.WAKE_WORD
    private fun alts(vararg texts: String) =
        """{"alternatives":[${texts.joinToString(",") { """{"confidence":1.0,"text":"$it"}""" }}]}""".toByteArray()

    /** Fake engine. Every call is logged; no native library, no model file, no audio device. */
    private class Fake(
        val verifyFailure: Throwable? = null,
        val openFailure: Throwable? = null,
        val ids: Map<String, Int> = mapOf(
            WakeResultJson.WAKE_WORD to WakePins.WAKE_ID, WakeResultJson.UNKNOWN to WakePins.UNKNOWN_ID
        ),
        val recognizerFailure: Throwable? = null,
        val alternativesFailure: Throwable? = null,
        val codes: ArrayDeque<Int> = ArrayDeque(),
        val results: ArrayDeque<() -> ByteArray?> = ArrayDeque(),
        val acceptFailure: Throwable? = null,
        val recognizerClose: () -> Unit = {},
        val modelClose: () -> Unit = {}
    ) : WakeEngine {
        val log = mutableListOf<String>()
        val words = mutableListOf<ByteArray>()
        val fedArrays = mutableListOf<ShortArray>()
        val returned = mutableListOf<ByteArray>()

        override fun verifiedModel(cancelled: () -> Boolean): File {
            log += "verify"
            verifyFailure?.let { throw it }
            if (cancelled()) throw CancelSignal()
            return File("model")
        }

        override fun openModel(dir: File): WakeModel {
            log += "model.open"
            openFailure?.let { throw it }
            return object : WakeModel {
                override fun findWord(word: ByteArray): Int {
                    words += word.copyOf()
                    val text = String(word, 0, word.size - 1, Charsets.UTF_8)
                    log += "find:" + if (text == WakeResultJson.WAKE_WORD) "wake" else text
                    return ids[text] ?: -1
                }

                override fun wakeRecognizer(): WakeNative {
                    log += "recognizer.open"
                    recognizerFailure?.let { throw it }
                    return native()
                }

                override fun close() { log += "model.close"; modelClose() }
            }
        }

        private fun native() = object : WakeNative {
            override fun setMaxAlternatives(count: Int) {
                log += "alternatives:$count"
                alternativesFailure?.let { throw it }
            }

            override fun acceptWaveform(samples: ShortArray, count: Int): Int {
                log += "accept:$count"
                fedArrays += samples
                acceptFailure?.let { throw it }
                return codes.removeFirstOrNull() ?: 0
            }

            override fun resultBytes(limit: Int): ByteArray? {
                log += "result:$limit"
                return results.removeFirst()().also { if (it != null) returned += it }
            }

            override fun close() { log += "recognizer.close"; recognizerClose() }
        }

        val nativeCalls get() = log.count { it.startsWith("accept") || it.startsWith("result") }
    }

    private fun results(vararg result: () -> ByteArray?): ArrayDeque<() -> ByteArray?> = ArrayDeque(result.toList())

    private val never = { false }
    private val openLog = listOf("verify", "model.open", "find:wake", "find:[unk]", "recognizer.open", "alternatives:2")
    private val pcm = ShortArray(WakeFormat.MAX_CHUNK) { (it % 300).toShort() }

    private fun ready(fake: Fake, adapter: WakeAdapter = WakeAdapter(fake)): WakeSession {
        val opening = adapter.open(never)
        assertTrue("$opening", opening is WakeOpening.Ready)
        return (opening as WakeOpening.Ready).session
    }

    private fun refused(reason: WakeRefusal, release: SpeechRelease = SpeechRelease.CONFIRMED) =
        WakeOpening.Refused(reason, release)

    // Open sequence

    @Test fun opensInTheCheckedOrderWithTheExactWordsAndTwoAlternatives() {
        val fake = Fake()
        ready(fake)
        assertEquals(openLog, fake.log)
        assertEquals("d0b4d0b6d0b0d180d0b2d0b8d18100", fake.words[0].joinToString("") { "%02x".format(it) })
        assertArrayEquals("[unk]".toByteArray(Charsets.US_ASCII) + 0.toByte(), fake.words[1])
    }

    @Test fun wrongWakeOrUnknownIdOpensNoRecognizerAndClosesTheModel() {
        val wrong = listOf(-1, 0, WakePins.WAKE_ID - 1, WakePins.WAKE_ID + 1, WakePins.UNKNOWN_ID, Int.MIN_VALUE)
        for (id in wrong) {
            val fake = Fake(ids = mapOf(w to id, WakeResultJson.UNKNOWN to WakePins.UNKNOWN_ID))
            assertEquals("wake id $id", refused(WakeRefusal.UNAVAILABLE), WakeAdapter(fake).open(never))
            assertEquals(listOf("verify", "model.open", "find:wake", "model.close"), fake.log)
        }
        for (id in wrong.map { if (it == WakePins.UNKNOWN_ID) WakePins.WAKE_ID else it }) {
            val fake = Fake(ids = mapOf(w to WakePins.WAKE_ID, WakeResultJson.UNKNOWN to id))
            assertEquals("unk id $id", refused(WakeRefusal.UNAVAILABLE), WakeAdapter(fake).open(never))
            assertEquals(listOf("verify", "model.open", "find:wake", "find:[unk]", "model.close"), fake.log)
        }
    }

    @Test fun modelCheckFailureOpensNothing() {
        for (error in listOf(IOException("pins"), IllegalStateException("x"), OutOfMemoryError())) {
            val fake = Fake(verifyFailure = error)
            assertEquals(refused(WakeRefusal.UNAVAILABLE), WakeAdapter(fake).open(never))
            assertEquals(listOf("verify"), fake.log)
        }
    }

    @Test fun missingNativeExportOrLibraryOpensNothing() {
        for (error in listOf(UnsatisfiedLinkError("vosk_model_find_word"), IOException("encoding"))) {
            val fake = Fake(openFailure = error)
            assertEquals(refused(WakeRefusal.UNAVAILABLE), WakeAdapter(fake).open(never))
            assertEquals(listOf("verify", "model.open"), fake.log)
        }
    }

    @Test fun recognizerFailureClosesTheModelOnly() {
        val fake = Fake(recognizerFailure = IOException("Failed to create a recognizer"))
        assertEquals(refused(WakeRefusal.UNAVAILABLE), WakeAdapter(fake).open(never))
        assertEquals(openLog.dropLast(1) + "model.close", fake.log)
    }

    @Test fun alternativesFailureClosesRecognizerThenModel() {
        val fake = Fake(alternativesFailure = IllegalStateException("native"))
        assertEquals(refused(WakeRefusal.UNAVAILABLE), WakeAdapter(fake).open(never))
        assertEquals(openLog + listOf("recognizer.close", "model.close"), fake.log)
    }

    // Cancellation

    @Test fun cancelAtEveryPollIsCancelledAndClosesWhatWasOpened() {
        var polls = 0
        WakeAdapter(Fake()).open { polls++; false }.let { (it as WakeOpening.Ready).session.release() }
        // Before the model check, inside it, then after the check, the model, the IDs and the recognizer.
        assertTrue("polls $polls", polls >= 6)
        for (n in 1..polls) {
            val fake = Fake()
            var calls = 0
            val opening = WakeAdapter(fake).open { ++calls >= n }
            assertEquals("poll $n", refused(WakeRefusal.CANCELLED), opening)
            assertEquals("poll $n", fake.log.count { it == "recognizer.open" }, fake.log.count { it == "recognizer.close" })
            assertEquals("poll $n", fake.log.count { it == "model.open" }, fake.log.count { it == "model.close" })
            if (fake.log.contains("model.open")) assertEquals("poll $n", "model.close", fake.log.last())
            assertEquals(0, fake.nativeCalls)
        }
    }

    @Test fun throwingCancelCallbackCountsAsCancel() {
        for ((poll, expected) in listOf(3 to listOf("verify"), 4 to listOf("verify", "model.open", "model.close"))) {
            val fake = Fake()
            var calls = 0
            val opening = WakeAdapter(fake).open { if (++calls == poll) throw IllegalStateException("ui") else false }
            assertEquals(refused(WakeRefusal.CANCELLED), opening)
            assertEquals("poll $poll", expected, fake.log)
        }
    }

    @Test fun cancelBeforeOpenTouchesNothing() {
        val fake = Fake()
        assertEquals(refused(WakeRefusal.CANCELLED), WakeAdapter(fake).open { true })
        assertTrue(fake.log.isEmpty())
    }

    // Session results

    @Test fun incompleteSegmentsReadNoResult() {
        val fake = Fake(codes = ArrayDeque(listOf(0, 0, 0)))
        val session = ready(fake)
        repeat(3) { assertEquals(WakeOutcome.NO_MATCH, session.accept(pcm, 1_024)) }
        assertFalse(fake.log.any { it.startsWith("result") })
    }

    @Test fun completedWakeSegmentFinishesTheSession() {
        val fake = Fake(codes = ArrayDeque(listOf(0, 1)), results = results({ alts(w) }))
        val session = ready(fake)
        assertEquals(WakeOutcome.NO_MATCH, session.accept(pcm, 512))
        assertEquals(WakeOutcome.WAKE, session.accept(pcm, 512))
        assertEquals(1, fake.log.count { it == "result:${WakeResultJson.MAX_BYTES}" })
        val calls = fake.nativeCalls
        assertEquals(WakeOutcome.FAILURE, session.accept(pcm, 512))
        assertEquals("no native call after WAKE", calls, fake.nativeCalls)
        assertEquals(SpeechRelease.CONFIRMED, session.release())
        assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
    }

    @Test fun noMatchSegmentContinues() {
        val fake = Fake(
            codes = ArrayDeque(listOf(1, 1, 1)),
            results = results({ alts(WakeResultJson.UNKNOWN) }, { """{"text": ""}""".toByteArray() }, { alts(w) })
        )
        val session = ready(fake)
        assertEquals(WakeOutcome.NO_MATCH, session.accept(pcm, 100))
        assertEquals(WakeOutcome.NO_MATCH, session.accept(pcm, 100))
        assertEquals(WakeOutcome.WAKE, session.accept(pcm, 100))
    }

    @Test fun badResultsAreFailureAndFinish() {
        val cases = listOf<() -> ByteArray?>(
            { null },
            { throw OversizedResult() },
            { throw IllegalStateException("native") },
            { "{\"text\":".toByteArray() },
            { alts("привет") },
            { alts(w, w, w) }
        )
        for ((index, result) in cases.withIndex()) {
            val fake = Fake(codes = ArrayDeque(listOf(1, 0)), results = results(result))
            val session = ready(fake)
            assertEquals("case $index", WakeOutcome.FAILURE, session.accept(pcm, 100))
            val calls = fake.nativeCalls
            assertEquals(WakeOutcome.FAILURE, session.accept(pcm, 100))
            assertEquals(calls, fake.nativeCalls)
            assertEquals(SpeechRelease.CONFIRMED, session.release())
        }
    }

    @Test fun nativeFailureCodesReadNoResult() {
        for (code in listOf(-1, 2, -2, Int.MAX_VALUE, Int.MIN_VALUE)) {
            val fake = Fake(codes = ArrayDeque(listOf(code)), results = results({ alts(w) }))
            val session = ready(fake)
            assertEquals("code $code", WakeOutcome.FAILURE, session.accept(pcm, 100))
            assertFalse(fake.log.any { it.startsWith("result") })
        }
        val fake = Fake(acceptFailure = IllegalStateException("native"))
        assertEquals(WakeOutcome.FAILURE, ready(fake).accept(pcm, 100))
    }

    @Test fun invalidChunksAreFailureWithoutANativeCall() {
        for ((samples, count) in listOf(pcm to 0, pcm to -1, pcm to 1_025, ShortArray(10) to 11, ShortArray(0) to 1)) {
            val fake = Fake()
            val session = ready(fake)
            assertEquals("count $count", WakeOutcome.FAILURE, session.accept(samples, count))
            assertEquals(0, fake.nativeCalls)
            assertEquals(WakeOutcome.FAILURE, session.accept(pcm, 10))
            assertEquals(0, fake.nativeCalls)
        }
        val fake = Fake()
        val session = ready(fake)
        assertEquals(WakeOutcome.NO_MATCH, session.accept(pcm, 1))
        assertEquals(WakeOutcome.NO_MATCH, session.accept(pcm, WakeFormat.MAX_CHUNK))
        assertEquals(listOf("accept:1", "accept:1024"), fake.log.filter { it.startsWith("accept") })
    }

    @Test fun samplesAreBorrowedUnchangedAndResultBytesAreCleared() {
        val fake = Fake(codes = ArrayDeque(listOf(1)), results = results({ alts(w) }))
        val session = ready(fake)
        val before = pcm.copyOf()
        assertEquals(WakeOutcome.WAKE, session.accept(pcm, 700))
        assertSame(pcm, fake.fedArrays.single())
        assertArrayEquals(before, pcm)
        assertTrue("copied result bytes must be cleared", fake.returned.single().all { it == 0.toByte() })
    }

    // Release

    @Test fun releaseIsIdempotentAndBlocksLaterAccept() {
        val fake = Fake()
        val session = ready(fake)
        assertEquals(SpeechRelease.CONFIRMED, session.release())
        assertEquals(SpeechRelease.CONFIRMED, session.release())
        assertEquals(1, fake.log.count { it == "recognizer.close" })
        assertEquals(1, fake.log.count { it == "model.close" })
        assertEquals(WakeOutcome.FAILURE, session.accept(pcm, 10))
        assertEquals(0, fake.nativeCalls)
        assertFalse(fake.log.any { it.contains("final") || it.contains("partial") })
    }

    @Test fun sessionCloseFailureStillClosesTheModelAndBlocks() {
        for (failing in listOf("recognizer", "model")) {
            val fake = Fake(
                recognizerClose = { if (failing == "recognizer") throw IllegalStateException("free") },
                modelClose = { if (failing == "model") throw UnsatisfiedLinkError("free") }
            )
            val adapter = WakeAdapter(fake)
            val session = ready(fake, adapter)
            assertEquals(failing, SpeechRelease.FAILED, session.release())
            assertEquals(SpeechRelease.FAILED, session.release())
            assertEquals(listOf("recognizer.close", "model.close"), fake.log.takeLast(2))
            val before = fake.log.size
            assertEquals(refused(WakeRefusal.UNAVAILABLE, SpeechRelease.BLOCKED), adapter.open(never))
            assertEquals(refused(WakeRefusal.UNAVAILABLE, SpeechRelease.BLOCKED), adapter.open { true })
            assertEquals("blocked opens nothing", before, fake.log.size)
        }
    }

    @Test fun openPathCloseFailureIsFailedAndBlocks() {
        val fake = Fake(alternativesFailure = IllegalStateException("x"), recognizerClose = { throw IllegalStateException("free") })
        val adapter = WakeAdapter(fake)
        assertEquals(refused(WakeRefusal.UNAVAILABLE, SpeechRelease.FAILED), adapter.open(never))
        assertEquals("model.close", fake.log.last())
        assertEquals(refused(WakeRefusal.UNAVAILABLE, SpeechRelease.BLOCKED), adapter.open(never))
        val cancelled = Fake(modelClose = { throw IllegalStateException("free") })
        var calls = 0
        assertEquals(refused(WakeRefusal.CANCELLED, SpeechRelease.FAILED), WakeAdapter(cancelled).open { ++calls >= 4 })
    }

    @Test fun oneSessionAtATime() {
        val fake = Fake()
        val adapter = WakeAdapter(fake)
        val first = ready(fake, adapter)
        val logSize = fake.log.size
        assertEquals(refused(WakeRefusal.UNAVAILABLE), adapter.open(never))
        assertEquals(logSize, fake.log.size)
        first.release()
        ready(fake, adapter).release()
        assertEquals(2, fake.log.count { it == "recognizer.open" })
    }

    // Shape of the boundary

    @Test fun nativeSeamHasNoPartialFinalOrGrammarCall() {
        val methods = WakeNative::class.java.declaredMethods.filter { !it.isSynthetic }.map { it.name }.toSet()
        assertEquals(setOf("setMaxAlternatives", "acceptWaveform", "resultBytes"), methods)
        val model = WakeModel::class.java.declaredMethods.filter { !it.isSynthetic }.map { it.name }.toSet()
        assertEquals(setOf("findWord", "wakeRecognizer"), model)
        assertEquals(Int::class.javaPrimitiveType, WakeNative::class.java.getMethod(
            "acceptWaveform", ShortArray::class.java, Int::class.javaPrimitiveType).returnType)
    }

    @Test fun outcomesAndOpeningsCarryNoText() {
        assertEquals(listOf("NO_MATCH", "WAKE", "FAILURE"), WakeOutcome.values().map { it.name })
        assertEquals("Refused(reason=UNAVAILABLE, release=CONFIRMED)", refused(WakeRefusal.UNAVAILABLE).toString())
        val opening = WakeAdapter(Fake()).open(never)
        assertEquals("Ready", opening.toString())
        assertEquals("WakeSession", (opening as WakeOpening.Ready).session.toString())
        for (type in listOf(WakeOpening.Ready::class.java, WakeOpening.Refused::class.java)) {
            assertFalse(type.declaredFields.any { !Modifier.isStatic(it.modifiers) && it.type == String::class.java })
        }
    }

    @Test fun neverThrowsForAnyEngineError() {
        val errors = listOf(StackOverflowError(), RuntimeException(), UnsatisfiedLinkError())
        for (error in errors) {
            try {
                WakeAdapter(Fake(verifyFailure = error)).open(never)
                WakeAdapter(Fake(openFailure = error)).open(never)
                WakeAdapter(Fake(recognizerFailure = error)).open(never)
                ready(Fake(acceptFailure = error)).accept(pcm, 1)
            } catch (e: Throwable) {
                fail("threw $e")
            }
        }
    }
}
