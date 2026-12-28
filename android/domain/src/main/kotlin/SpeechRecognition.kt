package local.yajarvis.speech

/** Accepted input: signed PCM16, 16 kHz, mono, 1..80,000 samples (at most five seconds). */
object SpeechFormat {
    const val SAMPLE_RATE = 16_000
    const val CHANNELS = 1
    const val MAX_SAMPLES = 80_000
}

/**
 * Borrowed PCM16 input. The caller owns [samples]: keep them unchanged until decode returns,
 * then clear them. Only the first [count] samples are read.
 */
class SpeechInput(
    val samples: ShortArray,
    val count: Int,
    val sampleRate: Int,
    val channels: Int
) {
    val isValid: Boolean
        get() = sampleRate == SpeechFormat.SAMPLE_RATE &&
            channels == SpeechFormat.CHANNELS &&
            count in 1..SpeechFormat.MAX_SAMPLES &&
            count <= samples.size

    override fun toString() = "SpeechInput(count=$count, sampleRate=$sampleRate, channels=$channels)"
}

sealed interface Transcript {
    /** Final recognized text. [toString] hides the text so that it cannot reach logs by accident. */
    class Text(val value: String) : Transcript {
        init { require(value.isNotBlank()) }
        override fun equals(other: Any?) = other is Text && other.value == value
        override fun hashCode() = value.hashCode()
        override fun toString() = "Text(length=${value.length})"
    }
    data object NoSpeech : Transcript
    data object InvalidInput : Transcript
    data object Cancelled : Transcript
    data object Unavailable : Transcript
}

/** Outcome of releasing the native resources of one call. */
enum class SpeechRelease {
    /** Every native resource that the call opened was released, or the call opened none. */
    CONFIRMED,

    /** A release attempt failed in this call. The native state is unknown. */
    FAILED,

    /** The call opened nothing because an earlier release failed. The native state is still unknown. */
    BLOCKED;

    /** False means: close the process-wide gate and start no other audio operation until process exit. */
    val confirmed: Boolean get() = this == CONFIRMED
}

/** Result of one decode. A failed or blocked release never carries recognized text. */
class Decoded(val transcript: Transcript, val release: SpeechRelease) {
    init { require(release.confirmed || transcript !is Transcript.Text) }
    override fun equals(other: Any?) = other is Decoded && other.transcript == transcript && other.release == release
    override fun hashCode() = 31 * transcript.hashCode() + release.hashCode()
    override fun toString() = "Decoded($transcript, $release)"
}

/** Result of model preparation. Preparation opens no microphone, audio focus or native model. */
enum class Preparation {
    /** Model files are staged and checked. Native loading is not proven by this result. */
    PREPARED,
    CANCELLED,
    UNAVAILABLE,

    /** An earlier release failed. Nothing was done. */
    BLOCKED
}

interface SpeechRecognizer {
    /**
     * Blocking. Stages the packaged model files if needed. [cancelled] is polled during the copy.
     * Call it on the same worker as [decode], before capture. It never throws.
     */
    fun prepare(cancelled: () -> Boolean): Preparation

    /**
     * Blocking offline decode. Call it on a worker thread, one call at a time per instance.
     * [cancelled] is polled cooperatively; a native call in progress is not interrupted.
     * Returns only after every release attempt. It never throws.
     */
    fun decode(input: SpeechInput, cancelled: () -> Boolean): Decoded
}
