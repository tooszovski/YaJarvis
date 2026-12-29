package local.yajarvis.voice

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source policy of the Android reply PCM adapter (YJ-156). `:audio` has no host test source set, so this test reads
 * the adapter source. android/domain/build.gradle.kts passes the path in [SOURCE] and declares the file as a test
 * input. The playback rules are tested on the JVM in [ReplyTrackDeviceTest]; this test only pins the platform mapping.
 * It is not proof of API 30 compatibility: Android lint with minSdk 30 is the check for that.
 */
class ReplyAdapterSourceTest {
    private val source: String by lazy {
        val path = requireNotNull(System.getProperty(SOURCE)) { "Gradle must set $SOURCE" }
        val file = File(path)
        assertEquals("AndroidReplyAudio.kt", file.name)
        assertEquals("audio", file.parentFile.parentFile.parentFile.parentFile.name)
        assertTrue("adapter source not found at ${file.absolutePath}", file.isFile)
        file.readText()
    }

    private fun count(pattern: String) = Regex(pattern).findAll(source).count()

    @Test fun focusIsOneTransientRequestWithMainLooperCallbacksAndNoDelayedGain() {
        // The only focus kind: transient. No other gain kind, no delayed gain.
        assertEquals(listOf("AUDIOFOCUS_GAIN_TRANSIENT"), Regex("""AUDIOFOCUS_GAIN\w*""").findAll(source).map { it.value }.toList())
        assertEquals(1, count("""AudioFocusRequest\.Builder\("""))
        assertTrue(source.contains(".setAcceptsDelayedFocusGain(false)"))
        assertTrue(source.contains(".setWillPauseWhenDucked(true)"))
        assertTrue(source.contains("Handler(Looper.getMainLooper())"))
        assertTrue(source.contains("if (change < 0) lost() }, main)"))
        assertEquals(1, count("""\.requestAudioFocus\("""))
        assertEquals(1, count("""\.abandonAudioFocusRequest\("""))
    }

    @Test fun theTrackIsOneStreamPcm16MonoTrackAtTheReplyRate() {
        assertEquals(1, count("""AudioTrack\.Builder\("""))
        assertTrue(source.contains(".setTransferMode(AudioTrack.MODE_STREAM)"))
        assertTrue(source.contains(".setSampleRate(ReplyAudio.SAMPLE_RATE)"))
        assertTrue(source.contains("const val CHANNEL = AudioFormat.CHANNEL_OUT_MONO"))
        assertTrue(source.contains("const val ENCODING = AudioFormat.ENCODING_PCM_16BIT"))
        assertTrue(source.contains("AudioTrack.getMinBufferSize(ReplyAudio.SAMPLE_RATE, CHANNEL, ENCODING)"))
        assertTrue(source.contains(".setBufferSizeInBytes(bufferFrames * FRAME_BYTES)"))
    }

    @Test fun writesAreNonBlockingAndTheEndComesFromTheMarkerAndTheHead() {
        assertEquals(1, count("""\.write\("""))
        assertTrue(source.contains("track.write(samples, offset, count, AudioTrack.WRITE_NON_BLOCKING)"))
        assertEquals(1, count("""setNotificationMarkerPosition\("""))
        assertEquals(1, count("""\bplaybackHeadPosition\b"""))
        assertTrue(source.contains("override fun onMarkerReached(track: AudioTrack?) = callbacks.marker()"))
        assertTrue(source.contains("track.setPlaybackPositionUpdateListener(position, main)"))
        assertTrue(source.contains("track.addOnRoutingChangedListener(routing, main)"))
        // Periodic notifications are not an end.
        assertTrue(source.contains("override fun onPeriodicNotification(track: AudioTrack?) = Unit"))
    }

    @Test fun theAdapterChangesNoGlobalAudioStateAndAsksForNoPrivilege() {
        val forbidden = listOf(
            "setStreamVolume", "adjustStreamVolume", "adjustVolume", "adjustSuggestedStreamVolume", "setVolume",
            "setMode(", "MODE_IN_", "setSpeakerphoneOn", "setPreferredDevice", "setCommunicationDevice", "BluetoothSco",
            "setMicrophoneMute", "setRingerMode", "EXCLUSIVE", "MAY_DUCK", "FLAG_AUDIBILITY_ENFORCED", "FLAG_BYPASS",
            "USAGE_ALARM", "USAGE_NOTIFICATION", "USAGE_VOICE_COMMUNICATION", "PERFORMANCE_MODE", "setAllowedCapturePolicy",
            "MODE_STATIC", "WRITE_BLOCKING", "AudioRecord", "RECORD_AUDIO", "MODIFY_AUDIO", "Intent", "Socket", "URL(",
            "Log.", "println", "printStackTrace", "File(", "getSharedPreferences"
        )
        for (call in forbidden) assertFalse("AndroidReplyAudio.kt contains $call", source.contains(call))
    }

    @Test fun theAdapterUsesNoApiAboveLevel30ThatThisTestKnows() {
        // A spot check only. Lint with minSdk 30 is the real gate.
        val newer = listOf(
            "StartThresholdInFrames", "setOffloadedPlayback", "setOffloadDelayPadding", "AudioDescriptor",
            "setAudioDescriptionMixLeveldB", "getAudioDescriptionMixLeveldB", "setDualMonoMode", "getDualMonoMode"
        )
        for (call in newer) assertFalse("AndroidReplyAudio.kt uses $call", source.contains(call))
    }

    @Test fun theAndroidFactoryUsesTheProcessWideWorkerGateAndWatchdog() {
        assertTrue(source.contains("ReplyTrackDevice(AndroidReplyPlatform(context.applicationContext))"))
        assertTrue(source.contains("AudioRuntime.worker, context.mainExecutor, AudioRuntime.gate"))
        assertTrue(source.contains("watchdog = AudioRuntime.alarm"))
    }

    private companion object {
        const val SOURCE = "yajarvis.replyAdapterSource"
    }
}
