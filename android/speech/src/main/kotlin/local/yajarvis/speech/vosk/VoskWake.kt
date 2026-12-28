package local.yajarvis.speech.vosk

import android.content.Context
import android.content.res.AssetManager
import com.sun.jna.Native
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import local.yajarvis.speech.SpeechRelease
import local.yajarvis.speech.WakeFormat
import local.yajarvis.speech.WakeOpening
import local.yajarvis.speech.WakeOutcome
import local.yajarvis.speech.WakeRecognition
import local.yajarvis.speech.WakeRefusal
import local.yajarvis.speech.WakeSession
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Bounded local wake recognition with the packaged, pinned Vosk model. One fixed grammar, no
 * transcript, no network, no microphone, no storage of audio or text, no logging by this module.
 * Create one instance per process and use it only from the audio worker.
 */
object VoskWake {
    fun recognition(context: Context): WakeRecognition {
        val app = context.applicationContext
        // The same staging root as VoskSpeech: one model copy, guarded by the ModelStore lock.
        val store = ModelStore(File(app.noBackupFilesDir, "vosk")) {
            app.assets.open(it, AssetManager.ACCESS_STREAMING)
        }
        return WakeAdapter(VoskWakeEngine(store))
    }
}

/** Pins of the wake path. The word IDs are valid only for exactly these model files. */
internal object WakePins {
    /** SHA-256 of vosk-model-small-ru-0.22.zip, equal to speech/model/vosk-model-small-ru-0.22.lock. */
    const val ARCHIVE_SHA = "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"

    /**
     * The exact staged file set. HCLr.fst (olabel_lookahead) with Gr.fst (ngram) and no HCLG.fst is
     * the graph shape for which the grammar constructor builds a runtime grammar graph. With an
     * HCLG.fst the pinned source would warn and decode with the unrestricted graph, so an extra or
     * changed file must stop the wake path before the constructor.
     */
    val FILES: Map<String, String> = mapOf(
        "README" to "b662517cacda14945e159538d6dd8faff23bd706e024c4fb338b6013c9939b9e",
        "am/final.mdl" to "36d67b53dc90d96ea48097f9e17e7c5937689ad76cb8bed25091317bbaf25919",
        "conf/mfcc.conf" to "1e2228006d01d805ad1c267fee9f79709ca87ac51bd82b0e3f5c69ba543f0fc4",
        "conf/model.conf" to "dd7178da0e99fdbe489816c1e9702c3daa28e02accacc2993e0becb7af33b80c",
        "graph/Gr.fst" to "189b4f67c69eb34b9d8b47b12f184665e5445667ca5264579b61c6b9eb2cef1e",
        "graph/HCLr.fst" to "0b096f4676f306aa3e60d2244ef1e24c5c699b8794acf3c3946b59bcc9dca831",
        "graph/disambig_tid.int" to "c3af3dbc5eb301c4b282480d785c04b1642a8db83210a12332e9790e50146fd2",
        "graph/phones/word_boundary.int" to "23081404fe1cc7338c013a4beec133637147d60472c06ab64ff88ee3d028a7b5",
        "ivector/final.dubm" to "7dffe22bd992d7274fba925632bded4756d82dfd9b962d3c703110251fdf35b8",
        "ivector/final.ie" to "94f2558d00fe199ac01409281352eb16707ec075baaf9cc0d7b53011583cfa0e",
        "ivector/final.mat" to "956577d396b636fe359b4321f10df5ed6a76bdfdec366b4a2b7d3242e524f04f",
        "ivector/global_cmvn.stats" to "c600cbf4acfbfac99d587040d48dc31129cd635b112ff15bfa2e9d3b0cece1f8",
        "ivector/online_cmvn.conf" to "a2f3571754b64297cb7efb2e7ca3df61995c5a45fcbb97188f90613552bb2dfe",
        "ivector/splice.conf" to "9f0c5f7c82d18eaf25d8bce470efa9f7741f88411fe428774bc0a9bb69a24756"
    )

