package local.yajarvis.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import local.yajarvis.voice.ReplyAudio
import local.yajarvis.voice.ReplyAudioBackend
import local.yajarvis.voice.ReplyAudioDevice
import local.yajarvis.voice.ReplyAudioRunner
import local.yajarvis.voice.ReplyFocusRequest
import local.yajarvis.voice.ReplyTrack
import local.yajarvis.voice.ReplyTrackCallbacks
import local.yajarvis.voice.ReplyTrackDevice
import local.yajarvis.voice.ReplyTrackPlatform

/**
 * The Android reply PCM device (YJ-156): one transient speech focus request and one AudioTrack in MODE_STREAM, PCM16
 * mono at [ReplyAudio.SAMPLE_RATE]. The playback rules (bounded buffer, partial non-blocking writes, silence pad,
 * marker completion with the head, route and focus loss, stop and release confirmation) live in [ReplyTrackDevice]
 * in `:domain`, which host tests cover with a fake of this platform. This file only maps the port to public APIs of
 * API level 30.
 *
 * It never changes a stream level, the audio mode, the speaker route or a preferred device, and asks for no special
 * focus or privileged attribute. It needs no permission. It plays only PCM that the runner gives it; nothing is stored.
 */
fun androidReplyDevice(context: Context): ReplyAudioDevice =
    ReplyTrackDevice(AndroidReplyPlatform(context.applicationContext))

/**
 * The reply runner of one VoiceLoop on the process-wide audio worker, release gate and watchdog, the same objects
 * that the capture, TTS, probe and wake runs use. Call it on the main thread; create one runner per VoiceLoop.
 * [backend] null gives UNAVAILABLE for every reply.
 */
fun androidReplyAudio(context: Context, backend: ReplyAudioBackend?): ReplyAudioRunner = ReplyAudioRunner(
    androidReplyDevice(context), backend, AudioRuntime.worker, context.mainExecutor, AudioRuntime.gate,
    watchdog = AudioRuntime.alarm
)

/**
 * The platform calls. The worker calls every method; the focus listener and the track listeners run on the main
 * looper through [main], never on the worker. The listeners only record events; the worker inspects the track; see [ReplyTrackDevice].
 */
internal class AndroidReplyPlatform(context: Context) : ReplyTrackPlatform {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    override fun now(): Long = SystemClock.elapsedRealtime()

    override fun sleep(millis: Long) = Thread.sleep(millis)

    override fun post(task: Runnable) {
        // A false answer means that the main looper quits: the check is lost and the run ends at its deadline.
        main.post(task)
    }

    override fun focusRequest(lost: () -> Unit): ReplyFocusRequest {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(SPEECH)
            // A duck is a loss for a reply: the listener gets it and the run stops. No delayed gain.
            .setWillPauseWhenDucked(true)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(AudioManager.OnAudioFocusChangeListener { change -> if (change < 0) lost() }, main)
            .build()
        return object : ReplyFocusRequest {
            override fun request() = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

            override fun abandon() = manager.abandonAudioFocusRequest(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    override fun minBufferFrames(): Int {
        val bytes = AudioTrack.getMinBufferSize(ReplyAudio.SAMPLE_RATE, CHANNEL, ENCODING)
        return if (bytes <= 0) bytes else bytes / FRAME_BYTES
    }

    override fun track(bufferFrames: Int, callbacks: ReplyTrackCallbacks): ReplyTrack? {
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(SPEECH)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(ENCODING)
                        .setSampleRate(ReplyAudio.SAMPLE_RATE)
                        .setChannelMask(CHANNEL)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferFrames * FRAME_BYTES)
                .build()
        } catch (_: UnsupportedOperationException) {
            // build() throws this for a track that did not initialize; AOSP states that no release is needed then.
            return null
        } catch (_: IllegalArgumentException) {
            // A parameter check before the native setup.
            return null
        }
        return AndroidTrack(track, callbacks, main)
    }

    /** One AudioTrack. The listener objects are fixed per track, so detach removes exactly what listen added. */
    private class AndroidTrack(
        private val track: AudioTrack,
        private val callbacks: ReplyTrackCallbacks,
        private val main: Handler
    ) : ReplyTrack {
        private val position = object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack?) = callbacks.marker()

            override fun onPeriodicNotification(track: AudioTrack?) = Unit
        }

        private val routing: AudioRouting.OnRoutingChangedListener =
            AudioRouting.OnRoutingChangedListener { callbacks.routing() }

        override val initialized get() = track.state == AudioTrack.STATE_INITIALIZED

        override val capacityFrames get() = track.bufferCapacityInFrames

        override fun listen() {
            track.setPlaybackPositionUpdateListener(position, main)
            track.addOnRoutingChangedListener(routing, main)
        }

        override fun mark(frames: Int) = track.setNotificationMarkerPosition(frames) == AudioTrack.SUCCESS

        override fun play() = track.play()

        override val playing get() = track.playState == AudioTrack.PLAYSTATE_PLAYING

        override fun write(samples: ShortArray, offset: Int, count: Int) =
            track.write(samples, offset, count, AudioTrack.WRITE_NON_BLOCKING)

        override fun head() = track.playbackHeadPosition

        override fun route(): Int? = track.routedDevice?.id

        override fun pause() = track.pause()

        override fun flush() = track.flush()

        override fun stop() = track.stop()

        override val stopped get() = track.playState == AudioTrack.PLAYSTATE_STOPPED

        override fun detach() {
            try {
                track.setPlaybackPositionUpdateListener(null)
            } finally {
                track.removeOnRoutingChangedListener(routing)
            }
        }

        override fun release() = track.release()

        override val released get() = track.state == AudioTrack.STATE_UNINITIALIZED
    }

    private companion object {
        const val CHANNEL = AudioFormat.CHANNEL_OUT_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        /** PCM16 mono: one frame is one 16-bit sample. */
        const val FRAME_BYTES = 2

        /** The same attributes as the reviewed TTS path, for the focus request and the track. */
        val SPEECH: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        init {
            // CHANNEL and ENCODING above are fixed to the reply contract. A contract change must fail here.
            check(ReplyAudio.CHANNELS == 1 && ReplyAudio.BITS_PER_SAMPLE == 16 && FRAME_BYTES == 2)
        }
    }
}
