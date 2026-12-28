package local.yajarvis.speech.vosk

import local.yajarvis.speech.Decoded
import local.yajarvis.speech.Preparation
import local.yajarvis.speech.SpeechFormat
import local.yajarvis.speech.SpeechInput
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.Transcript

/**
 * One decode owns one model and one recognizer. It attempts to close the recognizer, then the
 * model, on every exit, and reports the result as [SpeechRelease]. After a failed release the
 * instance is blocked: it opens nothing again and reports [SpeechRelease.BLOCKED].
 * Retains no input reference; the chunk copy and collected text are cleared before return.
 */
internal class Decoder(private val engine: Engine) : SpeechRecognizer {
    @Volatile private var blocked = false

    override fun prepare(cancelled: () -> Boolean): Preparation {
        if (blocked) return Preparation.BLOCKED
        val poll = safePoll(cancelled)
        return try {
            if (poll()) throw CancelSignal()
            engine.prepare(poll)
            if (poll()) Preparation.CANCELLED else Preparation.PREPARED
        } catch (e: CancelSignal) {
            Preparation.CANCELLED
        } catch (e: Throwable) {
            Preparation.UNAVAILABLE
        }
    }

    override fun decode(input: SpeechInput, cancelled: () -> Boolean): Decoded {
        if (blocked) return Decoded(Transcript.Unavailable, SpeechRelease.BLOCKED)
        if (!input.isValid) return Decoded(Transcript.InvalidInput, SpeechRelease.CONFIRMED)
        val isCancelled = safePoll(cancelled)
        if (isCancelled()) return Decoded(Transcript.Cancelled, SpeechRelease.CONFIRMED)
        val chunk = ShortArray(minOf(CHUNK, input.count))
        val parts = ArrayList<String>()
        var model: EngineModel? = null
        var recognizer: EngineRecognizer? = null
        fun poll() { if (isCancelled()) throw CancelSignal() }
        var transcript: Transcript = try {
            model = engine.openModel(isCancelled)
            poll()
            recognizer = model.recognizer(SpeechFormat.SAMPLE_RATE.toFloat())
            poll()
            var offset = 0
            while (offset < input.count) {
                val n = minOf(CHUNK, input.count - offset)
                input.samples.copyInto(chunk, 0, offset, offset + n)
                val segment = recognizer.accept(chunk, n)
                poll()
                if (segment) {
                    parts += ResultJson.text(recognizer.result())
                    poll()
                }
                offset += n
            }
            parts += ResultJson.text(recognizer.finalResult())
            poll()
            val text = parts.map(String::trim).filter(String::isNotEmpty).joinToString(" ")
            if (text.isEmpty()) Transcript.NoSpeech else Transcript.Text(text)
        } catch (e: CancelSignal) {
            Transcript.Cancelled
        } catch (e: Throwable) {
            Transcript.Unavailable
        } finally {
            chunk.fill(0)
            parts.clear()
        }
        val released = close(recognizer) and close(model)
        if (!released) {
            blocked = true
            if (transcript is Transcript.Text) transcript = Transcript.Unavailable
            return Decoded(transcript, SpeechRelease.FAILED)
        }
        // A cancel request that arrives during the last native call or the release drops a late result.
        if (transcript !is Transcript.Cancelled && isCancelled()) transcript = Transcript.Cancelled
        return Decoded(transcript, SpeechRelease.CONFIRMED)
    }

    /** Attempts the close. Any throwable means the release is not confirmed. */
    private fun close(resource: AutoCloseable?): Boolean = try {
        resource?.close()
        true
    } catch (e: Throwable) {
        false
    }

    /** A callback that throws counts as a cancel request, so that content is dropped. */
    private fun safePoll(cancelled: () -> Boolean): () -> Boolean = {
        try {
            cancelled()
        } catch (e: Throwable) {
            true
        }
    }

    companion object {
        /** 100 ms at 16 kHz: the upper bound on work between cancellation polls. */
        const val CHUNK = 1_600
    }
}