    /** Exact symbol IDs in the output symbol table of the pinned Gr.fst. */
    const val WAKE_ID = 211_934
    const val UNKNOWN_ID = 249_971

    /** The one grammar. Never empty: an empty grammar ("[]") restores the unrestricted graph. */
    val GRAMMAR = "[\"${WakeResultJson.WAKE_WORD}\", \"${WakeResultJson.UNKNOWN}\"]"

    /** NUL-terminated UTF-8 for vosk_model_find_word. Fresh copies, so no caller can change the pin. */
    fun wakeWordC(): ByteArray = cString(WakeResultJson.WAKE_WORD)
    fun unknownC(): ByteArray = cString(WakeResultJson.UNKNOWN)

    private fun cString(word: String) = word.toByteArray(Charsets.UTF_8) + 0.toByte()
}

// Seams over the native calls, so that JVM tests run without libvosk.

internal interface WakeEngine {
    /** Stages the model, hashes every file again and checks the pins. Returns the model directory. */
    @Throws(IOException::class)
    fun verifiedModel(cancelled: () -> Boolean): File

    /** Loads libvosk, resolves the exact exports, then opens one native model. */
    @Throws(IOException::class)
    fun openModel(dir: File): WakeModel
}

internal interface WakeModel : AutoCloseable {
    fun findWord(word: ByteArray): Int

    /** The constrained constructor with [WakePins.GRAMMAR] only. There is no other constructor here. */
    @Throws(IOException::class)
    fun wakeRecognizer(): WakeNative
}

internal interface WakeNative : AutoCloseable {
    fun setMaxAlternatives(count: Int)

    /** The raw C code of vosk_recognizer_accept_waveform_s: 1, 0 or -1. */
    fun acceptWaveform(samples: ShortArray, count: Int): Int

    /** See [WakeNatives.result]. */
    fun resultBytes(limit: Int): ByteArray?
}

/**
 * The wake port logic over [WakeEngine]. Fail closed: any doubt gives [WakeRefusal.UNAVAILABLE] or
 * [WakeOutcome.FAILURE], never [WakeOutcome.WAKE]. Every opened native resource is closed on every
 * path, recognizer first, then model; a failed close blocks the instance.
 */
internal class WakeAdapter(private val engine: WakeEngine) : WakeRecognition {
    @Volatile private var blocked = false
    @Volatile private var active: Session? = null

    override fun open(cancelled: () -> Boolean): WakeOpening {
        if (blocked) return WakeOpening.Refused(WakeRefusal.UNAVAILABLE, SpeechRelease.BLOCKED)
        if (active != null) return WakeOpening.Refused(WakeRefusal.UNAVAILABLE, SpeechRelease.CONFIRMED)
        val isCancelled = safePoll(cancelled)
        fun poll() { if (isCancelled()) throw CancelSignal() }
        var model: WakeModel? = null
        var native: WakeNative? = null
        val reason = try {
            poll()
            val dir = engine.verifiedModel(isCancelled)
            poll()
            model = engine.openModel(dir)
            poll()
            // Exact IDs before the constructor: the constructor skips a missing grammar word silently.
            if (model.findWord(WakePins.wakeWordC()) != WakePins.WAKE_ID) throw IOException("wake word ID")
            if (model.findWord(WakePins.unknownC()) != WakePins.UNKNOWN_ID) throw IOException("unknown word ID")
            poll()
            native = model.wakeRecognizer()
            native.setMaxAlternatives(WakeResultJson.MAX_ALTERNATIVES)
            poll()
            val session = Session(model, native)
            active = session
            return WakeOpening.Ready(session)
        } catch (e: CancelSignal) {
            WakeRefusal.CANCELLED
        } catch (e: Throwable) {
            WakeRefusal.UNAVAILABLE
        }
        val released = close(native) and close(model)
        if (!released) blocked = true
        return WakeOpening.Refused(reason, if (released) SpeechRelease.CONFIRMED else SpeechRelease.FAILED)
    }

