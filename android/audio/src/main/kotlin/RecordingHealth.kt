package local.yajarvis.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.PowerManager
import android.os.SystemClock
import local.yajarvis.session.BackgroundMicRunner
import local.yajarvis.session.ProbeDevice
import local.yajarvis.session.ProbeMicrophone
import local.yajarvis.session.RecordingIssue

/** The Android device of the background probe. Every call runs on the shared audio worker. */
internal class ProbeRecorder(private val context: Context) : ProbeDevice {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)

    override fun permitted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    override fun now() = SystemClock.elapsedRealtime()

    override fun preflight(): RecordingIssue? = when {
        !power.isInteractive -> RecordingIssue.SCREEN_OFF
        audio.isMicrophoneMute -> RecordingIssue.MUTED
        else -> null
    }

    override fun microphone(): ProbeMicrophone? {
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, mono, pcm)
        if (minimum <= 0) return null
        // Lint does not follow permitted(), so the explicit check stays directly before the constructor.
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO")
        }
        // A small fixed platform buffer, not the one second of the foreground recorder. The probe reads at most
        // 1024 samples per call.
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC, RATE, mono, pcm, BackgroundMicRunner.platformBufferBytes(minimum)
        )
        return RecordingHealth(record, audio, power)
    }

    private companion object {
        const val RATE = 16_000
    }
}

/**
 * One probe recorder with its platform health checks. An issue is sticky: after the first mute,
 * silenced client, route change or screen off, the capture never resumes.
 * The route check runs only after the platform reports a routed device.
 */
internal class RecordingHealth(
    private val record: AudioRecord,
    private val audio: AudioManager,
    private val power: PowerManager
) : ProbeMicrophone {
    private var route: Int? = null
    private var issue: RecordingIssue? = null

    override val ready get() = record.state == AudioRecord.STATE_INITIALIZED

    override fun start(): Boolean {
        record.startRecording()
        return record.recordingState == AudioRecord.RECORDSTATE_RECORDING
    }

    override fun read(buffer: ShortArray) = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)

    override fun issue(): RecordingIssue? {
        issue?.let { return it }
        val found = when {
            !power.isInteractive -> RecordingIssue.SCREEN_OFF
            audio.isMicrophoneMute -> RecordingIssue.MUTED
            record.activeRecordingConfiguration?.isClientSilenced == true -> RecordingIssue.SILENCED
            routeChanged() -> RecordingIssue.ROUTE_CHANGED
            else -> null
        }
        issue = found
        return found
    }

    private fun routeChanged(): Boolean {
        val now = record.routedDevice?.id
        val first = route
        if (first == null) {
            route = now
            return false
        }
        return now != first
    }

    override fun stop() {
        if (record.state == AudioRecord.STATE_INITIALIZED) record.stop()
    }

    override fun release() = record.release()
}
