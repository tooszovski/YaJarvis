package local.yajarvis.session

/**
 * The narrow port of the TTS diagnostic. [AudioRunner] calls it only on the shared worker, under the
 * process-wide [ReleaseGate]. The port takes no text: the adapter speaks one fixed synthetic phrase, so
 * no transcript, answer, Rust result or other user or household data can reach the engine.
 *
 * Every call may block or throw. The voice flags describe declared capability only. They are not proof
 * that the voice files exist or that synthesis works without a network.
 */
interface TtsPlatform {
    /**
     * Creates one instance of the default system engine. Returns null if creation failed and the adapter
     * confirmed that no part of the instance remains. Throws if the adapter cannot confirm that; the run then
     * closes the [ReleaseGate] for the process, because a partial instance may still hold an engine connection.
     * The platform may call [TtsCallbacks.initialized] before this call returns, later, more than once or never.
     * The adapter must not start an engine install, a data download or a settings screen.
     */
    fun open(callbacks: TtsCallbacks): TtsEngine?

    /** Requests transient focus with the speech attributes of the engine. Returns null if denied. [lost] may run on any thread. */
    fun focus(lost: () -> Unit): Release?

    /** A monotonic clock in milliseconds. */
    fun now(): Long
}

/** One engine instance. Valid only between a successful [TtsPlatform.open] and [shutdown]. */
interface TtsEngine {
    /** The package of the default engine setting. It is not proof of the process that serves this instance. */
    fun defaultEngine(): String?

    /** The voices that the engine declares. Null if the engine gave no list. Never selects a voice. */
    fun voices(): List<TtsVoice>?

    /**
     * Selects the voice with [name] from the last [voices] result. Returns false without a platform call if
     * [name] occurs more than once in that result. Returns true only for a success status.
     */
    fun select(name: String): Boolean

    /**
     * The voice of this client as `TextToSpeech.getVoice()` describes it, or null. On Android this can be the
     * voice name that this client requested, looked up in a new voice list. It is not proof of the voice that
     * the engine uses for synthesis, and not proof of synthesis without a network.
     */
    fun current(): TtsVoice?

    /**
     * Queues the fixed diagnostic phrase of the adapter once, with a flush of the queue and the ID [utterance].
     * Takes no text. Returns true if the engine queued the request; that is not proof that sound played.
     */
    fun speak(utterance: String): Boolean

    /** Stops the playback of this instance. Throws if the engine does not confirm the stop. */
    fun stop()

    /** Ends this instance and its connection to the engine. */
    fun shutdown()
}

/** Engine callbacks. They may run on any thread, early, late, more than once or never. They only record state. */
interface TtsCallbacks {
    fun initialized(success: Boolean)
    fun utterance(id: String?, event: UtteranceEvent)
}

enum class UtteranceEvent { START, DONE, ERROR, STOPPED }

/** The declared properties of one voice, as the engine reports them. Null means unknown. */
data class TtsVoice(
    val name: String,
    val language: String?,
    val country: String?,
    val networkRequired: Boolean?,
    /** The raw feature keys of the voice. Null if the engine gave none. */
    val features: Set<String>?
)

/**
 * The bounded diagnostic fields of one TTS run. No phrase, no text and no audio.
 * [engine] and [voice] are engine-defined identifiers, filtered by [TtsVoices.label].
 */
data class TtsReport(
    /** The package of the default engine setting, not proof of the serving process. */
    val engine: String? = null,
    /** The size of the declared voice list. Null if the list was not read or not given. */
    val voices: Int? = null,
    val russian: Int = 0,
    /** The eligible voices with a name that occurs once in the list. See [TtsVoices.usable]. */
    val eligible: Int = 0,
    /** The eligible voice that the run chose. */
    val voice: String? = null,
    /**
     * Playback only: `setVoice` returned success, and the client voice that [TtsEngine.current] then described
     * had the chosen name and was eligible. This describes the request of this client, not the voice that the
     * engine uses, and it is not proof of synthesis without a network.
     */
    val confirmed: Boolean = false
) {
    fun summary() = listOfNotNull(
        "default ${engine ?: "-"}",
        "voices ${voices ?: "-"}",
        "ru $russian",
        "eligible $eligible",
        voice?.let { "voice $it" },
        "setVoice ok".takeIf { confirmed }
    ).joinToString(" · ")
}

