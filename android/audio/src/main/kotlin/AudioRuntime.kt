package local.yajarvis.audio

import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import local.yajarvis.session.BackgroundMicProbe
import local.yajarvis.session.BackgroundMicRunner
import local.yajarvis.session.ReleaseGate

/**
 * The process-wide audio owner: one release gate, one serial resource worker and one background probe.
 * The foreground runners of every Activity and the background probe share the gate and the worker, so
 * MIC, TONE, SPEECH, TEXT, TTS_CHECK, TTS_PLAY and the probe never run together and nothing waits in a queue.
 */
object AudioRuntime {
    internal val gate = ReleaseGate()

    internal val worker = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        // Prepare, capture, decode, the Rust call and every release run here, never on the main thread.
        Thread(task, "yajarvis-audio")
    }.apply { allowCoreThreadTimeOut(true) }

    /** Independent of the main thread and of the worker, so a blocked platform call cannot delay it. */
    private val watchdog = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "yajarvis-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /**
     * The limited view of [watchdog]: runs the task once after the delay on the watchdog thread.
     * Closing the result cancels a pending task. The probe and the foreground TTS runs use it.
     */
    internal val alarm: (Long, Runnable) -> AutoCloseable = { millis, task ->
        val pending = watchdog.schedule(task, millis, TimeUnit.MILLISECONDS)
        AutoCloseable { pending.cancel(false) }
    }

    private var probe: BackgroundMicProbe? = null

    /** The single background probe of the process. Created on first use; never persisted. */
    @Synchronized
    fun probe(context: Context): BackgroundMicProbe = probe ?: run {
        val app = context.applicationContext
        val random = SecureRandom()
        BackgroundMicProbe(
            gate = gate,
            runner = BackgroundMicRunner(ProbeRecorder(app), worker, app.mainExecutor, gate),
            clock = SystemClock::elapsedRealtime,
            watchdog = alarm,
            // The last resort after an unconfirmed release: the platform drops the recorder of a dead process.
            // The service is START_NOT_STICKY, so nothing restarts the probe.
            terminate = { Process.killProcess(Process.myPid()) },
            // Random generations: a Stop PendingIntent of an earlier process never matches a new run.
            generations = { random.nextLong() and Long.MAX_VALUE }
        ).also { probe = it }
    }
}
