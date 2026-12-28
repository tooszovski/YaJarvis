package local.yajarvis.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import local.yajarvis.session.Release
import local.yajarvis.session.TtsCallbacks
import local.yajarvis.session.TtsEngine
import local.yajarvis.session.TtsPlatform
import local.yajarvis.session.TtsVoice
import local.yajarvis.session.TtsVoices
import local.yajarvis.session.UtteranceEvent

/**
 * The Android TTS adapter of the diagnostic. All calls run on the shared audio worker, never on the main thread.
 * It uses only the public [TextToSpeech] API with the default system engine. It never lists or switches engines,
 * never starts an install, a voice data check, a download or a settings screen, and never changes the volume or the route.
 * The engine receives only [PHRASE].
 */
internal class AndroidTts(private val context: Context) : TtsPlatform {
    private val manager = context.getSystemService(AudioManager::class.java)

    override fun open(callbacks: TtsCallbacks): TtsEngine? {
        // The domain filter compares raw feature keys. A platform with other keys gets no engine: fail closed.
        if (!FEATURE_KEYS_MATCH) return null
        // The default constructor binds the default system engine. The listener may run before the constructor returns.
        // If the constructor throws, a partial binding is possible: the throw goes to the runner, which fails closed.
        val tts = TextToSpeech(context) { status -> callbacks.initialized(status == TextToSpeech.SUCCESS) }
        return try {
            Engine(tts, callbacks)
        } catch (failure: Throwable) {
            // The same order as Engine.shutdown: the listener, then the instance. If a step throws, that throw goes
            // to the runner, which fails closed: the release of this instance is not confirmed.
            try {
                tts.setOnUtteranceProgressListener(null)
            } finally {
                tts.shutdown()
            }
            // Both steps returned: no part of this instance remains. Report a creation failure for a RuntimeException;
            // any other throw goes on to the runner.
            if (failure !is RuntimeException) throw failure
            null
        }
    }

    override fun focus(lost: () -> Unit): Release? {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(SPEECH)
            // A duck is a loss for this diagnostic: the listener gets it and the run stops. No delayed gain.
            .setWillPauseWhenDucked(true)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { change -> if (change < 0) lost() }
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
        return Release {
            check(manager.abandonAudioFocusRequest(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        }
    }

    override fun now() = SystemClock.elapsedRealtime()

    private class Engine(private val tts: TextToSpeech, callbacks: TtsCallbacks) : TtsEngine {
        /**
         * The platform voices of the last [voices] call whose name occurs once in it. [select] accepts only these:
         * with a duplicate name, a lookup by name could give the entry that the domain did not check.
         */
        private var listed = emptyMap<String, Voice>()

        init {
            tts.setAudioAttributes(SPEECH)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = callbacks.utterance(utteranceId, UtteranceEvent.START)
                override fun onDone(utteranceId: String?) = callbacks.utterance(utteranceId, UtteranceEvent.DONE)
                @Deprecated("The platform calls onError(String, Int) on this API level.")
                override fun onError(utteranceId: String?) = callbacks.utterance(utteranceId, UtteranceEvent.ERROR)
                override fun onError(utteranceId: String?, errorCode: Int) =
                    callbacks.utterance(utteranceId, UtteranceEvent.ERROR)
                override fun onStop(utteranceId: String?, interrupted: Boolean) =
                    callbacks.utterance(utteranceId, UtteranceEvent.STOPPED)
            })
        }

        override fun defaultEngine(): String? = tts.defaultEngine

        override fun voices(): List<TtsVoice>? {
            listed = emptyMap()
            val found: Set<Voice?> = tts.voices ?: return null
            val voices = found.filterNotNull()
            listed = voices.groupBy { it.name }.filterValues { it.size == 1 }.mapValues { it.value.single() }
            return voices.map(::describe)
        }

        override fun select(name: String): Boolean {
            val voice = listed[name] ?: return false
            return tts.setVoice(voice) == TextToSpeech.SUCCESS
        }

        /** getVoice describes the voice that this client requested. It is not proof of the voice of synthesis. */
        override fun current(): TtsVoice? = tts.voice?.let(::describe)

        override fun speak(utterance: String): Boolean =
            tts.speak(PHRASE, TextToSpeech.QUEUE_FLUSH, null, utterance) == TextToSpeech.SUCCESS

        override fun stop() {
            check(tts.stop() == TextToSpeech.SUCCESS)
        }

        override fun shutdown() {
            try {
                tts.setOnUtteranceProgressListener(null)
            } finally {
                tts.shutdown()
            }
        }

        private fun describe(voice: Voice) = TtsVoice(
            name = voice.name,
            language = voice.locale?.language,
            country = voice.locale?.country,
            networkRequired = voice.isNetworkConnectionRequired,
            features = voice.features?.toSet()
        )
    }

    companion object {
        /** The only text that this app gives to a TTS engine. Synthetic; no user or household data. */
        const val PHRASE = "Проверка русского голоса завершена."

        /** The same attributes for the focus request and the engine. */
        private val SPEECH: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        private val FEATURE_KEYS_MATCH =
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED == TtsVoices.NOT_INSTALLED &&
                TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS == TtsVoices.NETWORK_SYNTHESIS &&
                TextToSpeech.Engine.KEY_FEATURE_NETWORK_RETRIES_COUNT == TtsVoices.NETWORK_RETRIES &&
                TextToSpeech.Engine.KEY_FEATURE_NETWORK_TIMEOUT_MS == TtsVoices.NETWORK_TIMEOUT
    }
}
