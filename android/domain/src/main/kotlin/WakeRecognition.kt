package local.yajarvis.speech

/**
 * Bounded local wake recognition: one fixed word, no transcript. This is the port only. The runner
 * that owns the microphone, the shared gate, the deadline, the evidence and the release policy is
 * a separate integration.
 *
 * Input: signed PCM16, 16 kHz, mono, borrowed chunks of 1..[MAX_CHUNK] samples. The caller owns
 * and clears each chunk after [WakeSession.accept] returns. The port keeps no PCM reference.
 */
object WakeFormat {
    const val SAMPLE_RATE = 16_000
    const val CHANNELS = 1
    const val MAX_CHUNK = 1_024
}

/**
 * Result of one [WakeSession.accept] call. No value holds text: a recognized word never leaves the
 * adapter.
 */
enum class WakeOutcome {
    /** No completed segment, or a completed segment that is not exactly the wake word. Continue. */
    NO_MATCH,

    /**
     * A completed segment in which every hypothesis is exactly the one wake word. The session is
     * finished. This is a candidate only: the runner accepts it only after a confirmed release and
     * a check that its own generation, deadline and stop conditions are still valid.
     */
    WAKE,

    /**
     * A native failure, invalid input, or a malformed, unexpected or oversized result. The session
     * is finished. Release it.
     */
    FAILURE
}

/** Why [WakeRecognition.open] returned no session. */
enum class WakeRefusal {
    /** A cancel request was seen before the session was returned. */
    CANCELLED,

    /**
     * The model, the native library, an exact native export, an exact word ID or the constrained
     * recognizer was not available or did not match the pins. Also returned while a session is open.
     */
    UNAVAILABLE
}

sealed interface WakeOpening {
    /** The constrained recognizer is open. The caller must call [WakeSession.release] exactly once on every path. */
    class Ready(val session: WakeSession) : WakeOpening {
        override fun toString() = "Ready"
    }

    /**
     * Nothing stays open. If [release] is not [SpeechRelease.CONFIRMED], close the process-wide gate
     * and start no other audio operation until process exit.
     */
    data class Refused(val reason: WakeRefusal, val release: SpeechRelease) : WakeOpening
}

/** One open constrained recognizer. Use it from the worker that opened it, one call at a time. */
interface WakeSession {
    /**
     * Blocking. Feeds the first [count] samples of [samples] to the recognizer. Reads a result only
     * for a completed segment; never reads a partial or a final result. Never throws.
     * After [WakeOutcome.WAKE], [WakeOutcome.FAILURE] or [release], it returns [WakeOutcome.FAILURE]
     * and makes no native call.
     */
    fun accept(samples: ShortArray, count: Int): WakeOutcome

    /**
     * Blocking. Attempts to free the recognizer, then the model, also when the first attempt fails.
     * Reads no result. Idempotent: a second call returns the first result and frees nothing.
     * Waits for an [accept] in progress, so do not call it from a watchdog. Never throws.
     */
    fun release(): SpeechRelease
}

interface WakeRecognition {
    /**
     * Blocking; call it on the audio worker before the microphone opens. It opens no microphone.
     * Checks the staged model against the pins (full hash), loads the native library, checks the
     * exact native exports and the exact word IDs, then creates the one constrained recognizer.
     * [cancelled] is polled between steps and during the model check; a native call in progress
     * is not interrupted. A callback that throws counts as a cancel request. Never throws.
     * At most one session is open per instance. After a failed release every later call returns
     * [WakeOpening.Refused] with [SpeechRelease.BLOCKED] and opens nothing.
     */
    fun open(cancelled: () -> Boolean): WakeOpening
}
