package local.yajarvis.speech.vosk

import java.io.IOException

/** Thrown when a cancellation poll returns true. It carries no stack trace and no content. */
internal class CancelSignal : RuntimeException(null, null, false, false)

/** Seam over the native recognizer so that JVM tests run without libvosk. */
internal interface Engine {
    /** Stages the model files only. Polls [cancelled] during the copy and throws [CancelSignal]. */
    @Throws(IOException::class)
    fun prepare(cancelled: () -> Boolean)

    /** Stages the model files if needed, then opens one native model. Polls like [prepare]. */
    @Throws(IOException::class)
    fun openModel(cancelled: () -> Boolean): EngineModel
}

internal interface EngineModel : AutoCloseable {
    @Throws(IOException::class)
    fun recognizer(sampleRate: Float): EngineRecognizer
}

internal interface EngineRecognizer : AutoCloseable {
    /** Returns true when an utterance segment is complete and [result] holds it. Throws on a native failure. */
    fun accept(samples: ShortArray, count: Int): Boolean
    fun result(): String
    fun finalResult(): String
}