/** The voice policy of the diagnostic. */
object TtsVoices {
    /** Equal to `TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED`. */
    const val NOT_INSTALLED = "notInstalled"
    /** Equal to `TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS`. */
    const val NETWORK_SYNTHESIS = "networkTts"
    /** Equal to `TextToSpeech.Engine.KEY_FEATURE_NETWORK_RETRIES_COUNT`. A parameter of network synthesis. */
    const val NETWORK_RETRIES = "networkRetriesCount"
    /** Equal to `TextToSpeech.Engine.KEY_FEATURE_NETWORK_TIMEOUT_MS`. A parameter of network synthesis. */
    const val NETWORK_TIMEOUT = "networkTimeoutMs"

    /** Keys that contradict an installed voice without network synthesis. */
    val CONFLICTING = setOf(NOT_INSTALLED, NETWORK_SYNTHESIS, NETWORK_RETRIES, NETWORK_TIMEOUT)

    private const val LABEL = 64

    /**
     * A declared installed Russian voice without network: language "ru", network not required,
     * a known feature set and no conflicting key. Unknown values are not eligible.
     */
    fun eligible(voice: TtsVoice): Boolean {
        val features = voice.features ?: return false
        return voice.name.isNotBlank() && voice.language == "ru" && voice.networkRequired == false &&
            features.none { it in CONFLICTING }
    }

    /**
     * The eligible voices of [voices] whose name occurs exactly once in [voices]. The rule runs before any
     * selection: `setVoice` gets a platform voice by name, so with two entries of one name it could get the
     * entry that is not eligible, or another eligible entry than the one checked. A duplicate name therefore
     * removes every entry of that name, eligible or not, in any order.
     */
    fun usable(voices: Collection<TtsVoice>?): List<TtsVoice> {
        val all = voices.orEmpty()
        val count = all.groupingBy { it.name }.eachCount()
        return all.filter { count[it.name] == 1 && eligible(it) }
    }

    /** A stable choice from [usable]: ru-RU first, then the name. Null if no voice is usable. */
    fun choose(voices: Collection<TtsVoice>?): TtsVoice? = usable(voices)
        .sortedWith(compareBy<TtsVoice>({ it.country != "RU" }, { it.name }))
        .firstOrNull()

    /** Keeps ASCII letters, digits, '.', '_' and '-', at most [LABEL] characters. Null if nothing remains. */
    fun label(value: String?): String? = value
        ?.filter { (it in 'a'..'z') || (it in 'A'..'Z') || (it in '0'..'9') || it == '.' || it == '_' || it == '-' }
        ?.take(LABEL)
        ?.ifEmpty { null }
}

/** Records the callbacks of one engine instance for one run. A later instance gets a new object. */
internal class TtsSignals(val utterance: String) : TtsCallbacks {
    @Volatile private var init: Boolean? = null
    @Volatile private var end: UtteranceEvent? = null
    private val lock = Any()

    /** The first init status, or null while the engine did not report. */
    val initialized: Boolean? get() = init

    /** The first terminal event of [utterance], or null. */
    val ended: UtteranceEvent? get() = end

    override fun initialized(success: Boolean) {
        synchronized(lock) { if (init == null) init = success }
    }

    override fun utterance(id: String?, event: UtteranceEvent) {
        // A foreign, empty or repeated callback changes nothing.
        if (id != utterance || event == UtteranceEvent.START) return
        synchronized(lock) { if (end == null) end = event }
    }
}