    private inner class Session(private val model: WakeModel, private val native: WakeNative) : WakeSession {
        private var finished = false
        private var release: SpeechRelease? = null

        @Synchronized
        override fun accept(samples: ShortArray, count: Int): WakeOutcome {
            if (finished) return WakeOutcome.FAILURE
            val outcome = if (count < 1 || count > WakeFormat.MAX_CHUNK || count > samples.size) {
                WakeOutcome.FAILURE
            } else try {
                when (native.acceptWaveform(samples, count)) {
                    0 -> WakeOutcome.NO_MATCH
                    1 -> completed()
                    else -> WakeOutcome.FAILURE
                }
            } catch (e: Throwable) {
                WakeOutcome.FAILURE
            }
            if (outcome != WakeOutcome.NO_MATCH) finished = true
            return outcome
        }

        /** Reads the completed segment once, classifies it and clears the copied bytes. */
        private fun completed(): WakeOutcome {
            val bytes = native.resultBytes(WakeResultJson.MAX_BYTES) ?: return WakeOutcome.FAILURE
            return try {
                WakeResultJson.classify(bytes)
            } finally {
                bytes.fill(0)
            }
        }

        @Synchronized
        override fun release(): SpeechRelease {
            release?.let { return it }
            finished = true
            val released = close(native) and close(model)
            if (!released) blocked = true
            val result = if (released) SpeechRelease.CONFIRMED else SpeechRelease.FAILED
            release = result
            active = null
            return result
        }

        override fun toString() = "WakeSession"
    }

    /** Attempts the close. Any throwable means the release is not confirmed. */
    private fun close(resource: AutoCloseable?): Boolean = try {
        resource?.close()
        true
    } catch (e: Throwable) {
        false
    }

    /** A callback that throws counts as a cancel request. */
    private fun safePoll(cancelled: () -> Boolean): () -> Boolean = {
        try {
            cancelled()
        } catch (e: Throwable) {
            true
        }
    }
}

/**
 * The native engine. [openModel] is not covered by JVM tests: it needs libvosk and the staged model.
 * [verifiedModel] makes no native call; ModelStoreVerifyTest covers its refusal of a model that is not the pin.
 */
internal class VoskWakeEngine(private val store: ModelStore) : WakeEngine {
    override fun verifiedModel(cancelled: () -> Boolean): File {
        val verified = store.stageVerified(cancelled)
        if (verified.archiveSha != WakePins.ARCHIVE_SHA || verified.files != WakePins.FILES) {
            throw IOException("staged model is not the pinned wake model")
        }
        return verified.dir
    }

    override fun openModel(dir: File): WakeModel {
        LibVosk.setLogLevel(LogLevel.WARNINGS) // Loads libvosk through the official binding.
        // The pinned binding passes the grammar as a Java String with the JNA default encoding.
        if (Charset.forName(Native.getDefaultStringEncoding()) != Charsets.UTF_8) {
            throw IOException("JNA string encoding is not UTF-8")
        }
        VoskAccept.register()
        val natives = WakeNatives.resolve() // A missing export throws here, before the model opens.
        val model = Model(dir.path)
        return object : WakeModel {
            override fun findWord(word: ByteArray): Int = natives.findWord(model.pointer, word)

            override fun wakeRecognizer(): WakeNative {
                // vosk_recognizer_new_grm. No grammar update call, no unrestricted constructor on this path.
                val native = Recognizer(model, WakeFormat.SAMPLE_RATE.toFloat(), WakePins.GRAMMAR)
                val pointer = native.pointer
                return object : WakeNative {
                    override fun setMaxAlternatives(count: Int) = native.setMaxAlternatives(count)
                    override fun acceptWaveform(samples: ShortArray, count: Int): Int =
                        VoskAccept.vosk_recognizer_accept_waveform_s(pointer, samples, count)
                    override fun resultBytes(limit: Int): ByteArray? = natives.result(pointer, limit)
                    override fun close() = native.close()
                }
            }

            override fun close() = model.close()
        }
    }
}
