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
import local.yajarvis.session.Microphone
import local.yajarvis.session.ProbeDevice
import local.yajarvis.session.ProbeMicrophone
import local.yajarvis.session.RecordingIssue

/**
 * The platform conditions that forbid a capture before a recorder opens: screen off, then system microphone mute.
 * Shared by the background probe, the wake test and the foreground command capture.
 */
internal fun recordingPreflight(audio: AudioManager, power: PowerManager): RecordingIssue? = when {
    !power.isInteractive -> RecordingIssue.SCREEN_OFF
    audio.isMicrophoneMute -> RecordingIssue.MUTED
    else -> null
}

/** The Android device of the background probe and of the wake test. Every call runs on the shared audio worker. */
internal class ProbeRecorder(private val context: Context) : ProbeDevice {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)

    override fun permitted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    override fun now() = SystemClock.elapsedRealtime()

    override fun preflight(): RecordingIssue? = recordingPreflight(audio, power)

    override fun microphone(): ProbeMicrophone? = open(strict = false)

    /** The same recorder, with health checks that treat an unknown route or configuration as a failure. */
    override fun wakeMicrophone(): ProbeMicrophone? = open(strict = true)

    private fun open(strict: Boolean): ProbeMicrophone? {
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, mono, pcm)
        if (minimum <= 0) return null
        // Lint does not follow permitted(), so the explicit check stays directly before the constructor.
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO")
        }
        // A small fixed platform buffer, not the one second of the foreground recorder. Both runs read at most
        // 1024 samples per call.
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC, RATE, mono, pcm, BackgroundMicRunner.platformBufferBytes(minimum)
        )
        return RecordingHealth(record, audio, power, strict)
    }

    private companion object {
        const val RATE = 16_000
    }
}

/**
 * One recorder with its platform health checks, polled before every read. A found issue is sticky: after the
 * first mute, silenced client, route change or screen off, the capture never resumes. The route check runs only
 * after the platform reports a routed device; a routed device that disappears later counts as a route change.
 *
 * [strict] (wake test and foreground command capture): a missing routed device or a missing active recording
 * configuration is [RecordingIssue.UNKNOWN]. Before the first healthy check it is not sticky, so the wake runner can
 * wait a bounded settle time; after one healthy check it is sticky. The command runner never waits: it ends the
 * capture at the first UNKNOWN, because nothing here marks which buffered samples came before a known health.
 * There are no health callbacks; polling only. Zero PCM never names a mute here: only the platform reports do.
 *
 * It is both a [ProbeMicrophone] and a foreground [Microphone]: the two interfaces have the same members. The
 * foreground MIC probe gets the same recorder and never calls [issue].
 */
internal class RecordingHealth(
    private val record: AudioRecord,
    private val audio: AudioManager,
    private val power: PowerManager,
    private val strict: Boolean = false
) : ProbeMicrophone, Microphone {
    private var route: Int? = null
    private var issue: RecordingIssue? = null
    private var healthy = false

    override val ready get() = record.state == AudioRecord.STATE_INITIALIZED

    override fun start(): Boolean {
        record.startRecording()
        return record.recordingState == AudioRecord.RECORDSTATE_RECORDING
    }

    override fun read(buffer: ShortArray) = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)

    override fun issue(): RecordingIssue? {
        issue?.let { return it }
        val configuration = record.activeRecordingConfiguration
        val routed = record.routedDevice?.id
        val found = when {
            !power.isInteractive -> RecordingIssue.SCREEN_OFF
            audio.isMicrophoneMute -> RecordingIssue.MUTED
            configuration?.isClientSilenced == true -> RecordingIssue.SILENCED
            routeChanged(routed) -> RecordingIssue.ROUTE_CHANGED
            else -> null
        }
        issue = found
        if (found != null || !strict) return found
        if (configuration == null || routed == null) {
            if (healthy) issue = RecordingIssue.UNKNOWN
            return RecordingIssue.UNKNOWN
        }
        healthy = true
        return null
    }

    private fun routeChanged(now: Int?): Boolean {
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
