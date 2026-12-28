package local.yajarvis.speech.vosk

import android.content.Context
import android.content.res.AssetManager
import java.io.File
import local.yajarvis.speech.SpeechRecognizer
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Offline Russian recognizer backed by the packaged Vosk model. No network, no microphone, no
 * storage of audio or text. Create one instance per process and use it from one worker.
 */
object VoskSpeech {
    fun recognizer(context: Context): SpeechRecognizer {
        val app = context.applicationContext
        // noBackupFilesDir keeps the 89 MiB model copy out of Auto Backup.
        val store = ModelStore(File(app.noBackupFilesDir, "vosk")) {
            app.assets.open(it, AssetManager.ACCESS_STREAMING)
        }
        return Decoder(VoskEngine(store))
    }
}

internal class VoskEngine(private val store: ModelStore) : Engine {
    override fun prepare(cancelled: () -> Boolean) {
        store.stage(cancelled)
    }

    override fun openModel(cancelled: () -> Boolean): EngineModel {
        val dir = store.stage(cancelled)
        // No native call starts after an observed cancel request.
        if (cancelled()) throw CancelSignal()
        LibVosk.setLogLevel(LogLevel.WARNINGS) // Loads libvosk through the official binding.
        VoskAccept.register()
        val model = Model(dir.path)
        return object : EngineModel {
            override fun recognizer(sampleRate: Float): EngineRecognizer {
                val native = Recognizer(model, sampleRate)
                val pointer = native.pointer
                return NativeRecognizer(
                    acceptWaveform = { samples, count -> VoskAccept.vosk_recognizer_accept_waveform_s(pointer, samples, count) },
                    result = { native.result },
                    finalResult = { native.finalResult },
                    free = native::close
                )
            }

            override fun close() = model.close()
        }
    }
}
