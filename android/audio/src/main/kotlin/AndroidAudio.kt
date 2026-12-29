package local.yajarvis.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.os.PowerManager
import android.os.SystemClock
import local.yajarvis.session.AudioDevice
import local.yajarvis.session.AudioRunner
import local.yajarvis.session.Beeper
import local.yajarvis.session.Clarifier
import local.yajarvis.session.ForegroundAudio
import local.yajarvis.session.Microphone
import local.yajarvis.session.RecordingIssue
import local.yajarvis.session.Release
import local.yajarvis.speech.SpeechFormat
import local.yajarvis.speech.SpeechRecognizer

/** Android adapter. All calls below run on the shared audio worker, never on the main thread. */
private class AndroidDevice(private val context: Context) : AudioDevice {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)

    override fun permitted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    /** The same screen and system mute checks as the background probe and the wake test. */
    override fun preflight(): RecordingIssue? = recordingPreflight(manager, power)

    override fun focus(lost: () -> Unit): Release? {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change -> if (change < 0) lost() }
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
        return Release {
            check(manager.abandonAudioFocusRequest(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        }
    }

    override fun microphone(): Microphone? {
        val rate = SpeechFormat.SAMPLE_RATE
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rate, mono, pcm)
        if (minimum <= 0) return null
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO")
        }
        // One second of platform buffer, so a late poll of the worker does not drop samples. The same ordinary MIC
        // source and format as before. AudioRecord gives no proven frame boundary between audio before and after a
        // health answer, so the runner never reads after an unknown health: the first poll must be known and good.
        val input = AudioRecord(MediaRecorder.AudioSource.MIC, rate, mono, pcm, maxOf(rate * 2, minimum))
        // Strict health: a missing route or recording configuration is UNKNOWN, which the runner refuses at once.
        // Start, read, stop and release are the same platform calls as before.
        return RecordingHealth(input, manager, power, strict = true)
    }

    override fun beeper(): Beeper {
        val player = ToneGenerator(AudioManager.STREAM_MUSIC, 25)
        return object : Beeper {
            override fun play(millis: Int) = player.startTone(ToneGenerator.TONE_PROP_BEEP, millis)
            override fun stop() = player.stopTone()
            override fun release() = player.release()
        }
    }

    override fun now() = SystemClock.elapsedRealtime()
}

/**
 * Creates the foreground runner of one Activity. The worker and the release gate are process-wide:
 * a recreated Activity shows the release of the previous run and starts nothing until it ends,
 * and a failed release blocks every later run until the process ends. Give the same process-wide
 * [speech] and [clarifier] instances to every call. [speech] null means that speech is unavailable.
 * TTS_CHECK and TTS_PLAY use the same gate and worker, and the process-wide watchdog bounds their release.
 */
fun androidAudio(context: Context, speech: SpeechRecognizer?, clarifier: Clarifier): ForegroundAudio {
    val app = context.applicationContext
    return AudioRunner(
        AndroidDevice(app), AudioRuntime.worker, context.mainExecutor, AudioRuntime.gate,
        speech, clarifier,
        tts = AndroidTts(app),
        watchdog = AudioRuntime.alarm
    )
}
