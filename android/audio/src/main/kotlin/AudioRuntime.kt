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
import local.yajarvis.session.ForegroundWake
import local.yajarvis.session.ReleaseGate
import local.yajarvis.session.WakeRunner
import local.yajarvis.speech.WakeRecognition

/**
 * The process-wide audio owner: one release gate, one serial resource worker, one background probe with its
 * wake test, and one foreground wake check. The foreground runners of every Activity, the probe, the wake test
 * and the foreground wake check share the gate and the worker, so MIC, TONE, SPEECH, TEXT, TTS_CHECK, TTS_PLAY,
 * the probe, the wake test and the foreground wake check never run together and nothing waits in a queue.
 */
object AudioRuntime {
    internal val gate = ReleaseGate()

    internal val worker = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        // Prepare, capture, decode, the Rust call, the wake recognizer and every release run here, never on the main thread.
        Thread(task, "yajarvis-audio")
    }.apply { allowCoreThreadTimeOut(true) }

    /** Independent of the main thread and of the worker, so a blocked platform call cannot delay it. */
    private val watchdog = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "yajarvis-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /**
     * The limited view of [watchdog]: runs the task once after the delay on the watchdog thread.
     * Closing the result cancels a pending task. The probe, the wake test and the foreground TTS runs use it.
     */
    internal val alarm: (Long, Runnable) -> AutoCloseable = { millis, task ->
        val pending = watchdog.schedule(task, millis, TimeUnit.MILLISECONDS)
        AutoCloseable { pending.cancel(false) }
    }

    private var probe: BackgroundMicProbe? = null
    private var foregroundWake: ForegroundWake? = null

    /** The one wake port of the process (one model staging, at most one open session), shared by both wake runs. */
    private var wakePort: WakeRecognition? = null
    private var wakePortTried = false

    /** Calls [wake] once per process. Null after a creation failure: every wake run is unavailable. */
    private fun wakePort(wake: () -> WakeRecognition?): WakeRecognition? {
        if (!wakePortTried) {
            wakePortTried = true
            wakePort = try {
                wake()
            } catch (_: RuntimeException) {
                null
            }
        }
        return wakePort
    }

    private fun terminate() {
        Process.killProcess(Process.myPid())
    }

    /**
     * The single background probe of the process. Created on first use; never persisted. [wake] is called at most
     * once per process, for the process-wide wake port; null means that the wake test is unavailable.
     */
    @Synchronized
    fun probe(context: Context, wake: () -> WakeRecognition? = { null }): BackgroundMicProbe = probe ?: run {
        val app = context.applicationContext
        val random = SecureRandom()
        val recorder = ProbeRecorder(app)
        val port = wakePort(wake)
        BackgroundMicProbe(
            gate = gate,
            runner = BackgroundMicRunner(recorder, worker, app.mainExecutor, gate),
            clock = SystemClock::elapsedRealtime,
            watchdog = alarm,
            terminate = { terminate() },
            // Random generations: a Stop PendingIntent of an earlier process never matches a new run.
            generations = { random.nextLong() and Long.MAX_VALUE },
            wake = WakeRunner(recorder, port, worker, app.mainExecutor, gate)
        ).also { probe = it }
    }

    /**
     * The single foreground wake check of the process: one explicit tap on the visible screen, ordinary MIC, strict
     * health, at most 30 s. No service and no notification. The same gate, worker, watchdog, wake port and process
     * end as the probe, so it never runs together with any other audio operation. Created on first use; never
     * persisted, and it never starts by itself.
     */
    @Synchronized
    fun foregroundWake(context: Context, wake: () -> WakeRecognition? = { null }): ForegroundWake =
        foregroundWake ?: run {
            val app = context.applicationContext
            ForegroundWake(
                gate = gate,
                runner = WakeRunner(ProbeRecorder(app), wakePort(wake), worker, app.mainExecutor, gate, strict = true),
                clock = SystemClock::elapsedRealtime,
                watchdog = alarm,
                terminate = { terminate() }
            ).also { foregroundWake = it }
        }
}
